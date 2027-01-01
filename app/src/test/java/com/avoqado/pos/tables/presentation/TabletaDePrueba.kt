package com.avoqado.pos.tables.presentation

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.FilaConSecuencia
import com.avoqado.pos.core.data.local.database.FilaSinResolver
import com.avoqado.pos.core.data.local.database.IntentSinResolver
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_ACKED
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_HELD
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_PENDING
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.local.database.SyncIntentPayload
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncIntentsRequest
import com.avoqado.pos.core.data.sync.SyncIntentsResponse
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.vincularCallFixtureQ16
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.payment.AlmacenEnMemoria
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.ApiFuenteDeVersiones
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.AppliedServiceCharge
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TableSyncCoordinator
import com.avoqado.pos.tables.data.TableWaiter
import com.avoqado.pos.tables.data.TablesResponse
import com.avoqado.pos.tables.data.coloresDeMesaEnMemoria
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal const val SUCURSAL = "v-separar"

internal fun json(texto: String): JsonObject = Json.parseToJsonElement(texto).jsonObject

// MARK: - La cuenta de las pruebas

/** «Mesa 4»: Tacos $120, Refresco $40 y Pozole $90, con 10 % de descuento (−$25.00) y 10 % de servicio (+$22.50) = $247.50. */
internal val TACOS = OrderDetailItem("i1", "p1", "Tacos", 1, 120.0, 120.0, parteCents = 11880)
internal val REFRESCO = OrderDetailItem("i2", "p2", "Refresco", 1, 40.0, 40.0, parteCents = 3960)
internal val POZOLE = OrderDetailItem("i3", "p3", "Pozole", 1, 90.0, 90.0, parteCents = 8910)

/** La cuenta «o1» como la contesta el SERVIDOR (los importes de la cabecera no cambian con [items]: es la lectura de ese momento). */
internal fun mesa4(vararg items: OrderDetailItem = arrayOf(TACOS, REFRESCO, POZOLE), total: Double = 247.5, version: Int = 3) = OrderDetail(
    id = "o1", orderNumber = "1001", status = "CONFIRMED", paymentStatus = "PENDING", subtotal = 250.0, total = total, covers = 3,
    discountAmount = 25.0, discounts = listOf(AppliedOrderDiscount("od1", "10 % de descuento", 25.0)),
    serviceChargeAmount = 22.5, serviceCharges = listOf(AppliedServiceCharge("sc1", name = "Servicio 10 %", amount = 22.5)),
    version = version, waiter = TableWaiter("mesero-1", "Mesero"), items = items.toList(),
    preBillBalance = Math.round(total * 100).toInt().let { PreBillBalance(it, 0, it) },
)

/** La mesa 4 del plano con la cuenta «o1». */
internal fun planoConMesa4(vararg cuentas: OpenCheckSummary = arrayOf(OpenCheckSummary("o1", "1001", covers = 3, total = 247.5, itemCount = 3,
    version = 3, waiterId = "mesero-1", waiterName = "Mesero"))) =
    listOf(DiningTable("m4", "4", status = if (cuentas.isEmpty()) "AVAILABLE" else "OCCUPIED", openOrders = cuentas.toList()))

// MARK: - El disco

/**
 * La cola en disco: guarda filas de verdad y corre las transacciones REALES del DAO (las compone la interfaz). Una transacción que truena
 * no deja nada, como en Room.
 */
