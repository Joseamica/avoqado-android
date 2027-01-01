package com.avoqado.pos.core.data.sync

import android.content.Context
import android.util.Log
import com.avoqado.pos.core.data.local.firmes
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.IntentSinResolver
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.local.database.esMesaConSaldo
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.losQueSubenSolos
import com.avoqado.pos.tables.data.ServiceChargeOption
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

private const val TAG = "🔁 SyncOutbox"

data class TrabajoSinResolver(val intents: Int, val rechazados: Int, val tipos: Set<String>, val cobradoEnColaCents: Int,
    /** hz:d8f737a3:D1: entre los rechazados hay un cobro en efectivo (se revisa como cobro, no se «marca resuelto»). */
    val cobroRechazado: Boolean = false,
    /** La hora de lo primero de [enCamino], sin retroceder nunca en la fila: con el reloj atrasado, lo que va detrás no parece anterior. */
    val primeroEnCamino: Long = 0) {
    val enCamino: Int get() = intents - rechazados

    /** Un cobro espera sólo a lo de su cuenta que se guardó ANTES que él: lo de después lo espera a él (`SyncOutbox.detieneA`, hz:d4a69b04:D1). */
    fun vaAntesDe(cobro: PendingPaymentEntity): Boolean = enCamino > 0 && primeroEnCamino < cobro.createdAt
}

/** hz:0dc01bdd:D1: un tipo de pedido elegido en este aparato. [confirmado]: el SERVIDOR ya lo tiene. */
data class TipoElegido(val seq: Long, val tipo: String, val confirmado: Boolean)

/**
 * hz:0dc01bdd:D1: el tipo de una cuenta: el último que se eligió aquí y que su última lectura todavía no trae; si no hay, el leído. [elegidos]
 * va en el orden de la cola; [leidaHasta] es hasta qué fila ya venía en esa lectura ([AlPedirLaCuenta]).
 */
internal fun tipoDelPedido(elegidos: List<TipoElegido>, leidaHasta: Long, leido: String?): String? =
    elegidos.lastOrNull { !it.confirmado || it.seq > leidaHasta }?.tipo ?: leido

/**
 * hz:0dc01bdd:D1: el tipo que trajo la última lectura y hasta qué fila de la cola ya venía en ella. Van juntos y APARTE de la cuenta: lo que se debe
 * se guarda en cuanto llega, sin esperar a saber esto (Codex r7 a r10: mezclarlos dejaba cobrar un saldo viejo).
 */
@kotlinx.serialization.Serializable
data class TipoVisto(val tipo: String?, val hasta: Long,
    /** hz:15ec4b14:D25: lo mismo con la nota. [notaHasta] null = lo guardó una versión que no la leía: vale la de la cuenta guardada. */
    val nota: String? = null, val notaHasta: Long? = null)

/** hz:0dc01bdd:D1: cómo iba la cola al PEDIR una cuenta. La respuesta trae lo ya confirmado; lo que seguía por subir, quizá no. */
class AlPedirLaCuenta(private val seq: Long, private val porSubir: Set<Long>) {
    /** Cuándo: de dos lecturas manda la que se pidió después, llegue cuando llegue (Codex r11). */
    val pedidaEn: Long = System.nanoTime()
    /** Al LLEGAR, con lo elegido para esa cuenta: hasta entonces no se sabe con qué otra llave pudo nacer. */
    fun leidaHasta(elegidos: List<TipoElegido>): Long = elegidos.firstOrNull { it.seq in porSubir }?.let { it.seq - 1 } ?: seq
}

/** D5 · B2a: una fila sin resolver de la cola que toca la orden. `importeCents`: en el efectivo y en una separación. B2b: `seq` (0 = no se leyó). */
data class FilaDeLaOrden(
    val id: String,
    val tipo: String,
    val estado: String,
    val importeCents: Int?,
    val seq: Long = 0,
    val requiereRevision: Boolean = false,
    /** hz:14c40593:D4: en un `SPLIT_ORDER`, la llave de la cuenta que se separó, que se llevó [importeCents]. */
    val cuentaSeparada: String? = null,
    /** Lo que dejó en la de origen. Sin los dos importes, al separar no se supo cuánto valía cada una. */
    val restoCents: Int? = null,
    /** Sin descuentos, servicio ni IVA aparte al separar: lo que se pida después vale su precio en las dos cuentas. */
    val sinAjustes: Boolean = false,
    /** En un «Deshacer» (`MERGE_ORDERS`), la llave de la cuenta que regresa. */
    val deshace: String? = null,
    /** hz:28d26371:D2: en un `APPLY_SERVICE_CHARGE`, el cobro que el MESERO vio al tocarlo. Sin él (lo encoló otra versión) no se sabe cuánto vale. */
    val cobro: ServiceChargeOption? = null,
    /** hz:0dc01bdd:D1: sólo cambia el tipo de pedido: no mueve lo que se debe. */
    val soloTipo: Boolean = false,
)

/**
 * Offline-first Corte B — el OUTBOX del POS.
 *
 * Toda mutación de mesas hecha sin red se `enqueue()` aquí (write-ahead, antes
 * de cualquier efecto) y se reproduce FIFO contra el reducer del server
 * (POST /mobile/venues/:id/sync/intents) en cuanto hay conexión.
 *
 * Triggers de replay (lección de la auditoría de la TPV — la cola LIGADA a la
 * reconexión, no a un worker de 15 min):
 * 1. Inmediato al encolar (si hay red, el intent ni se nota). Quien encola dentro de una transacción suya lo dispara al cerrarla ([despertar]).
 * 2. Al evento de reconexión de ConnectivityMonitor.
 * 3. Timer de seguridad (5 min) por si ambos fallan.
 *
 * Los acks se emiten en [acks] para que TableSession/VMs intercambien
 * localOrderId → orderId de server. Los REJECTED quedan en cuarentena visible
 * ([rejectedCount]) — jamás se descartan en silencio.
 */
