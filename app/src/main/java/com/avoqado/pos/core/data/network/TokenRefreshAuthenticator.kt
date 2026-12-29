package com.avoqado.pos.core.data.network

import android.util.Log
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.avoqado.pos.core.data.local.SecureStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 🔴 `@Singleton` NO es decorativo: el single-flight de abajo se apoya en que exista UNA
 * sola instancia con UN solo `refreshLock`. Hoy sobrevivía de casualidad —sólo lo inyecta
 * el provider `@Singleton` del OkHttpClient—, así que una segunda inyección habría creado
 * otro candado y roto el single-flight sin un solo error.
 */
@Singleton
class TokenRefreshAuthenticator @Inject constructor(
    private val secureStorage: SecureStorage,
    /**
     * Candado que abarca TAMBIÉN el refresco de `AuthRepository` (Retrofit). El
     * `refreshLock` de aquí abajo sólo ve a los hilos que entran por un 401; el incidente
     * del 2026-09-02 lo produjo el otro camino. Ver `RefrescoExclusivo`.
     */
    private val refrescoExclusivo: RefrescoExclusivo,
) : Authenticator {

    private val json = Json { ignoreUnknownKeys = true }

    private val refreshLock = Any()

    /**
     * De quién es cada sesión que se está renovando o abriendo en este momento (`staffId`). Con varias en la caja (hz:45c542ef:D4) sólo se
     * espera la PROPIA: si el SERVIDOR se tarda en abrir la de Beto, Carla cobra sin esperarlo. Por persona y no por sello, como
     * [RefrescoExclusivo]. Bajo [refreshLock].
     */
    private val enCurso = mutableSetOf<String?>()

    /**
     * Lo que dejó el ÚLTIMO refresco de cada sesión. Quien esperaba (Task 14) lo REUSA en vez de disparar el suyo — el servidor rota el
     * refresh token, así que un segundo refresco consumiría un grant ya usado y se leería como reutilización (revoca la sesión entera,
     * cajero fuera a media venta). Bajo [refreshLock].
     */
    private val ultimos = mutableMapOf<String?, RefreshOutcome>()

    /**
     * Cliente y base URL PROPIOS del refresco, deliberadamente separados del
     * OkHttpClient que arma NetworkModule — ese cliente necesita a este
     * Authenticator como su propio `.authenticator(...)`, así que usarlo aquí
     * sería un ciclo de dependencias (mismo patrón que
     * ManagerOverrideCoordinator; ver el comentario en NetworkModule.kt).
     * Producción usa los valores por defecto; las pruebas los sustituyen por
     * un MockWebServer — `internal var`, no parámetro del constructor, para
     * no obligar a Hilt/Dagger a resolver un `OkHttpClient`/`String` sueltos
     * que no tienen binding en el grafo.
     */
    internal var refreshHttpClient: OkHttpClient = ConexionesCompartidas.base.newBuilder()
        // Nace del mismo cliente base que el principal: reusa sus conexiones abiertas (ver ConexionesCompartidas).
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    internal var refreshBaseUrl: String = ApiConstants.BASE_URL

    /**
     * hz:fa9f0001:D3 (Codex r3 #6): los encabezados del aparato (`x-device-id`…) para la liga a otra sucursal. El SERVIDOR registra el
     * aparato en la sucursal nueva al ligarlo; sin ellos, la primera acción ahí puede salir «Este dispositivo todavía no está
     * registrado». Lo pone `NetworkModule` (aquí sería un ciclo de dependencias).
     */
    @Volatile
    internal var encabezadosDelAparato: okhttp3.Interceptor? = null

    /**
     * R105 (Codex r7 #2): plazo TOTAL de cada renovación (`callTimeout`: conectar, esperar y leer todo el cuerpo). Los de conexión y
     * lectura valen por cada operación del socket: una respuesta a gotas no los vence nunca, y como la renovación corre DENTRO de la
     * llamada que recibió el 401, cancelar esa llamada no la corta: se quedaba esperando sin fin (y con ella el candado de «Por pagar»).
     * Al vencer falla como sin red (`NetworkFailure`): la sesión sigue viva, igual que hoy. Se aplica a cada llamada, así vale también
     * para el cliente con guarda de WINDOWS. Las pruebas lo acortan.
     */
    internal var plazoTotalDelRefrescoMs: Long = 15_000L

    /**
     * A dónde va el rastro de un refresco que no se pudo hacer (punto 3 del arreglo de Testarudo,
     * 15-oct): sin esto el fallo no quedaba en ningún lado y la causa sólo se podía adivinar.
     * Las pruebas lo sustituyen; Crashlytics no está inicializado en una prueba unitaria.
     */
    /**
     * Reloj MONOTÓNICO en ms (las pruebas lo sustituyen). No la hora del aparato: si el sistema la corrige hacia atrás,
     * la ventana de [VENTANA_TRAS_FALLO_MS] se volvería una hora (auditoría de Codex, 16-oct).
     */
    internal var reloj: () -> Long = { System.nanoTime() / 1_000_000 }

    internal var reportarFallo: (SesionSinRenovar) -> Unit = { e ->
        runCatching {
            FirebaseCrashlytics.getInstance().apply {
                setCustomKey("sesion_sin_renovar_motivo", e.motivo)
                recordException(e)
            }
        }
    }

    /** Un reporte por ráfaga: con el internet caído, cada petición de la tablet pasaría por aquí. */
    @Volatile
    private var ultimoReporteMs: Long? = null

    /**
     * El último refresco de cada sesión que falló por red o SERVIDOR, y cuándo (ver [VENTANA_TRAS_FALLO_MS]). Por persona: con varias sesiones
     * en la caja (hz:45c542ef:D4), un tropiezo del SERVIDOR con la de Ana no deja 10 s sin cobrar a Carla. Bajo [refreshLock].
     */
    private val fallos = mutableMapOf<String?, Pair<RefreshOutcome, Long>>()

    /**
     * Resultado de UN intento de refresco. Nunca colapsa un fallo de RED y un
     * rechazo de NEGOCIO en el mismo `null`: esa mezcla era justo lo que
     * convertía cualquier apagón de wifi en un logout (Task 13,
     * offline-first-y-hub-lan.md §2.3: "un fallo de RED se convierte en
     * intent; un rechazo de NEGOCIO se propaga tal cual").
     */
    private sealed class RefreshOutcome {
        data class Success(
            val accessToken: String,
            val refreshToken: String,
            val marcasDeSucursal: List<com.avoqado.pos.core.data.local.MarcaDeSucursal> = emptyList(),
        ) : RefreshOutcome()
        /** [motivo] = `red:<clase del fallo>`, para el reporte. Nunca lleva tokens. */
        data class NetworkFailure(val motivo: String) : RefreshOutcome()

        /**
         * El servidor SÍ contestó, pero con algo que no afirma que el
         * refresh token murió (500/502/503/429, o un 200 con cuerpo
         * inválido). Se comporta EXACTAMENTE como `NetworkFailure`: nunca
         * cierra sesión. Encontrado en revisión (Crítico): un deploy normal
         * del backend —que aquí tarda minutos— responde 502/503 mientras
         * está arriba; sin este caso, cualquier POS con el access vencido
         * en ese instante perdía la sesión completa por un tropiezo
         * temporal del servidor, exactamente lo que estas dos tareas
         * existen para evitar.
         */
        data class TransientServerFailure(val httpCode: Int) : RefreshOutcome()

        /** El servidor respondió 401/403: dijo explícitamente que el refresh
         *  token ya no sirve. El ÚNICO caso (junto con no tener refresh
         *  token guardado) que cierra sesión. [porRelevo]: el rechazo trae
         *  `code: SESSION_SWITCHED_USER` (hz:5e806e4b:D7). [motivo]: lo que se le dice a la persona ([motivoParaLaPersona]).
         *  [codigo]: el `code` del SERVIDOR. */
        data class Rejected(val httpCode: Int, val porRelevo: Boolean = false, val motivo: String? = null, val codigo: String? = null) : RefreshOutcome()

        /** La renovación salió bien, pero mientras viajaba la sesión cambió (otra persona entró con su PIN, o se
         *  cerró): sus llaves no se guardan ni se reenvía nada con ellas (Codex, D9 del Cambio, 29-oct). */
        object SesionCambiada : RefreshOutcome()
    }

    /**
     * Marca una petición que NO se puede reenviar sola tras refrescar la sesión.
     *
     * 🔴 P1 de la auditoría de Codex (19-sep). Existe para la declaración del cajero «ya revisé la
     * terminal: no se cobró», que es una AFIRMACIÓN HUMANA sobre lo que alguien está viendo en ese
     * momento — y por eso el producto la definió online-only, sin cola y sin reintentos. Reenviarla
     * sola al refrescar el token la convierte en lo que se prohibió: una afirmación que se aplica
     * sin que nadie la vuelva a hacer.
     *
     * La sesión SÍ se refresca (echar al cajero a media venta sería peor); lo que no se hace es
     * repetir la petición. El llamador recibe el 401 y le pide al cajero que confirme otra vez.
     */
    companion object {
        const val NO_AUTO_RETRY_HEADER = "X-No-Auto-Retry"

        private const val VENTANA_DE_REPORTE_MS = 5 * 60_000L

        /** Tras un refresco fallido por red/servidor, nadie vuelve a intentarlo durante esta ventana. */
        const val VENTANA_TRAS_FALLO_MS = 10_000L

        /** `switch-user` con credencial: a quien entra le cambiaron el PIN, ya no trabaja aquí o la credencial es de otro aparato. */
        const val CREDENCIAL_YA_NO_VALE = 422
        /** Los `code` con que `switch-user` dice que en esa sucursal nadie puede entrar (suspendida, cerrada o con el alta a medias). */
        private val LA_SUCURSAL_NO_ABRE = setOf(SUCURSAL_NO_OPERA, "ALTA_SIN_TERMINAR")
        const val ESPERA_A_QUE_SE_LIBERE_MS = 50L
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        val requestPath = response.request.url.encodedPath

        // Los endpoints que validan un PIN devuelven 401 cuando el PIN está mal — y eso NO
        // significa que la sesión del aparato haya muerto. Refrescar y reintentar aquí es peor
        // que inútil: al fallar la segunda vez, el autenticador concluye que el refresh token ya
        // no sirve y CIERRA LA SESIÓN.
        //
        // 🔴 Medido en la Samsung el 2026-08-29: al teclear un PIN en «Cambiar usuario», la app
        // se fue a la pantalla de login. Servidor: `switch-user 401 → refresh 200 → switch-user
        // 401` y fuera. Alguien que se equivoca de PIN perdía su sesión — justo en el mostrador.
        // El reloj checador ya había chocado con esto y por eso su ruta estaba exenta; faltaba
        // la de cambiar de usuario.
        if (requestPath.contains("/mobile/venues/") && requestPath.contains("/time-clock/")) {
            return null
        }
        // Cambiar usuario y el PIN del gerente (D16): lo de arriba, salvo que el 401 sea del TOKEN y no del PIN (el SERVIDOR
        // lo dice con `error: Unauthorized`). Con la sesión vencida, un PIN correcto se leía como «PIN incorrecto» o «Tu
        // sesión expiró». Se renueva y se reintenta una sola vez; el 401 del reintento es del PIN y no cierra la sesión.
        if (requestPath.contains("/mobile/venues/") &&
            (requestPath.contains("/auth/switch-user") || requestPath.endsWith("/permission-overrides")) &&
            (response.request.header("X-Retry-After-Refresh") != null || !esRechazoDelToken(response))
        ) {
            return null
        }

        // 🔴 El PROPIO refresco viaja sin Authorization (`AuthInterceptor` lo excluye), así
        // que su 401 nunca puede significar «el access venció»: significa que el refresh
        // token no sirve. Sin esta exención, un 401 del refresco que hace `AuthRepository`
        // por Retrofit hace que OkHttp invoque a este autenticador, que manda OTRO refresco
        // con el token recién rotado — y eso sí es reutilización de verdad: el servidor
        // revoca la familia y la sesión entera. Misma familia que las dos exenciones de
        // arriba: un 401 que no habla del access token no se responde refrescando.
        if (requestPath.endsWith("/auth/refresh")) {
            return null
        }

        val sello = response.request.sello

        // 🔴 D4 (29-oct): la petición salió con la sesión de [sello]. Si mientras viajaba salió esa persona de esta caja, su 401
        // es de una sesión que ya no está: no se renueva la de quien está ahora ni se le reenvía lo de otra persona. El
        // 401 llega a quien la mandó, que lo trata como siempre (pausa, aviso), sin cerrar la sesión de nadie. Sin sello
        // (no pasó por `AuthInterceptor`; en la app no pasa) se queda como antes. hz:45c542ef:D4: si su sesión quedó guardada,
        // sigue aquí y se renueva ésa. También la que ya se reenvió: si la caja se fue a otra sucursal, su «no» era de la anterior (hz:4c6cc82a:D19).
        if (sello != null && !sigueEnLaCaja(sello)) {
            Log.w("🔐", "401 de una sesión que ya no está: no se renueva ni se reenvía")
            return null
        }

        if (response.request.header("X-Retry-After-Refresh") != null) {
            // hz:5e806e4b:D7 (B′): renovó bien justo antes de que el SERVIDOR cerrara la sesión por un relevo en camino.
            if (rechazoPorRelevoEnCurso(response, sello)) return null
            // Esta petición YA se reintentó una vez con el token que un
            // refresco EXITOSO dejó vigente (ver `buildRetry`: el header sólo
            // se agrega tras un `RefreshOutcome.Success`), y aun así volvió
            // 401. Un fallo de RED nunca produce un reintento, así que esta
            // rama sólo se alcanza con una respuesta HTTP real del servidor:
            // es rechazo de negocio de verdad.
            // Sólo si la sesión sigue con el access con que salió: si mientras tanto entró otra persona, no se la expulsa.
            val accessUsado = response.request.header("Authorization")?.removePrefix("Bearer ")
            if (secureStorage.clearSessionSiSigueElAccess(accessUsado)) Log.e("🔐", "Token refresh failed - logging out")
            else Log.w("🔐", "401 tras renovar, pero la sesión ya es otra: no se cierra")
            return null
        }

        // hz:5e806e4b:D7 (B′): el SERVIDOR cerró esta sesión porque otra persona entró con su PIN y ese relevo sigue en camino.
        if (rechazoPorRelevoEnCurso(response, sello)) return null

        val quien = secureStorage.sesionDe(sello ?: secureStorage.generacion)?.staffId
        synchronized(refreshLock) {
            if (quien in enCurso) {
                // Otro hilo ya está refrescando esta misma sesión (Task 14): esperar su
                // resultado y REUSARLO en vez de refrescar también.
                while (quien in enCurso) {
                    try {
                        (refreshLock as Object).wait(10_000)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                // El líder ya notificó: si dejó éxito, reintentamos con el token nuevo. Si dejó fallo
                // de red, esta petición falla igual que la suya (sin red); si
                // dejó rechazo, no reintentamos — nada nuevo que probar.
                val delLider = ultimos[quien]
                if (delLider is RefreshOutcome.NetworkFailure || delLider is RefreshOutcome.TransientServerFailure) {
                    fallarSinRed(response, delLider, reportar = false)
                }
                return if (noReenviar(response)) null else buildRetry(response, delLider, sello)
            }
            // 🔴 Ráfaga (QA en la D3, 16-oct): al reabrir con el servidor caído, cada petición del arranque
            // disparaba su propio refresco en cuanto el anterior fallaba — 17 en 4 s. Si el último falló por
            // red/servidor hace menos de [VENTANA_TRAS_FALLO_MS], esta petición falla igual, sin volver a pedir.
            // `in 0 until`: un transcurrido NEGATIVO (reloj que retrocede) da la ventana por vencida, nunca la alarga.
            fallos[quien]?.takeIf { (_, cuando) -> reloj() - cuando in 0 until VENTANA_TRAS_FALLO_MS }
                ?.let { (previo, _) -> fallarSinRed(response, previo, reportar = false) }
            enCurso += quien
            ultimos.remove(quien)
        }

        try {
            val porAbrir = secureStorage.sesionDe(sello ?: secureStorage.generacion)?.takeIf { it.refresh == null }?.porAbrir
            val outcome = if (porAbrir != null) abrirLaDe(porAbrir) else renovarEnTurno(sello)
            synchronized(refreshLock) {
                ultimos[quien] = outcome
                if (outcome is RefreshOutcome.NetworkFailure || outcome is RefreshOutcome.TransientServerFailure) {
                    fallos[quien] = outcome to reloj()
                } else {
                    fallos.remove(quien)
                }
            }
            return applyOutcome(response, outcome, sello)
        } finally {
            synchronized(refreshLock) {
                enCurso -= quien
                (refreshLock as Object).notifyAll()
            }
        }
    }

    /** ¿La sesión con que salió [sello] sigue en esta caja, en la pantalla o guardada (hz:45c542ef:D4)? */
    private fun sigueEnLaCaja(sello: Long): Boolean = secureStorage.siSigueLaGeneracion(sello) || secureStorage.accessSiSigue(sello) != null

    /**
     * Renueva la de [sello] DENTRO del turno de su dueña: mientras corre, cualquier otro refresco de esa misma sesión (el de `AuthRepository`,
     * el de quien la usa para abrir la suya) espera en vez de solaparse. El refresh token se LEE ahí adentro, no antes de pedir el turno: si
     * otro camino acabara de rotarlo mientras esperábamos, el de fuera ya está consumido y mandarlo sería justo el doble refresco que ese
     * turno existe para evitar. Y si alguien la renovó durante esa espera, ya está fresca: no se pide otra vez.
     */
    private fun renovarEnTurno(sello: Long?): RefreshOutcome {
        val suya = secureStorage.sesionDe(sello ?: secureStorage.generacion)
        return refrescoExclusivo.enExclusiva(suya?.staffId) { renovarSiSigueSiendo(suya?.access, sello) }
    }

    /** [antes]: el access que tenía cuando se decidió renovarla. Si ya es otro, alguien la renovó. */
    private fun renovarSiSigueSiendo(antes: String?, sello: Long?): RefreshOutcome {
        val hoy = secureStorage.sesionDe(sello ?: secureStorage.generacion)
        return if (antes != null && hoy?.access != null && hoy.access != antes && hoy.refresh != null) RefreshOutcome.Success(hoy.access, hoy.refresh)
        else renovarLaDe(sello)
    }

    /**
     * Renueva la sesión de [sello] y la guarda donde esté en ese momento, comparando con la llave que se mandó: si ya es otra, no se pisa.
     * Corre dentro de `RefrescoExclusivo`.
     */
    private fun renovarLaDe(sello: Long?): RefreshOutcome {
        // Sin sesión: entró o salió alguien mientras esta petición esperaba turno (el refresh guardado ya es de otra sesión, y renovarla por
        // un 401 ajeno no le toca; Codex plan r1 #3), o ya no hay nadie adentro (una consulta que salió después del cierre: no hay nada que
        // cerrar otra vez; D4, iPhone 30-oct).
        val suya = secureStorage.sesionDe(sello ?: secureStorage.generacion) ?: return RefreshOutcome.SesionCambiada
        val refreshToken = suya.refresh ?: return when {
            suya.porAbrir != null -> RefreshOutcome.SesionCambiada // entró alguien sin internet mientras se esperaba el turno
            // Sin refresh token no hay nada que intentar: no es un fallo de red, es una sesión que ya no existe localmente.
            secureStorage.clearSessionSiSigue(null) -> RefreshOutcome.Rejected(httpCode = 0)
            else -> RefreshOutcome.SesionCambiada
        }
        // hz:4c6cc82a:D19: sólo la caja sabe en qué sucursal está (pudo cambiarse sin internet y su llave seguir en la anterior). Con eso el
        // SERVIDOR cierra a quien le quitaron ésa y no saca a quien ya se fue a otra suya. Una guardada sigue en la de su llave.
        val caja = (if (suya.staffId == secureStorage.userId) secureStorage.venueId else suya.sucursal)?.takeIf { it.isNotBlank() }
        return when (val r = refreshTokens(refreshToken, caja = caja)) {
            is RefreshOutcome.Success -> {
                // hz:ddfcd1d0:D5: las marcas son de las sucursales, no de la sesión: se guardan aunque la sesión ya sea otra.
                secureStorage.anotarMarcas(r.marcasDeSucursal)
                if (secureStorage.updateTokensSiSigue(refreshToken, r.accessToken, r.refreshToken)) r else RefreshOutcome.SesionCambiada
            }
            // El rechazo cierra sólo la sesión que se renovó: uno tardío no expulsa a quien entró después. Y uno «fue un
            // relevo» con el relevo en camino no cierra (hz:5e806e4b:D7, B′): lo anota para cuando el relevo termine.
            is RefreshOutcome.Rejected ->
                if (r.porRelevo && secureStorage.anotarRechazoPorRelevo(sello)) {
                    Log.w("🔐", "Renovación rechazada por un relevo en camino: no se cierra")
                    RefreshOutcome.SesionCambiada
                } else if (secureStorage.clearSessionSiSigue(refreshToken, r.motivo, en = caja)) r
                else RefreshOutcome.SesionCambiada
            else -> r
        }
    }

    /**
     * hz:45c542ef:D4 · Abre la sesión de quien entró sin internet. El SERVIDOR sólo la abre encima de una sesión viva de ESTE aparato: se
     * renueva la de cualquiera que la conserve en la caja (que no cambia de dueña ni se cierra) y con ella se manda la credencial.
     *
     * Con la primera que esté libre: nadie espera lo de otra persona si hay con qué. Se vuelven a mirar en cada vuelta: mientras se pide con
     * la de Ana, la suya se puede ir y Beto ya tener la de él. Si con una no se pudo, la que sigue: ese «no» puede ser de Ana (es de otra
     * sucursal, ya cerraron la suya) y no de quien entra. Sólo si ninguna sirve hay que iniciar sesión.
     */
    private fun abrirLaDe(quien: com.avoqado.pos.core.data.local.PorAbrir): RefreshOutcome {
        val alVerla = mutableMapOf<Long, String?>() // el access que traía cada una: si cambia mientras se espera, ya la renovaron
        val probadas = mutableSetOf<Long>()
        var tropiezo: RefreshOutcome? = null
        var negada = RefreshOutcome.Rejected(httpCode = 0)
        while (true) {
            val quedan = synchronized(secureStorage) {
                val sellos = secureStorage.sellosConLlave() - probadas
                if (sellos.isEmpty()) return tropiezo ?: noEntra(quien, negada)
                sellos.mapNotNull { sello -> secureStorage.sesionDe(sello)?.let { sello to it } }
            }
            quedan.forEach { (sello, suya) -> alVerla.getOrPut(sello) { suya.access } }
            var viva: RefreshOutcome? = null
            var suSucursal: String? = null
            for ((sello, suya) in quedan) {
                viva = refrescoExclusivo.siEstaLibre(suya.staffId) { renovarSiSigueSiendo(alVerla[sello], sello) } ?: continue
                probadas += sello
                suSucursal = com.avoqado.pos.bloqueo.sucursalDelToken(suya.access)
                break
            }
            if (viva == null) {
                // ponytail: sondeo, sólo mientras TODAS se están renovando; cada renovación tiene su plazo total.
                try {
                    Thread.sleep(ESPERA_A_QUE_SE_LIBERE_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return RefreshOutcome.NetworkFailure("interrumpido")
                }
                continue
            }
            when (val r = if (viva is RefreshOutcome.Success) pedirSuSesion(viva.accessToken, quien) else viva) {
                is RefreshOutcome.NetworkFailure -> return r
                is RefreshOutcome.TransientServerFailure -> tropiezo = r
                is RefreshOutcome.Rejected -> {
                    val alAbrir = viva is RefreshOutcome.Success
                    // Al renovar, la que no opera es la sucursal de ESA sesión, que puede no ser la de quien entra.
                    val esDeLaSucursal = r.codigo in LA_SUCURSAL_NO_ABRE && (alAbrir || suSucursal == quien.venueId)
                    // Al abrir, éstos son de quien entra o de su sucursal, no de la sesión con que se pidió: con otra dirían lo mismo.
                    if (alAbrir && (esDeLaSucursal || r.httpCode == CREDENCIAL_YA_NO_VALE)) return noEntra(quien, r)
                    if (r.motivo != null && (alAbrir || esDeLaSucursal)) negada = r // lo que se le dice si ninguna sirve
                }
                else -> if (viva is RefreshOutcome.Success) return r // se abrió, o quien entraba ya no está
            }
        }
    }

    private fun noEntra(quien: com.avoqado.pos.core.data.local.PorAbrir, negada: RefreshOutcome.Rejected): RefreshOutcome =
        if (secureStorage.clearSessionSiSigueLaCredencial(quien.credencial, negada.motivo ?: NO_SE_ABRIO_SU_SESION)) negada else RefreshOutcome.SesionCambiada

    /** Pide la sesión de [quien] encima de la de [access]. Un «no» del SERVIDOR regresa tal cual: [abrirLaDe] decide de quién es. */
    private fun pedirSuSesion(access: String, quien: com.avoqado.pos.core.data.local.PorAbrir): RefreshOutcome {
        val request = Request.Builder()
            .url("$refreshBaseUrl/mobile/venues/${quien.venueId}/auth/switch-user")
            .header("ngrok-skip-browser-warning", "true")
            .header("Authorization", "Bearer $access")
            .post(json.encodeToString(ConCredencial.serializer(), ConCredencial(quien.credencial)).toRequestBody("application/json".toMediaType()))
            .build()
        // 401 y 403: con ESTA sesión no (no es de aquí), o la sucursal no opera ([LA_SUCURSAL_NO_ABRE]). El 401 del TOKEN es otra cosa: se
        // acaba de renovar, así que es el SERVIDOR que no pudo leer la sesión en su base (hz:4e87da3e:D10: contesta 401 a propósito).
        val r = pedirLlaves(request, conElAparato = true) {
            it.code == 403 || it.code == CREDENCIAL_YA_NO_VALE || (it.code == 401 && !esRechazoDelToken(it))
        }
        return if (r is RefreshOutcome.Success && !secureStorage.abrirSiSigue(quien.credencial, r.accessToken, r.refreshToken)) RefreshOutcome.SesionCambiada
        else r
    }

    private fun applyOutcome(response: Response, outcome: RefreshOutcome, sello: Long?): Request? {
        return when (outcome) {
            is RefreshOutcome.Success -> {
                Log.d("🔐", "Token refreshed successfully")
                if (noReenviar(response)) null else buildRetry(response, outcome, sello)
            }
            is RefreshOutcome.NetworkFailure -> {
                // offline-first-y-hub-lan.md §2.3: un fallo de RED se
                // convierte en "sigue vivo", nunca en logout. La sesión, el
                // outbox y la pantalla se quedan como están; esta petición
                // falla como lo que es —falta de red— y se reintenta cuando
                // vuelva. 🔴 Antes devolvía null y el 401 «Token has expired»
                // llegaba tal cual al cajero (Testarudo, 15-oct).
                Log.e("🔐", "Token refresh failed: sin red (${outcome.motivo}) - la sesion sigue viva")
                fallarSinRed(response, outcome, reportar = true)
            }
            is RefreshOutcome.TransientServerFailure -> {
                // El servidor contestó (no fue un fallo de red), pero con
                // algo que tampoco afirma que la sesión murió — se trata
                // IGUAL que NetworkFailure: nunca cierra sesión.
                Log.e("🔐", "Token refresh failed: error transitorio del servidor (${outcome.httpCode}) - la sesion sigue viva")
                fallarSinRed(response, outcome, reportar = true)
            }
            RefreshOutcome.SesionCambiada -> {
                Log.w("🔐", "La sesión cambió mientras se renovaba: no se guarda ni se reenvía")
                null
            }
            is RefreshOutcome.Rejected -> {
                // El servidor respondió 401/403: dijo explícitamente que el
                // refresh token ya no sirve (vencido de verdad, o
                // reutilización detectada y la familia entera fue
                // revocada), o no había refresh token guardado. Eso SÍ es
                // logout real.
                // La sesión ya se cerró al decidir (bajo el candado de SecureStorage, sólo si era la renovada).
                Log.e("🔐", "Token refresh rejected by server (${outcome.httpCode}) - logging out")
                null
            }
        }
    }

    /**
     * La petición no se pudo autenticar porque no hubo red para renovar la sesión: falla como
     * falta de red ([SesionSinRenovar], un IOException) y no con el 401. Lo que ya sabe tratar la
     * falta de red (encolar el efectivo, «Sin conexión», reintentar) lo trata bien sin cambiarlo.
     */
    private fun fallarSinRed(response: Response, outcome: RefreshOutcome, reportar: Boolean): Nothing {
        val motivo = when (outcome) {
            is RefreshOutcome.NetworkFailure -> outcome.motivo
            is RefreshOutcome.TransientServerFailure -> "servidor:${outcome.httpCode}"
            else -> "desconocido"
        }
        val error = SesionSinRenovar(motivo)
        val ahora = reloj()
        val previo = ultimoReporteMs
        if (reportar && (previo == null || ahora - previo !in 0..VENTANA_DE_REPORTE_MS)) {
            ultimoReporteMs = ahora
            reportarFallo(error)
        }
        // OkHttp no cierra el cuerpo del 401 si el autenticador lanza: se cierra aquí. `body?`,
        // no `response.close()`: éste truena con una respuesta sin cuerpo.
        response.body?.close()
        throw error
    }

    /**
     * hz:5e806e4b:D7 (B′): ¿el 401 dice que el SERVIDOR cerró la sesión porque otra persona entró con su PIN en este aparato, y ese
     * relevo sigue en camino? Entonces no se renueva ni se cierra: la consulta recibe su 401, como hoy, y si el relevo termina sin
     * instalar a nadie lo cierra él (`SecureStorage.terminarRelevo`). Sin relevo en curso es la respuesta perdida del PIN y sigue el
     * camino de hoy. Ésta es la única decisión de cierre por un 401 marcado: ningún lector de 401 la toma por su cuenta.
     */
    private fun rechazoPorRelevoEnCurso(response: Response, sello: Long?): Boolean {
        val cuerpo = try { response.peekBody(4096).string() } catch (_: Exception) { null }
        if (!esRechazoPorRelevo(cuerpo) || !secureStorage.anotarRechazoPorRelevo(sello)) return false
        Log.w("🔐", "401 de la sesión que cerró un relevo en camino: no se renueva ni se cierra")
        return true
    }

    /**
     * ¿El 401 lo dio el middleware del token? Un cuerpo ilegible no lo prueba: `false`, como un PIN equivocado. hz:4e87da3e:D5: también
     * si dice que la sesión ya se cerró (`code: SESSION_CLOSED`, p. ej. sacaron el aparato desde el panel): no es el PIN.
     */
    private fun esRechazoDelToken(response: Response): Boolean = try {
        val raiz = json.parseToJsonElement(response.peekBody(4096).string()) as? kotlinx.serialization.json.JsonObject
        (raiz?.get("error") as? kotlinx.serialization.json.JsonPrimitive)?.content == "Unauthorized" ||
            (raiz?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.content == "SESSION_CLOSED"
    } catch (_: Exception) {
        false
    }

    /** ¿Esta petición prohíbe el reenvío automático? Ver [NO_AUTO_RETRY_HEADER]. */
    private fun noReenviar(response: Response): Boolean =
        response.request.header(NO_AUTO_RETRY_HEADER) != null

    /**
     * El reenvío sale con el access de SU sesión, leído al armarlo: si entre guardar la renovación y reenviar entró
     * otra persona, no se reenvía (D4). Sin sello, con el del refresco, como antes.
     */
    private fun buildRetry(response: Response, outcome: RefreshOutcome?, sello: Long?): Request? {
        val success = outcome as? RefreshOutcome.Success ?: return null
        // La que acaba de dar el SERVIDOR y no la que se lea del disco: en WINDOWS, si el disco no la guardó, se leería la vencida, y el 401
        // del reenvío cerraba la sesión (hz:45c542ef:D4). La siguiente renovación manda la llave vieja y el SERVIDOR la recupera.
        if (sello != null && secureStorage.accessSiSigue(sello) == null) return null
        return reenvio(response, success.accessToken)
    }

    private fun reenvio(response: Response, access: String): Request = response.request.newBuilder()
        .header("Authorization", "Bearer $access")
        .header("X-Retry-After-Refresh", "true")
        .build()

    /**
     * hz:fa9f0001:D3 (dirección A, Astra): la renovación que liga la sesión a otra sucursal, por el mismo camino síncrono y con el mismo
     * plazo total que la del 401. Por el cliente de Retrofit podía quedarse esperando turno detrás de las peticiones que esperan esta
     * misma renovación (el despachador de OkHttp tiene cupo por servidor) y no terminar nunca. Bloquea: llamarla fuera del hilo de
     * pantalla y dentro de `RefrescoExclusivo`. `null` = no se renovó (sin red, el SERVIDOR tropezó o la negó): nada se guardó.
     */
    internal fun renovarParaLaSucursal(refreshToken: String, venueId: String): com.avoqado.pos.auth.data.model.RefreshResponse? =
        (refreshTokens(refreshToken, venueId, conElAparato = true) as? RefreshOutcome.Success)
            ?.let { com.avoqado.pos.auth.data.model.RefreshResponse(it.accessToken, it.refreshToken, it.marcasDeSucursal) }

    /** [venueId]: a cuál se cambia. [caja]: en cuál está quien sólo renueva. */
    private fun refreshTokens(refreshToken: String, venueId: String? = null, conElAparato: Boolean = false, caja: String? = null): RefreshOutcome {
        val body = json.encodeToString(
            TokenRefreshRequest.serializer(),
            TokenRefreshRequest(refreshToken, venueId, caja),
        ).toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url("$refreshBaseUrl/mobile/auth/refresh")
            .header("ngrok-skip-browser-warning", "true")
            .post(body)
            .build()
        // SÓLO 401/403 es el servidor afirmando que el refresh token murió.
        return pedirLlaves(request, conElAparato) { it.code == 401 || it.code == 403 }
    }

    /** Manda [request], que contesta con las llaves de una sesión. [laNiega]: ¿con eso el SERVIDOR la niega de verdad? */
    private fun pedirLlaves(request: Request, conElAparato: Boolean, laNiega: (Response) -> Boolean): RefreshOutcome {
        return try {
            refreshHttpClient.newBuilder().callTimeout(plazoTotalDelRefrescoMs, TimeUnit.MILLISECONDS)
                .apply { if (conElAparato) encabezadosDelAparato?.let { addInterceptor(it) } }.build()
                .newCall(request).execute().use { httpResponse ->
                if (httpResponse.isSuccessful) {
                    val tokens = httpResponse.body?.string()?.let {
                        json.decodeFromString<TokenRefreshResponse>(it)
                    }
                    if (tokens != null) {
                        RefreshOutcome.Success(tokens.accessToken, tokens.refreshToken, tokens.marcasDeSucursal)
                    } else {
                        // 200 sin cuerpo utilizable: SÍ hubo respuesta, pero
                        // ninguna que afirme que el refresh token es
                        // inválido. Nunca cerramos sesión por algo que el
                        // servidor no dijo.
                        RefreshOutcome.TransientServerFailure(httpResponse.code)
                    }
                } else if (laNiega(httpResponse)) {
                    // Cualquier otro código (500/502/503/429…)
                    // es el servidor tropezando, no negando la sesión —
                    // clasificarlo aquí desloguearía a cualquier POS con el
                    // access vencido durante un deploy normal del backend.
                    val cuerpo = try { httpResponse.body?.string() } catch (_: IOException) { null }
                    RefreshOutcome.Rejected(
                        httpResponse.code, esRechazoPorRelevo(cuerpo), motivoParaLaPersona(httpResponse.code, cuerpo),
                        ServerErrorText.mensajeYCodigo(cuerpo).second,
                    )
                } else {
                    RefreshOutcome.TransientServerFailure(httpResponse.code)
                }
            }
        } catch (e: IOException) {
            // Sin conexión, DNS, timeout, host inalcanzable: la definición
            // exacta de "fallo de RED" de offline-first-y-hub-lan.md §2.3.
            Log.e("🔐", "Token refresh network error: ${e.message}")
            RefreshOutcome.NetworkFailure("red:${e.javaClass.simpleName}")
        } catch (e: Exception) {
            // JSON corrupto u otro tropiezo que tampoco es el servidor
            // afirmando que la sesión murió. Sólo el TIPO: el mensaje de
            // kotlinx.serialization trae el cuerpo tras «JSON input:», y ahí
            // viajan los tokens de la sesión — no van a logcat.
            Log.e("🔐", "Token refresh unexpected error: ${e.javaClass.simpleName}")
            RefreshOutcome.NetworkFailure("servidor:ilegible:${e.javaClass.simpleName}")
        }
    }
}

/** hz:5e806e4b:D7 (B′): el `code` con que el SERVIDOR dice «esta sesión la cerró un relevo por PIN en este aparato». */
internal const val SESION_CERRADA_POR_RELEVO = "SESSION_SWITCHED_USER"

/** hz:77a30fe8:D8: el `code` con que el SERVIDOR dice «la sucursal de esta sesión ya no opera» (suspendida o cerrada). */
internal const val SUCURSAL_NO_OPERA = "VENUE_NOT_OPERATIONAL"

/**
 * hz:4c6cc82a:D19: el `code` con que el SERVIDOR dice «a ESTA persona le quitaron la sucursal». No es [SUCURSAL_NO_OPERA]: a quien entró sin
 * internet y abre su sesión con ésta no le quitaron nada.
 */
internal const val ACCESO_QUITADO = "VENUE_ACCESS_REVOKED"

/**
 * hz:77a30fe8:D8: el motivo de un rechazo que sí le sirve a la persona: el de un 403, el de su sucursal suspendida o el de que se la
 * quitaron. El de una llave vencida («Token de refresco inválido o expirado») no se enseña, y un cuerpo que no es del SERVIDOR no trae
 * ninguno. El de una credencial que ya no vale lo pone la caja: el del SERVIDOR («Escribe tu PIN para entrar.») no explica por qué salió
 * (hz:45c542ef:D4).
 */
internal fun motivoParaLaPersona(httpCode: Int, cuerpo: String?): String? =
    if (httpCode == TokenRefreshAuthenticator.CREDENCIAL_YA_NO_VALE) EL_PIN_YA_NO_SIRVE
    else ServerErrorText.mensajeYCodigo(cuerpo).let { (mensaje, codigo) ->
        mensaje.takeIf { httpCode == 403 || codigo == SUCURSAL_NO_OPERA || codigo == ACCESO_QUITADO }
    }

/** hz:4c6cc82a:D19: entró sin internet y, al volver, ninguna sesión de la caja sirvió para abrir la suya (le quitaron el acceso a la otra). */
internal const val NO_SE_ABRIO_SU_SESION = "Volvió el internet y esta caja no pudo abrir tu sesión. Vuelve a iniciar sesión."

internal const val EL_PIN_YA_NO_SIRVE =
    "Volvió el internet y el PIN con que entraste ya no sirve: te lo cambiaron o ya no tienes acceso a esta sucursal. Vuelve a iniciar sesión."

/** ¿El cuerpo de un 401 dice que la sesión la cerró un relevo por PIN? Un cuerpo ilegible no lo prueba: `false`. */
internal fun esRechazoPorRelevo(cuerpo: String?): Boolean = try {
    val raiz = kotlinx.serialization.json.Json.parseToJsonElement(cuerpo ?: return false) as? kotlinx.serialization.json.JsonObject
    (raiz?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.content == SESION_CERRADA_POR_RELEVO
} catch (_: Exception) {
    false
}

@Serializable
private data class TokenRefreshRequest(val refreshToken: String, val venueId: String? = null, val sucursalDeLaCaja: String? = null)

/** hz:45c542ef:D4 · `switch-user` sin PIN: con una credencial el SERVIDOR nunca cierra la sesión con que se pide. */
@Serializable
private data class ConCredencial(val credencial: String)

@Serializable
private data class TokenRefreshResponse(
    val accessToken: String,
    val refreshToken: String,
    val marcasDeSucursal: List<com.avoqado.pos.core.data.local.MarcaDeSucursal> = emptyList(),
)