internal class DiscoDeLaTablet(resto: SyncIntentDao = mockk(relaxed = true)) : SyncIntentDao by resto {
    private val enDisco = MutableStateFlow<List<SyncIntentEntity>>(emptyList())
    val filas: List<SyncIntentEntity> get() = enDisco.value.sortedBy { it.seq }
    val guardado = ConcurrentHashMap<String, CachedPayloadEntity>()
    /** La app murió (o se llenó el disco) justo entre la fila y la tarjeta del plano. */
    @Volatile var muereAlGuardarLaTarjeta = false
    /** Lo que pasa justo antes de que una fila deje de estar por subir: ahí cabe una respuesta que venía en camino. */
    @Volatile var alResolver: () -> Unit = {}
    /** Lo que tarda el disco en decir los tipos elegidos. */
    @Volatile var antesDeLeerLosTipos: suspend () -> Unit = {}
    /** Lo que tarda el disco en escribir una fila de la cola. */
    @Volatile var antesDeEscribir: suspend () -> Unit = {}
    /** El disco se llenó: nada nuevo se puede escribir en la cola. */
    @Volatile var lleno = false
    /** La app ya murió: la respuesta que venía en camino no alcanza a soltar su fila. */
    @Volatile var apagado = false
    /** La cola no se puede leer (escribir sí): nunca quiere decir «no hay nada». */
    @Volatile var ilegible = false
    private val ultima = AtomicLong()

    private fun de(venueId: String, vararg estados: String) = filas.filter { it.venueId == venueId && it.status in estados }
    private fun leer() { if (ilegible) error("El disco no se puede leer") }
    private fun cambiar(id: String, cambio: (SyncIntentEntity) -> SyncIntentEntity) =
        enDisco.update { todas -> todas.map { if (it.id == id) cambio(it) else it } }

    override suspend fun findById(id: String) = filas.firstOrNull { it.id == id }
    override suspend fun findForVenue(venueId: String, id: String) = filas.firstOrNull { it.id == id && it.venueId == venueId }
    override suspend fun seedSequenceState() = Unit
    override suspend fun sequenceState(): Long? = ultima.get()
    override suspend fun maxSeq(): Long = filas.maxOfOrNull { it.seq } ?: 0L
    override suspend fun advanceSequenceState(floor: Long): Int { ultima.updateAndGet { maxOf(it, floor) }; return 1 }
    override suspend fun insertSqlQ16(entity: SyncIntentEntity): Long {
        if (lleno) error("El disco se llenó")
        if (filas.any { it.id == entity.id }) return -1L
        enDisco.update { it + entity }
        return entity.seq
    }
    override suspend fun insert(entity: SyncIntentEntity): Long = super<SyncIntentDao>.insert(entity)
    override suspend fun insertWithNextSeq(entity: SyncIntentEntity): Long = super<SyncIntentDao>.insertWithNextSeq(entity)
    override suspend fun insertWithNextSeqTransactionQ16(entity: SyncIntentEntity): Long { antesDeEscribir()
        return enUnaTransaccion { super<SyncIntentDao>.insertWithNextSeqTransactionQ16(entity) } }
    override suspend fun insertWithNextSeqYTarjeta(entity: SyncIntentEntity, tarjeta: CachedPayloadEntity): Long =
        enUnaTransaccion { super<SyncIntentDao>.insertWithNextSeqYTarjeta(entity, tarjeta) }
    override suspend fun insertPreparationWithNextSeq(entity: SyncIntentEntity, snapshots: List<CachedPayloadEntity>): Long =
        enUnaTransaccion { super<SyncIntentDao>.insertPreparationWithNextSeq(entity, snapshots) }
    override suspend fun savePreparationSnapshots(snapshots: List<CachedPayloadEntity>) {
        if (muereAlGuardarLaTarjeta) error("El disco se llenó")
        snapshots.forEach { guardado[it.cacheKey] = it }
    }
    override suspend fun resolverCobroQ15(id: String, venueId: String, sentSeq: Long, status: String, errorCode: String?, message: String?,
        resultJson: String?, motivo: String?, economicJson: String?, ahora: Long) =
        super<SyncIntentDao>.resolverCobroQ15(id, venueId, sentSeq, status, errorCode, message, resultJson, motivo, economicJson, ahora)
    override suspend fun registrarResultadoQ15(venueId: String, id: String, motivo: String?, resultadoJson: String?, ahora: Long): Int = 1
    override suspend fun retenerIntentQ15(venueId: String, id: String, motivo: String, ahora: Long): Int { cambiar(id) { it.copy(q15Reason = motivo) }; return 1 }
    override suspend fun resolve(id: String, status: String, errorCode: String?, message: String?, resultJson: String?) {
        alResolver()
        cambiar(id) { it.copy(status = status, errorCode = errorCode, message = message, resultJson = resultJson) }
    }

