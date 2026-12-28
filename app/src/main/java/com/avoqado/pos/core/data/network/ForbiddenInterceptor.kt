package com.avoqado.pos.core.data.network

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class ForbiddenResponse(
    val error: String? = null,
    val message: String? = null,
    val required: String? = null,
    val userRole: String? = null,
    /**
     * Sólo viene cuando el 403 es del CANDADO DE PLAN, no de permisos. Se
     * distingue porque presentarlo como "no tienes permisos" manda al mesero a
     * pedirle permisos a su jefe en vez de al upsell — el mismo bug que iOS ya
     * documenta haber evitado en `APIClient.swift`.
     */
    val featureCode: String? = null,
    /**
     * Sólo viene cuando el venue activó el PIN de autorización de gerente Y el
     * 403 es de permisos. `null` (server viejo o switch apagado) = no se ofrece
     * teclado; el comportamiento es exactamente el de hoy.
     */
    val overridable: Boolean? = null,
)

/** hz:ddfcd1d0:D5: casi siempre es falta de permiso, pero no todo «no» lo es (las ventas apagadas tampoco). */
data class AvisoDeRechazo(
    val titulo: String,
    val mensaje: String,
    /** Con qué sesión salió la petición: puede esperar a que haya pantalla, y para entonces ya entró otra persona (hz:801a9cf9:D2, Codex r13). */
    val sesion: Long? = null,
)

@Singleton
class ErrorNotifier @Inject constructor() {
    private val _forbiddenError = MutableStateFlow<AvisoDeRechazo?>(null)
    val forbiddenError: StateFlow<AvisoDeRechazo?> = _forbiddenError.asStateFlow()

    /** Título y texto viajan JUNTOS (Codex r16): dos rechazos casi a la vez no pueden cruzar el título de uno con el texto del otro. */
    fun notify(message: String, titulo: String = TITULO_SIN_PERMISO, sesion: Long? = null) {
        _forbiddenError.value = AvisoDeRechazo(titulo, message, sesion)
    }

    companion object {
        const val TITULO_SIN_PERMISO = "No tienes permiso"
        const val TITULO_VENTAS_APAGADAS = "Ventas apagadas"
        const val TITULO_SIN_ACCESO = "Sin acceso"
        const val VENTAS_APAGADAS =
            "Esta sucursal tiene las ventas apagadas: aquí no se vende. Si aquí sí se debe vender, pídele al dueño que lo revise en el panel."
    }

    /** Sólo borra [leido]: si mientras se leía llegó otro, ése se queda. */
    fun clear(leido: AvisoDeRechazo? = _forbiddenError.value) {
        _forbiddenError.compareAndSet(leido, null)
    }
}

