package com.avoqado.pos.payment.data

import android.util.Log
import com.avoqado.pos.cashdrawer.data.CODIGO_CIERRE_EN_PROCESO
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.PaymentSyncStatus
import com.avoqado.pos.core.data.local.database.RevisionCanceladoCero
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.network.conSello
import com.avoqado.pos.core.util.ConnectivityMonitor
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PaymentSyncService @Inject constructor(
    private val dao: PendingPaymentDao,
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val connectivityMonitor: ConnectivityMonitor,
    /**
     * 🔴 EL CAJÓN VIAJA EN ESTE MISMO CARRIL, Y VA PRIMERO (F1, 5-sep-2026).
     *
     * La cola del cajón no tenía quién la reprodujera al volver la red: sólo se disparaba al entrar
     * a la pantalla de Caja, que es justo donde el cajero NO está (está en Cobrar). Este servicio ya
     * tiene lo que hace falta —ciclo de vida de app, observador de red y temporizador— así que el
     * replay del cajón se engancha aquí en vez de estrenar un servicio y un timer paralelos.
     */
    private val cajon: CashDrawerRepository,
    private val syncOutbox: SyncOutbox,
    /**
     * 🔴 D2 v7 (24-oct): lo que nadie resolvió se da por COBRADO antes de reproducir la cola (ver
     * [CashPaymentRepository.darPorCobradasLasAbandonadas]). Obligatorio a propósito (ronda 1, M6): sin él la cola no barre, y
     * eso no se puede apagar en silencio.
     */
    private val cashPaymentRepository: CashPaymentRepository,
    /** D22: «el servidor ya confirmó un cobro de esta sucursal»; Ventas e Informes se recargan solos con esto. */
    private val avisosDeVentas: com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas = com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas(),
    /** D12: la marca «la abrió aquí» de la orden que la cola crea al volver la red (antes de su `/pay`). */
    private val cuentasAbiertasAqui: com.avoqado.pos.orders.data.CuentasAbiertasAqui? = null,
    /** D63: los cobros retenidos que un gerente dejó para soporte ya no frenan cerrar sesión ni cambiar de sucursal. */
    private val cobrosParaSoporte: CobrosParaSoporte? = null,
    /** hz:14c40593:D4 (A10): el plano dice en qué cuenta quedó un cobro que no entró en la que se pidió. */
    private val mesas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
) {
    // MARK: - Constants

    companion object {
        private const val TAG = "🔄 PaymentSync"
        private const val MAX_RETRIES = 10
        /**
         * hz:77672fb6:D6 (B, founder 6-dic): un 408/429 o un 4xx de un intermediario no dice nada de la venta. Con la pasada que espera
         * su pausa se reintenta cada 30 s, y con el tope de siempre llegaba a «por revisar» en ~3.5 min. Con éste, en ≈ 30 min (2 + 4 + 8 + 16 s
         * y 59 × 30 s), como Square, que vence los cobros sin red por tiempo y no por intentos. Los fallos del servidor se cuentan
         * aparte (`fallosDelServidor`, hz:7790b122:D2): un 5xx o un corte después de muchos 408/429 tiene sus propios [MAX_RETRIES].
         */
        private const val MAX_RETRIES_DEL_CAMINO = 63
        /** D67: un corte de red gasta a lo más un intento por ventana (10 intentos ≈ 30 min de cortes seguidos). */
        internal const val VENTANA_DE_CORTES_MS = 3L * 60 * 1000
        private const val SYNC_INTERVAL_MS = 15L * 60 * 1000  // 15 minutes
        private const val MAX_PAYMENTS_PER_SYNC = 10
        private const val MAX_DRAIN_BATCHES = 100
        private const val INITIAL_BACKOFF_MS = 1000L  // 1 second
        private const val MAX_BACKOFF_MS = 30_000L    // 30 seconds
        private const val CLEANUP_AFTER_MS = 24L * 60 * 60 * 1000  // 24 hours

        /**
         * 🔴 Cuántas vueltas «caja → cobros» da UNA sincronización mientras alguna avance (efectivo sin red en el turno
         * correcto, barrera 3). Con un aparato que abrió A, cerró A y abrió B sin red: 1.ª apertura A y cobros de A (el cierre
         * de A espera a sus cobros); 2.ª cierre de A, apertura B y cobros de B; 3.ª por si algo más quedó listo.
         */
        internal const val MAX_VUELTAS = 3

        /** El largo máximo que el servidor acepta para la caja de la venta; algo más largo no se manda (sería un 400). */
        private const val LARGO_MAXIMO_DE_LA_CAJA = 64
        private val JSON_MEDIA = "application/json".toMediaType()

        private val RESPONSE_JSON = Json { ignoreUnknownKeys = true }

        /** Lo que se espera a que la ruta suba antes de mandar nada. Ver [alReconectar]. */
        internal const val ESPERA_DE_ESTABILIZACION_MS = 2000L

        /**
         * «Volvió la red» = pasar de NO plenamente conectado a plenamente conectado, esperar a que
         * la ruta suba, y sólo entonces actuar. UNA vez por transición, nunca por cada emisión.
         *
         * Vive aquí, fuera del `collect`, para que un test lo ejercite con un flujo falso y tiempo
         * virtual: es la única parte del disparador donde se puede meter un defecto (actuar dos
         * veces, actuar sin haber estado caído, mandar antes de que la ruta suba) y las tres se
         * ven en segundos. Medido el 5-sep: la app mandó su `POST /open` justo cuando el WiFi
         * apenas subía, falló, y NADIE volvió a intentarlo en 8 minutos.
         */
        internal suspend fun alReconectar(
            plenamenteConectado: Flow<Boolean>,
            esperaMs: Long = ESPERA_DE_ESTABILIZACION_MS,
            accion: suspend () -> Unit,
        ) {
            var estuvoCaido = false
            plenamenteConectado.collect { conectado ->
                if (!conectado) {
                    estuvoCaido = true
                } else if (estuvoCaido) {
                    estuvoCaido = false
                    delay(esperaMs)
                    accion()
                }
            }
        }

        /**
         * The create-order endpoint answers {"success":true,"order":{...}}; other endpoints
         * wrap their payload in "data". Both envelopes live in the same controller file, so
         * read both — OrderRepository.parseCreateOrderResponse learned this on day one and
         * this parser never did, which is why a successful creation looked like a failure.
         */
        internal fun classifyOrderCreation(
            code: Int,
            body: String,
            contentType: String? = null,
            ngrokError: String? = null,
            correlationId: String? = null,
        ): OrderResolution = when {
            code in 200..299 -> {
                val orderId = extractOrderId(body)
                if (orderId.isNullOrBlank()) {
                    // The server accepted it, so the order EXISTS — we just cannot read its
                    // id. Retrying would POST /orders again and create a duplicate, which is
                    // strictly worse than stopping. Quarantine it so a person can link it.
                    OrderResolution.PermanentFailure("Orden creada pero sin id legible en la respuesta")
                } else {
                    OrderResolution.Ready(orderId)
                }
            }
            code == 401 -> OrderResolution.AuthExpired
            // hz:77672fb6:D2: 408/429 y el 4xx de un INTERMEDIARIO (portal cautivo, proxy, túnel caído) no dicen nada de la venta.
            // Se reintenta con el MISMO pedido congelado (lleva su externalId: el SERVIDOR deduplica), con el tope del camino
            // (MAX_RETRIES_DEL_CAMINO → «por revisar», D6). Mandarlo a revisión al primer intento dejaba el efectivo cobrado sin subir solo.
            // Codex r1 #1: y un 4xx sin `X-Correlation-ID` (el SERVIDOR la pone en CADA respuesta, D14) tampoco lo contestó nuestra API.
            code in 400..499 && (OrderRepository.isTransient4xx(code, contentType, ngrokError, body) || correlationId.isNullOrBlank()) ->
                OrderResolution.RetryableFailure("Respuesta $code de la red, no del servidor de Avoqado", delCamino = true)
            code in 400..499 -> OrderResolution.PermanentFailure("Order recreate failed ($code): $body")
            else -> OrderResolution.RetryableFailure("Order recreate server error ($code)")
        }

        /**
         * La hora con la que viaja un cobro de la cola: la de la PRIMERA captura (Q15); fila heredada sin ella, su `createdAt`. Un «Reintentar»
         * reescribe `createdAt`, no la captura. El cajón del aparato enseña esta misma (hz:ddb06eb6:D2).
         */
        internal fun horaQueViaja(fila: PendingPaymentEntity): Long =
            ConciliacionDelCobro.leerCaptura(fila.q15CaptureJson, fila.venueId, fila.id)?.primeraCapturaEn ?: fila.createdAt

        /**
         * El cuerpo EXACTO que la cola reproduce contra el server.
         *
         * Vive aquí —y no dentro de `syncPayment`— para que un test pruebe el camino
         * que de verdad se ejecuta: un campo agregado a otro constructor de cuerpos
         * (el del cobro en vivo) NO llega jamás a la cola, y el hueco sólo se ve
         * meses después, en las ventas que el local cobró sin red.
         *
         * @param esCobroDeOrden true = va a `/orders/:id/pay`; false = va a `/fast`.
         */
        internal fun buildReplayBody(
            payment: PendingPaymentEntity,
            venueId: String,
            esCobroDeOrden: Boolean,
            /**
             * La caja de la venta YA TRADUCIDA al id del servidor (`CashDrawerRepository.idDeCajaParaElServidor`). Nula = no
             * viaja (fila sin caja, o caja local sin alias): el cuerpo queda byte a byte como hoy.
             */
            cajaParaElServidor: String? = null,
        ): String = buildJsonObject {
            val captura = ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson, payment.venueId, payment.id)
            val horaDeLaVenta = horaQueViaja(payment)
            put("venueId", venueId)
            put("amount", payment.amountCents)
            put("tip", payment.tipCents)
            put("status", "COMPLETED")
            // El método REAL de la cola, no un "CASH" fijo: reproducir un
            // cobro con terminal ajena como efectivo descuadra el arqueo.
            // 🔑 Si la venta se cobró con un TIPO DEL CATÁLOGO, viaja la referencia
            // {id, revision} y NO `method`: el server los rechaza juntos a propósito
            // (ambigüedad de dinero) y resuelve él la semántica desde su historial.
            // Sin esto la venta aterrizaba como EFECTIVO, callada.
            val tenderId = payment.tenderTypeId
            val tenderRev = payment.tenderRevision
            if (tenderId != null && tenderRev != null) {
                put("tenderTypeId", tenderId)
                put("tenderRevision", tenderRev)
            } else {
                val manual = runCatching {
                    com.avoqado.pos.payment.domain.ManualPaymentMethod.valueOf(payment.method)
                }.getOrNull()
                put("method", manual?.serverMethod ?: "CASH")
                manual?.externalSource?.let { put("externalSource", it) }
            }
            put("splitType", payment.splitType)
            put("staffId", payment.staffId)
            put("source", "AVOQADO_ANDROID")
            put("idempotencyKey", payment.id)
            // Redondeo de efectivo: el ajuste y el modo GUARDADOS en la fila (r6 #1), nunca el modo vigente del negocio. Sin ajuste no
            // viajan y el cuerpo es el de hoy.
            if (payment.cashRoundingCents != 0 && !payment.cashRoundingMode.isNullOrBlank()) {
                put("cashRoundingCents", payment.cashRoundingCents)
                put("cashRoundingMode", payment.cashRoundingMode)
            }
            // 🔴 "Esta venta YA OCURRIÓ y viene de mi cola." Con un tipo del catálogo,
            // el server honra la revisión que el cajero tenía enfrente al cobrar. Sin
            // esto, subir la comisión de un tipo el martes RECHAZA para siempre las
            // ventas del lunes que no habían sincronizado: atoradas en la cola, con un
            // banner que el cajero no puede quitar. Sólo lo manda ESTA cola, nunca un
            // cobro en vivo.
            put("isOfflineReplay", true)
            // hz:14c40593:D4 (A10): lo que decía la cuenta al cobrarla. Una fila de antes no lo trae y sube como hoy.
            if (esCobroDeOrden) captura?.loQueVio?.let { vio ->
                put("expectedBalanceBeforeCents", vio.saldoCents)
                vio.version?.let { put("versionVista", it) }
            }
            captura?.tarjetaPorConfirmar?.let { put("tarjetaPorConfirmar", it) } // D11: en `/pay` y en `/fast`
            // 🔴 EL CLIENTE de la venta rápida. Sólo en `/fast`: el cobro de una ORDEN
            // ya lleva su cliente desde que la orden se creó (`orderRequestJson`), y
            // `recordOrderPayment` ni siquiera lee este campo — mandarlo ahí sería
            // ruido que promete algo que ese endpoint no hace.
            if (!esCobroDeOrden) {
                payment.customerId?.takeIf { it.isNotBlank() }?.let { put("customerId", it) }
                // hz:f0195707:D2: quien recomendó, igual que en línea. Sin referido (o una fila de antes), el cuerpo no cambia.
                captura?.referralCode?.let { put("referralCode", it) }
                // La hora de la venta: el SERVIDOR fecha con ella la lealtad (promoción vigente y tope diario de sellos) y, desde D93
                // (encargo 18cc7f, founder 16-nov «B», como Square), la guarda aparte SÓLO para los reportes (`clientCreatedAt`): el
                // corte, el turno y el cajón siguen con la hora de llegada. Es la de la fila (se guarda ANTES de la red), así que cada
                // reintento manda la misma. Con cualquier forma de pago (el «Efectivo» del catálogo, la tarjeta de una terminal ajena o
                // la transferencia también se vendieron a esa hora). Un SERVIDOR viejo lo ignora.
                put("createdAtLocal", horaDeLaVenta)
            }
            // 🔴 LA CAJA DE LA VENTA (efectivo sin red en el turno correcto): el servidor saca de ahí el turno de la venta, y una
            // venta cuyo turno ya cerró queda aparte con aviso en vez de caer en el turno nuevo. Sólo cuenta con
            // `isOfflineReplay`, que este cuerpo siempre lleva. Al final y sólo si viene: sin caja, el cuerpo es el de hoy.
            cajaParaElServidor?.let { put("cashDrawerSessionId", it) }
            // Varias cajas (hz:de3ca3e4:D1): la caja del APARATO con la que empezó el cobro, guardada en la fila antes de la red. Una
            // fila de antes de v26 no la tiene y sube sin el campo (el SERVIDOR la da por la principal, como hoy).
            payment.cajaDelCobro?.takeIf { it.isNotBlank() }?.let { put("cajaDelCobro", it) }
            // hz:e37ffebf:D4: las estrellas del cliente, guardadas en la fila antes de la red. Sin ellas, el cuerpo es el de antes.
            OrderRepository.calificacionParaElServidor(payment.rating)?.let { put("reviewRating", it) }
            // D1 «fotocopia del ticket»: la copia del papel de esta parte, sólo en `/pay` (el contrato no la lleva a `/fast`). Una
            // columna ilegible no viaja: es texto del ticket y nunca puede frenar el cobro. Sin copia, el cuerpo es el de hoy.
            if (esCobroDeOrden) {
                // Regla C del folio revivido (founder, 10-nov): la hora en que se COBRÓ, en epoch ms y como NÚMERO: el SERVIDOR la lee
                // con `horaDeLaVenta` (un ISO sería ilegible) y la guarda en `Order.loyaltySaleAt` si este cobro salda la cuenta: un
                // folio cobrado antes de vencer revive con su comanda, y el sello cae en el día de la venta. Como la TPV. Producción la
                // acepta y la ignora (`/pay` no tiene esquema). Codex r1: la PRIMERA captura (la de la captura Q15, que manda); el
                // `createdAt` de la fila es la del último intento con la misma llave. Fila heredada sin esa hora: el `createdAt`.
                put("createdAtLocal", horaDeLaVenta)
                payment.lineasDelTicketJson
                    ?.let { runCatching { RESPONSE_JSON.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject }.getOrNull() }
                    ?.let { put("lineasDelTicket", it) }
            }
        }.toString()

        /**
         * El pedido congelado de la fila con la caja de la venta para `POST /orders` (efectivo sin red en el turno correcto):
         * la orden que la cola crea al volver la red nace en el turno de su caja. Sin caja, o con un pedido ilegible, el texto
         * ORIGINAL sin tocar (una fila vieja sube byte a byte como hoy).
         * hz:20d9a92c:D1: y con quien COBRÓ ([operador], de la captura): si su sesión ya no sirve lo sube otra persona, y el descuento es de quien cobró.
         */
        internal fun pedidoConLaCaja(orderRequestJson: String, cajaParaElServidor: String?, operador: String? = null): String {
            val extras = listOfNotNull(cajaParaElServidor?.let { "cashDrawerSessionId" to it }, operador?.let { "operadorId" to it })
            if (extras.isEmpty()) return orderRequestJson
            val pedido = runCatching { RESPONSE_JSON.parseToJsonElement(orderRequestJson) as? kotlinx.serialization.json.JsonObject }
                .getOrNull() ?: return orderRequestJson
            return kotlinx.serialization.json.JsonObject(
                pedido + extras.map { (campo, valor) -> campo to kotlinx.serialization.json.JsonPrimitive(valor) },
            ).toString()
        }

        /**
         * 🔴 ¿Este cobro puede salir ya? (barrera 1 por caja). Con caja: sí, salvo que su apertura siga esperando al servidor.
         * Sin caja (fila vieja, o no había caja abierta al cobrar): la regla global de hoy.
         */
        internal fun elCobroPuedeSalir(caja: String?, sinCajaPuedenSalir: Boolean, cajasEsperando: Set<String>): Boolean =
            if (caja == null) sinCajaPuedenSalir else caja !in cajasEsperando

        internal fun extractOrderId(body: String): String? {
            return try {
                val root = RESPONSE_JSON.parseToJsonElement(body).jsonObject
                root["order"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: root["data"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                    ?: root["id"]?.jsonPrimitive?.contentOrNull
            } catch (_: Exception) {
                null
            }
        }
    }

    // MARK: - State

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val _failedCount = MutableStateFlow(0)
    val failedCount: StateFlow<Int> = _failedCount.asStateFlow()

    private var isStarted = false
    private var syncJob: Job? = null
    private var syncRequested: SyncContext? = null
    private var syncCycle = 0L
    private var ultimaCandidataDeResultadoQ15: String? = null
    private data class SyncContext(val venue: String?, val actor: String?, val role: String?, val epoch: Long)
    private fun syncContext() = SyncContext(
        secureStorage.venueId, secureStorage.userId, secureStorage.userRole, syncOutbox.contextoDeSesionQ15(),
    )
    private var timerJob: Job? = null
    /**
     * hz:fa9f0001:D4 (dirección A, Astra): el reloj propio de la apertura que falló con red. Vive fuera de la pasada (como el reintento
     * corto del outbox de Mesas): uno a la vez, para UNA hora de vencimiento ([relojPara]); otros movimientos de la caja no lo reinician
     * y sólo un fallo nuevo con red (otra hora) lo vuelve a armar. Al vencer pide una pasada «por vencimiento», que no gasta los pases
     * del cierre que espera sus ventas (D6).
     */
    private var relojDeLaApertura: Job? = null
    private var relojPara: Long? = null
    private var connectivityJob: Job? = null
    /**
     * hz:77672fb6:D6: otro disparo (otra venta, «Reintentar», el reloj de 15 min, la red que vuelve) llegó mientras la pasada espera la
     * pausa de su venta ([esperarSuPausa]): da su vuelta ya. CONFLATED: varios disparos seguidos son una sola vuelta.
     */
    private val otroDisparo = Channel<Unit>(Channel.CONFLATED)
    /**
     * hz:fa9f0001:D4 (Codex r10): el reloj de la apertura venció con una pasada ya en marcha. Despierta su pausa como [otroDisparo], pero esa
     * vuelta es un vencimiento: no le cuenta un pase al cierre que espera sus ventas.
     */
    private val despertarPorVencimiento = Channel<Unit>(Channel.CONFLATED)
    /**
     * D6: hasta cuándo (según [ahora]) espera la pasada la pausa de su venta; `null` si no espera. Sólo lo lee
     * [esperarSincronizacionActualQ16] (pruebas): se pone ya con el plazo armado, y uno vencido no cuenta (la pasada que lo dejó
     * puede seguir en otro hilo tras la red).
     */
    private val enSuPausaHasta = MutableStateFlow<Long?>(null)

    /**
     * D67 (Codex r3 #1, misma familia por tercera vez): la generación de sesión con que arrancó la pasada. Los envíos de la cola
     * salen con ese [com.avoqado.pos.core.data.network.SelloDePeticion]: si a media pasada entra otra persona (cierre automático
     * sin `stop`), `AuthInterceptor` no los deja salir con su sesión ([com.avoqado.pos.core.data.network.SesionCambiada]).
     * Cubre cualquier disparo (reloj, flanco de red, una venta nueva). Renovar el token no cambia la generación. Si la sesión
     * cambió, la fila espera al siguiente disparo (ya de la persona nueva) en vez de salir con su sesión.
     */
    @Volatile private var selloDeLaPasada: Long? = null

    /**
     * hz:45c542ef:D4: con la sesión de quien COBRÓ [payment], si la conserva en esta caja; si no, con la de la pasada, como siempre.
     * hz:4c6cc82a:D19: el «no» a lo de otra sucursal no abre su ventana encima de quien trabaja en ésta: le decía que ya no tiene acceso.
     */
    private fun Request.Builder.conLaSesionDe(payment: PendingPaymentEntity): Request.Builder = apply {
        if (payment.venueId.isNotBlank() && payment.venueId != secureStorage.venueId) header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
        val pasada = selloDeLaPasada ?: return@apply
        conSello(selloPara(payment, pasada))
    }

    private fun selloPara(payment: PendingPaymentEntity, siNo: Long): Long = secureStorage.selloDe(quienCobro(payment), siNo, en = payment.venueId)

    /**
     * hz:a50287d5:D1: lo cobrado en una sucursal donde no trabaja quien está adentro (a la cajera se la quitaron y volvió a entrar en la otra)
     * espera a alguien de ahí. Se mandaba, el SERVIDOR contestaba 403 y quedaba «por revisar»: ya no subía solo aunque entrara quien sí podía.
     * Mientras, «Operaciones por revisar» lo enseña con su sucursal.
     */
    private fun esperaASuSucursal(payment: PendingPaymentEntity): Boolean {
        if (payment.venueId.isBlank()) return false
        if (selloPara(payment, secureStorage.generacion) to payment.venueId in sinAccesoA) return true
        if (payment.venueId == secureStorage.venueId) return false
        val autor = quienCobro(payment)
        if (secureStorage.sesionesGuardadas.any { it.staffId == autor && it.sirveEn(payment.venueId) }) return false // sale con la suya
        val suyas = secureStorage.venuesList
        return suyas.isNotEmpty() && suyas.none { it.id == payment.venueId }
    }

    /**
     * hz:4c6cc82a:D19: ¿el SERVIDOR dijo que la sesión con que salió [payment] no es de su sucursal? No habla de la venta: ese cobro
     * espera a alguien de ahí y no queda «por revisar». Pasa si se cambió sin internet a una que le quitaron, o si su lista de sucursales
     * todavía la trae. Se lee lo que contestó, no cómo está la caja: otro «no» sí es de la venta y se ve (Codex r5).
     */
    private fun niegaSuSucursal(code: Int, body: String, payment: PendingPaymentEntity): Boolean {
        if (code != 403 || !com.avoqado.pos.core.data.network.RespuestaProhibida.esSinAccesoAlNegocio(body)) return false
        sinAccesoA = sinAccesoA + (selloPara(payment, selloDeLaPasada ?: secureStorage.generacion) to payment.venueId)
        return true
    }

    /** (sello, sucursal) que el SERVIDOR negó en la última pasada; cada pasada vuelve a preguntar, por si se la regresaron. */
    @Volatile private var sinAccesoA: Set<Pair<Long, String>> = emptySet()

    private var pendingCountJob: Job? = null
    private var failedCountJob: Job? = null
    private var syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 🔴 SÓLO PARA PRUEBAS, y se fija ANTES de `start()`.
     *
     * En producción el servicio corre en `Dispatchers.IO` y nadie toca esto. Existe porque las
     * pruebas del ORDEN entre las dos colas dependían de `Thread.sleep(500)` de tiempo REAL: en
     * esta Mac, que corre con ~20 sesiones encima, medio segundo puede no alcanzar y la prueba
     * falla por CARGA, no por código. Con un `TestDispatcher` la misma prueba corre en tiempo
     * virtual y es determinista.
     */
    @Synchronized
    internal fun usarContextoDeSincronizacion(contexto: kotlin.coroutines.CoroutineContext) {
        syncCycle++
        syncRequested = null
        syncJob = null
        syncScope.cancel()
        syncScope = CoroutineScope(SupervisorJob() + contexto)
    }
    private val json = Json { ignoreUnknownKeys = true }

    /** Lo que la cola necesita de la respuesta al recrear la venta: el estado, el cuerpo y las marcas de quién contestó. */
    private data class RespuestaDeCrear(
        val code: Int,
        val body: String,
        val contentType: String?,
        val ngrokError: String?,
        val correlationId: String?,
    )

    internal sealed interface OrderResolution {
        data class Ready(val orderId: String) : OrderResolution
        /** [delCamino] = un 4xx que no contestó nuestra API (hz:77672fb6:D2): antes iba a revisión al instante y no frenaba la pasada. */
        data class RetryableFailure(val message: String, val delCamino: Boolean = false) : OrderResolution
        data class PermanentFailure(val message: String) : OrderResolution
        data object AuthExpired : OrderResolution
        /** D67: la red se cortó (sin red, conexión rechazada o cortada a media petición): pendiente sin gastar reintentos. */
        data object SinRespuesta : OrderResolution
    }

    /** Qué dejó la recuperación de una fila retenida (Q16). */
    private sealed interface Recuperacion {
        /** Payment identificado por lectura, con su resultado ya guardado; nunca vuelve al POST. */
        data object Aplicada : Recuperacion
        /** La recuperación vacía soltó la venta sin red: se relee la cola y sale en su lugar FIFO. */
        data object Soltada : Recuperacion
        /** Sigue retenida, o se le adoptó su orden del servidor (sale la vuelta siguiente): la vuelta sigue sin ella. */
        data class Retenida(val ordenAdoptada: String? = null) : Recuperacion
        /**
         * Codex N5 (regla final del controlador, igual en iOS): la consulta NO obtuvo respuesta del servidor (sin red,
         * conexión rechazada, transporte) o la sesión está muerta (401 / sesión sin renovar). Corta la vuelta (C1) sin
         * gastar reintentos. Una RESPUESTA que no sirve (5xx, 408, 429, ilegible) no es pausa: la fila sigue retenida, para
         * que un 500 persistente no detenga la cola para siempre.
         */
        data object Pausa : Recuperacion
    }

    /** Presupuesto sólo de lectura, compartido por todos los lotes/pasadas de UNA sincronización. */
    private class ConsultasDeResultadoQ15 { var seleccionadas: Set<String>? = null }

    private fun seleccionarConsultasQ15(pending: List<PendingPaymentEntity>, consultas: ConsultasDeResultadoQ15): Set<String> {
        consultas.seleccionadas?.let { return it }
        val venue = secureStorage.venueId
        val ids = pending.mapNotNull { fila -> fila.id.takeIf { fila.venueId == venue && ResultadoDeEfectivoPorLlave.captura(fila) != null } }
        val inicio = ids.indexOf(ultimaCandidataDeResultadoQ15) + 1
        return (if (ids.isEmpty()) emptySet() else List(minOf(ids.size, MAX_PAYMENTS_PER_SYNC)) {
            ids[(inicio + it) % ids.size]
        }.toSet()).also { consultas.seleccionadas = it }
    }

    /**
     * Waits for the real launched drain; no alternate test pipeline. D6: también regresa si la pasada se quedó esperando una pausa
     * que todavía no vence ([esperarSuPausa]); en ese caso sigue viva, con el turno.
     */
    internal suspend fun esperarSincronizacionActualQ16() {
        val job = syncJob ?: return
        coroutineScope {
            val enPausa = launch { enSuPausaHasta.first { hasta -> hasta != null && hasta > ahora() } }
            select<Unit> { job.onJoin {}; enPausa.onJoin {} }
            enPausa.cancel()
        }
    }

    // MARK: - Lifecycle

    @Synchronized
    fun start() {
        // D80: `AppState.onLoginSuccess` vuelve a llamar `start()` cuando entra otra persona sin que el servicio se haya detenido (el
        // cierre automático por renovación rechazada no llama `stop()`). Antes regresaba sin más y lo que la pasada de la persona
        // anterior dejó en la cola esperaba al reloj de 15 min; ahora pide la pasada de quien entró (si hay una en curso, al
        // terminar ésa: ver `invokeOnCompletion` en [syncNow]).
        if (isStarted) { syncNow(); return }
        isStarted = true
        Log.d(TAG, "Starting payment sync service")

        val scope = syncScope
        val cycle = syncCycle
        scope.launch {
            if (!synchronized(this@PaymentSyncService) { isStarted && syncCycle == cycle && syncScope === scope }) return@launch
            // Reset stuck SYNCING payments (crash recovery)
            dao.resetSyncingToPending()
            synchronized(this@PaymentSyncService) {
                if (!isStarted || syncCycle != cycle || syncScope !== scope) return@launch
                startCountObservers()
                // Immediate sync attempt, only while this start still owns its lifecycle.
                syncNow()
            }
        }

        // Start periodic timer
        startTimer()
        vigilarLaApertura()

        // Listen for connectivity changes
        startConnectivityListener()
    }

    @Synchronized
    fun stop() {
        if (!isStarted && syncJob == null) return
        isStarted = false
        syncCycle++
        syncRequested = null
        val stoppingJob = syncJob
        syncJob = null
        Log.d(TAG, "Stopping payment sync service")
        timerJob?.cancel()
        connectivityJob?.cancel()
        cajon.alSoltarUnaEntrada = null
        cajon.alCambiarLaCola = null
        relojDeLaApertura?.cancel()
        relojDeLaApertura = null
        relojPara = null
        stoppingJob?.cancel()
        pendingCountJob?.cancel()
        failedCountJob?.cancel()
    }

    // MARK: - Timer

    private fun startTimer() {
        timerJob?.cancel()
        val scope = syncScope
        val cycle = syncCycle
        timerJob = scope.launch {
            while (isActive) {
                delay(SYNC_INTERVAL_MS)
                // 🔴 Codex apps r8 #1: con red del APARATO basta (como iOS). Si sólo se sincronizaba con la bandera del servidor
                // encendida, una falla parcial (503 en el ping y en los cobros, salud profunda sana) la dejaba apagada para siempre y
                // el cierre que espera a sus ventas no volvía a contar un intento. El drenado conserva sus barreras; la salud la reenciende.
                if (connectivityMonitor.isConnected.value) {
                    synchronized(this@PaymentSyncService) {
                        if (isStarted && syncCycle == cycle && syncScope === scope) syncNow()
                    }
                }
            }
        }
    }

    // MARK: - Reloj de la apertura (hz:fa9f0001:D4)

    private fun vigilarLaApertura() {
        val scope = syncScope
        val cycle = syncCycle
        // Avisos directos del cajón (un solo oyente: este servicio). hz:fa9f0001:D2: una entrada que soltó la cola detenida en ella pide la
        // pasada. D4: cada cambio de la cola vuelve a mirar la hora de la apertura.
        // Codex r4 #1: el cajón avisa con su candado de la cola tomado; aquí sólo se lanza (nunca se toma el monitor en su hilo).
        cajon.alSoltarUnaEntrada = {
            scope.launch { synchronized(this@PaymentSyncService) { if (isStarted && syncCycle == cycle && syncScope === scope) syncNow() } }
        }
        cajon.alCambiarLaCola = { scope.launch { programarLaApertura(scope, cycle) } }
        // La apertura que ya esperaba antes de arrancar (reinicio de la app); una entrada soltada antes de arrancar ya la cubre esta pasada.
        programarLaApertura(scope, cycle)
    }

    @Synchronized
    private fun programarLaApertura(scope: CoroutineScope, cycle: Long) {
        if (!isStarted || syncCycle != cycle || syncScope !== scope) return
        val vence = cajon.vencimientoDeLaApertura()?.takeIf { it > 0 } ?: return // 0 = sin hora
        if (vence == relojPara) return // ya armado (o ya dio su vuelta) para esa hora: sin tormenta si no hay red
        relojDeLaApertura?.cancel()
        relojPara = vence
        relojDeLaApertura = scope.launch {
            while (true) {
                delay((vence - ahora()).coerceAtLeast(0))
                var propia = false
                val inicio = ahora()
                val pasada = synchronized(this@PaymentSyncService) {
                    if (!isStarted || syncCycle != cycle || syncScope !== scope || relojPara != vence) return@launch
                    // Codex r9: con una pasada ya en marcha se despierta su pausa (si espera el reintento de otro cobro, no se queda ahí
                    // hasta 30 s con la apertura ya vencida); Codex r10: esa vuelta no cuenta pase del cierre.
                    syncJob?.takeIf { it.isActive }?.also { syncNow(porVencimiento = true) }
                        ?: run { syncNow(porVencimiento = true); propia = true; syncJob }
                } ?: return@launch
                // Se espera a que la pasada termine. Si intentó la apertura y volvió a fallar con red, la hora cambió y el reloj nuevo es
                // otro. Una pasada ajena pudo empezar antes de vencer (la saltó): se pide la propia. Si la propia la encontró todavía en su
                // espera (la hora del aparato se corrigió hacia atrás, Codex r3 #9), se vuelve a esperar lo que falte.
                pasada.join()
                if (cajon.vencimientoDeLaApertura() != vence) return@launch
                // Codex r4 #7 y r5 #4: la apertura le tocó a su pasada sólo si había vencido al EMPEZAR y sigue vencida al terminar (la
                // hora del aparato pudo correrse hacia atrás en medio); si no, se vuelve a esperar lo que falte y se pide otra.
                if (propia && inicio >= vence && ahora() >= vence) return@launch
            }
        }
    }

    // MARK: - Connectivity Listener

    private fun startConnectivityListener() {
        connectivityJob?.cancel()
        val scope = syncScope
        val cycle = syncCycle
        connectivityJob = scope.launch {
            alReconectar(
                combine(
                    connectivityMonitor.isConnected,
                    connectivityMonitor.isServerReachable,
                ) { network, server -> network && server },
            ) {
                // 🔴 `syncNow()` arranca por el CAJÓN. Sin esa línea, esta reconexión mandaba los
                // cobros y dejaba la apertura en la cola — el defecto F1 completo.
                Log.d(TAG, "Network reconnected — triggering sync")
                synchronized(this@PaymentSyncService) {
                    if (isStarted && syncCycle == cycle && syncScope === scope) syncNow()
                }
            }
        }
    }

    // MARK: - La pasada espera la pausa de su venta

    /**
     * hz:77672fb6:D6, «la pasada espera su pausa» (founder, 7-dic, tras siete rondas de Codex con un despertar aparte de la pasada, cuyos
     * cruces salían de su propio estado: hora o marca en memoria, finalizador que reprograma, lectura fuera de la pasada). Tras un fallo
     * contado (408/429 o 4xx de un intermediario, que deja al SERVIDOR por vivo) la venta queda en su pausa entre reintentos (2, 4, 8, 16 y
     * luego 30 s) y el drenado se corta en ella. Antes nada la despertaba al vencer: esperaba al reloj de 15 min, a la red, a otra venta o a
     * «Reintentar» (medido en la SAMSUNG: 11 min 25 s con el internet ya bien). Ahora la MISMA pasada espera esa pausa sin soltar el turno
     * y da otra vuelta completa (caja → outbox → cobros), como Firestore: el temporizador del reintento vive dentro del flujo que reintenta.
     * La pausa sólo vive en la fila (`retryCount`, `lastRetryAt`); la espera se mide con el reloj de la corrutina, así que corregir la hora
     * del aparato no la alarga.
     * - Otro disparo ([syncNow] con la pasada en curso) la despierta antes: da la vuelta ya (la caja y el outbox salen como hoy) y, si la
     *   pausa no ha vencido, el drenado vuelve a cortarse en la venta y espera lo que falta. Nunca intenta antes de la pausa.
     * - Antes de cada vuelta, bajo el candado, las guardas de siempre: sigue arrancado, mismo ciclo y alcance, la MISMA sesión que la
     *   empezó (D80: si entró otra persona, termina y su pedido arranca la pasada con su sello), red del aparato y SERVIDOR vivos. Si una
     *   falla, la pasada termina como hoy y la venta espera al siguiente disparo (la reconexión, el reloj de 15 min).
     * - Sin tormenta: sólo se espera una pausa que dejó un intento contado (con tope y luego «por revisar»), y una vuelta que truena
     *   termina la pasada como hoy. `stop()` y el cambio de alcance la cancelan en plena espera.
     */
    /**
     * D6: espera la [PausaArmada] y dice si la pasada da otra vuelta: `null` = termina, como hoy; `true` = la pidió un disparo (cuenta
     * pase del cierre, como cada disparo en `develop`); `false` = venció la pausa (no cuenta pase: Codex r8 #2 y r9 #3–#4).
     * Si la red o el SERVIDOR cayeron mientras tanto, termina: la vuelta la da la reconexión tras su espera, como hoy (Codex r8 #1, r9 #1–#2).
     */
    private suspend fun esperarSuPausa(armada: PausaArmada, scope: CoroutineScope, cycle: Long, contexto: SyncContext, sello: Long): Boolean? {
        Log.d(TAG, "⏳ La venta está en su pausa entre reintentos: la pasada la espera y vuelve a intentar")
        var porAviso = false
        var cayo = false
        try {
            enSuPausaHasta.value = armada.hasta // el plazo ya corre (lo arrancó la pasada): una prueba puede mover el reloj
            select<Unit> {
                armada.caida.onJoin {} // primero: con la caída y el plazo listos a la vez, gana la caída
                otroDisparo.onReceive { porAviso = true }
                despertarPorVencimiento.onReceive {}
                armada.plazo.onJoin {}
            }
            cayo = armada.caida.isCompleted // antes de cancelarlo: un vigía cancelado también cuenta como terminado
        } finally {
            enSuPausaHasta.value = null
            armada.cancelar()
        }
        return synchronized(this) {
            val sigue = !cayo &&
                isStarted && syncCycle == cycle && syncScope === scope && syncContext() == contexto &&
                secureStorage.generacion == sello &&
                connectivityMonitor.isConnected.value && connectivityMonitor.isServerReachable.value
            if (!sigue) return@synchronized null
            // Esta vuelta atiende lo que se pidió mientras esperaba, también el aviso que llegó junto con el que la despertó
            // (Codex r8 #5: si se quedaba en el canal, la siguiente espera daba otra vuelta de más).
            // Siempre se vacía el canal (Codex r10 #5: con `||` el aviso que llegaba después del que la despertó se quedaba).
            val sobrante = otroDisparo.tryReceive().isSuccess
            despertarPorVencimiento.tryReceive() // esta vuelta ya atiende al reloj de la apertura
            val pedida = porAviso || sobrante || syncRequested != null
            syncRequested = null
            pedida
        }
    }

    /** D6: la pausa de una venta, armada en cuanto el drenado se cortó: su plazo y el vigía de caídas de la red o del SERVIDOR. */
    private class PausaArmada(val plazo: Job, val caida: Job, val hasta: Long) {
        fun cancelar() { plazo.cancel(); caida.cancel() }
    }

    /** UNDISPATCHED: el plazo y el vigía quedan armados antes de seguir con la consulta de salud del cierre (Codex r8 #3). */
    private fun CoroutineScope.armarPausa(pausa: Long): PausaArmada = PausaArmada(
        plazo = launch(start = CoroutineStart.UNDISPATCHED) { delay(pausa) },
        caida = launch(start = CoroutineStart.UNDISPATCHED) {
            combine(connectivityMonitor.isConnected, connectivityMonitor.isServerReachable) { red, servidor -> red && servidor }.first { !it }
        },
        hasta = ahora() + pausa,
    )

    /**
     * Q16: intenta soltar o adoptar una fila retenida. Una escritura que no se logra (CAS) o un alias ilegible SUBEN y
     * cortan la vuelta; sin respuesta del servidor o con la sesión muerta es [Recuperacion.Pausa] (Codex N5).
     */
    private suspend fun recuperarOrdenRetenidaQ16(payment: PendingPaymentEntity): Recuperacion {
        val sigue = Recuperacion.Retenida()
        if (payment.paymentType != "ORDER" || payment.q15Reason != ConciliacionDelCobro.PRICE_PROOF_PENDING ||
            (!payment.orderId.isNullOrBlank() && syncOutbox.aliasDurableQ16(payment.venueId,payment.orderId)?.isNotBlank() != true) || payment.venueId.isBlank() ||
            ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson,payment.venueId,payment.id) == null) return sigue
        val external = externalIdDelPedido(payment.orderRequestJson) ?: return sigue
        val (code, response) = try {
            // D80: con el sello de la pasada; si entró otra persona, `AuthInterceptor` no la deja salir (⇒ Pausa, sin gastar nada).
            val request = Request.Builder().url("${ApiConstants.BASE_URL}/mobile/venues/${payment.venueId}/sync/recovery")
                .post(buildJsonObject { put("externalOrderIds",kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(external)))) }.toString().toRequestBody(JSON_MEDIA))
                .conLaSesionDe(payment).build()
            withContext(despachadorDeRed) { client.newCall(request).execute().use { it.code to it.body?.string() } }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) {
            // Sin respuesta (sin red, conexión rechazada, transporte) o sesión sin renovar ⇒ pausa, sin gastar reintentos.
            Log.w(TAG,"La recuperación no obtuvo respuesta; la vuelta se corta: ${error.message}")
            return Recuperacion.Pausa
        }
        if (code == 401) return Recuperacion.Pausa
        // Cualquier otra respuesta que no sirva (5xx, 408, 429, 404 de un backend viejo, ilegible) ⇒ sigue retenida y la vuelta sigue.
        if (code !in 200..299) return sigue
        val data = runCatching { json.parseToJsonElement(response ?: "").jsonObject["data"] as? kotlinx.serialization.json.JsonObject }.getOrNull()
            ?: return sigue
        if ((data["intents"] as? kotlinx.serialization.json.JsonArray)?.isEmpty() != true) return sigue
        val orders = data["orders"] as? kotlinx.serialization.json.JsonArray ?: return sigue
        if (orders.isEmpty()) {
            // Q16 (2.24.1): el servidor no tiene la orden porque nunca se creó (no había red). Se quita la marca
            // que puso la 2.24.0 y esta misma vuelta la crea y la cobra (ver `ventaSinRedConPedido`).
            if (!ventaSinRedConPedido(payment)) return sigue
            check(dao.soltarVentaSinRedQ16(payment.venueId,payment.id) == 1)
            return Recuperacion.Soltada
        }
        if (orders.size != 1) return sigue
        // Codex P1-3: la captura dice qué venta se cobró. Si trae pedido, su `externalId` tiene que ser el consultado
        // (el del pedido de la fila); si no, la orden encontrada es de OTRA venta y no se adopta. Captura vieja sin pedido ⇒ como antes.
        ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson,payment.venueId,payment.id)?.orderRequestJson?.let {
            if (externalIdDelPedido(it) != external) return sigue
        }
        val order = orders.single() as? kotlinx.serialization.json.JsonObject ?: return sigue
        val ref = (order["externalId"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        val id = (order["orderId"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return sigue
        if (ref != external) return sigue
        if (!payment.orderId.isNullOrBlank() && syncOutbox.aliasDurableQ16(payment.venueId,payment.orderId) != id) return sigue
        check(dao.recuperarOrdenQ16(payment.venueId,payment.id,payment.orderId,id) == 1)
        // Codex N1: la orden adoptada entra a lo bloqueado de esta vuelta (la fila ya la trae; el objeto en memoria no).
        return Recuperacion.Retenida(ordenAdoptada = id)
    }

    private suspend fun recuperarResultadoPorLlaveQ15(payment: PendingPaymentEntity, identidades: Set<String>): Recuperacion {
        val retenida = Recuperacion.Retenida()
        val capture = ResultadoDeEfectivoPorLlave.captura(payment) ?: return retenida
        val contexto = syncContext()
        val ciclo = syncCycle
        // D80: la sesión de la PASADA, no la de este momento: si entró otra (o la misma persona volvió a entrar), ni se consulta ni
        // se guarda lo consultado con su sesión.
        val sello = selloDeLaPasada
        fun vigente() = isStarted && syncCycle == ciclo && syncContext() == contexto && (sello == null || sello == secureStorage.generacion) &&
            contexto.venue == payment.venueId && !contexto.actor.isNullOrBlank() &&
            connectivityMonitor.isConnected.value
        if (!vigente()) return Recuperacion.Pausa
        if (pausaRestante(payment) != null) return retenida
        if (syncOutbox.trabajoSinResolverDeLaOrden(payment.venueId, identidades).vaAntesDe(payment)) return retenida
        if (!vigente() || dao.findForVenue(payment.venueId, payment.id) != payment) return retenida
        val (code, body) = try {
            withContext(despachadorDeRed) {
                if (!vigente()) return@withContext 401 to ""
                val url = "${ApiConstants.BASE_URL}/mobile/venues/".toHttpUrl()
                    .newBuilder().addPathSegment(payment.venueId).addPathSegment("payments")
                    .addPathSegment("by-key").addPathSegment(payment.id).build()
                val request = Request.Builder().url(url)
                    .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "true")
                    .conLaSesionDe(payment)
                    .get().build()
                client.newCall(request).execute().use { it.code to (it.body?.string() ?: "") }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            Log.w(TAG, "No se pudo consultar el resultado del efectivo; sigue guardado", error)
            return Recuperacion.Pausa
        }
        if (code == 401 || !vigente()) return Recuperacion.Pausa
        if (code !in 200..299) return retenida
        val proof = ResultadoDeEfectivoPorLlave.normalizar(payment, body) ?: return retenida
        val external = ResultadoDeEfectivoPorLlave.external(capture.orderRequestJson)
        if (external != null && (external != ResultadoDeEfectivoPorLlave.external(payment.orderRequestJson) || proof.externalId != external)) return retenida
        val originales = listOfNotNull(payment.orderId, capture.orderId, capture.localOrderId).distinct()
        if (payment.paymentType == "ORDER" && originales.isEmpty() && external == null) return retenida
        for (order in originales) {
            if (!vigente()) return Recuperacion.Pausa
            if (order != proof.orderId && syncOutbox.aliasDurableQ16(payment.venueId, order) != proof.orderId) return retenida
        }
        if (!vigente()) return Recuperacion.Pausa
        if (syncOutbox.trabajoSinResolverDeLaOrden(payment.venueId, identidades + proof.orderId).vaAntesDe(payment)) return retenida
        val alias = capture.orderId?.takeIf { it != proof.orderId }?.let { it to proof.orderId }
        val evaluation = ConciliacionDelCobro.evaluar(payment.q15CaptureJson, payment.venueId, payment.id,
            if (payment.paymentType == "FAST") CanalDelCobro.FAST else CanalDelCobro.ORDER, proof.respuesta, alias,
            ordenNacidaEnLaCola = nacioSinOrden(payment),
            redondeoFirmadoCents = payment.cashRoundingCents, importeFinalCents = payment.amountCents)
        if (!evaluation.aplicado || evaluation.resultadoJson == null) return retenida
        return try {
            if (dao.recuperarResultadoPorLlaveQ15(payment, evaluation.motivo, evaluation.resultadoJson,
                    System.currentTimeMillis(), ::vigente) == 1) {
                // D22: el cobro retenido quedó confirmado al preguntar por su llave.
                avisosDeVentas.subio(payment.venueId)
                Recuperacion.Aplicada
            } else retenida
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            Log.e(TAG, "No se pudo guardar el resultado consultado; la próxima vuelta sólo lo consulta", error)
            retenida
        }
    }

    /**
     * Adenda Q16: con qué orden se identifica una fila — su `orderId` y el de su captura (servidor, `local_…` o alias de
     * Mesas, cada uno con la orden a la que resuelve su alias) y el `externalId` del pedido de la fila y del de la captura
     * (Codex N2). Dos filas que comparten una son de la MISMA cuenta. Vacío (FAST sin artículos) = no depende de nadie. Si
     * un alias no se puede leer, el error SUBE y corta la vuelta: seguir con menos identidades dejaría cobrar antes otra fila.
     */
    private suspend fun identidadesDeOrden(payment: PendingPaymentEntity): Set<String> {
        val captura = ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson, payment.venueId, payment.id)
        val ordenes = listOfNotNull(payment.orderId, captura?.orderId).filter { it.isNotBlank() }.distinct()
        return buildSet {
            addAll(ordenes)
            for (id in ordenes) syncOutbox.aliasDurableQ16(payment.venueId, id)?.takeIf { it.isNotBlank() }?.let { add(it) }
            externalIdDelPedido(payment.orderRequestJson)?.let { add(it) }
            externalIdDelPedido(captura?.orderRequestJson)?.let { add(it) }
        }
    }

    private fun externalIdDelPedido(raw: String?): String? = runCatching {
        (json.parseToJsonElement(raw ?: return null).jsonObject["externalId"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() && it.content.length <= 256 }?.content
    }.getOrNull()

    /**
     * 🔴 Q16 (2.24.1): la venta de mostrador cobrada SIN RED. Nace con `orderId` nulo porque crear la orden falló, y su
     * captura Q15 guarda el pedido completo con su `externalId`. Con eso la cola crea la orden al volver la red con el
     * MISMO `externalId` (el servidor deduplica) y la cobra con la MISMA llave; si el precio cambió, lo marca
     * `ConciliacionDelCobro` (aviso Q15 al gerente). La 2.24.0 la retenía esperando una «prueba de precio» que nadie
     * emite, y la cola se congelaba para siempre. Sólo `orderId == null`, que es lo que escribe la caja: `""`, el alias
     * de Mesas o un pedido distinto del capturado siguen retenidos.
     */
    private fun ventaSinRedConPedido(payment: PendingPaymentEntity): Boolean = payment.orderId == null && nacioSinOrden(payment)

    /**
     * La CAPTURA (inmutable) dice que la venta nació SIN orden y con el mismo pedido que la fila. Se decide con la captura
     * y no con la fila porque la recuperación Q16 puede escribirle a la fila el `orderId` de una orden ya creada (Codex P1-4).
     */
    private fun nacioSinOrden(payment: PendingPaymentEntity): Boolean {
        if (payment.paymentType != "ORDER") return false
        val captura = ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson, payment.venueId, payment.id) ?: return false
        val external = externalIdDelPedido(captura.orderRequestJson) ?: return false
        return captura.orderId == null && external == externalIdDelPedido(payment.orderRequestJson)
    }

    private suspend fun requierePruebaDePrecio(payment: PendingPaymentEntity): Boolean {
        if (payment.paymentType == "ORDER") return try {
            !ventaSinRedConPedido(payment) &&
                (payment.orderId.isNullOrBlank() || syncOutbox.aliasDurableQ16(payment.venueId,payment.orderId)?.isNotBlank() == true)
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { true }
        if (payment.paymentType != "FAST") return true
        // Sólo FAST sin artículos conserva su ruta; no degradar una orden a venta rápida.
        if (payment.orderRequestJson != null) return true
        return payment.itemsJson?.let { raw ->
            val items = runCatching { json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray }.getOrNull()
            items == null || items.isNotEmpty()
        } ?: false
    }

    // MARK: - Core Sync Logic

    // Codex N4: «¿hay un drenado activo? / arranco uno» es atómico; si no, reconexión y reintento manual podían
    // arrancar dos drenados a la vez sobre la misma cola.
    @Synchronized
    fun syncNow(porVencimiento: Boolean = false) {
        if (syncJob?.isActive == true) {
            if (porVencimiento) {
                // Codex r10: sin `syncRequested` ni [otroDisparo], que contarían un pase del cierre; el reloj pide su propia pasada al terminar ésta.
                despertarPorVencimiento.trySend(Unit)
                Log.d(TAG, "Sync already in progress: la apertura vencida despierta su pausa")
                return
            }
            syncRequested = syncContext()
            otroDisparo.trySend(Unit) // D6: si espera la pausa de su venta, da su vuelta ya
            Log.d(TAG, "Sync already in progress, one wake requested")
            return
        }

        val scope = syncScope
        val cycle = syncCycle
        val context = syncContext()
        syncRequested = null
        otroDisparo.tryReceive() // D6: un aviso de antes no adelanta la espera de esta pasada
        despertarPorVencimiento.tryReceive()
        val sello = secureStorage.generacion
        selloDeLaPasada = sello
        sinAccesoA = emptySet()
        // Install the owner and completion hook before the body can finish, even on an immediate dispatcher.
        // D80: la pasada lleva su sello en el contexto ([com.avoqado.pos.core.data.network.PasadaConSello]): el replay del cajón y
        // el outbox de Mesas que corre aquí mandan con la MISMA sesión que sus cobros, no con la de quien entre a media pasada.
        val job = scope.launch(com.avoqado.pos.core.data.network.PasadaConSello(sello), start = CoroutineStart.LAZY) {
            try {
                // 🔴 EL CAJÓN VA PRIMERO, Y LOS COBROS DE UNA CAJA ESPERAN A SU APERTURA (F1).
                //
                // El orden NO es cosmético: un cobro en efectivo que aterriza ANTES que el `OPEN`
                // de su caja nace con `shiftId = null` y sin `CASH_SALE` en el cajón, y ya no hay
                // quién lo reatribuya — el barrido del servidor no puede, porque el `openedAt` que
                // acaba registrando es la hora del replay y no la real. Medido en una Samsung el
                // 5-sep-2026. Esperar un ciclo es barato; un cobro huérfano es permanente.
                //
                // 🔴 Y DESDE EL 21-OCT LA BARRERA ES POR CAJA Y SE EVALÚA FILA POR FILA (efectivo sin red en el turno
                // correcto): un cobro cuya caja ya está confirmada sale aunque haya otra apertura pendiente; uno sin caja
                // conserva la regla global de hoy. Y como el cierre de una caja espera a SUS cobros (barrera 2), una sola
                // sincronización da hasta [MAX_VUELTAS] vueltas caja → outbox → cobros mientras alguna avance: apertura A,
                // cobros de A, cierre de A, apertura B, cobros de B — en ese orden y sin esperar al siguiente ciclo.
                // D6: si el drenado se corta en una venta que está en su pausa entre reintentos, esta MISMA pasada la espera y da
                // otra vuelta ([esperarSuPausa]).
                var armada: PausaArmada? = null
                // La primera vuelta la pidió un disparo, salvo la del reloj de la apertura (hz:fa9f0001:D4), que es un vencimiento.
                var porDisparo = !porVencimiento
                try { do {
                    val esperan = mutableSetOf<String>()
                    val bloqueadas = mutableSetOf<String>()
                    val consultasQ15 = ConsultasDeResultadoQ15()
                    var limpiado = false
                    // El tope del cierre que espera a sus ventas cuenta intentos (ver [contarPaseDelCierre]): qué cierres retuvo esta
                    // sincronización y si, después de retenerlos, la subida de cobros tuvo su oportunidad.
                    val retenidos = mutableListOf<com.avoqado.pos.cashdrawer.data.PendingDrawerOp>()
                    var corrioElDrenado = false
                    var ultimaBarrera: Pair<Boolean, Set<String>> = true to emptySet()
                    var pausa: Long? = null // D6: la de la venta en que se cortó el drenado
                    for (vuelta in 1..MAX_VUELTAS) {
                        val vivasAntes = cajon.operacionesVivasDelCajon()
                        despertarPorVencimiento.tryReceive() // Codex r11: esta vuelta ya revisa la apertura; no despierta la pausa siguiente
                        val sinCajaPuedenSalir = cajon.sincronizarCajonPrimero()
                        cajon.cierreQueEspera()?.let { retenidos += it }
                        val cajasEsperando = cajon.cajasQueEsperanSuApertura()
                        ultimaBarrera = sinCajaPuedenSalir to cajasEsperando
                        val avanzoElCajon = cajon.operacionesVivasDelCajon() < vivasAntes
                        if (!sinCajaPuedenSalir) {
                            Log.w(TAG, "⏸️ La apertura de la caja aún no llega al servidor: los cobros SIN caja esperan al siguiente ciclo")
                        }
                        if (!limpiado) {
                            // Cleanup old synced payments. D6 (Codex r6 #4): borrar lo ya subido no es requisito para subir lo pendiente; si
                            // falla, se registra y la pasada sigue (antes tumbaba la pasada).
                            try {
                                dao.deleteSynced(System.currentTimeMillis() - CLEANUP_AFTER_MS)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (e: Exception) { Log.e(TAG, "No se pudo limpiar lo ya sincronizado: ${e.message}") }
                            limpiado = true
                        }
                        // El efectivo de MESAS (`PAY_CASH` del outbox) también es cobro de su caja: sin esta vuelta, el cierre de A
                        // esperaría a un cobro de A que sólo sale con el siguiente disparo del outbox.
                        val delOutbox = try {
                            secureStorage.venueId?.takeIf { it.isNotBlank() }?.let { syncOutbox.replayNow(it) } ?: 0
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (e: Exception) { Log.e(TAG, "El outbox no se pudo reproducir en esta vuelta: ${e.message}"); 0 }
                        darPorCobradasLasAbandonadas()
                        pasarCobrosDeMesaASuCuenta()
                        val drenado = drenarCobros(sinCajaPuedenSalir, cajasEsperando, esperan, bloqueadas, consultasQ15)
                        if (retenidos.isNotEmpty() && drenado.corrio) corrioElDrenado = true
                        if (drenado.cortada) { pausa = drenado.pausa; break }
                        if (!avanzoElCajon && delOutbox == 0 && drenado.resueltos == 0) break
                        if (vuelta < MAX_VUELTAS) {
                            Log.d(TAG, "🔁 La vuelta $vuelta avanzó (cajón=$avanzoElCajon, outbox=$delOutbox, cobros=${drenado.resueltos}): otra vuelta caja → cobros")
                        }
                    }
                    // D6 (Codex r8 #3): la pausa corre desde que el drenado se cortó, no desde que termina la consulta de salud del cierre.
                    armada = pausa?.let { armarPausa(it) }
                    // D6 (Codex r8 #2, r9 #3–#4): el pase del cierre lo cuenta una vuelta que pidió un disparo, como en `develop`; las
                    // vueltas al vencer una pausa (cada 2–30 s) no, para que el cierre no se firme sin haber intentado subir sus ventas.
                    if (porDisparo) {
                        contarPaseDelCierre(retenidos, corrioElDrenado) {
                            val respaldo = drenarCobros(ultimaBarrera.first, ultimaBarrera.second, esperan, bloqueadas, consultasQ15)
                            // D6 (Codex r8 #4): si el drenado de respaldo deja una venta en su pausa, la pasada también la espera.
                            if (armada == null) armada = respaldo.pausa?.let { armarPausa(it) }
                            respaldo.corrio
                        }
                    }
                    val otraVuelta = armada?.let { esperarSuPausa(it, scope, cycle, context, sello) }
                    porDisparo = otraVuelta == true
                } while (otraVuelta != null)
                } finally { armada?.cancelar() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "Sync batch error: ${e.message}")
            }
        }
        syncJob = job
        job.invokeOnCompletion { cause ->
            synchronized(this@PaymentSyncService) {
                // stop/new owner may already have replaced it; an old finalizer owns nothing now.
                if (syncJob === job) {
                    syncJob = null
                    // D80: despierta la pasada que pidió la sesión VIGENTE, aunque no sea la de la pasada que termina (entró otra persona y
                    // pidió la suya con `start()`). Un pedido de una sesión que ya salió no despierta nada, como antes.
                    val pedida = syncRequested
                    val wake = pedida != null && syncContext() == pedida && cause == null && !job.isCancelled &&
                        syncScope === scope && scope.isActive && syncCycle == cycle
                    syncRequested = null
                    // The Job is REALLY completed and released here, never merely in its still-active finally.
                    if (wake) syncNow()
                }
            }
        }
        job.start()
    }

    /**
     * 🔴 D2 v7, punto 3: antes de cada pasada de la cola (también la primera, al arrancar), los apartados de efectivo que ya no son
     * de un flujo vivo pasan a `PENDING` con su misma llave y esta misma pasada los sube. Un fallo aquí no detiene la cola.
     */
    private suspend fun darPorCobradasLasAbandonadas() {
        try {
            // Rediseño r9: cada una entra al cajón del aparato en la MISMA escritura que la pasa a la cola (`SalidaDelApartado`).
            cashPaymentRepository.darPorCobradasLasAbandonadas().takeIf { it > 0 }
                ?.let { Log.d(TAG, "💵 $it cobro(s) en efectivo que nadie resolvió se dan por cobrados y suben con su llave") }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (e: Exception) { Log.e(TAG, "No se pudieron dar por cobrados los apartados sin dueño: ${e.message}") }
    }

    /**
     * hz:2218efb2:D3: el cobro de una mesa abierta sin internet que se guardó con el id de este aparato (hasta 2.25.86). El SERVIDOR no conoce
     * ese id y la fila se quedaba para siempre «esperando precio», sin que «Pagar» la encontrara al reabrir la mesa. En cuanto el acuse de la
     * apertura está en disco, la fila pasa al id del SERVIDOR: es la prueba de que son la misma cuenta. Va después de la cola de Mesas, que
     * trae ese acuse, y antes del drenado, que la sube. No necesita red; un fallo aquí no detiene la cola.
     */
    private suspend fun pasarCobrosDeMesaASuCuenta() {
        try {
            for (cobro in dao.cobrosDeCuentaSinSubir()) {
                val enLaFila = cobro.orderId?.takeIf { it.isNotBlank() } ?: continue
                if (!ConciliacionDelCobro.esDeCuentaQueYaExistia(cobro)) continue
                val deAqui = ConciliacionDelCobro.leerCaptura(cobro.q15CaptureJson, cobro.venueId, cobro.id)?.orderId ?: continue
                // La que ya trae el id del SERVIDOR sólo entra si se volvió a retener (falló leer el enlace al mandarla, o un «Reintentar» a la vez).
                if (enLaFila != deAqui && cobro.q15Reason != ConciliacionDelCobro.PRICE_PROOF_PENDING) continue
                try {
                    val delServidor = syncOutbox.aliasDurableQ16(cobro.venueId, deAqui) ?: continue
                    if (enLaFila != deAqui && enLaFila != delServidor) continue
                    if (dao.pasarALaCuentaDelServidor(cobro.venueId, cobro.id, enLaFila, delServidor) > 0) {
                        Log.d(TAG, "🔗 El cobro ${cobro.id} ya tiene la cuenta que le dio el servidor a su mesa")
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { Log.e(TAG, "No se pudo leer la cuenta del cobro ${cobro.id}: ${e.message}") }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { Log.e(TAG, "No se pudieron revisar los cobros de mesa: ${e.message}") }
    }

    /**
     * 🔴 Ronda 1 (M4): un flujo de cobro acaba de soltar sus apartados (otra venta, pantalla recreada, `onCleared`). Se dan por
     * cobrados EN EL ACTO, aunque haya una vuelta corriendo (que `syncNow` se saltaría), para que no se vean «sin confirmar» hasta
     * la siguiente. Corre en el alcance de la cola, que sobrevive a la pantalla.
     */
    fun darPorCobradasLasAbandonadasYa(): Job = syncScope.launch { darPorCobradasLasAbandonadas() }

    /**
     * Lo que dejó UNA pasada del drenado. [cortada] = la red, el backoff, la sesión o un error detienen la sincronización.
     * [corrio] = la pasada recorrió la cola (no se detuvo antes de empezar por el servidor marcado caído o el servicio detenido):
     * sin eso, la sincronización no intentó subir nada y no le cuenta un pase al cierre ([contarPaseDelCierre]). [pausa] (D6) = se
     * cortó en una venta que está en su pausa entre reintentos: cuánto le falta (0 = ya venció); la pasada la espera ([esperarSuPausa]).
     */
    private data class Drenado(val resueltos: Int, val cortada: Boolean, val corrio: Boolean = true, val pausa: Long? = null)

    /**
     * 🔴 EL TOPE DEL CIERRE QUE ESPERA A SUS VENTAS CUENTA INTENTOS, NO MINUTOS (founder, 24-oct-2026). Cuatro rondas de Codex
     * encontraron cuatro formas de contar tiempo sin que las ventas pudieran subir (sin red, servidor caído, app dormida o
     * Windows suspendida, reloj cambiado), y dos más que anotar el desenlace de cada cobro en cada salida de dos colas no se
     * puede hacer completo (r5, r6). Ahora: al terminar una sincronización cuya subida de cobros SÍ corrió, con el cierre retenido por sus
     * ventas (la marca de la última corrida TERMINADA del replay), si la consulta de salud del servidor (con su base de datos) contesta,
     * se le PIDE el pase al cajón ([com.avoqado.pos.cashdrawer.data.CashDrawerRepository.solicitarPaseConServidor]); lo cuenta la
     * siguiente corrida del replay que de verdad retenga ese cierre, bajo su candado, con al menos
     * [com.avoqado.pos.cashdrawer.data.ESPACIO_ENTRE_PASES_MS] de reloj del sistema encendido entre uno y otro (Codex apps r10–r11: así
     * la marca compartida sólo propone, y un cierre con algo vivo delante no cuenta). A los
     * [com.avoqado.pos.cashdrawer.data.PASES_DEL_CIERRE] pases sale igual y la venta tardía queda aparte con aviso. Sin red o
     * con el servidor caído no cuenta nada (y el cierre tampoco podría salir).
     */
    private suspend fun contarPaseDelCierre(
        retenidos: List<com.avoqado.pos.cashdrawer.data.PendingDrawerOp>,
        corrioElDrenado: Boolean,
        /** Una pasada real de la subida de cobros; devuelve si corrió. */
        drenarOtraVez: suspend () -> Boolean,
    ) {
        if (retenidos.isEmpty()) return
        if (!servidorContesta()) {
            Log.d(TAG, "📡 El servidor no contestó al terminar: el cierre retenido no suma pase")
            return
        }
        // 🔴 Codex apps r7 #1: un 500 de otra ruta (el outbox de Mesas) apaga la bandera del servidor y la subida no empieza; la
        // salud sí contestó (y volvió a encenderla), así que se da una pasada real antes de contar. Sin esto, el cierre no sumaba nunca.
        if (!corrioElDrenado && !drenarOtraVez()) return
        cajon.solicitarPaseConServidor(retenidos)
    }

    /** La consulta real del pase del cierre. Costura de prueba. */
    internal var servidorContesta: suspend () -> Boolean = { connectivityMonitor.elServidorContesta() }

    /**
     * hz:83064746:D4: la bandera del servidor la apaga el 5xx de CUALQUIER petición, y una cola que siempre recibe 500 la vuelve a apagar
     * en cada reconexión, antes de que ésta llegue aquí: el efectivo no subía nunca. Con la bandera apagada y algo por subir se le
     * pregunta a la salud, SIN prender la bandera (eso despertaría a todas las colas cada 2–3 s).
     */
    private suspend fun elServidorRecibeCobros(): Boolean = connectivityMonitor.isServerReachable.value ||
        (dao.getPendingPayments(1).isNotEmpty() && connectivityMonitor.elServidorContestaEn(
            ConnectivityMonitor.PLAZO_DE_LA_SALUD_DE_FONDO_MS, prenderLaBandera = false))

    /**
     * La cola de cobros, FIFO, con las barreras de siempre más la de la caja de CADA fila ([elCobroPuedeSalir]). [esperan] y
     * [bloqueadas] duran toda la sincronización (no la vuelta): cada retenida pide `/sync/recovery` a lo más una vez.
     */
    private suspend fun drenarCobros(
        sinCajaPuedenSalir: Boolean,
        cajasEsperando: Set<String>,
        esperan: MutableSet<String>,
        bloqueadas: MutableSet<String>,
        consultasQ15: ConsultasDeResultadoQ15,
    ): Drenado {
        var resueltos = 0
        // 🔴 Adenda Q16 (founder, 16-oct) + Codex 2.ª pasada: una venta RETENIDA ya no tapa la cola. Se queda
        // PENDIENTE con su marca y la vuelta sigue; sólo esperan, sin tocar la red, las filas de su MISMA orden
        // (`identidadesDeOrden`, más la orden que se le adoptó o que su envío resolvió). Como iOS, cada lote lee la
        // cola PENDIENTE entera y el tope cuenta cobros INTENTADOS: lo que espera no gasta el lote (N6). `esperan`
        // dura la sincronización entera, vueltas incluidas ⇒ cada retenida pide `/sync/recovery` a lo más una vez. La red, el backoff, la recuperación
        // caída y la cuenta por sincronizar siguen cortando la vuelta (FIFO, C1).
        fun esperar(payment: PendingPaymentEntity, identidades: Set<String>) { esperan += payment.id; bloqueadas += identidades }
        var lotes = 0
        repeat(MAX_DRAIN_BATCHES) {
            // Cortada antes de recorrer nada en esta pasada (el primer lote): no corrió, no es un intento para el tope del cierre.
            if (!isStarted || !elServidorRecibeCobros()) return Drenado(resueltos, cortada = true, corrio = lotes > 0)
            lotes++

            // ponytail: cada lote lee y decodifica toda la cola local (decenas de filas; la prueba usa 1,000). Techo:
            // con decenas de miles pendientes cada lote pesa. Salida: paginar por cursor (createdAt, id).
            val pending = dao.getPendingPayments(Int.MAX_VALUE).filter { it.id !in esperan }
            val seleccionadasQ15 = seleccionarConsultasQ15(pending, consultasQ15)
            if (pending.isEmpty()) {
                Log.d(TAG, "No pending payments to sync")
                return Drenado(resueltos, cortada = false)
            }

            Log.d(TAG, "Syncing ${pending.size} pending payments")
            var intentados = 0
            var soltada = false

            for (payment in pending) {
                if (!isStarted) return Drenado(resueltos, cortada = true)
                // La cola incluye otros negocios; su evidencia no comparte presupuesto ni identidades con el activo.
                if (payment.q15Reason == ConciliacionDelCobro.RESULTADO_NO_COMPROBADO && payment.venueId != secureStorage.venueId) {
                    esperan += payment.id
                    continue
                }
                if (esperaASuSucursal(payment)) { esperan += payment.id; continue }
                if (intentados >= MAX_PAYMENTS_PER_SYNC) break // lote lleno: se relee la cola
                // Visitar también avanza cuando su apertura/dependencia/backoff todavía impide consultar.
                val consultarResultadoQ15 = payment.id in seleccionadasQ15
                if (consultarResultadoQ15) ultimaCandidataDeResultadoQ15 = payment.id
                // 🔴 BARRERA 1 POR CAJA: si la apertura de la caja de ESTE cobro todavía no llega, la fila se detiene aquí
                // (FIFO: lo de detrás no se adelanta). Las anteriores ya salieron. No es un corte: si el cajón avanzó, la
                // siguiente vuelta la vuelve a evaluar.
                val cajaDeLaFila = payment.cashDrawerSessionId?.takeIf { it.isNotBlank() }
                if (!elCobroPuedeSalir(cajaDeLaFila, sinCajaPuedenSalir, cajasEsperando)) {
                    // Codex apps r1 #5 (como iOS): la fila SIN caja (versión anterior) espera, con su orden, pero no detiene a las
                    // de una caja ya confirmada; si las detuviera, el cierre de esa caja esperaría a una fila que espera a la
                    // apertura siguiente, que espera a ese cierre.
                    if (cajaDeLaFila == null) {
                        Log.w(TAG, "⏸️ ${payment.id}: cobro sin caja, espera a la apertura pendiente sin detener a los demás")
                        esperar(payment, identidadesDeOrden(payment))
                        continue
                    }
                    Log.w(TAG, "⏸️ ${payment.id}: la apertura de su caja ($cajaDeLaFila) aún no llega; la fila espera")
                    return Drenado(resueltos, cortada = false)
                }
                val identidades = identidadesDeOrden(payment)
                if (identidades.any { it in bloqueadas }) { esperar(payment, identidades); continue }

                if (payment.q15Reason != null) {
                    when (val recuperacion = if (payment.q15Reason == ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)
                        if (consultarResultadoQ15) recuperarResultadoPorLlaveQ15(payment, identidades) else Recuperacion.Retenida()
                        else recuperarOrdenRetenidaQ16(payment)) {
                        Recuperacion.Aplicada -> { resueltos++; continue }
                        // Q16: se soltó ⇒ se relee la cola y sale en esta misma vuelta, en su lugar FIFO.
                        Recuperacion.Soltada -> { soltada = true; break }
                        Recuperacion.Pausa -> return Drenado(resueltos, cortada = true)
                        is Recuperacion.Retenida -> { esperar(payment, identidades + listOfNotNull(recuperacion.ordenAdoptada)); continue }
                    }
                }

                // FIFO: si el más viejo sigue en backoff, no adelantamos cobros posteriores; la pasada espera su pausa (D6).
                pausaRestante(payment)?.let { falta ->
                    Log.d(TAG, "Stopping drain at ${payment.id} — backoff not elapsed")
                    return Drenado(resueltos, cortada = true, pausa = falta)
                }

                if (ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson, payment.venueId, payment.id) == null) {
                    check(dao.retenerPagoQ15(payment.venueId, payment.id, ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, System.currentTimeMillis()) == 1) { "No se pudo conservar el cobro por revisar" }
                    esperar(payment, identidades); continue
                }
                if (requierePruebaDePrecio(payment)) {
                    check(dao.retenerPagoQ15(payment.venueId, payment.id, ConciliacionDelCobro.PRICE_PROOF_PENDING, System.currentTimeMillis()) == 1)
                    esperar(payment, identidades); continue
                }
                if (payment.orderId != null) {
                    val trabajo = syncOutbox.trabajoSinResolverDeLaOrden(
                        payment.venueId, setOf(payment.orderId),
                    )
                    if (trabajo.vaAntesDe(payment)) {
                        // La fila espera aquí (FIFO), pero no es un corte: si Mesas avanzó, la siguiente vuelta lo vuelve a evaluar.
                        Log.d(TAG, "Stopping drain at ${payment.id} — order changes still queued")
                        return Drenado(resueltos, cortada = false)
                    }
                }

                intentados++
                dao.updateStatus(payment.id, PaymentSyncStatus.SYNCING.name)
                var resuelta: String? = null
                if (syncPayment(payment) { resuelta = it }) {
                    if (esperaASuSucursal(payment)) { esperar(payment, identidades + listOfNotNull(resuelta)); continue }
                    // Codex N3/N4: «retenida» lo dice la FILA (quedó PENDIENTE con su marca en la misma escritura),
                    // no una bandera. Retenida ⇒ sólo espera su orden (más la que su envío resolvió, N1); lo demás corta.
                    val fila = dao.findForVenue(payment.venueId, payment.id)
                    if (fila != null && fila.syncStatus == PaymentSyncStatus.PENDING.name && fila.q15Reason != null) {
                        esperar(payment, identidades + listOfNotNull(resuelta)); continue
                    }
                    // D6: si ESTE intento contó (`retryCount` subió), la venta quedó en su pausa y la pasada la espera; si la pausa ya
                    // venció mientras se guardaba el intento (aparato trabado, Codex r1 #3), da la vuelta enseguida. Un intento que no
                    // contó (sesión vencida, un corte dentro de su ventana) termina la pasada como hoy.
                    val pausa = fila?.takeIf { it.syncStatus == PaymentSyncStatus.PENDING.name && it.retryCount > payment.retryCount }
                        ?.let { pausaRestante(it) ?: 0L }
                    return Drenado(resueltos, cortada = true, pausa = pausa)
                }
                resueltos++
            }

            if (!soltada && intentados < MAX_PAYMENTS_PER_SYNC) return Drenado(resueltos, cortada = false)
        }
        Log.w(TAG, "Drain alcanzó el límite de seguridad de $MAX_DRAIN_BATCHES batches")
        return Drenado(resueltos, cortada = true)
    }

    /** Cobros que agotaron reintentos o que el servidor rechazó permanentemente. */
    suspend fun failedPayments(): List<PendingPaymentEntity> = dao.getFailedPayments().filter(RevisionCanceladoCero::mostrarFallido)

    data class PropuestaRevisionCortesia(
        val original: PendingPaymentEntity,
        val actor: String,
        val rol: String,
        val contexto: Long,
        val expected: kotlinx.serialization.json.JsonObject,
    )

    /** Consulta la cuenta original sin modificar la fuente ni habilitar su envío. */
    suspend fun prepararRevisionCortesia(id: String): PropuestaRevisionCortesia? {
        val venue = secureStorage.venueId?.takeIf(String::isNotBlank) ?: return null
        val actor = secureStorage.userId?.takeIf(String::isNotBlank) ?: return null
        val rol = secureStorage.userRole?.uppercase() ?: return null
        val contexto = syncOutbox.contextoDeSesionQ15()
        fun vigente() = contextoCortesiaVigente(venue, actor, rol, contexto, false)
        if (!vigente()) return null
        return try {
            val original = dao.findForVenue(venue, id)
            if (!vigente() || original == null) return null
            val entrada = entradaRevisionCortesia(original) ?: return null
            val data = consultarRevisionCortesia(venue, entrada, ::vigente) ?: return null
            if (!vigente() || data.textoCortesia("outcome") != "PREVIEW" || data.textoCortesia("originalPaymentKey") != original.id) return null
            val snapshot = data["snapshot"] as? JsonObject ?: return null
            if (!snapshotRevisionCortesiaValido(entrada, snapshot) || !vinculoRevisionCortesia(original, snapshot, ::vigente)) return null
            if (!vigente() || dao.findForVenue(venue, id) != original || !vigente()) return null
            PropuestaRevisionCortesia(original, actor, rol, contexto, snapshot)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }

    /** true sólo habilita K; la conciliación del drenado conserva la autoridad sobre su desenlace. */
    suspend fun confirmarRevisionCortesia(propuesta: PropuestaRevisionCortesia): Boolean {
        val original = propuesta.original
        fun vigente() = contextoCortesiaVigente(original.venueId, propuesta.actor, propuesta.rol, propuesta.contexto, true)
        if (!vigente()) return false
        return try {
            if (dao.findForVenue(original.venueId, original.id) != original || !vigente()) return false
            val entrada = entradaRevisionCortesia(original) ?: return false
            if (!snapshotRevisionCortesiaValido(entrada, propuesta.expected)) return false
            val body = JsonObject(entrada + mapOf("confirm" to JsonPrimitive(true), "expected" to propuesta.expected))
            val data = consultarRevisionCortesia(original.venueId, body, ::vigente) ?: return false
            if (!vigente() || data.textoCortesia("outcome") !in setOf("APPLIED", "ALREADY_APPLIED") ||
                data.textoCortesia("originalPaymentKey") != original.id) return false
            val snapshot = data["snapshot"] as? JsonObject ?: return false
            if (!snapshotRevisionCortesiaValido(entrada, snapshot) ||
                !resultadoRevisionCortesiaValido(original, propuesta.expected, snapshot) ||
                !vinculoRevisionCortesia(original, snapshot, ::vigente) || !vigente()) return false
            val changed = dao.reanudarCortesiaAntiguaQ4(original, ::vigente)
            // COMMIT ya pudo ocurrir: una revocación no se representa como rollback ni despierta la sesión anterior.
            if (changed != 1 || !vigente()) return false
            syncNow()
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    private fun contextoCortesiaVigente(venue: String, actor: String, rol: String, contexto: Long, confirmar: Boolean): Boolean {
        if (venue.isBlank() || actor.isBlank() || secureStorage.venueId != venue || secureStorage.userId != actor ||
            secureStorage.userRole?.uppercase() != rol || syncOutbox.contextoDeSesionQ15() != contexto ||
            !RevisionCanceladoCero.esGerente(rol)) return false
        val roles = com.avoqado.pos.core.domain.RoleManager(secureStorage)
        // Lista efectiva actual; la lista antigua vacía conserva el respaldo gerente ya vigente en las revisiones.
        return secureStorage.venuePermissions.isEmpty() || roles.hasVenuePermission(if (confirmar) "orders:comp" else "orders:read")
    }

    /** Sólo proyecta el contrato público desde el original íntegro. Nunca reserializa para persistirlo. */
    private fun entradaRevisionCortesia(original: PendingPaymentEntity): JsonObject? {
        if (original.syncStatus != "FAILED" || original.q15Reason != null || original.paymentType != "ORDER" ||
            original.method != "CASH" || original.amountCents != 0 || original.tipCents != 0 ||
            original.tenderTypeId != null || original.tenderRevision != null) return null
        val capture = ConciliacionDelCobro.leerCaptura(original.q15CaptureJson, original.venueId, original.id) ?: return null
        if (capture.amountCents != 0 || capture.tipCents != 0 || capture.method != "CASH" ||
            capture.tenderTypeId != null || capture.tenderRevision != null || capture.splitType != original.splitType ||
            capture.customerId != original.customerId || capture.cashTenderedCents != original.cashTenderedCents ||
            capture.changeCents != original.changeCents || capture.orderRequestJson == null ||
            capture.orderRequestJson != original.orderRequestJson) return null
        val pedido = runCatching { json.parseToJsonElement(capture.orderRequestJson) as? JsonObject }.getOrNull() ?: return null
        val external = externalIdDelPedido(original.orderRequestJson) ?: return null
        val references = listOfNotNull(original.orderId, capture.orderId, capture.localOrderId, external)
        if (original.id.isBlank() || original.capturedOrderRef?.let { it.isBlank() || it !in references } == true) return null
        if (pedido.enteroCortesia("total") != 0) return null
        val items = pedido["items"] as? JsonArray ?: return null
        if (items.size !in 1..100) return null
        val lines = ArrayList<JsonElement>(items.size)
        val externalIds = HashSet<String>()
        for (raw in items) {
            val item = raw as? JsonObject ?: return null
            val lineId = item.textoCortesia("externalId")?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
            val product = item.textoCortesia("productId")?.takeIf(String::isNotBlank) ?: return null
            val quantity = item.enteroCortesia("quantity")?.takeIf { it > 0 } ?: return null
            val reason = item.textoCortesia("cortesiaReason")?.takeIf { it.length <= 500 && it.isNotBlank() } ?: return null
            if (!externalIds.add(lineId) || item.booleanCortesia("isCortesia") != true ||
                item["promotionRef"]?.let { it != JsonNull } == true) return null
            val modifiers = if (item["modifierIds"] == null) JsonArray(emptyList()) else item["modifierIds"] as? JsonArray ?: return null
            if (modifiers.size > 100 || modifiers.any { (it as? JsonPrimitive)?.takeIf { id -> id.isString && id.content.isNotBlank() } == null }) return null
            lines += buildJsonObject {
                put("externalId", lineId); put("productId", product); put("quantity", quantity)
                put("modifierIds", modifiers); put("isCortesia", true); put("cortesiaReason", reason.trim())
            }
        }
        return buildJsonObject {
            put("originalPaymentKey", original.id); put("externalId", external)
            put("expectedAmount", 0); put("expectedTip", 0); put("lines", JsonArray(lines)); put("confirm", false)
        }
    }

    private suspend fun consultarRevisionCortesia(venue: String, body: JsonObject, vigente: () -> Boolean): JsonObject? {
        if (!vigente()) return null
        return withContext(despachadorDeRed) {
            // La espera del dispatcher también puede cambiar sesión/permisos. El cliente conserva su autenticación instalada.
            if (!vigente() || !connectivityMonitor.isConnected.value || !connectivityMonitor.isServerReachable.value) return@withContext null
            val request = Request.Builder().url("${ApiConstants.BASE_URL}/mobile/venues/$venue/orders/courtesy-review")
                .post(body.toString().toRequestBody(JSON_MEDIA)).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful || !vigente()) return@use null
                val root = json.parseToJsonElement(response.body?.string() ?: return@use null) as? JsonObject ?: return@use null
                if (!vigente() || root.booleanCortesia("success") != true) return@use null
                root["data"] as? JsonObject
            }
        }
    }

    private suspend fun vinculoRevisionCortesia(original: PendingPaymentEntity, snapshot: JsonObject, vigente: () -> Boolean): Boolean {
        val canonical = snapshot.textoCortesia("orderId") ?: return false
        val capture = ConciliacionDelCobro.leerCaptura(original.q15CaptureJson, original.venueId, original.id) ?: return false
        for (bound in listOfNotNull(original.orderId, capture.orderId, capture.localOrderId).distinct()) {
            if (!vigente() || bound.isBlank()) return false
            if (bound != canonical) {
                val resolved = syncOutbox.aliasDurableQ16(original.venueId, bound)
                if (!vigente() || resolved != canonical) return false
            }
        }
        return vigente()
    }

    /** Presupuesto acotado y tupla pública PESOS completa; no calcula descuentos ni el resultado financiero. */
    private fun snapshotRevisionCortesiaValido(entrada: JsonObject, snapshot: JsonObject): Boolean {
        if (snapshot.textoCortesia("orderId").isNullOrBlank() || snapshot.textoCortesia("externalId") != entrada.textoCortesia("externalId") ||
            listOf("orderNumber", "status", "paymentStatus", "originSystem", "contratoDePrecio").any { snapshot.textoCortesia(it) == null } ||
            snapshot.enteroCortesia("version")?.let { it >= 0 } != true ||
            listOf("tableId", "servedById").any { snapshot[it] != JsonNull && snapshot.textoCortesia(it) == null }) return false
        val money = listOf("subtotal", "discountAmount", "taxAmount", "serviceChargeAmount", "deliveryFeeAmount", "tipAmount", "total", "paidAmount", "remainingBalance")
        if (money.any { snapshot.centavosCortesia(it) == null } || snapshot.centavosCortesia("total")!! < 0 ||
            snapshot.centavosCortesia("paidAmount") != 0L || snapshot.centavosCortesia("tipAmount") != 0L ||
            snapshot.textoCortesia("paymentStatus") != "PENDING" || snapshot.textoCortesia("originSystem") == "POS_SOFTRESTAURANT" ||
            snapshot.textoCortesia("status") !in setOf("PENDING", "CONFIRMED", "PREPARING", "READY")) return false
        val originals = (entrada["lines"] as? JsonArray)?.map { it as? JsonObject ?: return false } ?: return false
        val actuals = snapshot["lines"] as? JsonArray ?: return false
        if (actuals.size !in 1..100 || actuals.size != originals.size) return false
        val source = originals.associateBy { it.textoCortesia("externalId") }
        val lineIds = HashSet<String>(); val externalIds = HashSet<String>(); val modifierRowIds = HashSet<String>()
        for (raw in actuals) {
            val line = raw as? JsonObject ?: return false
            val original = source[line.textoCortesia("externalId")] ?: return false
            val id = line.textoCortesia("id")?.takeIf(String::isNotBlank) ?: return false
            if (!lineIds.add(id) || !externalIds.add(line.textoCortesia("externalId")!!) ||
                line.textoCortesia("productId") != original.textoCortesia("productId") ||
                line.enteroCortesia("quantity") != original.enteroCortesia("quantity") ||
                listOf("unitPrice", "total", "discountAmount", "taxAmount").any { line.centavosCortesia(it) == null } ||
                line.booleanCortesia("isCortesia") == null ||
                (line["cortesiaReason"] != JsonNull && line.textoCortesia("cortesiaReason") == null) ||
                (line["appliedDiscountId"] != JsonNull && line.textoCortesia("appliedDiscountId") == null)) return false
            if (line.textoCortesia("cortesiaReason")?.length?.let { it > 500 } == true) return false
            if (line.booleanCortesia("isCortesia") == true &&
                (line.textoCortesia("cortesiaReason") != original.textoCortesia("cortesiaReason") || line.centavosCortesia("total") != 0L)) return false
            val modifierIds = line["modifierIds"] as? JsonArray ?: return false
            val modifiers = line["modifiers"] as? JsonArray ?: return false
            if (modifierIds.size > 100 || modifiers.size > 100) return false
            val expanded = ArrayList<String>()
            for (modifierRaw in modifiers) {
                val modifier = modifierRaw as? JsonObject ?: return false
                val rowId = modifier.textoCortesia("id")?.takeIf(String::isNotBlank) ?: return false
                val modifierId = modifier.textoCortesia("modifierId")?.takeIf(String::isNotBlank) ?: return false
                val quantity = modifier.enteroCortesia("quantity") ?: return false
                if (!modifierRowIds.add(rowId) || quantity !in 1..(100 - expanded.size) || modifier.centavosCortesia("price") == null) return false
                repeat(quantity) { expanded.add(modifierId) }
            }
            val declared = modifierIds.map { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: return false }.sorted()
            val originalModifiers = (original["modifierIds"] as JsonArray).map { (it as JsonPrimitive).content }.sorted()
            if (declared != expanded.sorted() || declared != originalModifiers) return false
        }
        return true
    }

    private fun resultadoRevisionCortesiaValido(original: PendingPaymentEntity, expected: JsonObject, actual: JsonObject): Boolean {
        if (listOf("orderId", "externalId", "orderNumber", "status", "paymentStatus", "originSystem", "contratoDePrecio", "tableId", "servedById").any { expected[it] != actual[it] }) return false
        val before = (expected["lines"] as JsonArray).map { it as JsonObject }.associateBy { it.textoCortesia("externalId") }
        for (raw in actual["lines"] as JsonArray) {
            val line = raw as JsonObject; val previous = before[line.textoCortesia("externalId")] ?: return false
            if (line["id"] != previous["id"] || line.centavosCortesia("unitPrice") != previous.centavosCortesia("unitPrice") ||
                line["modifiers"] != previous["modifiers"]) return false
        }
        if (actual.enteroCortesia("version")!! < expected.enteroCortesia("version")!!) return false
        // Reutiliza la prueba existente de total/cortesías originales, adaptando sólo la respuesta temporal de revisión.
        val evidence = buildJsonObject { put("data", buildJsonObject { put("total", actual.getValue("total")); put("items", actual.getValue("lines")) }) }
        return CortesiaPersistida.confirmada(requireNotNull(original.orderRequestJson), evidence.toString())
    }

    private fun JsonObject.textoCortesia(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.booleanCortesia(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonObject.enteroCortesia(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    private fun JsonObject.centavosCortesia(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.let {
        // aCentavos() redondea para otros flujos; aquí una fracción no representable se rechaza, nunca se redondea.
        runCatching { it.toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
            ?.takeIf { cents -> cents in -9_007_199_254_740_991L..9_007_199_254_740_991L }
    }

    data class PropuestaRevisionCancelada(
        val original: PendingPaymentEntity, val actor: String, val rol: String, val contexto: Long,
        val ordenAcreditada: String? = null,
    )
    private fun vigente(propuesta: PropuestaRevisionCancelada) = secureStorage.venueId == propuesta.original.venueId &&
        secureStorage.userId == propuesta.actor && secureStorage.userRole?.uppercase() == propuesta.rol &&
        RevisionCanceladoCero.esGerente(propuesta.rol) && syncOutbox.contextoDeSesionQ15() == propuesta.contexto

    private suspend fun consultarCancelado(row: PendingPaymentEntity): String? {
        val external = RevisionCanceladoCero.externalId(row) ?: return null
        val body = buildJsonObject {
            put("externalOrderIds", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(external))))
            put("includeCancelledPaymentEvidence", true)
        }.toString()
        return try {
            withContext(despachadorDeRed) {
                val request = Request.Builder().url("${ApiConstants.BASE_URL}/mobile/venues/${row.venueId}/sync/recovery")
                    .post(body.toRequestBody(JSON_MEDIA)).build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) RevisionCanceladoCero.evidencia(row, response.body?.string().orEmpty()) else null
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    private val revisionCanceladaMutex = kotlinx.coroutines.sync.Mutex()

    /** Sólo consulta; no habilita replay ni despierta el drenador. */
    suspend fun prepararRevisionCancelada(id: String): PropuestaRevisionCancelada? {
        val venue = secureStorage.venueId ?: return null
        val original = dao.findForVenue(venue, id) ?: return null
        return (prepararRevisionCancelada(original) as? RetryOutcome.CancelledZeroPaymentReview)?.propuesta
    }

    private suspend fun prepararRevisionCancelada(original: PendingPaymentEntity): RetryOutcome {
        if ((original.syncStatus != "FAILED" && !(original.syncStatus == "EN_VUELO" &&
                original.q15Reason == ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)) ||
            original.paymentType != "ORDER" || original.amountCents != 0 || original.tipCents != 0) return RetryOutcome.StillQueued
        val actor = secureStorage.userId?.takeIf { it.isNotBlank() } ?: return RetryOutcome.StillQueued
        val propuesta = PropuestaRevisionCancelada(original, actor, secureStorage.userRole?.uppercase().orEmpty(), syncOutbox.contextoDeSesionQ15())
        if (!vigente(propuesta) || original.q15ReviewedAt != null) return RetryOutcome.StillQueued
        val proof = consultarCancelado(original) ?: return RetryOutcome.ConsultaSinPrueba
        val orderId = RevisionCanceladoCero.ordenAcreditada(original, proof) ?: return RetryOutcome.ConsultaSinPrueba
        if (!vigente(propuesta) || dao.findForVenue(original.venueId, original.id) != original) return RetryOutcome.StillQueued
        return RetryOutcome.CancelledZeroPaymentReview(propuesta.copy(ordenAcreditada = orderId))
    }

    /** Confirmation is a new read, never permission inferred from the proposal or a timestamp. */
    suspend fun confirmarRevisionCancelada(propuesta: PropuestaRevisionCancelada): Boolean {
        if (!revisionCanceladaMutex.tryLock()) return false
        try {
            if (!vigente(propuesta) || propuesta.ordenAcreditada.isNullOrBlank()) return false
            val original = propuesta.original
            if (dao.findForVenue(original.venueId, original.id) != original || original.q15ReviewedAt != null) return false
            val proof = consultarCancelado(original) ?: return false
            if (RevisionCanceladoCero.ordenAcreditada(original, proof) != propuesta.ordenAcreditada) return false
            return com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.write(original.venueId) {
                if (!vigente(propuesta) || dao.findForVenue(original.venueId, original.id) != original) return@write false
                dao.revisarCanceladoSinCobroQ15(original.venueId,original.id,original.orderId,
                    original.orderRequestJson,original.q15ResultJson,original.syncStatus,original.q15CaptureJson,
                    original.createdAt,original.capturedOrderRef,original.splitType,original.customerId,
                    original.cashTenderedCents,original.changeCents,original.q15Reason,proof,propuesta.actor,propuesta.rol,System.currentTimeMillis()) == 1
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return false }
        finally { revisionCanceladaMutex.unlock() }
    }

    /**
     * Reabre explícitamente un cobro fallido para conciliación. Nunca crea una
     * llave nueva: conserva [PendingPaymentEntity.id] y por tanto la garantía
     * de idempotencia del intento original.
     */
    /**
     * Reintento MANUAL desde "Operaciones por revisar", con el desenlace real.
     *
     * 🔴 Antes devolvía Unit y la pantalla pintaba una palomita verde pasara lo
     * que pasara. Con el cobro rechazado por el server (400), el gerente veía
     * "Cobro enviado de nuevo a sincronización" y el mismo cobro seguía en la
     * lista: la pantalla decía que sí y los hechos decían que no. En una
     * pantalla cuyo único trabajo es responder "¿este cobro entró?", esa mentira
     * es peor que no tener el botón.
     */
    suspend fun retryFailedPayment(id: String): RetryOutcome {
        val venue = secureStorage.venueId ?: return RetryOutcome.StillQueued
        val original = dao.findForVenue(venue, id) ?: return RetryOutcome.StillQueued
        if (original.syncStatus == "SYNCED") return RetryOutcome.Applied
        if ((original.syncStatus == "FAILED" || (original.syncStatus == "EN_VUELO" &&
                original.q15Reason == ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)) &&
            original.paymentType == "ORDER" && original.amountCents == 0 && original.tipCents == 0) {
            return prepararRevisionCancelada(original)
        }
        if (original.syncStatus != "FAILED" || original.q15Reason != null) return RetryOutcome.StillQueued
        if (ConciliacionDelCobro.leerCaptura(original.q15CaptureJson, original.venueId, original.id) == null) {
            check(dao.retenerPagoQ15(original.venueId, original.id, ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, System.currentTimeMillis()) == 1)
            return RetryOutcome.StillQueued
        }
        if (requierePruebaDePrecio(original)) {
            check(dao.retenerPagoQ15(original.venueId, original.id, ConciliacionDelCobro.PRICE_PROOF_PENDING, System.currentTimeMillis()) == 1)
            return RetryOutcome.StillQueued
        }
        dao.retryFailed(id)
        syncNow()
        // `syncNow()` corre en su propio scope: hay que ESPERAR (con tope) el
        // desenlace de ESTA fila. Leer el estado de inmediato contestaba
        // "quedó en cola" con el server contestando 400 un segundo después —
        // el mensaje salía antes del round-trip (visto en la T3, 2026-08-09).
        // El tope lo pone withTimeoutOrNull, NO System.currentTimeMillis(): la espera
        // usa delay(), y tope y espera tienen que leer el MISMO reloj. Mezclarlos
        // colgaba la suite — bajo runTest delay() es tiempo virtual y vuelve al
        // instante, así que el reloj de pared no avanzaba y el bucle giraba sin fin
        // hasta agotar el heap.
        return withTimeoutOrNull(12_000) {
            var outcome: RetryOutcome? = null
            while (outcome == null) {
                outcome = when (dao.syncStatusOf(id)) {
                    // La fila desaparece si otra pasada ya la limpió: se aplicó.
                    PaymentSyncStatus.SYNCED.name -> RetryOutcome.Applied
                    null -> RetryOutcome.StillQueued
                    PaymentSyncStatus.FAILED.name -> RetryOutcome.Rejected(dao.lastErrorOf(id))
                    else -> {
                        delay(400)
                        null
                    }
                }
            }
            outcome
        }
        // Tope alcanzado sin resolución: genuinamente en cola (sin red o server
        // lento). No es éxito ni rechazo.
            ?: RetryOutcome.StillQueued
    }

    /**
     * El gerente resolvió el cobro a mano y lo descarta de la cuarentena.
     * Devuelve false si la fila ya no estaba FAILED (otra pasada la movió).
     */
    suspend fun dismissFailedPayment(id: String): Boolean = dao.deleteFailed(id) > 0

    /** Qué pasó con un reintento manual. */
    sealed interface RetryOutcome {
        /** El server lo aceptó (o ya lo tenía). Se acabó. */
        data object Applied : RetryOutcome
        /** Sigue encolado — típicamente sin red. Se reintentará solo. */
        data object StillQueued : RetryOutcome
        /** La consulta no acreditó cancelación sin cobros; se conserva sin replay. */
        data object ConsultaSinPrueba : RetryOutcome
        /** El server lo rechazó otra vez. Necesita a un humano. */
        data class Rejected(val error: String?) : RetryOutcome
        data class CancelledZeroPaymentReview(val propuesta: PropuestaRevisionCancelada) : RetryOutcome
    }

    /** Lectura persistida para impedir logout/cambio de venue con trabajo oculto: lo que falta enviar y los cobros por revisar. */
    suspend fun blockingWorkCount(): Int = sinEnviarCount() + porRevisarCount()

    /** Los cobros fallidos que un gerente todavía no revisa, de todas las sucursales: no salen solos. */
    suspend fun porRevisarCount(): Int = dao.getFailedPayments().count { !RevisionCanceladoCero.revisado(it) }

    /**
     * D34 (Codex r2 #2 y r3): [porRevisarCount] partido, en UNA lectura, en los de [venueId] (los que «Operaciones por revisar» le enseña)
     * y los de otras sucursales (sólo se ven con esa sucursal abierta).
     */
    suspend fun porRevisarPorSucursal(venueId: String): PorRevisar {
        val filas = dao.getFailedPayments().filterNot(RevisionCanceladoCero::revisado).filterNot(::dejadoParaSoporte)
        val aqui = filas.count { it.venueId == venueId }
        return PorRevisar(aqui = aqui, deOtraSucursal = filas.size - aqui)
    }

    /** Ver [porRevisarPorSucursal]. */
    data class PorRevisar(val aqui: Int, val deOtraSucursal: Int)

    /** Los cobros fallidos sin revisar de [venueId]: los que «Operaciones por revisar» le enseña a esa sucursal (D34). */
    suspend fun porRevisarDeLaSucursal(venueId: String): Int = porRevisarPorSucursal(venueId).aqui

    /**
     * D52: las MISMAS filas que cuenta [blockingWorkCount] (la cola PENDING/SYNCING, los `EN_VUELO` sin la cortesía ya revisada y los
     * FAILED sin revisar), con su sucursal. `""` = filas viejas sin sucursal: salen con la que esté abierta. Codex D52 r1 #3: una fila que
     * cambia de estado entre dos lecturas no se cuenta dos veces.
     */
    private suspend fun filasQueFrenan(): List<PendingPaymentEntity> =
        (dao.getUnsyncedPayments() + dao.enVueloDeTodas().filterNot(RevisionCanceladoCero::revisado) +
            dao.getFailedPayments().filterNot(RevisionCanceladoCero::revisado)).distinctBy { it.id }.filterNot(::dejadoParaSoporte)

    /**
     * D63: las filas que esperan a una persona y que «Operaciones por revisar» no enseñaba en ningún lado, aunque el freno las cuenta:
     * las viejas SIN sucursal (Codex r1 #1; la hoja sólo leía las de su sucursal exacta) y las de aquí sin motivo Q15 que no son
     * `FAILED` (un `PENDING` heredado sin captura, Codex r3 #2: sin red no se le pone motivo y no estaba en ninguna lista). Las
     * `FAILED` sin motivo ya salen en «Cobros sin confirmar» y las de motivo Q15 en «Cobros por revisar». Con o sin nota.
     */
    suspend fun retenidasSinOtraVista(): List<PendingPaymentEntity> {
        val abierta = secureStorage.venueId?.takeIf { it.isNotBlank() } ?: return emptyList()
        return (dao.getUnsyncedPayments() + dao.enVueloDeTodas() + dao.getFailedPayments()).distinctBy { it.id }
            .filter { CobrosParaSoporte.aplica(it, abierta) && (it.venueId.isBlank() || (it.q15Reason == null && it.syncStatus != "FAILED")) }
    }

    /** D63: la fila tiene la nota de un gerente y sigue retenida ([CobrosParaSoporte.vigente]): se queda en el aparato, sin frenar. */
    private fun dejadoParaSoporte(fila: PendingPaymentEntity): Boolean = cobrosParaSoporte?.vigente(fila) == true

    /**
     * D63: «Dejar para soporte» de un gerente. Relee la fila de la base (la de la hoja pudo cambiar) y guarda la nota con la sesión
     * vigente. 🔴 No toca la fila: ni la borra, ni la sube, ni le cambia el estado (la respuesta del gerente no es prueba, Q15).
     */
    suspend fun dejarParaSoporte(id: String, declaracion: CobrosParaSoporte.Declaracion): CobrosParaSoporte.Resultado {
        val notas = cobrosParaSoporte ?: return CobrosParaSoporte.Resultado.NO_SE_PUDO
        val venueId = secureStorage.venueId?.takeIf { it.isNotBlank() } ?: return CobrosParaSoporte.Resultado.NO_APLICA
        // Codex r1 #1: también la fila vieja sin sucursal, que el freno cuenta como de la abierta.
        val fila = dao.findForVenue(venueId, id) ?: dao.findForVenue("", id) ?: return CobrosParaSoporte.Resultado.NO_APLICA
        val nombre = listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName).joinToString(" ").trim()
        return notas.dejar(fila, venueId, declaracion, secureStorage.userId, nombre, secureStorage.userRole)
    }

    /** D52: lo que frena, de UNA foto: lo de [deAqui] (la sucursal abierta y lo viejo sin sucursal) y lo de otras, por sucursal. */
    data class FrenoPorSucursal(val deAqui: Int, val deOtras: Map<String, Int>)

    /** D52: [blockingWorkCount] partido por sucursal en UNA foto (Codex r1 #4: restar dos lecturas inventaba trabajo de aquí). */
    suspend fun frenoPorSucursal(venueId: String): FrenoPorSucursal {
        val (aqui, otras) = filasQueFrenan().partition { it.venueId == venueId || it.venueId.isBlank() }
        return FrenoPorSucursal(aqui.size, otras.groupingBy { it.venueId }.eachCount())
    }

    /**
     * D52: lo que frena DEJAR la sucursal [venueId] (cambiar de sucursal): lo suyo y lo viejo sin sucursal. Lo de otra sucursal ya espera
     * a la suya; ir hacia ella es justo la salida.
     */
    suspend fun bloqueantesDeLaSucursal(venueId: String): Int = frenoPorSucursal(venueId).deAqui

    /** D52: las filas de otras sucursales, para que «Operaciones por revisar» las enseñe con su nombre (sin acciones). */
    suspend fun pendientesDeOtrasSucursales(venueId: String): List<PendingPaymentEntity> =
        filasQueFrenan().filter { it.venueId != venueId && it.venueId.isNotBlank() }

    /**
     * Lo que todavía va a salir: la cola y un cobro interrumpido (la app murió a media petición), que tampoco puede irse con la
     * sesión: nadie ha decidido todavía si ese dinero entró. Lo usa el cambio de usuario por PIN (D28): un FAILED no sale solo,
     * lo reintenta o descarta un gerente, y el reintento manda el `staffId` original.
     */
    suspend fun sinEnviarCount(): Int = dao.getUnsyncedPayments().size + dao.enVueloCount()

    /**
     * D53: lo que frena el cambio de usuario por PIN: la cola ([sinEnviarCount] sin los `EN_VUELO` ni, hz:d4a69b04:D1, lo retenido que ya
     * no sale de ella) y los apartados que se resuelven SOLOS ([CashPaymentRepository.enVueloQueSeResuelveSolo]). Un apartado que espera a
     * una persona («Ya pagó de otra forma» a medias, uno de la app de antes) ya no lo frena: no sale solo y el gerente tiene que poder
     * entrar a resolverlo; conserva su `staffId`. «Cerrar sesión» y cambiar de sucursal siguen contándolos todos ([blockingWorkCount]).
     */
    suspend fun sinEnviarParaElRelevo(): Int = losQueVanASalirSolos().size + cashPaymentRepository.enVueloQueSeResuelveSolo()

    private suspend fun losQueVanASalirSolos(): List<PendingPaymentEntity> =
        dao.getUnsyncedPayments().filter {
            PendingCashSales.todaviaPuedeSubir(it) && !ConciliacionDelCobro.esperaPrecioParaSiempre(it) && !esperaASuSucursal(it)
        }

    /** hz:45c542ef:D4: los cobros en efectivo que van en camino ahora mismo: nadie entra encima de ellos. */
    suspend fun enCaminoParaElRelevo(): Int = cashPaymentRepository.enVueloQueSeResuelveSolo()

    /** hz:45c542ef:D4: ¿todavía va a salir solo algún cobro que hizo [staffId]? Lo que espera a una persona no cuenta. */
    suspend fun faltaSubirDe(staffId: String): Boolean =
        (losQueVanASalirSolos() + cashPaymentRepository.losQueSeResuelvenSolos()).any { quienCobro(it) == staffId }

    private fun quienCobro(payment: PendingPaymentEntity): String? =
        ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson, payment.venueId, payment.id)?.operadorId

    /** D53: los apartados del local que esperan a una persona ([CashPaymentRepository.enVueloPorRevisar]); el aviso los cuenta «por revisar». */
    suspend fun sinConfirmarPorRevisar(): Int = cashPaymentRepository.enVueloPorRevisar()

    private fun calculateBackoff(retryCount: Int): Long {
        return minOf(
            (Math.pow(2.0, retryCount.toDouble()) * INITIAL_BACKOFF_MS).toLong(),
            MAX_BACKOFF_MS,
        )
    }

    /** El reloj de la pausa entre reintentos: con él se guarda `lastRetryAt` y se mide cuánto falta. Costura de prueba (hz:77672fb6:D6). */
    internal var ahora: () -> Long = { System.currentTimeMillis() }

    /**
     * Dónde corre el HTTP de la pasada: `Dispatchers.IO`. Costura de prueba (hz:34b8fc6d:D2): las pruebas de reloj lo ponen en el mismo
     * despachador de la pasada para que TODA la pasada corra en el hilo de la prueba. Si no, tras cada respuesta la pasada seguía en el
     * hilo de OkHttp mientras la prueba movía el reloj o la red, y con la máquina cargada se cruzaban (C28 y C33 fallaban a veces).
     */
    internal var despachadorDeRed: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    /**
     * Cuánto le falta a la pausa entre reintentos de [fila] (de 1 ms a la pausa entera), o `null` si no está en pausa. Un último
     * intento EN EL FUTURO (se corrigió la hora del aparato) no es una espera: se reintenta (Codex apps r7 #2).
     */
    private fun pausaRestante(fila: PendingPaymentEntity): Long? {
        if (fila.retryCount <= 0) return null
        val pausa = calculateBackoff(fila.retryCount)
        val desde = ahora() - (fila.lastRetryAt ?: 0)
        return if (desde in 0 until pausa) pausa - desde else null
    }

    // MARK: - Single Payment Sync

    /** [alResolverOrden] recibe la orden que creó `/orders`, para bloquear su cuenta si el envío termina retenido (Codex N1). */
    private suspend fun syncPayment(payment: PendingPaymentEntity, alResolverOrden: (String) -> Unit = {}): Boolean {
        // true = detener el drain (auth o infraestructura transitoria).
        val venueId = payment.venueId.ifBlank { secureStorage.venueId.orEmpty() }
        if (venueId.isBlank()) {
            dao.updateStatusWithError(
                payment.id,
                PaymentSyncStatus.FAILED.name,
                "No venueId for pending payment",
            )
            return false
        }

        try {
            // 🔴 La caja de la venta, ya traducida al id del servidor. Nula = no viaja (fila sin caja, o caja local sin alias).
            val cajaParaElServidor = cajaDelCobroParaElServidor(payment, venueId)
            var resolvedOrderId: String? = payment.orderId
            if (payment.paymentType == "ORDER" && (resolvedOrderId == null || CortesiaPersistida.solicitada(payment.orderRequestJson))) {
                when (val result = resolveMissingOrderId(payment, venueId, cajaParaElServidor)) {
                    is OrderResolution.Ready -> {
                        if (resolvedOrderId != null && resolvedOrderId != result.orderId) {
                            dao.updateStatusWithError(payment.id,PaymentSyncStatus.FAILED.name,CortesiaPersistida.AVISO)
                            return false
                        }
                        resolvedOrderId = result.orderId.also(alResolverOrden)
                        // D12: la abrió esta caja; si el /pay no la salda (o no llega), queda marcada. Opción D (un solo dueño): sólo si la
                        // cola la CREÓ; una cuenta que ya existía (la cortesía que se re-resuelve) nunca se marca aquí.
                        if (payment.orderId == null) cuentasAbiertasAqui?.marcar(venueId, result.orderId)
                    }
                    is OrderResolution.AuthExpired -> {
                        dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
                        return true
                    }
                    is OrderResolution.SinRespuesta -> {
                        sinRespuesta(payment, "Sin respuesta al recrear la orden")
                        return true
                    }
                    is OrderResolution.PermanentFailure -> {
                        dao.updateStatusWithError(payment.id, PaymentSyncStatus.FAILED.name, result.message)
                        return false
                    }
                    is OrderResolution.RetryableFailure -> {
                        val tope = if (result.delCamino) MAX_RETRIES_DEL_CAMINO else MAX_RETRIES
                        handleNetworkError(payment, result.message, result.delCamino)
                        // Codex r1 #3: si un 4xx del camino agotó el tope, la fila ya quedó «por revisar» y la pasada sigue con el cobro
                        // siguiente, como antes con el rechazo permanente. Un 5xx o un error siguen deteniéndola (Codex r2 #5: el servidor
                        // caído no debe mandar a revisión otras filas en la misma pasada).
                        return !(result.delCamino && payment.retryCount >= tope)
                    }
                }
            }

            val esCobroDeOrden = payment.paymentType == "ORDER" && resolvedOrderId != null
            val url: String

            if (esCobroDeOrden) {
                // Order payment: POST /mobile/venues/{venueId}/orders/{orderId}/pay
                url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/orders/$resolvedOrderId/pay"
            } else {
                // Fast payment: POST /mobile/venues/{venueId}/fast
                url = "${ApiConstants.BASE_URL}/mobile/venues/$venueId/fast"
            }

            val capture = ConciliacionDelCobro.leerCaptura(payment.q15CaptureJson,venueId,payment.id)
            val originalId = capture?.orderId
            val aliasComprobado = if (esCobroDeOrden && originalId != null && originalId != resolvedOrderId) {
                val external = runCatching { json.parseToJsonElement(payment.orderRequestJson ?: "").jsonObject["externalId"] as? kotlinx.serialization.json.JsonPrimitive }.getOrNull()
                val durable = try { syncOutbox.aliasDurableQ16(venueId,originalId) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                // hz:2218efb2:D3: el cobro de una mesa no lleva pedido; su prueba es el acuse de la apertura ([durable]).
                val pedidoSinReferencia = payment.orderRequestJson != null && (external?.isString != true || external.content.isBlank())
                if (pedidoSinReferencia || durable != resolvedOrderId) {
                    // Codex N3: PENDIENTE y con su marca en la MISMA escritura (la de resultado); si no se logra, corta la vuelta.
                    check(dao.registrarResultadoQ15(venueId,payment.id,false,ConciliacionDelCobro.PRICE_PROOF_PENDING,null,System.currentTimeMillis()) == 1)
                    return true
                }
                originalId to requireNotNull(resolvedOrderId)
            } else null
            val bodyJson = buildReplayBody(conLaCajaQueViaja(payment, venueId), venueId, esCobroDeOrden, cajaParaElServidor)

            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody(JSON_MEDIA))
                .conLaSesionDe(payment)
                .build()

            val (code, responseBody, headers) = withContext(despachadorDeRed) {
                val response = client.newCall(request).execute()
                Triple(
                    response.code,
                    response.cuerpoOVacioSiEsDelCamino(),
                    Triple(response.header("content-type"), response.header("ngrok-error-code"), response.header("X-Correlation-ID")),
                )
            }

            return handleSyncResult(payment, code, responseBody, headers.first, headers.second, aliasComprobado,
                deNuestraApi = !headers.third.isNullOrBlank())

        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (e: com.avoqado.pos.core.data.network.SesionSinRenovar) {
            // La sesión venció sin red para renovarla: igual que el 401 de siempre, no gasta
            // reintentos (diez parpadeos del internet no pueden mandar un efectivo a cuarentena).
            Log.w(TAG, "⚠️ Sesión sin renovar (${e.motivo}) — pausing sync, payment ${payment.id} stays PENDING")
            dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
            return true
        } catch (e: com.avoqado.pos.core.data.network.SesionCambiada) {
            // D67 (Codex r3): la pasada empezó con otra sesión; no sale con la de otra persona. Sin gastar intentos: lo sube
            // la pasada de quien está ahora.
            Log.w(TAG, "⚠️ La sesión cambió durante la pasada: ${payment.id} queda pendiente")
            dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
            return true
        } catch (e: java.io.IOException) {
            sinRespuesta(payment, e.message ?: "Error de red")
            return true
        } catch (e: Exception) {
            handleNetworkError(payment, e.message ?: "Error desconocido")
            return true
        }
    }

    /**
     * La caja con la que este cobro viaja: la de la fila, traducida por el alias del cajón. Sólo se pregunta si la fila trae
     * caja (una fila vieja no toca el cajón), y un id inválido para el servidor no se manda (sería un 400 permanente).
     */
    private fun cajaDelCobroParaElServidor(payment: PendingPaymentEntity, venueId: String): String? =
        payment.cashDrawerSessionId?.takeIf { it.isNotBlank() }
            ?.let { cajon.cajaDelCobroParaElServidor(it, venueId) }
            ?.takeIf { it.isNotBlank() && it.length <= LARGO_MAXIMO_DE_LA_CAJA }

    /**
     * hz:d412f812:D1: el efectivo cobrado después de contar la caja no entra a ella ([CashDrawerRepository.seCobroTrasContar]). La fila no cambia.
     * ponytail: un tipo del catálogo también lleva la marca, porque la cola no sabe si entra al cajón. Marcar de más sólo lo saca de «Métodos de pago» de ese
     * corte (y, en una caja extra, lo cuenta en el turno de la principal); marcar de menos inventaría un faltante. Si importa: guardar `opensCashDrawer` en la fila.
     */
    private suspend fun conLaCajaQueViaja(payment: PendingPaymentEntity, venueId: String): PendingPaymentEntity {
        val porOtroMedio = payment.tenderTypeId == null &&
            com.avoqado.pos.payment.domain.ManualPaymentMethod.entries.any { it.name == payment.method }
        if (porOtroMedio || !cajon.seCobroTrasContar(venueId, payment.cashDrawerSessionId, payment.cajaDelCobro, payment.createdAt)) return payment
        return payment.copy(cajaDelCobro = com.avoqado.pos.cashdrawer.data.CAJA_NINGUNA)
    }

    private suspend fun resolveMissingOrderId(payment: PendingPaymentEntity, venueId: String, cajaParaElServidor: String?): OrderResolution {
        val orderRequestJson = payment.orderRequestJson
            ?: return OrderResolution.PermanentFailure("Missing orderRequestJson for ORDER sync")

        // La orden que la cola crea nace en el turno de la caja de la venta (el pedido congelado no cambia en disco).
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/orders")
            .post(pedidoConLaCaja(orderRequestJson, cajaParaElServidor, quienCobro(payment)).toRequestBody(JSON_MEDIA))
            .conLaSesionDe(payment)
            .build()

        return try {
            val respuesta = withContext(despachadorDeRed) {
                client.newCall(request).execute().use { response ->
                    // Codex r1 #2: el 401 se decide con el estado; su cuerpo no importa y leerlo con la red cortada gastaba un intento.
                    if (response.code == 401) return@use null
                    RespuestaDeCrear(
                        response.code,
                        response.cuerpoOVacioSiEsDelCamino(),
                        response.header("content-type"),
                        response.header("ngrok-error-code"),
                        response.header("X-Correlation-ID"),
                    )
                }
            } ?: return OrderResolution.AuthExpired
            val (code, body) = respuesta
            if (niegaSuSucursal(code, body, payment)) return OrderResolution.AuthExpired

            if (code in 200..299 && !CortesiaPersistida.confirmada(orderRequestJson, body)) {
                return OrderResolution.PermanentFailure(CortesiaPersistida.AVISO)
            }
            classifyOrderCreation(code, body, respuesta.contentType, respuesta.ngrokError, respuesta.correlationId).also {
                if (it is OrderResolution.Ready) {
                    Log.d(TAG, "✅ Recreated order for queued payment ${payment.id}: ${it.orderId}")
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (e: com.avoqado.pos.core.data.network.SesionSinRenovar) {
            OrderResolution.AuthExpired
        } catch (e: com.avoqado.pos.core.data.network.SesionCambiada) {
            OrderResolution.AuthExpired // D67 (Codex r3): no salió con la sesión de otra persona; sin gastar intentos
        } catch (e: java.io.IOException) {
            OrderResolution.SinRespuesta // D67: un corte de red no gasta reintentos
        } catch (e: Exception) {
            OrderResolution.RetryableFailure(e.message ?: "Error recreando orden")
        }
    }

    private fun extractOrderId(body: String): String? = Companion.extractOrderId(body)

    /** hz:7790b122:D2 (Codex r2 #3): un 408/429 ya dice lo que es sin su cuerpo; si la red se corta al leerlo, sigue siendo del camino. */
    private fun okhttp3.Response.cuerpoOVacioSiEsDelCamino(): String =
        try { body?.string() ?: "" } catch (e: java.io.IOException) { if (code == 408 || code == 429) "" else throw e }

    @androidx.annotation.VisibleForTesting
    internal suspend fun handleSyncResult(
        payment: PendingPaymentEntity,
        code: Int,
        body: String,
        contentType: String? = null,
        ngrokError: String? = null,
        aliasComprobado: Pair<String,String>? = null,
        /** hz:7790b122:D3: ¿la respuesta trae `X-Correlation-ID`? El SERVIDOR la pone en CADA respuesta (D14); un intermediario no. */
        deNuestraApi: Boolean = true,
    ): Boolean {
        return when {
            code in 200..299 -> {
                val evaluation = ConciliacionDelCobro.evaluar(payment.q15CaptureJson, payment.venueId, payment.id,
                    if (payment.paymentType == "FAST") CanalDelCobro.FAST else CanalDelCobro.ORDER, body, aliasComprobado,
                    // Q16: la orden nació en la cola desde el pedido de esta fila (`resolveMissingOrderId`, o la que adoptó
                    // la recuperación). Se decide con la captura: la adopción ya le escribió `orderId` a la fila (Codex P1-4).
                    ordenNacidaEnLaCola = nacioSinOrden(payment),
                    // Redondeo de efectivo: contra la FILA FINAL (importe y ajuste ya corregidos); la captura queda para auditoría.
                    redondeoFirmadoCents = payment.cashRoundingCents, importeFinalCents = payment.amountCents)
                try {
                    check(dao.registrarResultadoQ15(payment.venueId, payment.id, evaluation.aplicado,
                        evaluation.motivo, evaluation.resultadoJson, System.currentTimeMillis()) == 1) { "No se pudo conservar el resultado del cobro" }
                    // D22: confirmado y guardado: Ventas e Informes de esta sucursal se recargan solos.
                    if (evaluation.aplicado) {
                        avisosDeVentas.subio(payment.venueId)
                        com.avoqado.pos.tables.domain.cobroEnOtraCuenta(body)?.let { mesas?.avisarAlPlano(it) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    // Codex N3: el respaldo deja la fila PENDIENTE con su marca en una sola escritura (no SYNCING).
                    runCatching { dao.registrarResultadoQ15(payment.venueId,payment.id,false,ConciliacionDelCobro.RESULTADO_NO_COMPROBADO,null,System.currentTimeMillis()) }
                    Log.e(TAG,"No se pudo conservar el resultado; el cobro sigue guardado",e)
                    return true
                }
                !evaluation.aplicado // Unknown identity holds this UUID (and, desde la adenda Q16, sólo a las filas de su orden); applied never replays.
            }
            code == 401 || niegaSuSucursal(code, body, payment) -> {
                // Auth expired — don't burn retries, stop batch
                Log.w(TAG, "⚠️ Auth expired — pausing sync, payment ${payment.id} stays PENDING")
                dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
                true  // STOP batch
            }
            code == 409 && codigoDelCuerpo(body) == ConciliacionDelCobro.PRICE_PROOF_PENDING -> {
                try { check(dao.registrarResultadoQ15(payment.venueId, payment.id, false,
                    ConciliacionDelCobro.PRICE_PROOF_PENDING, null, System.currentTimeMillis()) == 1) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { Log.e(TAG, "No se pudo conservar la espera de precio", error) }
                true
            }
            // 🔴 El servidor está CERRANDO el turno de este cobro (efectivo sin red en el turno correcto): dura milisegundos. Se
            // queda PENDIENTE sin gastar un reintento —diez cierres seguidos no pueden mandar un efectivo a cuarentena— y la
            // fila se detiene (FIFO). Es el mismo código que el cajón ya trata como transitorio.
            code == 409 && codigoDelCuerpo(body) == CODIGO_CIERRE_EN_PROCESO -> {
                Log.w(TAG, "⏸️ Payment ${payment.id}: el servidor está cerrando su turno ($CODIGO_CIERRE_EN_PROCESO); sigue PENDIENTE sin gastar reintento")
                dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
                true
            }
            code == 409 -> {
                // 🔴 Un 409 NO afirma que el cobro haya quedado registrado.
                //
                // Se daba por hecho que 409 == "duplicado, ya lo tengo" y se marcaba SYNCED,
                // o sea que se BORRABA de la cola. Pero el reintento idempotente de verdad
                // responde 200 con el pago existente (`order.mobile.service.ts`, rama
                // `Reintento idempotente detectado`) — nunca 409. Los 409 que sí manda ese
                // endpoint significan lo contrario: `ORDER_PAYMENT_CONFLICT` es
                // "la cuenta cambió mientras se cobraba, NO lo registré, vuelve a intentar".
                // Marcarlo SYNCED perdía la venta con el efectivo ya en el cajón.
                //
                // Reintentar es seguro SIEMPRE: `idempotencyKey` = el id local del pago y
                // viaja idéntico en cada intento, así que el server deduplica por
                // [venueId, idempotencyKey]. O cae en el camino idempotente (200) o lo
                // registra bien. Agotados los reintentos cae a cuarentena VISIBLE, nunca
                // a un borrado silencioso.
                //
                // Es la misma lección del doble cobro con tarjeta: nunca concluir un
                // desenlace desde una respuesta que no lo afirma.
                Log.w(TAG, "⚠️ Payment ${payment.id} recibió 409 (no confirma registro) — se reintenta: $body")
                handleNetworkError(payment, "Conflicto al registrar el cobro; se reintentará")
                true  // corta el batch para preservar el FIFO
            }
            // 🔴 Un 4xx de un INTERMEDIARIO (portal cautivo, proxy de plaza,
            // túnel caído) no dice nada de la venta: es red, no negocio. Mandarlo
            // a cuarentena marcaba un cobro legítimo como fallido permanente.
            // hz:7790b122:D3: y un 4xx con JSON pero sin `X-Correlation-ID` tampoco lo contestó nuestra API (como al crear, D14).
            code in 400..499 && (OrderRepository.isTransient4xx(code, contentType, ngrokError, body) || !deNuestraApi) -> {
                handleNetworkError(payment, "Respuesta $code de la red, no del servidor de Avoqado", delCamino = true)
                // Codex r4 #5: como al recrear la orden, si agotó el tope del camino la fila ya quedó «por revisar» y la pasada sigue.
                payment.retryCount < MAX_RETRIES_DEL_CAMINO
            }
            code in 400..499 -> {
                // Rechazo de NEGOCIO de nuestra API — permanente, a cuarentena.
                Log.e(TAG, "❌ Payment ${payment.id} failed permanently: $code - $body")
                dao.updateStatusWithError(payment.id, PaymentSyncStatus.FAILED.name, "Error $code: $body")
                false
            }
            code >= 500 -> {
                // Server error — retryable
                handleNetworkError(payment, "Error del servidor ($code)")
                true
            }
            else -> {
                handleNetworkError(payment, "Código inesperado: $code")
                true
            }
        }
    }

    /** El `code` de negocio del cuerpo de un error (`{code}` o `{error:{code}}`), o `null`. Se lee la LLAVE, nunca el texto. */
    private fun codigoDelCuerpo(body: String): String? = runCatching {
        val value = json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
        val reason = value?.get("code") ?: (value?.get("error") as? kotlinx.serialization.json.JsonObject)?.get("code")
        (reason as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    }.getOrNull()

    /**
     * hz:7790b122:D2: dos topes. Un fallo del camino (408/429/4xx de un intermediario) va a revisión al llegar el TOTAL a
     * [MAX_RETRIES_DEL_CAMINO]; uno del SERVIDOR o de la red, a los [MAX_RETRIES] fallos del servidor (`fallosDelServidor`) o
     * con el total agotado. Antes compartían el total: tras 10 × 429, un solo 503 mandaba el efectivo a revisión.
     */
    private suspend fun handleNetworkError(payment: PendingPaymentEntity, error: String, delCamino: Boolean = false) {
        val agotado = payment.retryCount >= MAX_RETRIES_DEL_CAMINO || (!delCamino && payment.fallosDelServidor >= MAX_RETRIES)
        if (agotado) {
            Log.e(TAG, "❌ Payment ${payment.id} exceeded max retries — marking FAILED")
            dao.updateStatusWithError(payment.id, PaymentSyncStatus.FAILED.name, error)
        } else if (delCamino) {
            Log.w(TAG, "⚠️ Payment ${payment.id} retry ${payment.retryCount + 1}/$MAX_RETRIES_DEL_CAMINO (camino): $error")
            dao.incrementRetryDelCamino(payment.id, ahora())
        } else {
            Log.w(TAG, "⚠️ Payment ${payment.id} retry ${payment.fallosDelServidor + 1}/$MAX_RETRIES (servidor): $error")
            dao.incrementRetry(payment.id, ahora())
        }
    }

    /**
     * D67: un corte de red (sin red, conexión rechazada o cortada a media petición, o un cuerpo que no se terminó de leer)
     * gasta a lo más UN intento cada [VENTANA_DE_CORTES_MS]. Con internet a medias cada «volvió la red» (~10 s) gastaba uno y a
     * los 10 el efectivo ya cobrado iba a «por revisar» (J: 4 de 10 en 40 s); ahora eso pide ~30 min de cortes seguidos. Sin
     * tope, un cobro que SIEMPRE se corta trabaría la cola y el relevo para siempre (Codex r1 #1): a los 10 sigue yendo a «por
     * revisar» y suelta la cola. Viaja con su llave: reenviarlo no duplica.
     */
    private suspend fun sinRespuesta(payment: PendingPaymentEntity, error: String) {
        val desdeElUltimo = ahora() - (payment.lastRetryAt ?: 0)
        if (payment.retryCount > 0 && desdeElUltimo in 0 until VENTANA_DE_CORTES_MS) {
            Log.w(TAG, "⚠️ Corte de red al subir ${payment.id}: queda pendiente sin gastar otro intento ($error)")
            dao.updateStatus(payment.id, PaymentSyncStatus.PENDING.name)
        } else {
            handleNetworkError(payment, error)
        }
    }

    // MARK: - Count Refresh

    private fun startCountObservers() {
        pendingCountJob?.cancel()
        failedCountJob?.cancel()

        pendingCountJob = syncScope.launch {
            dao.getPendingCount().collect { _pendingCount.value = it }
        }
        failedCountJob = syncScope.launch {
            dao.getFailedCount().collect { _failedCount.value = it }
        }
    }
}