    private inline fun enUnaTransaccion(escribir: () -> Long): Long {
        val antes = enDisco.value
        val guardadoAntes = guardado.toMap()
        return try { escribir() } catch (e: Throwable) {
            enDisco.value = antes
            guardado.clear(); guardado.putAll(guardadoAntes)
            throw e
        }
    }

    override suspend fun sinResolver(venueId: String): List<IntentSinResolver> { leer()
        return de(venueId, STATUS_PENDING, STATUS_HELD, STATUS_REJECTED).map { IntentSinResolver(it.type, it.status, it.payloadJson) } }
    override suspend fun filasSinResolver(venueId: String): List<FilaSinResolver> { leer()
        return de(venueId, STATUS_PENDING, STATUS_HELD, STATUS_REJECTED).map { FilaSinResolver(it.id, it.type, it.status, it.payloadJson, it.q15Reason, it.seq) } }
    override suspend fun filasDesde(venueId: String, desde: Long): List<FilaConSecuencia> { leer()
        return filas.filter { it.venueId == venueId && (it.seq > desde || it.status in setOf(STATUS_PENDING, STATUS_HELD, STATUS_REJECTED)) }
            .map { FilaConSecuencia(it.id, it.type, it.status, it.seq, it.payloadJson) } }
    override suspend fun cambiosDeTipo(venueId: String): List<FilaConSecuencia> { leer(); antesDeLeerLosTipos()
        return de(venueId, STATUS_PENDING, STATUS_HELD, STATUS_ACKED).filter { it.type == "UPDATE_DETAILS" &&
            listOf("orderType", "notes", "customerGroupId").any { campo -> "\"$campo\"" in it.payloadJson } }
            .map { FilaConSecuencia(it.id, it.type, it.status, it.seq, it.payloadJson) } }
    override suspend fun canceladasYSeparadas(venueId: String): List<IntentSinResolver> =
        filas.filter { it.venueId == venueId && it.status != STATUS_REJECTED && it.type in setOf("CANCEL_ORDER", "SPLIT_ORDER", "SPLIT_BY_SEAT") }
            .map { IntentSinResolver(it.type, it.status, it.payloadJson) }
    override suspend fun pendingFifo(venueId: String, limit: Int) = de(venueId, STATUS_PENDING, STATUS_HELD).take(limit)
    override suspend fun pendingFifoLane(venueId: String, preparationLane: Boolean, limit: Int, despuesDe: Long) =
        de(venueId, STATUS_PENDING, STATUS_HELD).filter { (it.type == "KDS_ITEM_PROGRESS") == preparationLane && it.seq > despuesDe }.take(limit)
    override suspend fun soltar(id: String): Int = if (!apagado && findById(id)?.status == STATUS_HELD) { cambiar(id) { it.copy(status = STATUS_PENDING) }; 1 } else 0
    override suspend fun descartar(id: String): Int {
        val estaba = findById(id)?.status in setOf(STATUS_PENDING, STATUS_HELD)
        if (estaba) enDisco.update { todas -> todas.filterNot { it.id == id } }
        return if (estaba) 1 else 0
    }
    override suspend fun soltarRetenidos(): Int = de(SUCURSAL, STATUS_HELD).onEach { fila -> cambiar(fila.id) { it.copy(status = STATUS_PENDING) } }.size
    override suspend fun pendingCount(venueId: String): Int = de(venueId, STATUS_PENDING).size
    override suspend fun heldCount(venueId: String): Int = de(venueId, STATUS_HELD).size
    override suspend fun porSubirDe(venueId: String, staffId: String): Int = de(venueId, STATUS_PENDING, STATUS_HELD).count { it.staffId == staffId }
    override suspend fun rejectedCount(venueId: String): Int = de(venueId, STATUS_REJECTED).size
    override suspend fun rejectedIntents(venueId: String) = de(venueId, STATUS_REJECTED)
    override suspend fun dismiss(id: String) = enDisco.update { todas -> todas.filterNot { it.id == id } }
    override suspend fun pendingPayloads(venueId: String, type: String) =
        de(venueId, STATUS_PENDING).filter { it.type == type }.map { SyncIntentPayload(it.payloadJson, it.createdAt, it.id, it.q15Reason) }
    override fun observarEstado(id: String): Flow<String?> = enDisco.map { todas -> todas.firstOrNull { it.id == id }?.status }.distinctUntilChanged()
    override suspend fun preparationStatusesSql(venueId: String, ids: List<String>) = filas.filter { it.venueId == venueId && it.id in ids }
    override suspend fun preparationStatuses(venueId: String, ids: List<String>) = super<SyncIntentDao>.preparationStatuses(venueId, ids)
}