class ForbiddenInterceptor(
    private val errorNotifier: ErrorNotifier,
    private val overrideCoordinator: ManagerOverrideCoordinator,
    /** hz:133bb4b6:D4: ¿el token sigue en la sucursal anterior tras un cambio ([com.avoqado.pos.core.data.local.SecureStorage.sucursalPorLigar])? */
    private val sucursalPorLigar: () -> Boolean = { false },
    /** ¿La sesión sigue siendo la del sello de la petición? (D4). Las pruebas que no lo miran la dan por buena. */
    private val sigueLaSesion: (Long) -> Boolean = { true },
) : Interceptor {

    companion object {
        /** Marca las peticiones que corren solas, sin que nadie las pida. */
        const val BACKGROUND_HEADER = "X-Avoqado-Background"

        /** La función interpreta y presenta su propio error con contexto operativo. */
        const val LOCAL_ERROR_HEADER = "X-Avoqado-Local-Error"

        /**
         * La petición corre con un plazo CORTO y no puede quedarse esperando a
         * que una persona teclee un PIN.
         *
         * 🔴 Lo pone la ruta del dinero (`OrderRepository.moneyClient`,
         * `callTimeout` de 15 s). Sin esto, el teclado se abría DENTRO de la
         * llamada: a los 15 s OkHttp la cancelaba con `InterruptedIOException`,
         * que `isQueueableError` clasifica como fallo de red — y una venta que
         * el server RECHAZÓ por permisos terminaba encolada, pintada como
         * cobrada, sumada al corte y con su comanda impresa. Marcada así, el
         * 403 vuelve como RESPUESTA (no como excepción) y sigue el camino de
         * siempre: rechazo de negocio, visible, sin encolar.
         */
        const val FAIL_FAST_HEADER = "X-Avoqado-Fail-Fast"

        /** Token de un solo uso del PIN de autorización de gerente. */
        const val PERMISSION_OVERRIDE_HEADER = "X-Permission-Override"

        /** Permisos 4e-4 (hz:1c2e2347:D7): en una LECTURA, el PIN del gerente atado a una operación. En un registro va en el cuerpo. */
        const val AUTORIZACION_ATADA_HEADER = "X-Autorizacion-Atada"

        /**
         * D24: las consultas que salieron JUNTAS (Informes pone la misma en sus 4). Si el servidor las rechaza por el mismo
         * permiso, comparten UN PIN de gerente en vez de abrir un teclado cada una. Sin ella, un PIN por petición.
         */
        const val RAFAGA_HEADER = "X-Avoqado-Rafaga"

        /**
         * hz:a3cf9914:D28: la respuesta del reenvío con el PIN del gerente. Sólo la lee [sinConfirmarTrasAutorizar]; ningún otro
         * lector de encabezados la mira.
         */
        const val CON_AUTORIZACION_HEADER = "X-Avoqado-Con-Autorizacion"
    }

    private val json = Json { ignoreUnknownKeys = true }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // hz:133bb4b6:D4: se mira AL SALIR (la liga puede terminar mientras la petición viaja).
        val salioSinLigar = sucursalPorLigar()
        val response = chain.proceed(request)

        // 🔴 Un rechazo de una tarea de FONDO no interrumpe a nadie.
        //
        // Este interceptor es global, así que el replay del outbox — que corre
        // solo, sin que nadie lo pida — sacaba el diálogo modal encima de la
        // pantalla en la que estuviera el mesero. Medido en la tablet: 23
        // rechazos seguidos del mismo intent = el diálogo saltando una y otra
        // vez sobre el calendario. Esos rechazos ya tienen su sitio: la
        // cuarentena, donde alguien puede resolverlos con calma.
        if (request.header(BACKGROUND_HEADER) != null) {
            if (response.code == 403) {
                Log.w("🔒 RBAC", "403 en tarea de fondo (${request.url.encodedPath}) — va a cuarentena, sin diálogo")
            }
            return response
        }

        // Algunos módulos tienen errores de dominio mucho más útiles que el modal
        // RBAC global (por ejemplo: "esta terminal es Cremería, escanea en Caja").
        // Si el repositorio ya los presentará, no dupliques ni tapes ese mensaje.
        if (request.header(LOCAL_ERROR_HEADER) != null) {
            // hz:4c6cc82a:D14: salvo éste, que no es de ningún módulo: varias pantallas lo leían como falta de un permiso.
            // La respuesta les llega igual, así que lo que decidan con ella (soltar o conservar un cobro) no cambia.
            if (response.code == 403 && esSinAcceso(response)) {
                avisar(request, ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL, ErrorNotifier.TITULO_SIN_ACCESO)
            }
            return response
        }

        if (response.code != 403) return response

        // hz:133bb4b6:D4: tras cambiar de sucursal sin SERVIDOR, una pantalla pide la nueva con el token aún de la anterior y
        // `validateVenueAccess` contesta este texto (URL ≠ token). No es falta de permiso: en cuanto se liga, la pantalla vuelve a
        // pedir. Sólo ese texto y sólo si salió sin ligar; cualquier otro «no» (o éste con la sucursal ya ligada) sigue igual.
        if (salioSinLigar && RespuestaProhibida.esTokenDeOtraSucursal(response.peekBody(4096).string())) {
            Log.w("🔒 RBAC", "403 de sucursal sin ligar en ${request.url.encodedPath} — el token sigue en la anterior, sin ventana")
            return response
        }

        return classifyForbidden(chain, request, response)
    }

    /**
     * Clasifica un 403 y decide qué hacer con él.
     *
     * Se llama una segunda vez —y sólo una— sobre el reintento con token: para
     * entonces la petición YA lleva el header, así que la rama del teclado se
     * salta sola y no hay recursión infinita.
     */
    private fun classifyForbidden(
        chain: Interceptor.Chain,
        request: okhttp3.Request,
        response: Response,
    ): Response {
        val body = response.peekBody(4096).string()

        // 🔴 Un 403 NO prueba que falten permisos: prueba que ALGUIEN dijo que
        // no, y ese alguien puede no ser nuestra API.
        //
        // Medido en hardware el 2026-08-13: con el túnel de ngrok caído, la
        // app decía "No tienes permisos" y mandaba a buscar un problema de
        // roles inexistente — mientras el banner de sin conexión estaba
        // puesto, o sea contradiciéndose en la misma pantalla. En producción
        // la API vive detrás de Cloudflare, que responde 403 con HTML (WAF,
        // rate limit, reglas de país), y las terminales de PlayTelecom operan
        // dentro de redes corporativas de Walmart con proxy.
        //
        // Nuestro 403 SIEMPRE trae JSON con `error` o `message`
        // (`authorizeRole.middleware.ts`). El del intermediario, no. Si el
        // cuerpo no es nuestro, esto es un fallo de transporte y le toca al
        // ConnectivityBanner, no a un modal de permisos.
        val parsed = try {
            json.decodeFromString<ForbiddenResponse>(body)
        } catch (_: Exception) {
            null
        }
        // D22: la misma regla que usa la recarga automática para decidir si un 403 la detiene (`RespuestaProhibida`).
        if (parsed == null || !RespuestaProhibida.esDenegacionPropia(body)) {
            Log.w(
                "🔒 RBAC",
                "403 sin cuerpo nuestro en ${request.url.encodedPath} " +
                    "(${response.header("Content-Type")}) — intermediario, no permisos",
            )
            return response
        }

        // hz:ddfcd1d0:D5 (full-testing en la D3): las ventas apagadas tampoco. La tablet lo sabe desde que entra y ni llega aquí;
        // esto es la ventana en que el dueño las apagó con la caja ya abierta (se entera sola al renovar la sesión, ≤ 10 min).
        // Decía «No tienes permiso» y mandaba al gerente a revisar el puesto.
        if (RespuestaProhibida.esVentasApagadas(body)) {
            Log.w("🔒 RBAC", "403 de ventas apagadas en ${request.url.encodedPath} — no es falta de permiso")
            avisar(request, ErrorNotifier.VENTAS_APAGADAS, ErrorNotifier.TITULO_VENTAS_APAGADAS)
            return response
        }

        // El candado de PLAN tampoco es falta de permiso: lo resuelve el
        // upsell, no un administrador dando permisos.
        if (parsed.featureCode != null) {
            Log.w("🔒 RBAC", "403 de candado de plan (${parsed.featureCode}) — sin modal de permisos")
            return response
        }

        // 🔴 PIN de autorización de gerente. Sólo llega aquí lo que YA se
        // descartó arriba: no es de un intermediario y no es candado de plan
        // — o sea, un "no" real de nuestra API por falta de permiso.
        //
        // El reintento vive AQUÍ, bloqueando el hilo de red, a propósito: así
        // el resultado llega al ViewModel que hizo la llamada original. Si el
        // token se pidiera "por fuera", ese ViewModel ya habría pintado un
        // error y el éxito posterior sería invisible. Es el mismo patrón que
        // `TokenRefreshAuthenticator` con el 401.
        //
        // El guard del header evita el bucle: si la petición ya traía un
        // token y aun así volvió 403 (expirado, reusado), no se vuelve a
        // pedir; se cae al mensaje de siempre.
        if (parsed.overridable == true &&
            parsed.required != null &&
            request.header(PERMISSION_OVERRIDE_HEADER) == null &&
            // Una llamada con plazo corto (la ruta del dinero) NO se retiene
            // esperando a una persona: se cae al mensaje de abajo, que el
            // cajero SÍ ve, en vez de morir por timeout y encolarse como venta
            // buena. Autorizar un cobro con PIN necesita pedir el token FUERA
            // de la llamada; hasta entonces, aquí el "no" es un no.
            request.header(FAIL_FAST_HEADER) == null
        ) {
            // D4: si mientras viajaba entró o salió alguien, no se le pide a nadie el PIN de gerente por la acción de
            // otra persona ni se reenvía; el «no» se queda como «no». Se vuelve a mirar al tener el token (el teclado
            // puede tardar lo que tarde el gerente).
            val sello = request.sello
            if (sello != null && !sigueLaSesion(sello)) return response
            // D24: si la llamada ya se cortó (la pantalla dejó de verse, o venció su plazo), no se le gasta un token. Ni si ya entró otra
            // persona: su teclado se quita solo (hz:4df35876:D1).
            val vivo = { !chain.call().isCanceled() && (sello == null || sigueLaSesion(sello)) }
            val contexto = request.tag(ContextoDelGerente::class.java)?.texto
            val token = if (contexto != null && sello != null) {
                runBlocking { overrideCoordinator.autorizarApertura(parsed.required, contexto, sello, vivo) }
            } else {
                overrideCoordinator.awaitToken(parsed.required, rafaga = request.header(RAFAGA_HEADER), vivo = vivo)
            }
            if (token != null && sello != null && !sigueLaSesion(sello)) return response
            if (token != null) {
                response.close()
                val retriedRequest = request.newBuilder()
                    .header(PERMISSION_OVERRIDE_HEADER, token)
                    .build()
                Log.d("🔒 RBAC", "Reintentando ${request.url.encodedPath} con autorización de gerente")
                // hz:a3cf9914:D28: el reenvío con el PIN se lee ENTERO aquí, para que un corte a media respuesta también salga marcado.
                // Sólo se MARCA: la misma excepción (su tipo, mensaje y causa) o la misma respuesta con su cuerpo ya leído.
                val retriedResponse = try {
                    val crudo = chain.proceed(retriedRequest)
                    val cuerpo = crudo.body
                    val bytes = cuerpo?.bytes()
                    crudo.newBuilder()
                        .header(CON_AUTORIZACION_HEADER, "1")
                        .apply { if (cuerpo != null) body(bytes!!.toResponseBody(cuerpo.contentType())) }
                        .build()
                } catch (e: java.io.IOException) {
                    e.addSuppressed(EnviadoConAutorizacion)
                    throw e
                }
                // Si el token no alcanzó (caducó, ya se usó), el "no" NO puede
                // quedarse mudo — un botón que no hace nada es el bug que este
                // interceptor existe para evitar. Se clasifica igual, y la rama
                // de arriba ya no se abre porque la petición lleva el header.
                if (retriedResponse.code == 403) {
                    return classifyForbidden(chain, retriedRequest, retriedResponse)
                }
                return retriedResponse
            }
            // Canceló. La acción falla como fallaba antes, pero SIN el modal
            // de "no tienes permiso": ya le dijimos por qué en el teclado.
            Log.w("🔒 RBAC", "El usuario canceló la autorización para ${parsed.required}")
            return response
        }

        // hz:4df35876:D1: contestó cuando ya entró otra persona. El «no tienes permiso» no es de ella.
        if (request.sello.let { it != null && !sigueLaSesion(it) }) return response

        // El server manda el detalle técnico ("Permission 'x' required"), útil
        // para logs; a la persona se le enseña algo que pueda accionar.
        //
        // 🔴 El código del permiso se loguea A PROPÓSITO, y con la ruta: desde
        // 2026-08-16 ya no aparece en pantalla —ahí va la acción en español— así
        // que este renglón es el único sitio donde queda registrado cuál fue.
        // Sin él, un reporte de "no me deja" se vuelve imposible de rastrear.
        val message = ServerErrorText.humanize(parsed.message, "No tienes permisos para esta acción")
        Log.w(
            "🔒 RBAC",
            "403 Forbidden en ${request.url.encodedPath} — falta '${parsed.required ?: "?"}' " +
                "(rol ${parsed.userRole ?: "?"}); en pantalla: $message",
        )
        // hz:4c6cc82a:D14: aquí no falta un permiso del puesto, y «No tienes permiso» mandaba al gerente a buscarlo.
        val sinAcceso = message == ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL
        avisar(request, message, if (sinAcceso) ErrorNotifier.TITULO_SIN_ACCESO else ErrorNotifier.TITULO_SIN_PERMISO)

        return response
    }

    private fun esSinAcceso(response: Response): Boolean =
        ServerErrorText.humanize(ServerErrorText.mensajeYCodigo(response.peekBody(4096).string()).first) ==
            ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL

    /**
     * hz:801a9cf9:D2 (Codex r12 y r15): si mientras viajaba entró otra persona, ese «no» no es suyo: el gerente leía que a él le falta
     * permiso, y además tapaba el aviso que sí era de él.
     */
    private fun avisar(request: Request, mensaje: String, titulo: String = ErrorNotifier.TITULO_SIN_PERMISO) {
        if (request.sello.let { it == null || sigueLaSesion(it) }) errorNotifier.notify(mensaje, titulo, request.sello)
    }
}