@Singleton
class SyncOutbox @Inject constructor(
    private val dao: SyncIntentDao,
    private val apiService: ApiService,
    private val connectivityMonitor: ConnectivityMonitor,
    private val secureStorage: SecureStorage,
    /**
     * 🔴 EL EFECTIVO DE MESAS VIAJA POR AQUÍ, Y TAMBIÉN TIENE QUE ESPERAR A LA CAJA (P2-3).
     *
     * En este workspace un cobro en efectivo llega al servidor por DOS colas: la de
     * `PaymentSyncService` (venta rápida) y los intents `PAY_CASH` de este outbox (mesas). La
     * ronda anterior sólo protegió la primera, así que al volver la red un `PAY_CASH` de mesa
     * podía aterrizar antes que el `POST /open` y nacer con `shiftId = null` — el defecto F1 por
     * la otra puerta, con el mismo dinero de por medio y sin nadie mirando.
     */
    private val cajon: com.avoqado.pos.cashdrawer.data.CashDrawerRepository,
    @ApplicationContext context: Context,
    private val cachedPayloads: com.avoqado.pos.core.data.local.database.CachedPayloadDao,
    private val tableSession: com.avoqado.pos.tables.data.TableSession = com.avoqado.pos.tables.data.TableSession(),
    /** D22: «el servidor ya confirmó una operación de esta sucursal»; Ventas e Informes se recargan solos con esto. */
    private val avisosDeVentas: AvisosDeVentasSubidas = AvisosDeVentasSubidas(),
    /** D5 · B2b (piloto): punto de paso ② — lo que entra a la cola y no es ronda, cobro ni cocina borra la foto de su mesa. */
    private val fotos: FotosDeMesas? = null,
    /** hz:74e85c6b:D2: las copias que una pantalla de cocina no ha recibido; las de una ronda descartada se van con ella. */
    private val entregasKds: com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao? = null,
    /** hz:d4a69b04:D1: qué cobro a medias se resuelve solo ([losQueSubenSolos]). null sólo en pruebas que no lo miran: cuentan todos. */
    private val cobros: com.avoqado.pos.payment.data.CashPaymentRepository? = null,
) {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Se fija antes de start; producción conserva IO. Permite probar el drenaje real sin timers concurrentes. */
    internal fun usarContextoDeSincronizacion(contexto: kotlin.coroutines.CoroutineContext) {
        check(!started)
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + contexto)
    }
    private val replayMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val prefs = context.getSharedPreferences("sync_outbox", Context.MODE_PRIVATE).firmes(context)
    private val tableDrafts by lazy { com.avoqado.pos.tables.data.TableRoundDraftStore(context) }

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val _rejectedCount = MutableStateFlow(0)
    val rejectedCount: StateFlow<Int> = _rejectedCount.asStateFlow()

    private val _q15ReviewCount=MutableStateFlow(0)
    val q15ReviewCount:StateFlow<Int> = _q15ReviewCount.asStateFlow()
    fun contextoDeSesionQ15(): Long = tableSession.contextoActual()
    private val _q15HistoryUnavailable=MutableStateFlow(false)
    val q15HistoryUnavailable:StateFlow<Boolean> = _q15HistoryUnavailable.asStateFlow()
    private var reviewCountJob:Job?=null
    private data class ReviewCountContext(val venue: String, val actor: String?, val role: String?, val epoch: Long)
    private var reviewCountContext: ReviewCountContext? = null

    /** Rearma sólo la lectura Q15 al cambiar sesión; no vuelve a iniciar replay ni timers. */
    fun refreshQ15Observation() {
        val venue = activeVenueId
        val next = if (started && venue != null && secureStorage.venueId == venue) {
            ReviewCountContext(venue, secureStorage.userId, secureStorage.userRole, tableSession.contextoActual())
        } else null
        if (next != null && next == reviewCountContext && reviewCountJob?.isActive == true) return
        reviewCountJob?.cancel()
        reviewCountJob = null
        reviewCountContext = next
        _q15ReviewCount.value = 0
        _q15HistoryUnavailable.value = false
        if (next == null) return
        fun vigente() = started && reviewCountContext === next && activeVenueId == next.venue &&
            secureStorage.venueId == next.venue && secureStorage.userId == next.actor &&
            secureStorage.userRole == next.role && tableSession.contextoActual() == next.epoch
        reviewCountJob = scope.launch {
            try {
                dao.observarRevisionesQ15(next.venue, false, "").collect { count ->
                    if (vigente()) {
                        _q15ReviewCount.value = count
                        _q15HistoryUnavailable.value = false
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { if (vigente()) _q15HistoryUnavailable.value = true }
        }
    }

    private val _acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 64)
    val acks: SharedFlow<SyncAck> = _acks.asSharedFlow()

    private var started = false

    /**
     * Una ronda retenida en disco al arrancar es de un proceso que MURIÓ a medio envío (spec §5): se suelta UNA vez
     * por proceso, antes del primer replay, y el servidor deduplica por su llave. Sólo la primera vez: en un cambio
     * de sucursal podría haber una ronda en vuelo de verdad.
     */
    private var retenidosDeOtroProcesoSoltados = false
    private var activeVenueId: String? = null
    private var connectivityJob: Job? = null
    private var timerJob: Job? = null

    /**
     * na31f0d7 (nube, 17-nov; ensayo B1 del 16-nov): el reintento CORTO tras un `RETRY` del servidor. Antes, un «reintenta»
     * dejaba la fila esperando «el próximo disparador»; al volver la red ya no hay otro (la reconexión ya pasó y no se encola
     * nada nuevo), así que el siguiente era [SAFETY_TIMER_MS] (5 min). Caso real: la pantalla de cocina marca LISTO sin red y,
     * al volver, el servidor contesta `PREPARATION_DEPENDENCY_PENDING` porque la comanda de la otra caja aún no sube: el LISTO
     * llegó ~4 min tarde. Ahora: UN solo reintento programado a la vez (nunca se apilan), 15 s → 30 s → 60 s de tope, y
     * vuelve a 15 s cuando una corrida termina sin `RETRY`. Sólo corre con red y en la misma sucursal (lo revisa [replayNow]).
     * No cambia el orden, las barreras ni lo que se manda: es un disparador más, como el reloj.
     */
    private var reintentoCorto: Job? = null
    @Volatile private var esperaCortaMs = REINTENTO_CORTO_MIN_MS
    /** Codex r2/r3 R4: el único lugar del reintento corto, su sucursal y su vida se cambian bajo este candado (y en [stop]). */
    private val cerrojoDelReintento = Any()
    /** Sube en cada [stop]: un reintento de una vida anterior (otra sucursal o sesión) ni corre ni ocupa el lugar. */
    private var vidaDelReintento = 0L

    private fun programarReintentoCorto(venueId: String) {
        synchronized(cerrojoDelReintento) {
            // Una corrida de la sucursal anterior que termina después de `stop()` no ocupa el lugar de la nueva; y nunca dos.
            if (activeVenueId != venueId || reintentoCorto?.isActive == true) return
            // Codex r4: una sesión vencida no siempre pasa por `stop()`; sin sesión no se insiste (el reloj de 5 min sigue igual).
            if (!secureStorage.isLoggedIn) return
            val vida = vidaDelReintento
            val espera = esperaCortaMs
            esperaCortaMs = (espera * 2).coerceAtMost(REINTENTO_CORTO_MAX_MS)
            reintentoCorto = scope.launch {
                delay(espera)
                val sigue = synchronized(cerrojoDelReintento) {
                    (vidaDelReintento == vida && activeVenueId == venueId && secureStorage.isLoggedIn).also {
                        // Se suelta el lugar ANTES de correr: si esta corrida vuelve a recibir RETRY, programa el siguiente.
                        if (it && reintentoCorto === coroutineContext[Job]) reintentoCorto = null
                    }
                }
                if (sigue) {
                    Log.d(TAG, "🔁 Reintento corto del outbox tras un RETRY (${espera / 1000} s)")
                    replayNow(venueId)
                }
            }
        }
    }

    /** Identidad estable del dispositivo para el server (y la partición de folios). */
    val deviceId: String by lazy {
        prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }

    // MARK: - Folios particionados (truco Toast: cero colisiones offline)

    /**
     * Folio local provisional: partición estable de 2 dígitos derivada del
     * deviceId + contador persistido por venue → "47-001", "47-002"...
     * Dos dispositivos aislados jamás acuñan el mismo folio visible.
     */
    fun nextLocalFolio(venueId: String): String {
        val partition = abs(deviceId.hashCode()) % 90 + 10 // 10..99, estable
        val key = "folio_counter_$venueId"
        val next = prefs.getInt(key, 0) + 1
        // hz:f04f51bf:D6: la mesa ya queda firme (D3); si tras un apagado el número regresara, otra saldría con el mismo folio.
        prefs.edit().putInt(key, next).commit()
        return "$partition-${next.toString().padStart(3, '0')}"
    }

    // MARK: - Lifecycle

    fun start(venueId: String) {
        if (started && activeVenueId == venueId) {
            refreshQ15Observation()
            return
        }
        if (started) stop()
        started = true
        activeVenueId = venueId
        refreshQ15Observation()
        Log.d(TAG, "start() venue=$venueId device=${prefs.getString(KEY_DEVICE_ID, null)}")

        // 🔴 Una ronda retenida en disco al arrancar es de un proceso que MURIÓ a medio envío (spec §5): se suelta UNA
        // vez por proceso, antes del primer replay, y el servidor deduplica por su llave. Sólo la primera vez: en un
        // cambio de sucursal podría haber una ronda en vuelo de verdad.
        val soltarRetenidos = !retenidosDeOtroProcesoSoltados
        retenidosDeOtroProcesoSoltados = true

        scope.launch {
            // Corre en este `launch`, no antes de volver de `start()`: una ronda enviada en los primeros milisegundos de
            // un proceso nuevo podría soltarse aquí y reproducirse junto a su envío en línea. No duplica: las dos llevan
            // las MISMAS llaves y el servidor deduplica por `(orderId, externalId)`.
            if (soltarRetenidos) {
                val soltados = dao.soltarRetenidos()
                if (soltados > 0) Log.w(TAG, "🔓 $soltados ronda(s) retenida(s) de un proceso anterior vuelven a la cola")
            }
            dao.deleteOldAcked(System.currentTimeMillis() - ACKED_TTL_MS)
            refreshCounts(venueId)
            replayNow(venueId)
        }

        connectivityJob?.cancel()
        connectivityJob = scope.launch {
            var wasDown = false
            // "Plenamente conectado" = red física Y servidor alcanzable. Escuchar
            // AMBAS señales es clave: en el outage tipo Toast/Square (internet o
            // el server de Avoqado caído pero el WiFi del local vivo) la red
            // física NUNCA cambia — solo isServerReachable lo hace. Sin esto el
            // replay esperaría hasta el timer de seguridad (verificado en la
            // T3 Pro: sin el fix, la cola no se reproducía al volver el server).
            combine(
                connectivityMonitor.isConnected,
                connectivityMonitor.isServerReachable,
            ) { net, server -> net && server }.collect { fullyConnected ->
                if (!fullyConnected) {
                    wasDown = true
                } else if (wasDown) {
                    wasDown = false
                    Log.d(TAG, "Reconexión detectada (red+server) — replay del outbox")
                    delay(2_000) // estabilización de red (patrón PaymentSyncService)
                    replayNow(venueId)
                }
            }
        }

        timerJob?.cancel()
        timerJob = scope.launch {
            while (true) {
                delay(SAFETY_TIMER_MS)
                if (
                    connectivityMonitor.isConnected.value &&
                    connectivityMonitor.isServerReachable.value
                ) {
                    replayNow(venueId)
                }
            }
        }
    }

    fun stop() {
        reviewCountJob?.cancel();reviewCountJob=null;reviewCountContext=null
        _q15ReviewCount.value=0;_q15HistoryUnavailable.value=false
        started = false
        activeVenueId = null
        connectivityJob?.cancel()
        timerJob?.cancel()
        synchronized(cerrojoDelReintento) {
            vidaDelReintento++
            reintentoCorto?.cancel()
            reintentoCorto = null
            esperaCortaMs = REINTENTO_CORTO_MIN_MS
        }
    }

    // MARK: - Enqueue (write-ahead)

    /**
     * Escribe el intent ANTES de cualquier efecto y, si no va retenido, dispara el replay (con [preparationSnapshots], quien llama: [despertar]).
     *
     * @param id el id del intent (= idempotencyKey). Un llamador write-ahead pasa el suyo para poner la MISMA llave en
     *   el payload antes de escribirlo (patrón PAX `TablesRepository.addItems`).
     * @param retenido `true` = red de seguridad de un intento EN LÍNEA: se escribe pero no sale —y nada detrás sale—
     *   hasta [soltar] o [descartar].
     */
    /** El estado en vivo de un intent (lo mira la pantalla de resultado de un cobro encolado). */
    fun observarEstado(id: String): kotlinx.coroutines.flow.Flow<String?> = dao.observarEstado(id)

    /** Codex D3 #1: ¿queda en este aparato el intento [intentId]? Sin sucursal se responde que sí (como hoy). */
    suspend fun tieneElIntento(intentId: String): Boolean {
        val venueId = secureStorage.venueId ?: return true
        return dao.findForVenue(venueId, intentId) != null
    }

    /**
     * El id que el servidor le dio al pago de un `PAY_CASH` ya confirmado (ACKED) de ESTA sucursal: con él se liga el
     * cliente a SU venta. Sin él (no ha subido, rechazado, otra sucursal) es null y no se liga. Calca
     * `CashPaymentRepository.pagoDelServidor`; el ack trae `result.paymentId` y la conciliación Q15 lo repite.
     */
    suspend fun pagoDelServidor(intentId: String): String? {
        val venueId = secureStorage.venueId ?: return null
        val fila = dao.findForVenue(venueId, intentId) ?: return null
        if (fila.status != SyncIntentEntity.STATUS_ACKED) return null
        fun paymentIdDe(resultado: String?): String? = resultado?.let {
            runCatching {
                (json.parseToJsonElement(it).jsonObject["paymentId"] as? JsonPrimitive)
                    ?.takeIf { p -> p.isString }?.content?.takeIf { id -> id.isNotBlank() }
            }.getOrNull()
        }
        return paymentIdDe(fila.resultJson) ?: paymentIdDe(fila.q15ResultJson)
    }

    suspend fun enqueue(
        venueId: String,
        type: String,
        payload: JsonObject,
        id: String = UUID.randomUUID().toString(),
        retenido: Boolean = false,
        createdAtLocal: Long? = null,
        preparationSnapshots: List<com.avoqado.pos.core.data.local.database.CachedPayloadEntity>? = null,
        expectedActorStaffId: String? = null,
        cashTenderedCents: Int? = null, changeCents: Int? = null, splitType: String? = null,
        /** Mesa cobrada sin red: el saldo que el aparato espera tras este cobro (`ConciliacionDelCobro`). */
        restanteEsperadoCents: Int? = null,
        /** D16: la tarjeta del plano que se guarda en la MISMA transacción que este `OPEN_TABLE` o `SPLIT_ORDER` (nunca una sin la otra). */
        tarjetaDelPlano: com.avoqado.pos.core.data.local.database.CachedPayloadEntity? = null,
    ): String {
        require(tarjetaDelPlano == null || (type in CREAN_CUENTA && !retenido && tarjetaDelPlano.venueId == venueId))
        val actor = secureStorage.userId
        if (type == SyncIntentTypes.KDS_ITEM_PROGRESS) {
            check(!actor.isNullOrBlank() && actor == expectedActorStaffId && secureStorage.venueId == venueId) {
                "Cambió la sesión. Revisa el producto antes de continuar."
            }
            require(!retenido && preparationSnapshots != null)
        } else require(preparationSnapshots == null)
        // D16 r5 #2: abrir una mesa espera el candado del plano antes de escribir; si en esa espera entró otra persona con su PIN, la
        // apertura no se escribe a su nombre (el `catch` de quien llama desiste en silencio porque la sesión ya cambió). Igual el tipo de pedido.
        if (expectedActorStaffId != null) check(actor == expectedActorStaffId && secureStorage.venueId == venueId) {
            "Cambió la sesión. Vuelve a abrir la mesa."
        }
        // hz:ddfcd1d0:D5: en una sucursal que no vende (almacén o ventas apagadas) no se encola abrir mesa, ronda ni efectivo, ni sin
        // red. Lo demás (liberar una mesa, marcas de cocina…) sigue como siempre.
        if (type in TIPOS_DE_VENTA) secureStorage.avisoSinVentasDe(venueId)?.takeIf { it.isNotBlank() }?.let { error(it) }
        val originalPayload = json.encodeToString(JsonObject.serializer(), payload)
        // D5 · B2b, punto de paso ②: antes de escribirse. Si el disco falla, no se encola (y el llamador lo dice).
        if (type !in TIPOS_QUE_NO_TOCAN_LA_FOTO && !soloCambiaElTipo(type, originalPayload)) fotos?.let { f ->
            f.conFotoEn(originalPayload).takeIf { it.isNotEmpty() }?.let { Log.d(TAG, "📸 Foto borrada al encolar $type: $it") }
            f.borrarAntesDe(originalPayload)
        }
        val capture = if(type == SyncIntentTypes.PAY_CASH) com.avoqado.pos.payment.data.ConciliacionDelCobro.capturarIntent(
            venueId,id,originalPayload,cashTenderedCents,changeCents,splitType,restanteEsperadoCents,
            restanteEsperadoCents?.let { toleranciaSinRedQ16(venueId, payload) }) else null
        require(type != SyncIntentTypes.PAY_CASH || capture != null) { "No se pudo guardar el importe original del cobro" }
        // seq assigned atomically with the original proof, before any replay.
        val entity = SyncIntentEntity(
                id = id,
                venueId = venueId,
                staffId = actor,
                seq = 0, // reemplazado dentro de insertWithNextSeq
                type = type,
                payloadJson = originalPayload,
                q15CaptureJson = capture,
                capturedOrderRef = if(type == SyncIntentTypes.PAY_CASH) com.avoqado.pos.core.data.local.database.referenciaOriginalDelCobro(originalPayload) else null,
                status = if (retenido) SyncIntentEntity.STATUS_HELD else SyncIntentEntity.STATUS_PENDING,
                createdAt = createdAtLocal ?: System.currentTimeMillis(),
            )
        if (type == SyncIntentTypes.APPLY_SERVICE_CHARGE) cargosSinMandar += id // antes de escribirla: el envío la puede leer en cuanto exista
        val seq = when {
            preparationSnapshots != null -> dao.insertPreparationWithNextSeq(entity, preparationSnapshots)
            tarjetaDelPlano != null -> dao.insertWithNextSeqYTarjeta(entity, tarjetaDelPlano)
            else -> dao.insertWithNextSeq(entity)
        }
        // D16 r5 #1: la apertura ya quedó escrita con su tarjeta; un fallo al releer el contador no puede decirle al MESERO que no se
        // guardó. (Los demás tipos siguen como antes: el cobro en efectivo tiene su propio reintento con la misma llave.)
        if (tarjetaDelPlano != null) runCatching { refreshCounts(venueId) }.onFailure { Log.w(TAG, "No se pudo releer el contador de la cola", it) }
        else refreshCounts(venueId)
        Log.d(TAG, "📥 Encolado $type seq=$seq id=$id${if (retenido) " (retenido)" else ""}")
        // La marca de cocina se escribe dentro de la transacción de `KitchenPreparationRepository.act`, que la despierta al cerrarla.
        if (!retenido && preparationSnapshots == null) despertar(venueId)
        return id
    }

    /**
     * Manda lo pendiente sin esperarlo. Quien encola dentro de una transacción suya la llama DESPUÉS de cerrarla: una corrida que lee
     * antes no ve la fila, termina callada y nadie la repite hasta la siguiente acción o el reloj de 5 min (hz:fb02e3e1:D8).
     */
    fun despertar(venueId: String) {
        scope.launch { replayNow(venueId) }
    }

    /** La ronda en vuelo falló por red: su red de seguridad vuelve a la cola y el replay la manda (y lo de detrás). */
    suspend fun soltar(venueId: String, id: String) {
        withContext(NonCancellable) { dao.soltar(id) }
        refreshCounts(venueId)
        scope.launch { replayNow(venueId) }
    }

    /** La ronda llegó o el servidor la rechazó: su red de seguridad sobra; lo que esperaba detrás ya puede salir. */
    suspend fun descartar(venueId: String, id: String) {
        withContext(NonCancellable) { dao.descartar(id) }
        refreshCounts(venueId)
        scope.launch { replayNow(venueId) }
    }

    /** hz:0dc01bdd:D1: lo retenido entró en línea: queda confirmado, como si lo hubiera subido la cola, y lo de detrás ya puede salir. */
    suspend fun confirmar(venueId: String, id: String) {
        withContext(NonCancellable) { dao.resolve(id, SyncIntentEntity.STATUS_ACKED, null, null, null) }
        refreshCounts(venueId)
        scope.launch { replayNow(venueId) }
    }

    /**
     * hz:0dc01bdd:D1: elegir el tipo de [orderId] no borró la foto de su mesa, porque mientras está por subir no mueve lo que se debe. En cuanto deja
     * de estarlo con internet (lo aceptaron, lo rechazaron o un 500) sí: el SERVIDOR ya contestó. Por la cola lo hace [conservarAck].
     */
    fun elTipoYaNoEspera(orderId: String) { fotos?.invalidar(orderId) }

    /** hz:28d26371:D2: los cobros por servicio que escribió esta corrida de la app y que ningún envío de la cola ha llevado. */
    private val cargosSinMandar = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * hz:28d26371:D2: quita de la cola un cobro por servicio que no ha salido de este aparato, como Square sin internet (visto, 24-dic).
     * false = quizá ya salió (se está mandando, un envío lo llevó y nadie contestó, o la app se reinició): el SERVIDOR pudo ponerlo y la
     * cuenta lo volvería a traer. Sólo para una cuenta abierta sin red: en una del SERVIDOR lo pudo llevar el toque mismo.
     */
    suspend fun quitarCargoSinMandar(venueId: String, id: String): Boolean {
        if (!replayMutex.tryLock()) return false
        try { if (!cargosSinMandar.remove(id) || dao.descartar(id) != 1) return false } finally { replayMutex.unlock() }
        tableSession.avisos.seResolvio(id)
        refreshCounts(venueId)
        return true
    }

    // MARK: - Replay

    private suspend fun preparationLanesNegotiated(venueId: String): Boolean {
        if (secureStorage.venueId != venueId) return false
        val saved = cachedPayloads.get("preparation_capabilities:$venueId") ?: return false
        if (saved.venueId != venueId) return false
        val capability = runCatching {
            json.decodeFromString<com.avoqado.pos.kds.domain.PreparationCapabilities>(saved.json)
        }.getOrNull() ?: return false
        return capability.version == 1 && capability.enabled && capability.replayLaneVersion == 1
    }

    /**
     * Q16: ningún precio local/actual autoriza revalorar una venta ya capturada: la ronda espera al cobro de su mesa que sube solo y que se
     * guardó ANTES que ella ([detieneA]). El cobro espera igual, sólo a lo de antes ([TrabajoSinResolver.vaAntesDe]): si uno esperara a lo de
     * después, se esperarían los dos para siempre.
     * hz:d4a69b04:D1: al que ya no sube solo no lo espera (con internet la ronda tampoco): la cola es una sola fila, así que detenía las
     * rondas de todas las mesas, y con ellas al gerente que lo resuelve («Hay N operaciones sin enviar» en «Cambiar usuario»).
     */
    private suspend fun antesDePrecioPendiente(venueId: String, rows: List<SyncIntentEntity>): List<SyncIntentEntity> {
        require(rows.size <= BATCH_SIZE)
        val available = rows.takeWhile { it.q15Reason != com.avoqado.pos.payment.data.ConciliacionDelCobro.PRICE_PROOF_PENDING }
        val aliases = linkedMapOf<Int, Set<String>>()
        val resolved = mutableMapOf<String, Set<String>>()
        var enLaSucursal: List<PendingPaymentEntity>? = null
        var hayDeMesas: Boolean? = null
        for ((index, row) in available.withIndex()) {
            if (row.type !in setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS)) continue
            val payload = json.decodeFromString(JsonObject.serializer(), row.payloadJson)
            val original = (payload["localOrderId"] ?: payload["orderId"]) as? JsonPrimitive
            require(original != null && original.isString && original.content.isNotBlank()) { "No se pudo identificar la orden original" }
            val ref = original.content
            aliases[index] = try {
                resolved[ref] ?: try { tableDrafts.priceReferencesQ16(venueId, ref).also { resolved[ref] = it } }
                catch (unknown: com.avoqado.pos.tables.data.TableRoundDraftStore.UnknownHistoryQ16) {
                    val suben = enLaSucursal ?: cobros.losQueSubenSolos(venueId) { dao.cobrosSinSubirQ16(venueId) }.also { enLaSucursal = it }
                    val deMesas = hayDeMesas ?: dao.hayCobroDeMesasQueRetieneQ16(venueId).also { hayDeMesas = it }
                    if (deMesas || suben.any { it.detieneA(row) }) throw unknown
                    setOf(ref) // Absence proved for THIS row only; do not rewrite the historical Snapshot.
                }
            }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                check(dao.retenerIntentQ15(venueId,row.id,com.avoqado.pos.payment.data.ConciliacionDelCobro.PRICE_PROOF_PENDING,System.currentTimeMillis()) == 1)
                return rows.take(index)
            }
        }
        val refs = aliases.values.flatten().distinct()
        require(refs.size <= 100)
        if (refs.isEmpty()) return available
        val suben = cobros.losQueSubenSolos(venueId) { dao.cobrosSinSubirQ16(venueId, refs) }
        val deMesas = dao.cobrosDeMesasQueRetienenQ16(venueId, refs).toSet()
        val index = aliases.entries.firstOrNull { (i, ids) ->
            ids.any { it in deMesas } || suben.any { it.capturedOrderRef in ids && it.detieneA(available[i]) }
        }?.key ?: return available
        check(dao.retenerIntentQ15(venueId, rows[index].id, com.avoqado.pos.payment.data.ConciliacionDelCobro.PRICE_PROOF_PENDING, System.currentTimeMillis()) == 1) {
            "No se pudo conservar la espera de precio"
        }
        return rows.take(index)
    }

    /** De los que suben solos: ¿se guardó antes que [ronda] (o a la misma hora)? */
    private fun PendingPaymentEntity.detieneA(ronda: SyncIntentEntity) =
        createdAt <= ronda.createdAt && !com.avoqado.pos.payment.data.ConciliacionDelCobro.esperaPrecioParaSiempre(this)

    /**
     * Pregunta al SERVIDOR por la primera fila retenida: si la aceptó, conserva ese ACK; si no la tiene o la tiene sin aceptar, suelta la espera
     * de precio de una apertura o ronda y la admisión vuelve a decidir (`true`). Lo ambiguo y un cobro sin aceptar siguen retenidos.
     */
    private suspend fun recuperarRetenidoQ16(row: SyncIntentEntity, venueId: String, epoch: Long, sello: Long): Boolean {
        if (row.venueId != venueId || row.type !in setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)) return false
        val savedDevice = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() } ?: return false
        try {
            val payload = json.decodeFromString(JsonObject.serializer(), row.payloadJson)
            val local = payload["localOrderId"]
            if (local != null && (local !is JsonPrimitive || !local.isString || local.content.isBlank())) return false
            val response = apiService.recoverSyncQ16(venueId, kotlinx.serialization.json.buildJsonObject {
                put("deviceId", JsonPrimitive(savedDevice))
                put("intentIds", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(row.id))))
            }, com.avoqado.pos.core.data.network.SelloDePeticion(sello))
            val data = response["data"] as? JsonObject ?: return false
            val records = data["intents"] as? kotlinx.serialization.json.JsonArray ?: return false
            val orders = data["orders"] as? kotlinx.serialization.json.JsonArray
            // 19-oct (mesa sin red retenida, como mostrador en 2.25.0): vacío ESTRICTO = el servidor no tiene este intent (reserva
            // antes del efecto, así que mandarlo es idempotente). Se quita SÓLO la espera de precio de una apertura/ronda y la
            // admisión vuelve a decidir con la regla vigente; si todavía la retiene, la vuelve a marcar antes de mandar nada.
            if (records.isEmpty()) return orders?.isEmpty() == true && soltarEsperaDePrecio(row, venueId)
            if (records.size != 1 || orders?.isEmpty() != true) return false
            val raw = records.single() as? JsonObject ?: return false
            fun string(key: String) = (raw[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val seq = raw["seq"] as? JsonPrimitive ?: return false
            if (seq.isString || seq.content.toLongOrNull() != row.seq || string("id") != row.id ||
                string("type") != row.type || string("deviceId") != savedDevice ||
                !raw.containsKey("localRef") || raw["localRef"] != (local ?: kotlinx.serialization.json.JsonNull) ||
                prefs.getString(KEY_DEVICE_ID, null) != savedDevice) return false
            // hz:d4a69b04:D1 (auditoría r3): el SERVIDOR la tiene y no la aceptó (rechazada con la respuesta perdida, o a medio procesar).
            // Preguntar nunca la suelta y no hay botón. Reenviarla con su misma llave no la aplica dos veces: el rechazo guardado se repite (y sale
            // en «Operaciones por revisar») y la que quedó a medias se confirma, o se aplica por primera vez si no había entrado.
            if (string("status") == "REJECTED" || string("status") == "PROCESSING") return soltarEsperaDePrecio(row, venueId)
            if (string("status") != "ACKED" || raw["errorCode"] != kotlinx.serialization.json.JsonNull) return false
            val result = raw["result"] as? JsonObject ?: return false
            val ack = SyncAck(id = row.id, status = "ACKED", result = result)
            if (row.type == SyncIntentTypes.OPEN_TABLE && local != null) {
                val resolved = (result["orderId"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return false
                if (result["localOrderId"] != local) return false
                tableDrafts.promote(venueId, (local as JsonPrimitive).content, resolved)
            }
            conservarAck(ack, row, venueId, savedDevice, savedDevice)
            if (activeVenueId == venueId) _acks.emit(ack.copy(contextoDeSesion = epoch, tipo = row.type, cuentas = cuentasDe(row)))
            return false
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { Log.w(TAG, "La recuperación sigue esperando: ${error.message}"); return false }
    }

    private suspend fun soltarEsperaDePrecio(row: SyncIntentEntity, venueId: String): Boolean =
        row.q15Reason == com.avoqado.pos.payment.data.ConciliacionDelCobro.PRICE_PROOF_PENDING &&
            row.type in setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS) && dao.soltarRetenidoQ16(venueId, row.id) == 1

    /**
     * Codex r2/r3 (19-oct): tolerancia de redondeo de las rondas sin red de ESTA mesa: 1¢ por componente de COMBO (el carrito
     * reparte el precio del paquete y redondea distinto que el servidor: 3×2 de $50 = $99.99 aquí, $100 allá). Una pieza de
     * precio normal no redondea: 0¢, para no tapar un cambio real chico en una mesa grande.
     * ponytail: 1¢ por OPCIÓN; una opción con varias unidades (6 piezas por $99.99) redondea hasta 1¢ por unidad y avisa de más
     * (falso positivo para el gerente; nunca esconde dinero). Salida: que la ronda lleve las unidades de cada opción (Codex r4).
     */
    private suspend fun toleranciaSinRedQ16(venueId: String, payload: JsonObject): Int {
        // D5 · B1: la mesa del servidor cobrada por la cola de mesas lleva `orderId`, igual que sus rondas.
        val ref = ((payload["localOrderId"] ?: payload["orderId"]) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return 0
        return dao.pendingFifo(venueId, 1000).filter { it.type == SyncIntentTypes.OPEN_TABLE || it.type == SyncIntentTypes.ADD_ITEMS }
            .sumOf { row -> runCatching {
                val p = json.decodeFromString(JsonObject.serializer(), row.payloadJson)
                if (((p["localOrderId"] ?: p["orderId"]) as? JsonPrimitive)?.content != ref) 0
                else (p["items"] as? kotlinx.serialization.json.JsonArray)?.sumOf { item ->
                    val combo = (item as? JsonObject)?.get("promotionRef") as? JsonObject ?: return@sumOf 0
                    ((combo["selections"] as? kotlinx.serialization.json.JsonArray)?.size ?: 1).coerceAtLeast(1) } ?: 0
            }.getOrDefault(0) }
    }

    internal suspend fun aliasDurableQ16(venueId: String, original: String): String? =
        withContext(Dispatchers.IO) { tableDrafts.loadResolved(venueId, original).first.takeIf { it != original && it.isNotBlank() } }

    private suspend fun enviarAdmitidoQ16(venueId: String, request: SyncIntentsRequest,
        token: AdmisionDePrecioQ16.Token, sello: Long): SyncIntentsResponse = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        val call=apiService.syncIntentsAdmittedQ16(venueId,request,token,com.avoqado.pos.core.data.network.SelloDePeticion(sello))
        continuation.invokeOnCancellation { call.cancel() }
        val admitted=AdmisionDePrecioQ16.admit(token) {
            if (continuation.isActive) call.enqueue(object: retrofit2.Callback<SyncIntentsResponse> {
                override fun onResponse(call: retrofit2.Call<SyncIntentsResponse>, response: retrofit2.Response<SyncIntentsResponse>) {
                    if (!continuation.isActive) return
                    val body=response.body()
                    if (response.isSuccessful && body != null) continuation.resumeWith(Result.success(body))
                    else continuation.resumeWith(Result.failure(retrofit2.HttpException(response)))
                }
                override fun onFailure(call: retrofit2.Call<SyncIntentsResponse>, error: Throwable) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(error))
                }
            })
        }
        if (!admitted && continuation.isActive) continuation.resumeWith(Result.failure(AdmisionDePrecioQ16.Changed()))
    }

    /**
     * hz:83064746:D4: como el efectivo de mostrador (`PaymentSyncService.elServidorRecibeCobros`): el 500 constante de OTRA cola («Pagar
     * después») apaga la bandera en cada reconexión, y el efectivo de Mesas podía no salir nunca. Con algo por mandar decide la salud.
     */
    private suspend fun elServidorContesta(venueId: String): Boolean = connectivityMonitor.isServerReachable.value ||
        (dao.pendingFifo(venueId, 1).isNotEmpty() && connectivityMonitor.elServidorContestaEn(
            ConnectivityMonitor.PLAZO_DE_LA_SALUD_DE_FONDO_MS, prenderLaBandera = false))

    /** @return cuántos intents resolvió el servidor en esta corrida (lo usan las vueltas de `PaymentSyncService.syncNow`). */
    /**
     * hz:fa9f0001:D3 (dirección A): liga la sesión a la sucursal si el cambio de sucursal no lo logró (`AuthRepository.ligarSiFalta`).
     * Lo pone [com.avoqado.pos.auth.presentation.AppState]; sin él (pruebas) no se detiene nada.
     */
    @Volatile var ligarLaSucursal: (suspend () -> Boolean)? = null

    suspend fun replayNow(venueId: String): Int {
        var resueltos = 0
        var huboReintenta = false // na31f0d7: alguna corrida del carril cortó por un RETRY (o un tropiezo local)
        if (activeVenueId != venueId || !connectivityMonitor.isConnected.value || !elServidorContesta(venueId)) return 0
        // 🔴 D80: la corrida manda con UNA sesión: la de la pasada que la corre (`PaymentSyncService`) o, si viene de los disparadores
        // propios (reloj, reconexión, un intent nuevo), la que hay al empezar. Si a media corrida entra otra persona, sus lotes no
        // salen con la sesión de ella (`AuthInterceptor` ⇒ `SesionCambiada`): se quedan PENDIENTES y los sube la pasada de quien
        // entró. El cajón de esta corrida, con el mismo sello.
        val sello = com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso() ?: secureStorage.generacion
        // 🔴 EL CAJÓN VA PRIMERO, TAMBIÉN POR ESTA PUERTA (P2-3). Es el MISMO punto de entrada y el
        // MISMO candado de un solo vuelo que usa `PaymentSyncService`: si ya hay un replay del
        // cajón en vuelo, éste espera su turno y encuentra la cola vacía, así que la apertura NUNCA
        // se manda dos veces por sumar un segundo llamador.
        val cobrosPuedenSalir = runCatching {
            withContext(com.avoqado.pos.core.data.network.PasadaConSello(sello)) { cajon.sincronizarCajonPrimero() }
        }
            .onFailure { Log.e(TAG, "❌ No se pudo sincronizar el cajón antes del outbox: ${it.message}") }
            .getOrDefault(true)
        // 🔴 La barrera de la apertura POR CAJA (efectivo sin red en el turno correcto): un intent con caja espera a la apertura de
        // SU caja, no a la de cualquiera. Barrera de datos, no de errores: si no se pudo leer, no detiene nada (como arriba).
        val cajasEsperando = runCatching { cajon.cajasQueEsperanSuApertura() }.getOrDefault(emptySet())
        // hz:fa9f0001:D3 (dirección A): `sync/intents` compara la sucursal con la del token. Tras un cambio de sucursal cuya liga no ha
        // salido bien, aquí se intenta; si no sale, los intents se quedan pendientes y el reintento corto (o la reconexión) vuelve.
        ligarLaSucursal?.takeIf { secureStorage.sucursalPorLigar() }?.let { ligar ->
            if (!runCatching { ligar() }.getOrDefault(false)) {
                Log.w(TAG, "⏸️ El token sigue en la sucursal anterior: Mesas espera a ligarlo")
                programarReintentoCorto(venueId)
                return 0
            }
        }
        replayMutex.withLock {
            val soltadasEnEsteCiclo = mutableSetOf<String>()
            val lanes: List<Boolean?> = if (preparationLanesNegotiated(venueId)) listOf(false, true) else listOf(null)
            for (lane in lanes) {
                var despuesDe = -1L // hz:f9598584:D1: lo que espera solo ya se mandó en esta corrida; se sigue con lo de atrás
                while (true) {
                    if (activeVenueId != venueId || lane != null && secureStorage.venueId != venueId) break
                    val contextoDeSesion = tableSession.contextoActual()
                    val precioToken = AdmisionDePrecioQ16.snapshot(venueId)
                    val enOrden = if (lane == null) dao.pendingFifo(venueId, BATCH_SIZE)
                        else dao.pendingFifoLane(venueId, lane, BATCH_SIZE, despuesDe)
                    if (enOrden.isEmpty()) break
                    // hz:45c542ef:D4: cada lote es de una sola persona y sale con SU sesión, si la conserva en esta caja; el tramo de la que
                    // sigue sale en la próxima vuelta, en su mismo orden.
                    val suSello = secureStorage.selloDe(enOrden.first().staffId, sello)
                    // La primera va siempre: si su sesión se cierra entre una pregunta y otra, el envío se detiene solo y se reintenta.
                    val leidos = enOrden.take(1) + enOrden.drop(1).takeWhile { secureStorage.selloDe(it.staffId, sello) == suSello }
                    if (leidos.first().q15Reason != null) {
                        // Soltada (19-oct): vuelve a pasar por la admisión de precio UNA vez por ciclo; nunca un bucle caliente.
                        if (recuperarRetenidoQ16(leidos.first(), venueId, contextoDeSesion, suSello) && soltadasEnEsteCiclo.add(leidos.first().id)) continue
                        break // no same-cycle re-price or hot loop after recovery
                    }

                    // 🔴 RONDA EN VUELO (spec §5): lo que va detrás de una ronda retenida NO sale hasta que ella se suelte o
                    // se descarte. Mismo principio que la barrera del cajón: cortar, nunca reordenar.
                    val antesDeLaRetenida = try {
                        antesDePrecioPendiente(venueId, leidos.take(hastaElPrimerRetenido(leidos.map { it.status })))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        Log.e(TAG, "No se pudo verificar la venta capturada antes de reproducirla", error)
                        break
                    }
                    if (antesDeLaRetenida.isEmpty()) {
                        Log.d(TAG, "⏸️ Una ronda en vuelo retiene la cola")
                        break
                    }

                    // 🔴 SE CORTA EN EL PRIMER `PAY_CASH`, NO SE REORDENA. El FIFO por aparato es lo
                    // que hace que una mesa se abra antes de que le agreguen artículos: adelantar lo
                    // que no es dinero rompería ese orden. Lo que NO es dinero sigue fluyendo; el
                    // cobro en efectivo y todo lo posterior esperan a que la caja aterrice.
                    // 🔴 Y POR CAJA (Codex r4 #1): un `PAY_CASH` o un `OPEN_TABLE` CON caja espera a la apertura de SU caja; el
                    // `OPEN_TABLE` de una mesa abierta en la caja B ya no puede adelantarse a la apertura de B.
                    val cuantos = cuantosIntentsSePuedenMandarPorCaja(
                        antesDeLaRetenida.map { it.type to cajaDelIntent(it) }, cobrosPuedenSalir, cajasEsperando,
                    )
                    val antesDeCaja = antesDeLaRetenida.take(cuantos)
                    val firstUnknown = antesDeCaja.indexOfFirst { it.type == SyncIntentTypes.PAY_CASH &&
                        (it.q15Reason != null || com.avoqado.pos.payment.data.ConciliacionDelCobro.leerCaptura(it.q15CaptureJson,it.venueId,it.id) == null) }
                    if (firstUnknown >= 0) {
                        val row=antesDeCaja[firstUnknown]
                        try { check(dao.retenerIntentQ15(row.venueId,row.id,row.q15Reason ?: com.avoqado.pos.payment.data.ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA,System.currentTimeMillis()) == 1) }
                        catch(e: Exception) { Log.e(TAG,"No se pudo conservar el cobro por revisar",e);break }
                    }
                    val batch = if(firstUnknown >= 0) antesDeCaja.take(firstUnknown) else antesDeCaja
                    if (batch.isEmpty()) {
                        Log.w(TAG, "⏸️ El outbox se detiene en el primer PAY_CASH: la caja aún no llega al servidor")
                        huboReintenta = true // na31f0d7 (Codex r2 #5): cuando la caja llegue, lo de atrás no espera 5 min
                        break
                    }

                    val request = SyncIntentsRequest(
                        deviceId = deviceId,
                        intents = batch.map {
                            SyncIntentWire(
                                id = it.id,
                                seq = it.seq,
                                type = it.type,
                                payload = payloadParaElCable(it),
                                staffId = it.staffId,
                                createdAtLocal = it.createdAt,
                            )
                        },
                    )

                    batch.forEach { cargosSinMandar -= it.id }
                    // Context captured before reading this batch also fences the Q16 query await.
                    val response = try {
                        if (batch.any { it.type == SyncIntentTypes.OPEN_TABLE || it.type == SyncIntentTypes.ADD_ITEMS })
                            enviarAdmitidoQ16(venueId, request, precioToken, suSello)
                        else apiService.syncIntents(venueId, request, com.avoqado.pos.core.data.network.SelloDePeticion(suSello))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (e: Exception) {
                        // Error de red/5xx: los intents quedan PENDING y el próximo
                        // trigger reintenta (idempotente). Jamás se pierden.
                        Log.w(TAG, "⚠️ Replay interrumpido (${batch.size} pendientes): ${e.message}")
                        huboReintenta = true // na31f0d7 (Codex r1 #7): con la red «arriba» no hay otra reconexión que lo dispare
                        break
                    }

                    if (response.data.isEmpty() || response.data.any { ack ->
                        batch.none { it.id == ack.id } || ack.status !in setOf("ACKED", "REJECTED", "RETRY")
                    } || response.data.map { it.id }.distinct().size != response.data.size) {
                        Log.w(TAG, "Respuesta de sync ilegible; las operaciones siguen pendientes")
                        break
                    }

                    var sawRetry = false
                    var algunoEspera = false
                    for (ack in response.data) {
                        val row = batch.firstOrNull { it.id == ack.id } ?: continue
                        // No se avisa a las pantallas: nada cambió, y la hoja se recargaría una vez por cada uno.
                        if (lane == true && ack.esperaSolo) { algunoEspera = true; continue }
                        if (ack.isRetry) {
                            // Transitorio: el intent se queda PENDING (no lo resolvemos).
                            // El server ya cortó el batch aquí (FIFO), así que salimos
                            // del while para NO re-leer el mismo PENDING en caliente;
                            // el próximo trigger (timer/reconexión) reintenta.
                            sawRetry = true
                            Log.d(TAG, "🔁 Intent ${ack.id} RETRY (${ack.errorCode}) — sigue pendiente, reintentaré")
                            if (activeVenueId == venueId) _acks.emit(ack.copy(contextoDeSesion = contextoDeSesion, tipo = row.type, cuentas = cuentasDe(row)))
                            break
                        }
                        if (ack.isAcked && row.type in CREAN_CUENTA) {
                            // La llave con que este aparato nombró a la cuenta que nace con esta fila.
                            val llave = if (row.type == SyncIntentTypes.OPEN_TABLE) "localOrderId" else "newLocalOrderId"
                            try {
                                val suya = json.decodeFromString(JsonObject.serializer(), row.payloadJson)[llave]
                                val nacida = cuentaNacida(ack.result)?.takeIf { it.local == (suya as? JsonPrimitive)?.content }
                                // Una apertura sin su liga no se da por hecha. Una separación sí: detenerla detendría la cola entera.
                                require(nacida != null || row.type != SyncIntentTypes.OPEN_TABLE || (suya == null && ack.result?.get(llave) == null))
                                nacida?.let { tableDrafts.promote(row.venueId, it.local, it.real) }
                            } catch (e: Exception) {
                                val message = "No se pudo recuperar la cuenta guardada. No se borró; se intentará de nuevo."
                                dao.resolve(ack.id, SyncIntentEntity.STATUS_PENDING, LOCAL_DRAFT_RECOVERY_FAILED, message, null)
                                val localRef = runCatching { json.decodeFromString(JsonObject.serializer(), row.payloadJson)[llave] }.getOrNull()
                                val recoveryResult = JsonObject((ack.result ?: JsonObject(emptyMap())) + listOfNotNull(localRef?.let { llave to it }).toMap())
                                if (activeVenueId == venueId) _acks.emit(ack.copy(status = "RETRY", errorCode = LOCAL_DRAFT_RECOVERY_FAILED, message = message, result = recoveryResult, contextoDeSesion = contextoDeSesion, tipo = row.type, cuentas = cuentasDe(row)))
                                Log.e(TAG, "No se pudo guardar el cambio de identidad de la mesa", e)
                                sawRetry = true
                                break
                            }
                        }
                        try {
                            conservarAck(ack,row,venueId,request.deviceId,deviceId)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Nada se notifica antes del commit; detenerse evita repetir este PENDING en caliente.
                            Log.e(TAG, "No se pudo guardar el resultado de sync", e)
                            sawRetry = true
                            break
                        }
                        resueltos++
                        if (activeVenueId == venueId) _acks.emit(ack.copy(contextoDeSesion = contextoDeSesion, tipo = row.type, cuentas = cuentasDe(row)))
                        if (!ack.isAcked) {
                            Log.w(TAG, "🚫 Intent ${ack.id} RECHAZADO: ${ack.errorCode} — ${ack.message}")
                        }
                    }
                    refreshCounts(venueId)
                    if (!sawRetry) Log.d(TAG, "✅ Replay de ${batch.size} intents aplicado")
                    if (sawRetry) { huboReintenta = true; break } // no hot-loop sobre el mismo PENDING
                    if (algunoEspera) { huboReintenta = true; despuesDe = batch.last().seq }
                    if (response.data.size != batch.size) break // partial response must not spin
                    if (batch.size < leidos.size) {
                        // El lote venía recortado por la barrera del cajón o por una ronda en vuelo. Volver al
                        // `while` lo re-leería en caliente.
                        Log.w(TAG, "⏸️ Quedan ${leidos.size - batch.size} intents esperando (caja o ronda en vuelo)")
                        huboReintenta = true // na31f0d7 (Codex r2 #5): lo que quedó detrás de la barrera no espera al reloj de 5 min
                        break
                    }
                }
            }
        }
        // na31f0d7: un RETRY no espera al reloj de 5 min. Una corrida que terminó sin RETRY regresa la espera a la mínima.
        if (huboReintenta) programarReintentoCorto(venueId) else if (activeVenueId == venueId) esperaCortaMs = REINTENTO_CORTO_MIN_MS
        return resueltos
    }

    /** La caja de la venta que trae un `PAY_CASH` o un `OPEN_TABLE` (efectivo sin red en el turno correcto); los demás no la llevan. */
    private fun cajaDelIntent(row: SyncIntentEntity): String? =
        if (row.type != SyncIntentTypes.PAY_CASH && row.type != SyncIntentTypes.OPEN_TABLE) null
        else com.avoqado.pos.cashdrawer.data.PendingCashSales.cajaDelPayload(row.payloadJson)

    /**
     * 🔴 EL PAYLOAD QUE SALE AL SERVIDOR: el de disco, con la caja de la venta TRADUCIDA al id del servidor
     * (`CashDrawerRepository.cajaDelCobroParaElServidor`): el alias, o la llave de su apertura si ésta sigue en la cola (salida A,
     * el SERVIDOR la resuelve); con la apertura rechazada se QUITA y el intent sube como hoy. Lo de disco no cambia: la captura Q15
     * sigue siendo la original. Un intent sin caja sale tal cual.
     */
    private suspend fun payloadParaElCable(row: SyncIntentEntity): JsonObject {
        val payload = json.decodeFromString(JsonObject.serializer(), row.payloadJson).let { conLaCajaQueViaja(row, it) }
        val campo = com.avoqado.pos.cashdrawer.data.PendingCashSales.CAMPO_DE_LA_CAJA
        if ((row.type != SyncIntentTypes.PAY_CASH && row.type != SyncIntentTypes.OPEN_TABLE) || !payload.containsKey(campo)) return payload
        val traducida = (payload[campo] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let { cajon.cajaDelCobroParaElServidor(it, row.venueId) }
            ?.takeIf { it.isNotBlank() && it.length <= 64 }
        return if (traducida == null) JsonObject(payload - campo) else JsonObject(payload + (campo to JsonPrimitive(traducida)))
    }

    /** hz:d412f812:D1: el efectivo cobrado después de contar la caja no entra a ella ([CashDrawerRepository.seCobroTrasContar]). Lo de disco no cambia. Un tipo del catálogo también, como en `PaymentSyncService`. */
    private suspend fun conLaCajaQueViaja(row: SyncIntentEntity, payload: JsonObject): JsonObject {
        fun texto(campo: String) = (payload[campo] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (row.type != SyncIntentTypes.PAY_CASH || (texto("method") ?: "CASH") != "CASH") return payload
        val gaveta = texto(com.avoqado.pos.cashdrawer.data.PendingCashSales.CAMPO_DE_LA_CAJA)
        if (!cajon.seCobroTrasContar(row.venueId, gaveta, texto("cajaDelCobro"), row.createdAt)) return payload
        return JsonObject(payload + ("cajaDelCobro" to JsonPrimitive(com.avoqado.pos.cashdrawer.data.CAJA_NINGUNA)))
    }

    /** Both HTTP replay and readonly recovery must use this same local commit before emitting ACK. */
    internal suspend fun conservarAck(ack: SyncAck, row: SyncIntentEntity, venueId: String, sentDeviceId: String, currentDeviceId: String) {
        val resultJson = ack.result?.let { json.encodeToString(JsonObject.serializer(), it) }
        // D5 · B2b (R5-1): un rechazo de algo de la mesa (su ronda, sobre todo) mata su foto: si el gerente la descarta y el borrador
        // la vuelve a encolar, nunca suma sobre la foto. Si el disco no deja borrarla, queda muerta en memoria y el rechazo se guarda
        // igual (Codex b2b-r1 #1): la fila rechazada pone gris, y con el piloto prendido «Marcar resuelta» no la quita hasta borrarla.
        // Lo de cocina no la toca, salvo que el rechazo pruebe que otra caja cambió la cuenta ([LA_CUENTA_CAMBIO]).
        if (!ack.isAcked && (!row.type.noPesaEnLaCuenta() || ack.errorCode in LA_CUENTA_CAMBIO)) runCatching { fotos?.invalidar(row.payloadJson) }
        // hz:0dc01bdd:D1 (Codex r10): elegir el tipo no la borró. Ya confirmado, sí: el SERVIDOR contesta con la versión de ahora, que puede traer
        // el descuento de otra caja. La lectura que sigue toma otra.
        if (ack.isAcked && soloCambiaElTipo(row.type, row.payloadJson)) runCatching { fotos?.invalidar(row.payloadJson) }
        if(ack.status == "REJECTED" && ack.errorCode == "STALE_DEVICE_SEQUENCE") {
            require(row.venueId == venueId && sentDeviceId.isNotBlank() && sentDeviceId == currentDeviceId)
            dao.resolveStaleSequence(ack.id,venueId,row.seq,
                ack.latestSeqFor(row.id,row.seq,row.venueId,venueId,sentDeviceId,currentDeviceId),ack.errorCode,ack.message,resultJson)
        } else if(row.type == SyncIntentTypes.PAY_CASH) {
            val evaluation = if(ack.isAcked) com.avoqado.pos.payment.data.ConciliacionDelCobro.evaluar(row.q15CaptureJson,row.venueId,row.id,
                com.avoqado.pos.payment.data.CanalDelCobro.ACK,resultJson ?: "",
                // Redondeo de efectivo: el ajuste firmado viaja en el payload del intento (el mismo que se mandó).
                redondeoFirmadoCents = redondeoDelIntento(row.payloadJson)) else null
            dao.resolverCobroQ15(row.id,venueId,row.seq,if(ack.isAcked) SyncIntentEntity.STATUS_ACKED else SyncIntentEntity.STATUS_REJECTED,
                ack.errorCode,ack.message,resultJson,evaluation?.motivo ?: if(!ack.isAcked) com.avoqado.pos.payment.data.ConciliacionDelCobro.RESULTADO_NO_COMPROBADO else null,
                evaluation?.resultadoJson,System.currentTimeMillis())
        } else {
            // nac50984 (0199df, Codex r1 #1a): la ronda que el SERVIDOR puso en una cuenta aparte (la pedida ya estaba cobrada) sale del
            // borrador de la cuenta pedida ANTES de guardar el ACK, aunque nadie tenga la mesa en pantalla: sus renglones nunca van a
            // aparecer en esa cuenta y se quedaba «por sincronizar» para siempre. Descartada (D29), ningún guardado posterior la revive.
            // Si el disco no deja, el ACK se guarda igual (sólo queda el borrador viejo, como hoy).
            if (ack.isAcked && row.type == SyncIntentTypes.ADD_ITEMS) cuentaAparteDelAcuse(ack.result)?.let { aparte ->
                cuentaDeLaRonda(row.payloadJson)?.takeIf { it != aparte }?.let { cuenta ->
                    runCatching { withContext(Dispatchers.IO) { tableDrafts.descartarRonda(venueId, cuenta, ack.id) } }
                        .onFailure { Log.w(TAG, "No se pudo sacar del borrador la ronda ${ack.id} (cuenta aparte): ${it.message}") }
                }
            }
            dao.resolve(ack.id,if(ack.isAcked) SyncIntentEntity.STATUS_ACKED else SyncIntentEntity.STATUS_REJECTED,ack.errorCode,ack.message,resultJson)
        }
        tableSession.avisos.seResolvio(ack.id) // hz:dcc82294:D6
        // D22: cualquier operación de la cola que el servidor confirmó (no sólo el cobro: artículos y descuentos cambian el
        // informe). Avisar de más cuesta una recarga agrupada; de menos, cifras viejas.
        if (ack.isAcked) avisosDeVentas.subio(row.venueId)
    }

    /** El `cashRoundingCents` (entero con signo) del payload de un `PAY_CASH`; 0 si no trae o no se lee. */
    private fun redondeoDelIntento(payloadJson: String): Int = runCatching {
        (json.decodeFromString(JsonObject.serializer(), payloadJson)["cashRoundingCents"] as? JsonPrimitive)
            ?.takeIf { !it.isString }?.content?.let { java.math.BigDecimal(it).intValueExact() }
    }.getOrNull() ?: 0

    private suspend fun refreshCounts(venueId: String) {
        _pendingCount.value = dao.pendingCount(venueId)
        _rejectedCount.value = dao.rejectedCount(venueId)
    }

    // MARK: - Cuarentena (operaciones rechazadas, visibles al gerente)

    /** Un intent rechazado, ya legible para la pantalla de resolución. */
    data class QuarantinedIntent(
        val id: String,
        val type: String,
        val errorCode: String?,
        val message: String?,
        val createdAt: Long,
        /** Lo que se mandó: de aquí sale de qué mesa es (hz:c17d3715:D1). */
        val payloadJson: String = "",
    )

    suspend fun rejectedIntents(venueId: String): List<QuarantinedIntent> =
        // D5 · B3 (C3): el mismo «Liberar mesa» rechazado dos veces porque la mesa sigue debiendo se ve una vez: el más reciente.
        dao.rejectedIntents(venueId).distinctBy { if (it.esMesaConSaldo()) "CLEAR_TABLE|${it.payloadJson}" else it.id }.map {
            QuarantinedIntent(it.id, it.type, it.errorCode, it.message, it.createdAt, it.payloadJson)
        }

    /** El gerente resolvió el rechazo a mano y lo descarta de la cuarentena. */
    suspend fun dismissRejected(venueId: String, id: String) {
        // D5 · B2b (R5-1): descartar la ronda tampoco deja que su borrador sume sobre la foto. Con el piloto prendido, si el disco no
        // deja borrarla, lanza y la fila rechazada se queda (la mesa sigue en gris); apagado, sigue como hoy (la foto queda muerta).
        val fila = dao.findForVenue(venueId, id)
        fotos?.let { f -> fila?.takeUnless { it.type.noPesaEnLaCuenta() }?.let { f.borrarAntesDe(it.payloadJson) } }
        // D29 (deuda A4): la ronda sale del borrador de su mesa ANTES que su fila. Sin esto, al reabrir la mesa `restoreDraft` la
        // volvía a encolar con el mismo id (una ronda del borrador sin fila es la que la app no alcanzó a encolar). Si la app muere
        // entre los dos pasos, la fila sigue y se vuelve a marcar; si el disco no deja, lanza y la fila se queda.
        if (fila?.type == SyncIntentTypes.ADD_ITEMS) cuentaDeLaRonda(fila.payloadJson)?.let { cuenta ->
            withContext(Dispatchers.IO) { tableDrafts.descartarRonda(venueId, cuenta, id) }
        }
        // hz:74e85c6b:D2: y ANTES que la fila, sus copias para la pantalla de cocina: sin la fila ya nadie sabe que esa ronda no existe
        // y le llegaría tarde a la cocina.
        if (fila?.type == SyncIntentTypes.ADD_ITEMS) {
            resueltas += id // antes de borrar: la copia que se esté guardando ahora se borra sola ([seDioPorResuelta])
            entregasKds?.borrarDeLaRonda(venueId, "round:$id:")
        }
        // Y un avance de cocina se esconde en vez de borrarse: la pantalla que lo guardó todavía no sabe que lo rechazaron (Codex código r3 #2).
        if (fila?.type == SyncIntentTypes.KDS_ITEM_PROGRESS) dao.esconderAvance(id) else dao.dismiss(id)
        // D5 · B3 (C3): resolver el «Liberar mesa» que se ve resuelve también sus gemelos escondidos (misma mesa, mismo motivo).
        if (fila?.esMesaConSaldo() == true) dao.rejectedIntents(venueId)
            .filter { it.id != id && it.esMesaConSaldo() && it.payloadJson == fila.payloadJson }.forEach { dao.dismiss(it.id) }
        refreshCounts(venueId)
    }

    // MARK: - hz:74e85c6b:D2: ¿la comanda atrasada todavía hace falta en la cocina?

    /** Las rondas que se dieron por resueltas con la app abierta. En memoria basta: quien puede guardar tarde su copia vive en este proceso. */
    private val resueltas = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** ¿Ese folio es de una ronda rechazada que ya se dio por resuelta? */
    fun seDioPorResuelta(sourceKey: String): Boolean = sourceKey.startsWith("round:") && sourceKey.split(':')[1] in resueltas

    /**
     * ¿Hay que mandarle [comanda] a la pantalla que no la recibió? No, si el SERVIDOR rechazó su ronda o si en este aparato se canceló su
     * cuenta. Una que se separó no cuenta como cancelada aunque se cancele el resto: parte de la ronda vive en la otra. Ante la duda, sí:
     * la cocina nunca ve menos que hoy, y la tarjeta dice que llegó tarde.
     */
    suspend fun sigueEnPie(venueId: String, comanda: com.avoqado.pos.core.data.lan.KdsComanda): Boolean = withContext(Dispatchers.IO) {
        try {
            val ronda = comanda.sourceKey.split(':').takeIf { it.first() == "round" }?.getOrNull(1)?.let { dao.findForVenue(venueId, it) }
            if (ronda?.status == SyncIntentEntity.STATUS_REJECTED) return@withContext false
            val aparte = cuentaAparteDelAcuse(ronda?.resultJson?.let { json.decodeFromString(JsonObject.serializer(), it) })
            val nombrada = if (aparte != null) listOf(aparte) else listOfNotNull(comanda.orderId, ronda?.let { cuentaDeLaRonda(it.payloadJson) })
            // La abierta sin red se nombra con su id local; el borrador sabe cuál le dio el SERVIDOR.
            val suya = nombrada.flatMap { listOf(it, tableDrafts.loadResolved(venueId, it).first) }.toSet()
            fun esLaSuya(fila: IntentSinResolver) = cuentaDeLaRonda(fila.payloadJson)
                ?.let { it in suya || tableDrafts.loadResolved(venueId, it).first in suya } == true
            val (canceladas, separadas) = dao.canceladasYSeparadas(venueId).partition { it.type == "CANCEL_ORDER" }
            canceladas.none(::esLaSuya) || separadas.any(::esLaSuya)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            Log.w(TAG, "No se pudo revisar si ${comanda.sourceKey} sigue en pie; se manda: ${e.message}")
            true
        }
    }

    /**
     * Lo que se canceló o se separó EN LÍNEA no pasa por la cola; sin anotarlo, nadie lo sabría al mandar una comanda atrasada. Es una
     * fila ya confirmada: no sale, no cuenta como pendiente, no toca fotos y se limpia con las demás. El SERVIDOR ya dijo que sí, así que
     * un tropiezo aquí sólo se registra.
     */
    suspend fun anotarHechoEnLinea(venueId: String, type: String, orderId: String) {
        runCatching {
            withContext(NonCancellable + Dispatchers.IO) {
                dao.insertWithNextSeq(SyncIntentEntity(id = UUID.randomUUID().toString(), venueId = venueId, staffId = secureStorage.userId, seq = 0,
                    type = type, payloadJson = JsonObject(mapOf("orderId" to JsonPrimitive(orderId))).toString(), status = SyncIntentEntity.STATUS_ACKED))
            }
        }.onFailure { Log.w(TAG, "No se pudo anotar $type hecho en línea: ${it.message}") }
    }

    /** nac50984 (0199df): `result.cuentaAparte.orderId` del ACK de `ADD_ITEMS` (SERVIDOR #471), o null. */
    private fun cuentaAparteDelAcuse(result: JsonObject?): String? =
        ((result?.get("cuentaAparte") as? JsonObject)?.get("orderId") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    /** La cuenta de una operación encolada: `orderId` (mesa del servidor) o `localOrderId` (abierta sin red; el borrador sigue su alias). */
    private fun cuentaDeLaRonda(payloadJson: String): String? = runCatching {
        val payload = Json.parseToJsonElement(payloadJson) as JsonObject
        listOf("orderId", "localOrderId").firstNotNullOfOrNull { campo ->
            (payload[campo] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    /**
     * Lectura persistida usada por las guardas de cerrar sesión y cambiar de venue: lo que falta enviar ([sinEnviarCount]) más
     * lo rechazado, que tampoco se deja atrás sin resolver.
     */
    suspend fun blockingWorkCount(venueId: String): Int = sinEnviarCount(venueId) + rechazadasCount(venueId)

    /** Lo REJECTED de [venueId]: no vuelve a salir solo y lo resuelve un gerente (D34 lo cuenta aparte para el texto del freno). */
    suspend fun rechazadasCount(venueId: String): Int = dao.rejectedCount(venueId)

    /**
     * Lo que todavía va a salir con la sesión abierta: PENDING + HELD — una ronda en vuelo (Task 7 review, 2026-09-28) también
     * cuenta, aunque el badge visible ([pendingCount]) no la muestre. Lo usa el cambio de usuario por PIN (D28): lo REJECTED no
     * vuelve a salir solo y sólo un gerente lo resuelve en la sesión abierta, así que frenarlo dejaba al mesero sin salida.
     */
    suspend fun sinEnviarCount(venueId: String): Int = dao.pendingCount(venueId) + dao.heldCount(venueId)

    /** hz:45c542ef:D4: las rondas que van en camino ahora mismo: nadie entra encima de ellas. */
    suspend fun enCaminoCount(venueId: String): Int = dao.heldCount(venueId)

    /** hz:45c542ef:D4: ¿todavía va a salir solo algo de Mesas que hizo [staffId]? Lo rechazado lo resuelve un gerente: no cuenta. */
    suspend fun faltaSubirDe(venueId: String, staffId: String): Boolean = dao.porSubirDe(venueId, staffId) > 0

    suspend fun trabajoSinResolverDeLaOrden(venueId: String, ids: Set<String>): TrabajoSinResolver = withContext(Dispatchers.IO) {
        val filas = dao.sinResolver(venueId)
        resumirTrabajo(filas, conAlias(venueId, ids, filas.map { it.payloadJson }))
    }

    /** hz:b7db38c8:D2: ¿a esta tablet le rechazaron algo de CUALQUIER cuenta que nadie ha revisado? «Liberar mesa» y las marcas de cocina no pesan en un saldo. */
    suspend fun hayCambiosDeCuentaRechazados(venueId: String): Boolean = withContext(Dispatchers.IO) {
        dao.sinResolver(venueId).any { it.status == SyncIntentEntity.STATUS_REJECTED && !it.type.noPesaEnLaCuenta() }
    }

    /**
     * Ola 7 (Codex r11): ¿hay trabajo de la cola EN CAMINO (pendiente, en vuelo o retenido; no lo rechazado) que nombre esta cuenta, por
     * cualquiera de [ids] o por el id local que la cola ya le mapeó? Entonces su Anular / Unir sale por la cola, detrás de él.
     */
    suspend fun trabajoEnCamino(venueId: String, ids: Set<String>): Boolean =
        withContext(Dispatchers.IO) {
            val filas = dao.sinResolver(venueId)
            // Aquí la cocina sí cuenta, como siempre: Anular y Unir salen detrás de lo que tenga por subir.
            resumirTrabajo(filas, conAlias(venueId, ids, filas.map { it.payloadJson }), conCocina = true).enCamino > 0
        }

    /**
     * hz:14c40593:D4: ¿hay EN CAMINO (pendiente o retenida; no rechazada) una separación de esta cuenta, o el «Deshacer» de una? Lo demás de
     * la cuenta sale detrás de ella. Una fila ilegible cuenta: no permite afirmar que no lo es.
     */
    suspend fun separacionEnCamino(venueId: String, orderId: String): Boolean = withContext(Dispatchers.IO) {
        val separaciones = dao.sinResolver(venueId).filter { it.status != SyncIntentEntity.STATUS_REJECTED && esSeparacion(it.type, it.payloadJson) }
        val ids by lazy { conAlias(venueId, setOf(orderId, tableDrafts.loadResolved(venueId, orderId).first), separaciones.map { it.payloadJson }) }
        separaciones.any { tocaLaOrden(it.payloadJson, ids) }
    }

    /** D5 · B2a: las filas sin resolver de la orden con su id, y el importe de cada efectivo (ilegible ⇒ falla, nunca cero). */
    suspend fun filasSinResolverDeLaOrden(venueId: String, ids: Set<String>): List<FilaDeLaOrden> = withContext(Dispatchers.IO) {
        val filas = dao.filasSinResolver(venueId)
        val expanded = conAlias(venueId, ids, filas.map { it.payloadJson })
        filas.filter { !it.type.noPesaEnLaCuenta() && tocaLaOrden(it.payloadJson, expanded) }.map {
            FilaDeLaOrden(it.id, it.type, it.status, if (it.type == TIPO_PAGO_EN_EFECTIVO) importeDelEfectivo(it.payloadJson) else null, it.seq,
                requiereRevision = it.q15Reason != null, soloTipo = soloCambiaElTipo(it.type, it.payloadJson)).conLoSeparado(it.payloadJson)
        }
    }

    /**
     * hz:c17d3715:D1: de [cuentas], las que alguna operación sin resolver nombra. Cuentan también cocina y «Liberar mesa», que no pesan en
     * el saldo pero sí salen en «Operaciones por revisar».
     */
    suspend fun conAlgoSinResolver(venueId: String, cuentas: Set<String>): Set<String> = withContext(Dispatchers.IO) {
        val payloads = dao.sinResolver(venueId).map { it.payloadJson }
        cuentas.filterTo(mutableSetOf()) { id -> conAlias(venueId, setOf(id), payloads).let { ids -> payloads.any { tocaLaOrden(it, ids) } } }
    }

    /**
     * hz:a3cf9914:D15: los descuentos de la LISTA que la orden todavía tiene por subir, por la fila que los lleva (fila → descuento). El
     * manual no cuenta (cada uno es otro) y lo rechazado tampoco: se puede volver a dar. Una fila ilegible se salta.
     */
    suspend fun descuentosEnLaCola(venueId: String, ids: Set<String>): Map<String, String> = withContext(Dispatchers.IO) {
        val filas = dao.filasSinResolver(venueId).filter { it.type == "APPLY_DISCOUNT" && it.status != SyncIntentEntity.STATUS_REJECTED }
        val expanded = conAlias(venueId, ids, filas.map { it.payloadJson })
        filas.filter { tocaLaOrden(it.payloadJson, expanded) }.mapNotNull { fila ->
            val descuento = runCatching { json.parseToJsonElement(fila.payloadJson).jsonObject["discountId"] as? JsonPrimitive }.getOrNull()
            descuento?.takeIf { it.isString }?.let { fila.id to it.content }
        }.toMap()
    }

    /** hz:0dc01bdd:D1: los tipos de pedido que se eligieron en este aparato para la cuenta, en orden. Uno rechazado no cuenta. */
    suspend fun tiposElegidos(venueId: String, ids: Set<String>): List<TipoElegido> = escritoAqui(venueId, ids, "orderType")

    /** hz:15ec4b14:D25: igual, las notas de la cuenta que se escribieron en este aparato («» = la borraron). */
    suspend fun notasEscritas(venueId: String, ids: Set<String>): List<TipoElegido> = escritoAqui(venueId, ids, "notes")

    /** hz:2eb4740a:D14: igual, los grupos de los clientes que se eligieron sin internet («» = sin cliente, o el suyo no tiene grupo). */
    suspend fun gruposElegidos(venueId: String, ids: Set<String>): List<TipoElegido> = escritoAqui(venueId, ids, "customerGroupId")

    private suspend fun escritoAqui(venueId: String, ids: Set<String>, campo: String): List<TipoElegido> = withContext(Dispatchers.IO) {
        val filas = dao.cambiosDeTipo(venueId).filter { campoDelPayload(it.payloadJson, campo) != null }
        val expanded = conAlias(venueId, ids, filas.map { it.payloadJson })
        filas.filter { tocaLaOrden(it.payloadJson, expanded) }
            .mapNotNull { fila -> campoDelPayload(fila.payloadJson, campo)?.let { TipoElegido(fila.seq, it, fila.status == SyncIntentEntity.STATUS_ACKED) } }
    }

    /** Se llama justo antes de pedirle una cuenta al SERVIDOR. La secuencia primero: lo que se elija entre las dos lecturas es posterior. */
    suspend fun alPedirLaCuenta(venueId: String): AlPedirLaCuenta = withContext(Dispatchers.IO) {
        val seq = secuenciaActual()
        AlPedirLaCuenta(seq, dao.cambiosDeTipo(venueId).filter { it.status != SyncIntentEntity.STATUS_ACKED }.map { it.seq }.toSet())
    }

    private fun campoDelPayload(payloadJson: String, campo: String): String? =
        runCatching { json.parseToJsonElement(payloadJson).jsonObject[campo] as? JsonPrimitive }.getOrNull()?.takeIf { it.isString }?.content

    /**
     * D5 · B2b: las filas de la orden posteriores a [desdeSeq] en cualquier estado, más las que siguen sin resolver, con su
     * secuencia. El efectivo con importe ilegible hace fallar la lectura (nunca cero).
     */
    suspend fun filasDeLaOrdenDesde(venueId: String, ids: Set<String>, desdeSeq: Long): List<FilaDeLaOrden> = withContext(Dispatchers.IO) {
        val filas = dao.filasDesde(venueId, desdeSeq)
        val expanded = conAlias(venueId, ids, filas.map { it.payloadJson })
        filas.filter { !it.type.noPesaEnLaCuenta() && tocaLaOrden(it.payloadJson, expanded) }.map {
            FilaDeLaOrden(it.id, it.type, it.status, if (it.type == TIPO_PAGO_EN_EFECTIVO) importeDelEfectivo(it.payloadJson) else null, it.seq,
                soloTipo = soloCambiaElTipo(it.type, it.payloadJson))
        }
    }

    /** D5 · B2b: la secuencia de la cola ahora; lo que se encole después tendrá una mayor. */
    /**
     * Cuenta con nombre: los `OPEN_TABLE` de este aparato que todavía no suben. El selector de fichas no elige la ficha de una que siga viva
     * (Arreglo #2; Codex r5 #3: sí la de una cuenta ya cobrada y soltada aquí), y el plano rearma con ellas la tarjeta que no alcanzó a
     * guardarse si la app murió entre las dos escrituras (Codex r5 #5). Una fila ilegible se salta.
     */
    suspend fun aperturasPendientes(venueId: String): List<AperturaPendiente> = withContext(Dispatchers.IO) {
        dao.pendingPayloads(venueId, SyncIntentTypes.OPEN_TABLE).mapNotNull { aperturaDe(it.payloadJson, it.createdAt, confirmada = false) }
    }

    /**
     * Codex r6 #5, r7 y r8 #3: TODAS las aperturas de ficha (con nombre) ya confirmadas después de la secuencia [desdeSeq] (la última que el
     * plano vio resuelta), en orden de la cola, leídas por páginas de [PAGINA_DE_CONFIRMADAS] (sin un tope que esconda una cuenta viva).
     * La tarjeta pudo no guardarse antes del acuse. Se purgan a los 7 días (`ACKED_TTL_MS`).
     */
    suspend fun aperturasConNombreConfirmadas(venueId: String, desdeSeq: Long): List<AperturaPendiente> = withContext(Dispatchers.IO) {
        paginarPorSecuencia(desdeSeq, PAGINA_DE_CONFIRMADAS, { desde, tope -> dao.aperturasConNombreConfirmadas(venueId, desde, tope) }) { it.seq }
            .mapNotNull { aperturaDe(it.payloadJson, it.createdAt, confirmada = true, it.seq) }
    }

    private fun aperturaDe(payloadJson: String, creadaEn: Long, confirmada: Boolean, seq: Long = 0): AperturaPendiente? = runCatching {
        val p = json.parseToJsonElement(payloadJson) as JsonObject
        fun texto(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        AperturaPendiente(tableId = texto("tableId")!!, localOrderId = texto("localOrderId"),
            covers = (p["covers"] as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it > 0 }, nombre = texto("customerName"),
            folio = texto("folioLocal"), mesero = texto("meseroNombre"), creadaEnMillis = creadaEn, confirmada = confirmada, seq = seq)
    }.getOrNull()

    suspend fun secuenciaActual(): Long = withContext(Dispatchers.IO) { maxOf(dao.sequenceState() ?: 0L, dao.maxSeq()) }

    /** hz:0dc01bdd:D1: [SyncAck.cuentas]. La que nació sin internet sigue en la cola con su llave de aquí, aunque ya se abra por la del SERVIDOR. */
    private suspend fun cuentasDe(row: SyncIntentEntity): Set<String> {
        val cuenta = (if (row.type == "UPDATE_DETAILS") cuentaDeLaRonda(row.payloadJson) else null) ?: return emptySet()
        return withContext(NonCancellable) { // la fila ya se resolvió: salirse de la mesa justo aquí no puede dejarla sin su aviso (Codex r14)
            withContext(Dispatchers.IO) { runCatching { setOf(cuenta, tableDrafts.loadResolved(row.venueId, cuenta).first) }.getOrDefault(emptySet()) }
        }
    }

    private fun conAlias(venueId: String, ids: Set<String>, payloads: List<String>): Set<String> =
        expandirAlias(ids, payloads) { local -> tableDrafts.loadResolved(venueId, local).first }

    companion object {
        /**
         * [ids] más los ids LOCALES de [payloads] que la cola ya ligó a alguno de ellos ([resolver]: local → id del servidor). Ola 8 (Codex
         * r12 #2): no sólo `localOrderId`, también `sourceLocalOrderId` y cualquier otra referencia local (`…LocalOrderId`, anidada): una
         * fusión encolada con su origen local cuenta como trabajo de esa cuenta aunque se la elija después por su id real.
         * (OPEN puede estar confirmado y depurado mientras ADD o MERGE conservan el id local.)
         */
        internal fun expandirAlias(ids: Set<String>, payloads: List<String>, resolver: (String) -> String): Set<String> {
            val expanded = ids.toMutableSet()
            fun locales(value: JsonElement, out: MutableSet<String>) {
                when (value) {
                    is JsonObject -> value.forEach { (k, v) ->
                        if ((k == "localOrderId" || k.endsWith("LocalOrderId")) && v is JsonPrimitive && v.isString && v.content.isNotBlank()) out += v.content
                        else locales(v, out)
                    }
                    is JsonArray -> value.forEach { locales(it, out) }
                    else -> {}
                }
            }
            val localIds = mutableSetOf<String>()
            payloads.forEach { runCatching { locales(Json.parseToJsonElement(it), localIds) } }
            for (local in localIds - ids) {
                if (resolver(local) in ids) expanded += local // un fallo de disco se propaga (nunca «la cuenta está limpia»)
            }
            return expanded
        }

        internal fun resumirTrabajo(filas: List<IntentSinResolver>, ids: Set<String>, conCocina: Boolean = false): TrabajoSinResolver {
            var intents = 0
            var rechazados = 0
            var cobrado = 0
            var cobroRechazado = false
            var hora = 0L // la más alta de la fila hasta aquí
            var primero: Long? = null
            val tipos = mutableSetOf<String>()
            for (fila in filas) {
                hora = maxOf(hora, fila.createdAt)
                if ((if (conCocina) fila.type.liberaLaMesa() else fila.type.noPesaEnLaCuenta()) || !tocaLaOrden(fila.payloadJson, ids)) continue
                intents++
                if (fila.status == SyncIntentEntity.STATUS_REJECTED) {
                    rechazados++
                    if (fila.type == TIPO_PAGO_EN_EFECTIVO) cobroRechazado = true
                } else if (primero == null) primero = hora
                if (!soloCambiaElTipo(fila.type, fila.payloadJson)) tipos += fila.type // [tipos] dice qué cambia lo que se debe
                if (fila.type == TIPO_PAGO_EN_EFECTIVO) cobrado = Math.addExact(cobrado, importeDelEfectivo(fila.payloadJson))
            }
            return TrabajoSinResolver(intents, rechazados, tipos, cobrado, cobroRechazado, primero ?: 0)
        }

        internal fun importeDelEfectivo(payloadJson: String): Int {
            val payload = Json.parseToJsonElement(payloadJson) as JsonObject
            val amount = payload["amountCents"] as? JsonPrimitive ?: error("Importe de pago ilegible")
            require(!amount.isString) { "Importe de pago ilegible" }
            val cents = amount.content.toBigDecimal().intValueExact()
            require(cents >= 0) { "Importe de pago negativo" }
            return cents
        }

        /**
         * D75 (hz:8024bc1c:D75): «Liberar mesa» actúa sobre la MESA, no sobre la cuenta. Desde D75 su payload nombra la cuenta que el
         * aparato quiso soltar (para que el SERVIDOR no lo rechace por OTRA cuenta de la mesa), pero eso no lo vuelve trabajo de esa
         * cuenta ni toca su foto: las lecturas por cuenta lo saltan, como cuando sólo llevaba la mesa.
         */
        internal fun String.liberaLaMesa() = this == "CLEAR_TABLE"

        /** «Separar en otra cuenta», o la unión que la deshace (`deshacerSeparacion`); una unión normal no lo es. */
        private fun esSeparacion(tipo: String, payloadJson: String): Boolean = tipo == "SPLIT_ORDER" || tipo == "MERGE_ORDERS" &&
            runCatching { (Json.parseToJsonElement(payloadJson) as JsonObject)["deshacerSeparacion"] == JsonPrimitive(true) }.getOrDefault(true)

        /** Con su clase y su valor escritos: los de fábrica de [ServiceChargeOption] cobrarían $0. */
        private fun cobroVisto(payloadJson: String): ServiceChargeOption? = runCatching {
            val cobro = Json.parseToJsonElement(payloadJson).jsonObject.getValue("cobro").jsonObject
            require("type" in cobro && "value" in cobro)
            Json.decodeFromJsonElement(ServiceChargeOption.serializer(), cobro)
        }.getOrNull()

        /** hz:14c40593:D4: lo que una separación, o su «Deshacer», dice de la cuenta. Lo que falta o no se entiende es null, nunca cero. */
        private fun FilaDeLaOrden.conLoSeparado(payloadJson: String): FilaDeLaOrden {
            if (tipo == SyncIntentTypes.APPLY_SERVICE_CHARGE) return copy(cobro = cobroVisto(payloadJson))
            if (tipo != "SPLIT_ORDER" && tipo != "MERGE_ORDERS") return this
            val datos = runCatching { Json.parseToJsonElement(payloadJson) as JsonObject }.getOrNull() ?: return this
            fun texto(campo: String) = (datos[campo] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun cents(campo: String) = (datos[campo] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()?.takeIf { it >= 0 }
            return copy(cuentaSeparada = texto("newLocalOrderId"), importeCents = cents("importeCents"), restoCents = cents("restoCents"),
                sinAjustes = datos["sinAjustes"] == JsonPrimitive(true),
                deshace = texto("sourceLocalOrderId").takeIf { datos["deshacerSeparacion"] == JsonPrimitive(true) })
        }

        /**
         * hz:fa553db3:D1: las marcas de cocina («Liberar» un tiempo) nombran la cuenta pero no cambian lo que se debe. Contaban como
         * «cambios sin sincronizar»: liberar sin internet, o que el SERVIDOR rechazara la liberación, dejaba la mesa sin poder cobrarse.
         */
        internal fun String.noPesaEnLaCuenta() = liberaLaMesa() || startsWith("KDS_")

        /**
         * hz:0dc01bdd:D1: lo que sólo cambia el tipo de pedido no mueve lo que se debe (con comensales o clienta, sí puede): la cuenta se sigue
         * pudiendo cobrar sin internet. Para TODO lo demás es un cambio por subir como cualquiera: con internet nada de la cuenta se le adelanta,
         * y si el SERVIDOR lo rechaza ya no se sabe cuánto se debe (casi siempre es que otra caja la cobró).
         */
        private val LA_CUENTA_Y_SU_TIPO = setOf("orderId", "localOrderId", "orderType")
        internal fun soloCambiaElTipo(tipo: String, payloadJson: String): Boolean = tipo == "UPDATE_DETAILS" && runCatching {
            val trae = (Json.parseToJsonElement(payloadJson) as JsonObject).filterValues { it !is JsonNull }.keys
            "orderType" in trae && LA_CUENTA_Y_SU_TIPO.containsAll(trae)
        }.getOrDefault(false)

        /** Rechazos de cocina que dicen que otra caja sí cambió la cuenta: anuló o movió el producto, o la canceló (auditoría r3 #1). */
        private val LA_CUENTA_CAMBIO = setOf("PREPARATION_ITEM_REMOVED", "PREPARATION_ITEMS_CHANGED", "PREPARATION_ORDER_CANCELLED")

        internal fun tocaLaOrden(payloadJson: String, ids: Set<String>): Boolean {
            fun contieneId(value: JsonElement): Boolean = when (value) {
                is JsonObject -> value.values.any(::contieneId)
                is JsonArray -> value.any(::contieneId)
                is JsonPrimitive -> value.isString && value.content in ids
            }
            // Un payload ilegible no permite afirmar que esta orden está limpia.
            return runCatching { contieneId(Json.parseToJsonElement(payloadJson)) }.getOrDefault(true)
        }

        const val LOCAL_DRAFT_RECOVERY_FAILED = "LOCAL_DRAFT_RECOVERY_FAILED"
        /**
         * D5 · B2b: lo que la foto de la mesa ya sabe contar (ronda y cobro posteriores) o no cambia su dinero (cocina, y liberar la
         * MESA: el SERVIDOR la rechaza si la cuenta debe y si no sólo cambia el estado de la mesa; B3 C1).
         */
        internal val TIPOS_QUE_NO_TOCAN_LA_FOTO = setOf(SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH,
            SyncIntentTypes.KDS_ITEM_PROGRESS, SyncIntentTypes.KDS_TICKET_MARK, "CLEAR_TABLE")
        /** Lo que hace nacer una cuenta en este aparato: su fila y su tarjeta del plano se guardan juntas y su acuse le da su id del SERVIDOR. */
        internal val CREAN_CUENTA = setOf(SyncIntentTypes.OPEN_TABLE, "SPLIT_ORDER")
        /** hz:ddfcd1d0:D5: lo que crea o cobra una venta. Una sucursal que no vende no lo encola. */
        internal val TIPOS_DE_VENTA = setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)
        /** El tipo de intent que MUEVE DINERO EN EFECTIVO. Espejo exacto del `SyncIntentType` del server. */
        internal const val TIPO_PAGO_EN_EFECTIVO = "PAY_CASH"

        /**
         * 🔴 Cuántas entradas del lote se pueden mandar cuando la caja todavía no llegó al servidor.
         *
         * Función PURA para poder ejercitar el corte sin red ni base: con la barrera abierta va el
         * lote entero; con la barrera cerrada va TODO lo anterior al primer `PAY_CASH` y ahí se
         * detiene. Lo que se protege es el dinero, no la cola: un `OPEN_TABLE` o un `ADD_ITEMS`
         * que aterrice sin caja abierta no pierde nada — un cobro en efectivo, sí, y para siempre.
         */
        internal fun cuantosIntentsSePuedenMandar(tipos: List<String>, cobrosPuedenSalir: Boolean): Int {
            if (cobrosPuedenSalir) return tipos.size
            val primerCobro = tipos.indexOf(TIPO_PAGO_EN_EFECTIVO)
            return if (primerCobro < 0) tipos.size else primerCobro
        }

        /**
         * 🔴 El corte del outbox POR CAJA (efectivo sin red en el turno correcto, Codex r4 #1): cada entrada es (tipo, caja del
         * payload). Un `PAY_CASH` o un `OPEN_TABLE` CON caja espera mientras la apertura de SU caja no llegue ([cajasEsperando]);
         * un `PAY_CASH` SIN caja conserva la regla global de hoy; lo demás nunca espera. FIFO: se corta en la primera que espera.
         */
        internal fun cuantosIntentsSePuedenMandarPorCaja(
            intents: List<Pair<String, String?>>,
            sinCajaPuedenSalir: Boolean,
            cajasEsperando: Set<String>,
        ): Int {
            for ((indice, intent) in intents.withIndex()) {
                val (tipo, caja) = intent
                val espera = when {
                    tipo == TIPO_PAGO_EN_EFECTIVO && caja == null -> !sinCajaPuedenSalir
                    (tipo == TIPO_PAGO_EN_EFECTIVO || tipo == SyncIntentTypes.OPEN_TABLE) && caja != null -> caja in cajasEsperando
                    else -> false
                }
                if (espera) return indice
            }
            return intents.size
        }

        /** Cuántas entradas del lote van ANTES de la primera ronda retenida (todas si no hay). Pura, como la del cajón. */
        internal fun hastaElPrimerRetenido(estados: List<String>): Int =
            estados.indexOf(SyncIntentEntity.STATUS_HELD).let { if (it < 0) estados.size else it }

        private const val KEY_DEVICE_ID = "sync_device_id"
        private const val BATCH_SIZE = 50
        private const val SAFETY_TIMER_MS = 5L * 60 * 1000
        /** na31f0d7: el reintento corto tras un RETRY empieza en 15 s y se duplica hasta 60 s. */
        internal const val REINTENTO_CORTO_MIN_MS = 15_000L
        internal const val REINTENTO_CORTO_MAX_MS = 60_000L
        private const val ACKED_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
}

/**
 * Un `OPEN_TABLE` de este aparato que todavía no sube ([SyncOutbox.aperturasPendientes]). [folio] y [mesero] sólo los lleva la apertura de
 * una ficha, para rearmar su tarjeta en este aparato (el SERVIDOR no los lee).
 */
data class AperturaPendiente(
    val tableId: String,
    val localOrderId: String?,
    val covers: Int? = null,
    val nombre: String? = null,
    val folio: String? = null,
    val mesero: String? = null,
    val creadaEnMillis: Long = 0,
    /** Ya subió (`ACKED`): el SERVIDOR la conoce con el id al que el borrador liga [localOrderId]. */
    val confirmada: Boolean = false,
    /** La secuencia de la cola (sólo en las confirmadas: la marca de hasta dónde el plano ya las vio resueltas). */
    val seq: Long = 0,
)

/** Codex r8 #3: cuántas aperturas confirmadas se leen por página. */
internal const val PAGINA_DE_CONFIRMADAS = 50

/** Lee [leer] por páginas de [pagina], en orden de secuencia, desde [desde] hasta que una página llega incompleta (todas, sin tope). */
internal suspend fun <T> paginarPorSecuencia(desde: Long, pagina: Int, leer: suspend (Long, Int) -> List<T>, seqDe: (T) -> Long): List<T> {
    val todas = mutableListOf<T>()
    var cursor = desde
    while (true) {
        val filas = leer(cursor, pagina)
        todas += filas
        if (filas.size < pagina) return todas
        cursor = seqDe(filas.last())
    }
}