/** `cached_payloads` del mismo disco: el plano guardado, que `savePreparationSnapshots` escribe junto con su fila. */
internal class GuardadoDeLaTablet(private val disco: DiscoDeLaTablet, resto: CachedPayloadDao = mockk(relaxed = true)) : CachedPayloadDao by resto {
    override suspend fun get(cacheKey: String): CachedPayloadEntity? = disco.guardado[cacheKey]
    override suspend fun upsert(entity: CachedPayloadEntity) { disco.guardado[entity.cacheKey] = entity }
    override suspend fun delete(cacheKey: String) { disco.guardado.remove(cacheKey) }
}

// MARK: - La tablet

/**
 * hz:14c40593:D4 · La tablet de «Separar cuenta»: pantalla, sesión, borradores, repositorio y cola REALES; sólo el SERVIDOR y el disco son
 * de prueba. [encender] otra vez es cerrar y volver a abrir la app: lo que estaba en memoria se fue y el disco sigue.
 *
 * [api] es estricta: una petición que la prueba no contesta no pasa por buena.
 */
internal class TabletaDePrueba {
    /** El hilo principal de la prueba (su `MainDispatcherRule`): en él vive la pantalla. */
    val hilo = StandardTestDispatcher()
    private val carpeta: File = Files.createTempDirectory("separar").toFile()
    val disco = DiscoDeLaTablet()
    private val guardado = GuardadoDeLaTablet(disco)
    val conRed = MutableStateFlow(true)
    val api = mockk<ApiService>()
    /** Lo que el SERVIDOR contesta al leer cada cuenta y el plano (con red). */
    val cuentas = ConcurrentHashMap<String, OrderDetail>()
    /** Cuántas veces se le pidió una cuenta al SERVIDOR. */
    val lecturas = AtomicInteger()
    /** Cuántas veces se pidió el plano: es lo último que hace la app con cada respuesta de la cola. Pedido no es pintado: [planoAlDia]. */
    val planos = AtomicInteger()
    /** Ya se pidió el plano [veces] veces y el último ya se pintó: entre una cosa y otra se sigue viendo el de antes (hz:ae1ef5f1:D9). */
    fun planoAlDia(veces: Int): Boolean = planos.get() >= veces && !repo.isLoading.value
    @Volatile var plano: List<DiningTable> = planoConMesa4()
    /** Uno solo para la pantalla, el repositorio y la cola, como en la app: la cola revisa que quien guarda siga siendo quien está. */
    val storage = coloresDeMesaEnMemoria()
    private val red = mockk<ConnectivityMonitor>(relaxed = true)
    private val cajon = mockk<CashDrawerRepository>(relaxed = true)
    private val contexto = mockk<Context>(relaxed = true)
    private val catalogo = mockk<ProductsRepository>(relaxed = true)
    private val cobrosLocales = mockk<CobrosLocalesDeLaCuenta>()
    /** Un cobro de la cuenta espera en OTRA cola (cobros, tarjeta o tarjeta de regalo); null = esa cola no se puede leer. */
    @Volatile var cobroEnOtraCola: Boolean? = false
    /** Lo que tarda esa cola: cada lectura de la cuenta a la vista toma la primera puerta y espera a que la prueba la abra. */
    val puertas = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    /** Quien imprime en cocina: lo que manda «¡MARCHAR!». */
    val cocina = mockk<ComandaDispatcher>(relaxed = true)
    /** La impresora de «Volver a imprimir comanda»: siempre imprime. */
    val impresora = mockk<ComandaPrinter>(relaxed = true).also { coEvery { it.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns ComandaPrinter.Result(1, 1, 0, null) }
    val impresoras = mockk<PrinterService>(relaxed = true).also { every { it.getDefaultPrinter(PrinterRole.KITCHEN) } returns
        SavedPrinter(id = "pr1", name = "Cocina", connectionType = "wifi", address = "192.168.1.50", port = 9100, roles = listOf(PrinterRole.KITCHEN.value)) }
    /** Las estaciones de cocina de la sucursal. Vacío: todo a la impresora de cocina. */
    var estaciones = PrintConfig()
    /** Los pagos que el MESERO dejó preparados en la cuenta, los cambios sin entregar y, si la prueba los pone, la cola de COBROS y los tiempos. */
    @Volatile var pagosPreparados: PreparacionDeMesa? = null
    /** Lo que el cobro deja guardado de cada cuenta (su propina sin cobrar), en el disco: sigue al volver a abrir la app. */
    val preparaciones = ConcurrentHashMap<String, PreparacionDeMesa>()
    val cambios = AvisosDeCambioDeMesa()
    var colaDeCobros: CashPaymentRepository? = null
    var tiempos: KitchenPreparationRepository? = null
    /** hz:3d4be3d8:D3: el descuento automático del catálogo; y el piloto de mesas sin red, que cobra con las [fotos] de las del SERVIDOR. */
    var ponAutomaticos: com.avoqado.pos.pos.domain.PonAutomaticos? = null
    var piloto = false
    private val trabajos = mutableListOf<Job>()
    /** Los saldos guardados del piloto sin red; sin ninguno, la cola se comporta como en un negocio que no lo tiene. */
    val fotos = com.avoqado.pos.core.data.sync.FotosDeMesas(File(carpeta, "fotos"))
    private val colas = mutableListOf<SyncOutbox>()
    private val pantallas = mutableListOf<ViewModel>()
    private val pantallaDelCliente = lazy { CustomerDisplayState() } // vive en el hilo principal, que aquí todavía no existe

    lateinit var sesion: TableSession private set
    lateinit var cola: SyncOutbox private set
    lateinit var repo: TableServiceRepository private set
    val borradores = TableRoundDraftStore(File(carpeta, "table-round-drafts"))

    init {
        vincularCallFixtureQ16(api)
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "00000000-0000-4000-8000-000000000001" // con otra cosa, la llave del toque no viaja en línea
        every { contexto.filesDir } returns carpeta
        every { contexto.getSharedPreferences(any(), any()) } returns prefs
        every { storage.venueId } returns SUCURSAL
        every { storage.userId } returns "mesero-1"
        every { storage.userRole } returns "WAITER" // con sus permisos de fábrica: sin `tables:update` no se encola «liberar mesa»
        every { storage.isLoggedIn } returns true
        every { storage.avisoSinVentasDe(any()) } returns null
        every { storage.leerPreparacionDeMesa(any(), any()) } answers { preparaciones[secondArg<String>()] ?: pagosPreparados }
        every { storage.guardarPreparacionDeMesa(SUCURSAL, any(), any(), any(), any()) } answers {
            val (cuenta, vista) = secondArg<String>() to thirdArg<Long?>()
            (preparaciones[cuenta]?.revision == vista).also { if (it) preparaciones[cuenta] = arg<PreparacionDeMesa>(3).copy(revision = (vista ?: 0) + 1) }
        }
        every { storage.olvidarPropinaSinCobrar(SUCURSAL, any()) } answers {
            preparaciones.computeIfPresent(secondArg()) { _, p -> if (p.pagos.isEmpty()) p.copy(propinaPendienteCents = 0) else p }
        }
        every { red.isConnected } returns conRed
        every { red.isServerReachable } returns conRed
        every { red.sinRespuesta } returns MutableStateFlow(false)
        every { catalogo.getProduct(any()) } returns null
        coEvery { cobrosLocales.hayPendiente(any(), any(), any(), any()) } coAnswers {
            if (secondArg<String>() == sesion.current()?.orderId) puertas.poll()?.await()
            cobroEnOtraCola ?: error("El disco no se puede leer")
        }
        coEvery { cajon.sincronizarCajonPrimero() } returns true
        coEvery { cajon.cajasQueEsperanSuApertura() } returns emptySet()
        coEvery { api.getOrderDetail(SUCURSAL, any()) } answers { val cual = secondArg<String>(); lecturas.incrementAndGet(); enLinea { OrderDetailResponse(order = cuentas[cual]) } }
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } answers { val cual = secondArg<String>(); enLinea { OrderDetailResponse(order = cuentas[cual]) } }
        coEvery { api.getTables(SUCURSAL, any()) } answers { planos.incrementAndGet(); enLinea { TablesResponse(data = plano) } }
        // Lo que el MESERO hace sin red no llega; con red, cada prueba dice qué contesta el SERVIDOR.
        coEvery { api.splitOrder(SUCURSAL, any(), any()) } answers { enLinea { error("La prueba no dijo qué contesta el SERVIDOR al separar") } }
        coEvery { api.splitOrderBySeat(SUCURSAL, any()) } answers { enLinea { error("La prueba no dijo qué contesta el SERVIDOR al dividir por puesto") } }
        coEvery { api.mergeOrders(SUCURSAL, any(), any()) } answers { enLinea { error("La prueba no dijo qué contesta el SERVIDOR al juntar") } }
        coEvery { api.addOrderItems(SUCURSAL, any(), any()) } answers { enLinea { error("La prueba no dijo qué contesta el SERVIDOR a la ronda") } }
        encender()
    }

