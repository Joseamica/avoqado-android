package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.enSuPantalla
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ReplayDeEntregasKds"

/**
 * Etapa 3 del KDS (3.5, D7) — el PAPEL de las entregas por WiFi que quedaron en disco: el proceso murió a media entrega, o su papel
 * de respaldo no salió. Sale con su trabajo congelado y se marca `FALLBACK_PRINTED`. Ofrecérselas a su pantalla es de [PantallasAlDia],
 * con el mismo reloj ([iniciar], hz:74e85c6b:D2). Las de otro venue se quedan (suspendidas), como en `ComandasPendientesStore`.
 *
 * Una fila se borra SÓLO cuando ya no debe papel ni pantalla, pasó la vigencia de 8 h, es ilegible, o es de un solo «Listo» y su papel
 * salió. La que prueba que su hoja de respaldo sobra ([respaldoQueSobra]) se queda las 8 h. Con el papel decidido (salió, o su estación no
 * tiene impresora) las demás se quedan sin él, para su pantalla ([papelDecidido]).
 * Si el papel no sale, el trabajo va a la libreta (si su única ranura está libre) y la fila se queda: la cierra el papel cuando por
 * fin sale ([EntregaPorWifi.cerrarPorPapel]).
 *
 * Ronda 2 (N2): una pasada del papel al abrir y otra cada minuto, como `ReplayDeComandasPendientes`, así que una impresora que se cae y regresa
 * saca su papel sin reabrir la app. Cada pasada reintenta lo elegible; la vigencia de 8 h es la que acota a una fila que no sale nunca.
 */