/**
 * Qué se autoriza y de quién es, para el renglón del teclado. Lo pone la petición que sigue aunque su pantalla se cierre: su PIN puede
 * salir sobre la ficha de otra persona (hz:nube0000:na59c6c6). Va en un tag: no viaja.
 */
data class ContextoDelGerente(val texto: String)

/**
 * hz:a3cf9914:D28: la marca de «esto se reenvió con el PIN del gerente y no sabemos si el SERVIDOR lo aplicó». Viaja en `suppressed` de
 * la MISMA excepción (su tipo, mensaje y causa no cambian, Dudas #6). Sin traza: nada que copiar.
 */
internal object EnviadoConAutorizacion : Throwable("Se reenvió con la autorización del gerente y no llegó la respuesta") {
    override fun fillInStackTrace(): Throwable = this
}

/** hz:a3cf9914:D28: ¿lo que falló se reenvió con el PIN del gerente y se perdió la respuesta? Lo leen sólo los que deciden encolar en Mesas. */
fun Throwable.sinConfirmarTrasAutorizar(): Boolean =
    // La causa también cuenta: la recuperación de pilas de las corrutinas copia la excepción con la original como causa.
    generateSequence(this) { it.cause }.take(20).any { e ->
        when (e) {
            is java.io.IOException -> e.suppressed.any { it === EnviadoConAutorizacion }
            is retrofit2.HttpException -> e.code() in 502..504 &&
                e.response()?.headers()?.get(ForbiddenInterceptor.CON_AUTORIZACION_HEADER) == "1"
            else -> false
        }
    }