    /** Sin red ninguna petición llega. */
    fun <T> enLinea(respuesta: () -> T): T = if (conRed.value) respuesta() else throw UnknownHostException("sin red")

    /** Abre la app: memoria nueva sobre el mismo disco. */
    fun encender() {
        apagarProcesos()
        sesion = TableSession()
        cola = SyncOutbox(disco, api, red, storage, cajon, contexto, guardado, sesion, fotos = fotos)
        val trabajo = SupervisorJob().also { trabajos += it }
        cola.usarContextoDeSincronizacion(Dispatchers.IO + trabajo)
        colas += cola
        repo = TableServiceRepository(api, PayloadCache(guardado), cola, sesion, RoleManager(storage), borradores, storage)
        TableSyncCoordinator(cola, sesion, repo, storage, disco).start() // al abrir la app, antes de cualquier mesa
    }

    /** Los borradores como los dejaba la versión que no anotaba qué tipo se había leído. */
    fun borradoresDeLaVersionAnterior() = File(carpeta, "table-round-drafts").listFiles().orEmpty().forEach {
        it.writeText(it.readText().replace(Regex("\"tipoVisto\":\\{[^}]*\\}"), "\"tipoVisto\":null"))
    }

    /** Los de la versión que todavía no sabía de grupos: ni la cuenta dice el suyo, ni los productos a qué hora se agregaron (hz:2eb4740a:D14). */
    fun borradoresDeAntesDeLosGrupos() = File(carpeta, "table-round-drafts").listFiles().orEmpty().forEach { archivo ->
        fun sinGrupos(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject(e.filterKeys { it !in setOf("grupo", "customerGroup", "automaticosQuitados") }
                .filterNot { (campo, valor) -> campo == "agregadoEn" && "automatico" in e && valor is JsonPrimitive }.mapValues { sinGrupos(it.value) })
            is JsonArray -> JsonArray(e.map(::sinGrupos))
            else -> e
        }
        archivo.writeText(sinGrupos(json(archivo.readText())).toString())
    }