@Singleton
class ReplayDeEntregasKds @Inject constructor(
    private val dao: EntregasKdsPendientesDao,
    private val entregaPorWifi: EntregaPorWifi,
    private val comandaDispatcher: ComandaDispatcher,
    private val syncOutbox: SyncOutbox,
    private val comandasPendientesStore: ComandasPendientesStore,
    /**
     * Ronda 3 (I1 de la revisión de la Task 7): la sucursal VIGENTE. Una pasada que se traslapa con un cambio de sucursal
     * imprimiría las filas de A en la LAN de B (con la config de B, sin encabezado de respaldo) y su `reintentar` pisaría
     * la config de impresión global con la de A. Por eso se revalida antes de CADA fila y antes de imprimir.
     */
    private val secureStorage: SecureStorage,
    private val pantallas: PantallasAlDia,
    /** nab17320 (Codex r4): revisar, imprimir y borrar una fila se hace con el turno que también toma «Ya la canté». */
    private val candadoDeCierres: CandadoDeCierres = CandadoDeCierres(),
) {
    private val candado = Mutex()
    private var reloj: Job? = null
    @Volatile private var venueDelReloj: String? = null

    /**
     * Paridad con iOS (ronda 1 de la Task 7): filas cuyo papel SALIÓ en este proceso pero no se pudo anotar (disco).
     * La siguiente pasada sólo reintenta ANOTARLO; sin esto, con el reloj de 60 s, sería un papel repetido por minuto
     * durante 8 h. Sólo se toca dentro de una pasada, bajo [candado]. ponytail: en memoria — si el proceso muere antes
     * de borrarla, la siguiente apertura la imprime UNA vez más (duplicado, nunca pérdida).
     */
    private val yaSalieron = mutableSetOf<String>()

    /**
     * 🔴 Guarda contra un despacho VIVO: la fila de una entrega en curso existe mientras `dispatch` decide su papel
     * (`insistir` puede tardar ~1 min). Se toman las filas creadas ANTES de que existiera este objeto (nace con
     * `AppState`, antes de cualquier venta: son de un proceso muerto) y las de este proceso que su despacho ya SOLTÓ
     * (`soltadaEnMillis`, N2). Una fila de este proceso sin soltar es de un despacho en curso: se deja. Sin `SystemClock` a
     * propósito (las pruebas de la JVM no lo tienen). ponytail: reloj de pared; un reloj que retrocede tras abrir haría
     * ver vivas como muertas (M2) — el arreglo es un conjunto en memoria de entregas en vuelo en [EntregaPorWifi].
     */
    private val arranqueDelProcesoMillis = System.currentTimeMillis()

    /**
     * El reloj: un tic ya y otro cada [INTERVALO_MS]. En cada uno se le ofrece a las pantallas y, cada [TICS_POR_PAPEL], DESPUÉS empieza a
     * salir en papel lo que sigue sin salir: así la hoja de respaldo no le gana a la pantalla que se acaba de prender. El papel va aparte (y de
     * a una pasada, [candado]): una impresora apagada tarda minutos y las pantallas no la esperan (hz:74e85c6b:D2, Codex código r1 #6).
     * Idempotente: llamarlo otra vez (`startOfflineOutbox` corre 2-3 veces al abrir y en cada cambio de sucursal) no crea otro reloj,
     * sólo cambia la sucursal a la que apunta.
     */
    fun iniciar(scope: CoroutineScope, venueId: String) {
        venueDelReloj = venueId
        if (reloj?.isActive == true) return
        reloj = scope.launch {
            var tic = 0
            while (isActive) {
                val tocaPapel = tic++ % TICS_POR_PAPEL == 0
                venueDelReloj?.let { v ->
                    sinTumbar("La pasada de las pantallas") { pantallas.pasada(v, arranqueDelProcesoMillis) }
                    sinTumbar("La revisión de los avisos") { quitarAvisosQueYaLlegaron(v) }
                    if (tocaPapel) launch { sinTumbar("La pasada del papel") { reproducirAlAbrir(v) } }
                }
                delay(INTERVALO_MS)
            }
        }
    }

    private inline fun sinTumbar(que: String, bloque: () -> Unit) {
        try {
            bloque()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$que tropezó: ${e.message}")
        }
    }

    /**
     * hz:74e85c6b:D2: «En cuanto la prendan, la comanda le llega sola». Lo que su pantalla ya no espera, no necesita que nadie lo cante: su
     * aviso se quita. Los avisos se toman ANTES de leer la base: uno que se ponga mientras tanto puede no venir en lo leído.
     */
    internal suspend fun quitarAvisosQueYaLlegaron(venueId: String) {
        val avisos = comandasPendientesStore.pendientes.value.filter { it.trabajo == null && it.causa == ReintentoDeComanda.CAUSA_SU_PANTALLA }
        if (avisos.isEmpty()) return
        val esperan = entregaPorWifi.esperanSuPantalla(venueId) ?: return
        if (!sigueVigente(venueId)) return
        avisos.filter { a -> a.estaciones.none { (a.orderNumber to it) in esperan } }.forEach { comandasPendientesStore.yaLaCante(it) }
    }

    /** Al cerrar sesión: sin sesión no se imprime nada de la sucursal anterior. */
    fun detener() {
        reloj?.cancel()
        reloj = null
        venueDelReloj = null
    }

    /**
     * UNA pasada del papel. Una sola a la vez (como `ReplayDeComandasPendientes`): si otra está en curso, ésta se omite — el
     * siguiente tic la repite. Una fila que truena no tumba la pasada ni la app (I1): se queda y el siguiente tic la
     * vuelve a intentar.
     */
    suspend fun reproducirAlAbrir(
        venueId: String,
        ahora: Long = System.currentTimeMillis(),
        arranqueDelProceso: Long = arranqueDelProcesoMillis,
    ) {
        if (!candado.tryLock()) {
            Log.d(TAG, "Ya hay una pasada en curso — ésta se omite")
            return
        }
        try {
            val filas = try {
                dao.delVenue(venueId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudieron leer las entregas pendientes: ${e.message}")
                return
            }
            for (fila in filas) {
                if (!sigueVigente(venueId)) return // las filas que faltan quedan SUSPENDIDAS: su sucursal las retoma
                // Con más de 8 h ya no es de nadie: ningún despacho dura tanto, y la prueba de que su pantalla la tiene no la suelta nadie.
                if (fila.creadaEnMillis >= arranqueDelProceso && fila.soltadaEnMillis == null && ahora - fila.creadaEnMillis <= VIGENCIA_MS) {
                    Log.d(TAG, "⏭️ ${fila.entregaId} es de un despacho en curso: se deja")
                    continue
                }
                try {
                    reproducir(fila, venueId, ahora)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "La entrega ${fila.entregaId} tropezó: ${e.message} — el siguiente tic la vuelve a intentar")
                }
            }
        } finally {
            candado.unlock()
        }
    }

    private suspend fun reproducir(fila: EntregaKdsPendienteEntity, venueId: String, ahora: Long) {
        // I4: una comanda de hace más de 8 h ya se resolvió (la cocina la preparó, alguien la cantó, el cliente se fue).
        // Imprimirla sola en la cocina manda comida que nadie pidió: se retira sin papel ni marca.
        if (ahora - fila.creadaEnMillis > VIGENCIA_MS) {
            // La prueba de que una hoja sobra espera además a que la libreta la suelte: la pudo apuntar horas después.
            if (fila.respaldoQueSobra()?.let(::laLibretaLoTiene) == true) return
            Log.w(TAG, "🗑️ ${fila.entregaId} tiene más de 8 h: se descarta sin imprimir")
            dao.borrar(fila.entregaId)
            return
        }
        if (fila.respaldoQueSobra() != null) return
        val guardado = fila.trabajo()
        if (guardado == null || !fila.enSuPantalla && KdsLanProtocol.decodeComanda(fila.mensajeJson) == null) {
            Log.w(TAG, "Entrega ilegible ${fila.entregaId}: se descarta")
            dao.borrar(fila.entregaId)
            return
        }
        if (fila.entregaId in yaSalieron) {
            dao.papelDecidido(fila, guardado, salio = true) // si vuelve a tronar, se queda en el conjunto y el siguiente tic insiste
            yaSalieron.remove(fila.entregaId)
            return
        }
        // D28: su hoja ya salió (o se cantó) en este proceso aunque la base no lo diga (la escritura falló): sólo la pantalla.
        val trabajo = if (entregaPorWifi.papelYaSalio(guardado)) guardado.copy(planes = emptyList()) else guardado
        if (trabajo.planes.isEmpty()) { // no debe papel (ya salió, no hay en qué, o espera su tiempo): sólo falta su pantalla
            if (fila.enSuPantalla) dao.borrar(fila.entregaId) // el papel salió y la pantalla la recibió casi a la vez: ya no falta nada
            return
        }
        // La libreta ya tiene ESTE papel (se guardó cuando no salió): su reloj lo imprime y cierra la fila. Imprimirlo
        // aquí también saldría dos veces. La fila espera: si la libreta lo suelta, el siguiente tic lo toma.
        if (laLibretaLoTiene(trabajo)) {
            Log.d(TAG, "📒 ${fila.entregaId} ya está en la libreta: su reloj lo imprime")
            return
        }
        // nab17320 (nube, 17-nov; Codex r1–r4): las filas se leyeron AL EMPEZAR la pasada, e imprimir otra fila o refrescar la config
        // tarda segundos. Si en ese rato alguien la resolvió —«Ya la canté» suelta la libreta y le quita el papel; o su papel salió por
        // otro camino—, esta copia ya es vieja: imprimirla sacaba una comanda que la cocina ya tiene. Revisar e imprimir se hace con
        // el TURNO que también toma el cierre de «Ya la canté» ([CandadoDeCierres]): no puede terminar en medio.
        candadoDeCierres.turno.withLock { decidirPapel(fila, venueId) }
    }

    /**
     * Con el turno de [CandadoDeCierres] tomado: relee la fila, revisa que siga con papel y sea de la sucursal vigente, y decide su
     * papel con lo RELEÍDO. D28 (Codex código r3): mientras la pasada atendía otras filas, la libreta pudo imprimir ésta y dejarla
     * sin papel en la base; la copia del inicio de la pasada ya no sirve. La memoria ([EntregaPorWifi.papelYaSalio]) sólo cubre la
     * escritura de ese despojo que falló.
     */
    private suspend fun decidirPapel(fila: EntregaKdsPendienteEntity, venueId: String) {
        val trabajo = releer(fila)?.takeIf { it.planes.isNotEmpty() } ?: return
        if (papelResuelto(trabajo)) return
        // I1: la consulta de lo cancelado da tiempo a un cambio de sucursal, y el refresco de la config
        // (hasta 1.5 s) también. Se revalida ANTES — nunca se refresca la config de una sucursal que ya no es la vigente —
        // y DESPUÉS: la config en memoria podría ser ya la de la otra y el papel saldría en su cocina. Paridad con iOS.
        // (Codex r4 #3: la consulta a la tabla va ANTES del refresco; entre el refresco y el papel sólo se relee la fila.)
        if (!sigueVigente(venueId)) return
        val canceladas = comandaDispatcher.canceladasDe(trabajo) // también espera: antes de la última revisión (hz:ffa5d034:D6)
        comandaDispatcher.refrescarConfig(venueId)
        // hz:74e85c6b:D2 (Codex código r1 #7): en esos segundos su pantalla la pudo recibir, y entonces su hoja de respaldo ya no sale.
        if (releer(fila)?.planes?.isNotEmpty() != true) return
        if (papelResuelto(trabajo)) return
        if (!sigueVigente(venueId)) return
        when (val estado = comandaDispatcher.reintentar(trabajo, refrescar = false, canceladas = canceladas)) {
            is EstadoDeComanda.Salio -> {
                // Codex 3.6 (#1): una fila de RONDA no sabe si su folio tenía otros tiempos (uno ya en la pantalla, sin
                // papel), y la marca esconde el folio ENTERO: sale en papel sin marca (duplicado, nunca pérdida).
                // hz:nube0000:na45839e: sólo la de un solo «Listo»; la de por producto ya avisó en `reintentar`.
                if (!fila.sourceKey.startsWith("round:") && KdsLanProtocol.decodeComanda(fila.mensajeJson)?.preparationVersion == 0) {
                    marcar(venueId, fila.sourceKey, fila.stationId, trabajo.orderNumber)
                }
                try {
                    dao.papelDecidido(fila, trabajo, salio = true)
                } catch (e: Throwable) {
                    yaSalieron += fila.entregaId // el papel ya salió: el siguiente tic sólo reintenta anotarlo
                    throw e
                }
            }
            is EstadoDeComanda.NoSalio -> when {
                // Sin ninguna impresora: no hay papel que reintentar (reenviarlo no le inventa una). Sin marca, y se queda para su pantalla.
                estado.trabajo == null -> {
                    Log.w(TAG, "🧾 ${fila.entregaId}: su estación no tiene impresora — se queda sin papel, para su pantalla")
                    dao.papelDecidido(fila, trabajo, salio = false)
                }
                // 🔴 Sin papel no se marca (escondería una comanda que nadie vio). Sólo se guarda en la libreta si está
                // libre (M4); si no, la fila se queda y este replay insiste por su cuenta. (D1: la libreta ya es una
                // lista y no pisaría a nadie; se conserva la regla para no cambiar este camino aquí.) Un aviso sin nada que reimprimir no
                // la ocupa: escondería ésta de la caja (hz:4268d38a:D2, Codex r2 #2).
                comandasPendientesStore.pendientes.value.none { it.trabajo != null } -> comandasPendientesStore.guardar(estado)
                else -> Log.d(TAG, "🧾 ${fila.entregaId} no salió y la libreta está ocupada: el siguiente tic insiste")
            }
            else -> Unit
        }
    }

    /** Otro ya lleva este papel, o ya salió, o alguien lo está cantando. */
    private fun papelResuelto(trabajo: TrabajoPendiente) =
        comandasPendientesStore.seEstaCerrando(trabajo) || laLibretaLoTiene(trabajo) || entregaPorWifi.papelYaSalio(trabajo)

    /**
     * nab17320 y D28: el trabajo de la fila tal como está AHORA en la base, o `null` si ya no está (se resolvió por otro camino), es
     * ilegible, o su hoja sobra ([respaldoQueSobra]; la de una estación con impresora sale siempre). Si la base no deja leer, esta pasada NO la
     * imprime (Codex r5 #1: pudo haberse cantado); la fila, si de verdad sigue, la retoma el siguiente tic (un minuto): espera, nunca pérdida.
     */
    private suspend fun releer(fila: EntregaKdsPendienteEntity): TrabajoPendiente? = try {
        val actual = dao.porId(fila.entregaId)
        if (actual == null) Log.i(TAG, "✋ ${fila.entregaId} ya se resolvió por otro camino: no se imprime")
        actual?.takeIf { it.respaldoQueSobra() == null }?.trabajo()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo releer ${fila.entregaId}: ${e.message} — el siguiente tic lo intenta")
        null
    }

    /** I1: si la sucursal ya no es la vigente, se deja todo (nada se borra) y la pasada termina. */
    private fun sigueVigente(venueId: String): Boolean {
        val vigente = secureStorage.venueId
        if (vigente == venueId) return true
        Log.i(TAG, "🏬 La sucursal cambió ($venueId → $vigente): sus entregas quedan suspendidas hasta que vuelva")
        return false
    }

    /**
     * ¿La libreta guarda el papel de esta fila? Mismo venue, misma orden y el MISMO plan (renglón por renglón).
     * 🔴 D1: se mira CADA comanda de la libreta, no sólo la que se enseña: con la lista, el papel puede estar en una
     * anterior, y su reloj también lo imprime (saldría dos veces).
     */
    private fun laLibretaLoTiene(trabajo: TrabajoPendiente): Boolean =
        trabajo.planes.isNotEmpty() && comandasPendientesStore.pendientes.value.any { aviso ->
            val enLibreta = aviso.trabajo ?: return@any false
            enLibreta.venueId == trabajo.venueId &&
                enLibreta.orderNumber == trabajo.orderNumber &&
                trabajo.planes.all { it in enLibreta.planes }
        }

    private suspend fun marcar(venueId: String, sourceKey: String, stationId: String, label: String) {
        try {
            syncOutbox.enqueue(
                venueId,
                SyncIntentTypes.KDS_TICKET_MARK,
                buildJsonObject {
                    put("sourceKey", sourceKey)
                    put("stationId", stationId)
                    put("action", KitchenDeliveryPolicy.FALLBACK_PRINTED)
                    put("label", label)
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo encolar la marca de papel $sourceKey: ${e.message}")
        }
    }

    companion object {
        /** hz:74e85c6b:D2: con la pantalla recién prendida la cocina no espera un minuto. */
        const val INTERVALO_MS = 10_000L
        /** N2: el papel, cada minuto, como `ReplayDeComandasPendientes` — un intento TCP contra la impresora de la LAN es barato. */
        const val TICS_POR_PAPEL = 6
        /**
         * I4 (decisión del controlador): la MISMA vigencia que la libreta — espejo de `ComandasPendientesStore.VIGENCIA_MS`,
         * que es privada. 8 h cubren un turno de mostrador y nunca llegan al día siguiente.
         */
        const val VIGENCIA_MS = 8L * 60 * 60 * 1_000
    }
}