    /** El aparato sin espacio: mientras corre [bloque], ningún borrador se puede escribir. */
    fun sinEspacioParaBorradores(bloque: () -> Unit) {
        val dir = File(carpeta, "table-round-drafts")
        check(dir.setWritable(false))
        try { bloque() } finally { dir.setWritable(true) }
    }

    fun abrir(cuenta: TableSession.Active) { sesion.start(cuenta) }

    /** La sesión de «Mesa 4» con la cuenta «o1» del SERVIDOR. */
    fun abrirMesa4() = abrir(TableSession.Active("m4", "4", "Salón", "o1", "1001", 3, 24750, TableSession.Mode.ORDERING))

    fun pantalla(): TableOrderViewModel {
        val impresion = mockk<PrintConfigRepository>(relaxed = true)
        every { impresion.getCurrentConfig() } answers { estaciones }
        return TableOrderViewModel(repo, sesion, impresion, impresora, impresoras, storage, cola, catalogo,
            red, mockk(relaxed = true), cocina, mockk(relaxed = true), draftStore = borradores, cobrosLocales = cobrosLocales,
            efectivoEnColaDeCobros = colaDeCobros, avisosDeCambio = cambios, preparacion = tiempos, ponAutomaticos = ponAutomaticos,
            fotos = fotos.takeIf { piloto }, planManager = mockk { every { concedidaPorAvoqado(TableOrderViewModel.CODIGO_PILOTO_SIN_RED) } returns piloto }).also {
            // Con `Dispatchers.IO` este disco en memoria a veces contesta antes de que la pantalla alcance a suspenderse: se salta la fila y pasa
            // a la cuenta nueva con la relectura de la anterior sin empezar, que luego deja «cargando» prendido para siempre. En la app no
            // pasa (`Main.immediate` la empieza en el acto); aquí la lectura se forma detrás de ella.
            it.discoParaFusionar = hilo
            pantallas += it
        }
    }

    /** El plano de las mesas, sobre la misma sesión, cola y repositorio. */
    fun planoDeMesas(hub: LanHubService = mockk(relaxed = true)) = TablesViewModel(repo, mockk(relaxed = true), sesion, mockk(relaxed = true), storage, cola, hub,
        FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), RoleManager(storage), mockk<ApiFuenteDeVersiones>(relaxed = true),
        mockk(relaxed = true), efectivoEnColaDeCobros = colaDeCobros, draftStore = borradores).also { pantallas += it }

    /** El cobro que abre «Pagar», sin estrellas ni propina: la misma sesión, la misma red y la misma cola de Mesas. La de COBROS, vacía. */
    fun cobro(): PaymentFlowViewModel {
        val ajustes = mockk<TpvSettingsRepository> {
            every { cashRoundingMode } returns MutableStateFlow(null)
            every { getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        }
        return PaymentFlowViewModel(
            tableSession = sesion, syncOutbox = cola, orderRepository = mockk(relaxed = true),
            cashPaymentRepository = CashPaymentRepository(storage, mockk(relaxed = true) { coEvery { findForVenue(any(), any()) } returns null }),
            tenderTypeRepository = mockk(relaxed = true) { every { tenderTypes } returns MutableStateFlow(emptyList()) },
            terminalPaymentService = mockk(relaxed = true) {
                every { pendienteDeLaVenta(any()) } returns null
                coEvery { fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
            },
            tpvSettingsRepository = ajustes, paymentSyncService = mockk(relaxed = true), cashDrawerRepository = cajon,
            kdsRepository = mockk(relaxed = true), kdsOrderBus = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = storage, comandaDispatcher = cocina, comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true), customerDisplay = pantallaDelCliente.value,
            areaTicketRepository = mockk(relaxed = true) { every { session.current() } returns null },
            cancelacionDeCobro = mockk(relaxed = true), savedStateHandle = SavedStateHandle(), connectivityMonitor = red,
            tableServiceRepository = repo, avisosDeCambio = cambios,
        ).also { pantallas += it }
    }

    // MARK: La cola

    suspend fun encolar(tipo: String, payload: String, id: String = "$tipo-${disco.filas.size}", retenido: Boolean = false): String {
        // «Liberar» un tiempo guarda su avance de cocina en la misma escritura, a nombre de quien lo tocó.
        val avance = if (tipo == "KDS_ITEM_PROGRESS") listOf(CachedPayloadEntity("preparation:$SUCURSAL:$id", SUCURSAL, "{}", 1L)) else null
        return cola.enqueue(SUCURSAL, tipo, json(payload), id = id, retenido = retenido, preparationSnapshots = avance,
            expectedActorStaffId = avance?.let { storage.userId })
    }

    /** La cola sube de verdad y el SERVIDOR contesta cada fila con [contesta]; con null la deja esperando (RETRY). */
    fun sincronizar(contesta: (tipo: String, payload: JsonObject) -> SyncAck?) {
        coEvery { api.syncIntents(SUCURSAL, any(), any()) } answers {
            val filas = secondArg<SyncIntentsRequest>().intents
            enLinea { SyncIntentsResponse(data = filas.map { (contesta(it.type, it.payload) ?: SyncAck("", "RETRY")).copy(id = it.id) }) }
        }
        conRed.value = true
        cola.stop() // ya andando, `start` no vuelve a mandar lo que quedó esperando (la app espera 15 s)
        cola.start(SUCURSAL)
    }

    /** Las filas de la cola en su orden: «TIPO ESTADO». */
    fun enLaCola(): List<String> = disco.filas.map { "${it.type} ${it.status}" }
    fun payload(tipo: String): JsonObject = json(disco.filas.last { it.type == tipo }.payloadJson)

    // MARK: Apagar

    private fun apagarProcesos() {
        // Lo que la pantalla dejó en disco regresa a su hilo: se espera a que termine antes de que la prueba lo suelte.
        val cerrando = pantallas.map { it.viewModelScope.coroutineContext.job.apply { cancel() } }
        val leyendo = pantallas.mapNotNull { (it as? TableOrderViewModel)?.leyendoParaCocina } // no es hija de la pantalla
        pantallas.clear()
        hilo.scheduler.esperarHasta("cerrar la pantalla") { (cerrando + leyendo).all { it.isCompleted } }
        colas.forEach { it.stop() }
        colas.clear()
        runBlocking { trabajos.forEach { it.cancelAndJoin() } }
        trabajos.clear()
    }

    fun apagar() { if (pantallaDelCliente.isInitialized()) pantallaDelCliente.value.idle(); apagarProcesos(); carpeta.deleteRecursively() }
}

/**
 * La cola y el repositorio trabajan de verdad en `Dispatchers.IO`: la pantalla se bombea hasta que [listo] (o truena a los 10 s diciendo
 * [que]). No avanza el reloj de la prueba: ningún plazo de la app se vence por esperar aquí.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.esperarHasta(que: String, listo: () -> Boolean) = testScheduler.esperarHasta(que, listo)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestCoroutineScheduler.esperarHasta(que: String, listo: () -> Boolean) {
    val limite = System.nanoTime() + 10_000_000_000L
    while (true) {
        runCurrent()
        if (listo()) return
        check(System.nanoTime() < limite) { "No pasó: $que" }
        Thread.sleep(2)
    }
}
