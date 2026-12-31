package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.model.PaymentMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.ColaDelCobro
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.SincronizacionDelCobro
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import com.avoqado.pos.cashdrawer.*
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.payment.domain.*
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.core.data.sync.*
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.util.ConnectivityMonitor
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import io.mockk.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertFalse

/** H2/H3: real VM + cash repository/drawer and outbox serialization/replay. */
@OptIn(ExperimentalCoroutinesApi::class)
class H2H3TenderCaptureTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val secureStorageForRepository = mockk<SecureStorage>(relaxed = true)
    private val sql = mockk<PendingPaymentDao>(relaxed = true)
    // Los defaults suspendidos son reales: callOriginal de MockK puede perder la espera de un retorno Unit.
    private val dao = object : PendingPaymentDao by sql {
        override suspend fun insert(payment: PendingPaymentEntity, antesDelInsert: (() -> Unit)?) =
            super<PendingPaymentDao>.insert(payment, antesDelInsert)
        override suspend fun insertTransactionQ16(payment: PendingPaymentEntity, antesDelInsert: (() -> Unit)?) =
            super<PendingPaymentDao>.insertTransactionQ16(payment, antesDelInsert)
        override suspend fun insertRaw(payment: PendingPaymentEntity) = super<PendingPaymentDao>.insertRaw(payment)
    }
    private val rows = linkedMapOf<String, PendingPaymentEntity>()
    private val writes = mutableListOf<PendingPaymentEntity>()
    private val pendingWritten = CompletableDeferred<Unit>()
    private val compuertasPropias = mutableListOf<CompletableDeferred<Unit>>()
    // Rediseño r9: la salida de `EN_VUELO` anota el cajón (el mismo cajón de verdad que el ViewModel usaba antes).
    private val salida by lazy { com.avoqado.pos.payment.data.SalidaDelApartado(dao, drawerDao, secureStorageForRepository) }
    private val cashPaymentRepository by lazy { CashPaymentRepository(secureStorageForRepository, dao, salida) }
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    /**
     * Task 16: la puerta de la caja. Por default deja pasar y la gaveta se lee como antes (del cajón); cada prueba de la puerta la
     * cambia.
     */
    private val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro>().also { p ->
        coEvery { p.revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(null, com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa)
        coEvery { p.sesionDelCobro(any()) } coAnswers { cashDrawerRepository.getOpenSession()?.id?.takeIf { it.isNotBlank() } }
        coEvery { p.efectivoAntesDeAbrir() } returns null
        every { p.imprimeAlAbrir() } returns false
    }
    private val kdsRepository = mockk<KDSRepository>(relaxed = true)
    private val kdsOrderBus = mockk<KDSOrderBus>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val secureStorage = secureStorageForRepository
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val estadoEnCola = MutableStateFlow<String?>("PENDING")

    private val tableSession = TableSession()
    private val intentDao = mockk<SyncIntentDao>(relaxed = true)
    private val api = mockk<ApiService>(relaxed = true)
    init { com.avoqado.pos.core.data.sync.vincularCallFixtureQ16(api) }
    private val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
    private val online = MutableStateFlow(false)
    private val intents = CopyOnWriteArrayList<SyncIntentEntity>()
    private val replayRequests = CopyOnWriteArrayList<SyncIntentsRequest>()
    private lateinit var outbox: SyncOutbox
    private val temporary = Files.createTempDirectory("h2-h3-").toFile()
    private val drawerDao = FakeCashDrawerDao()
    private val drawerPushes = CopyOnWriteArrayList<okhttp3.Request>()
    private var drawerStarted = false
    private var drawerFinished = CompletableDeferred<Unit>()
    private lateinit var customerDisplay: com.avoqado.pos.customerdisplay.CustomerDisplayState
    private lateinit var viewModel: PaymentFlowViewModel

    private fun otroImporte(cents: Int = 10_000) = CartState(
        items = listOf(CartItem(id = "linea", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = cents)),
    )

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
        coEvery { sql.insertRawSqlQ16(any()) } coAnswers {
            val row = firstArg<PendingPaymentEntity>()
            rows[row.id] = row
            writes += row
            if (row.syncStatus == "PENDING") pendingWritten.complete(Unit)
        }
        coEvery { sql.borrarSiEnVuelo(any()) } coAnswers {
            val id = firstArg<String>()
            if (rows[id]?.syncStatus == "EN_VUELO") { rows.remove(id); 1 } else 0
        }
        every { sql.observarEstado(any()) } answers { flowOf(rows[firstArg<String>()]?.syncStatus) }
        coEvery { sql.findByIdQ15(any()) } coAnswers { rows[firstArg<String>()] }
        coEvery { sql.findForVenue(any(), any()) } coAnswers {
            rows[secondArg<String>()]?.takeIf { it.venueId == firstArg<String>() }
        }
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } returns Result.failure(IOException("sin red"))
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any(), tarjetaPorConfirmar = any()) } returns Result.failure(IOException("sin red"))
        coEvery { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), tarjetaPorConfirmar = any()) } returns Result.failure(IOException("sin red"))
        val client = mockk<okhttp3.OkHttpClient>()
        every { client.newCall(any()) } answers {
            val request = firstArg<okhttp3.Request>()
            drawerPushes += request
            llamadaFalsa {
                every { execute() } returns okhttp3.Response.Builder().request(request)
                    .protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{}".toResponseBody()).build()
            }
        }
        val realDrawer = CashDrawerRepository(drawerDao, secureStorage, client, sinCobrosEnCola(), conectividadDePrueba())
        drawerDao.sessions["drawer-A"] = sesionLocal("drawer-A", openedAt = 1L)
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } coAnswers {
            drawerStarted = true
            try { realDrawer.addCashSale(firstArg(), secondArg(), arg(2), arg(3), arg(4), arg(5), arg(6), arg(7)) }
            finally { drawerFinished.complete(Unit) }
        }
        coEvery { kdsRepository.createOrder(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { kdsOrderBus.publish(any()) } returns Unit
        every { secureStorage.userId } returns "user-456"
        every { secureStorage.venueId } returns "venue-1"
        every { areaTicketRepository.session.current() } returns null

        val context = mockk<android.content.Context>(relaxed = true)
        val preferences = mockk<android.content.SharedPreferences>(relaxed = true)
        every { preferences.getString(any(), any()) } returns "h2-device"
        every { context.getSharedPreferences(any(), any()) } returns preferences
        every { context.filesDir } returns temporary
        every { connectivity.isConnected } returns online
        every { connectivity.isServerReachable } returns online
        coEvery { cashDrawerRepository.sincronizarCajonPrimero() } returns true
        coEvery { intentDao.insertWithNextSeq(any()) } coAnswers {
            val seq = intents.size.toLong() + 1
            intents += firstArg<SyncIntentEntity>().copy(seq = seq)
            seq
        }
        coEvery { intentDao.pendingFifo(any(), any()) } coAnswers { intents.filter { it.status == "PENDING" } }
        coEvery { api.syncIntents(any(), any(), any()) } coAnswers {
            replayRequests += secondArg<SyncIntentsRequest>()
            throw IOException("respuesta perdida") // keep the same durable row/key for retry
        }
        outbox = SyncOutbox(intentDao, api, connectivity, secureStorage, cashDrawerRepository,
            context, mockk(relaxed = true), tableSession)
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState()
        viewModel = nuevoViewModel()
    }

    /** [red] null = sin monitor de red, como en casi toda esta prueba. Una venta de tarjetas sólo cobra con la red arriba (Q34). */
    private fun nuevoViewModel(red: ConnectivityMonitor? = null, mesas: com.avoqado.pos.tables.data.TableServiceRepository? = null) = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk<PaymentSyncService>(relaxed = true),
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = kdsRepository,
            kdsOrderBus = kdsOrderBus,
            printerService = printerService,
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = ComandaDispatcher(
                mockk<PrintConfigRepository>(relaxed = true),
                ReintentoDeComanda(mockk<ComandaPrinter>(relaxed = true), reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                printerService,
            ).enElHiloDeLaPrueba(),
            tableSession = tableSession,
            syncOutbox = outbox,
            customerDisplay = customerDisplay,
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            puertaDeLaCaja = puerta,
            connectivityMonitor = red,
            tableServiceRepository = mesas,
        )

    private fun open(products: Boolean = true, orderId: String? = null, part: Int = 4000, tip: Int = 500) {
        val cart = if (products) CartState(items = listOf(
            CartItem(id = "p40", type = CartItemType.ProductItem("product-40"), name = "Producto A", unitPrice = 4000),
            CartItem(id = "p60", type = CartItemType.ProductItem("product-60"), name = "Producto B", unitPrice = 6000),
        )) else otroImporte()
        viewModel.setSplitConfig("CUSTOMAMOUNT", customAmountCents = part)
        viewModel.startPaymentFlow(cart, customerId = "customer-A", resumeOrderId = orderId, mesa = viewModel.mesaPorCobrar())
        viewModel.submitTip(tip)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
    }

    @After fun cleanup() = runBlocking {
        try {
            compuertasPropias.forEach { it.complete(Unit) }
            if (::viewModel.isInitialized) viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        } finally {
            if (::customerDisplay.isInitialized) customerDisplay.idle()
            if (::outbox.isInitialized) outbox.stop()
            temporary.deleteRecursively()
        }
    }

    private fun tender(physical: Boolean? = false, system: Boolean = false, base: String = "OTHER") =
        TenderTypeOption("tender-A", 7, "Medio A", system, base, true, "MORE", 1, physical)

    private suspend fun TestScope.finishCash() {
        runCurrent()
        // El cobro de una mesa lee la cola en IO, fuera del reloj de la prueba: se espera en tiempo real a que termine.
        repeat(300) {
            if (viewModel.state.value is PaymentFlowState.Processing) { withContext(Dispatchers.Default) { kotlinx.coroutines.delay(10) }; runCurrent() }
        }
        if (drawerStarted) drawerFinished.await()
        advanceUntilIdle()
    }

    private fun assertDrawer(count: Int, pushes: Int = count) {
        val events = drawerDao.events.values.filter { it.type == "CASH_SALE" }
        assertEquals(count, events.size)
        assertEquals(pushes, drawerPushes.size)
        events.forEach { assertEquals(4500, it.amountCents); assertEquals("venue-1", it.venueId) }
    }

    private fun provisional() {
        tableSession.start(TableSession.Active("table-A", "5", null, "local-A", "LOCAL-A", 0, 4000,
            TableSession.Mode.PAYING, isProvisional = true))
        open(orderId = "local-A")
    }

    @Test fun `provisional captures catalog identity and revision through real outbox replay retry`() = runTest {
        provisional()
        viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender()))
        finishCash()
        val row = intents.single()
        val payload = Json.parseToJsonElement(row.payloadJson).jsonObject
        assertEquals("tender-A", payload["tenderTypeId"]?.jsonPrimitive?.content)
        assertEquals(7, payload["tenderRevision"]?.jsonPrimitive?.int)
        assertEquals(4000, payload.getValue("amountCents").jsonPrimitive.int)
        assertEquals(500, payload.getValue("tipCents").jsonPrimitive.int)
        assertFalse(payload.containsKey("method")); assertFalse(payload.containsKey("externalSource"))
        // D1: la parte de una mesa abierta sin red va por el intent PAY_CASH, que NUNCA lleva la copia del ticket (fuera de la promesa).
        assertFalse(payload.containsKey("lineasDelTicket"))
        assertDrawer(0)
        // Enqueue wrote while offline. Start owns the real producer; two failed replays keep bytes/key.
        val started = CompletableDeferred<Unit>()
        coEvery { intentDao.deleteOldAcked(any()) } coAnswers { started.complete(Unit); Unit }
        outbox.start("venue-1"); started.await()
        online.value = true
        outbox.replayNow("venue-1"); outbox.replayNow("venue-1")
        assertTrue(replayRequests.size >= 2)
        replayRequests.forEach { request ->
            val wire = request.intents.single()
            assertEquals(row.id, wire.id); assertEquals(payload, wire.payload)
            assertEquals(row.seq, wire.seq)
        }
        assertEquals(row, intents.single())
        outbox.stop()
    }

    /**
     * P1 (A2, efectivo sin red en el turno correcto) — la mesa abierta sin red se cobra por el outbox (`PAY_CASH`): su payload
     * lleva la caja que estaba abierta al confirmar, para que el servidor sepa el turno de la venta aunque suba tarde.
     */
    @Test fun `P1 el PAY_CASH de una mesa provisional lleva la caja abierta al confirmar`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("caja-A-local", openedAt = 1L)
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        val payload = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals("caja-A-local", payload["cashDrawerSessionId"]?.jsonPrimitive?.content)
    }

    /** La DAO real: el mismo id conserva su fila y su secuencia (`insertWithNextSeqTransactionQ16`, probada en F04SyncSequenceSqlTest). */
    private fun colaQueConservaElMismoId() {
        coEvery { intentDao.insertWithNextSeq(any()) } coAnswers {
            val nuevo = firstArg<SyncIntentEntity>()
            intents.firstOrNull { it.id == nuevo.id }?.seq ?: (intents.size.toLong() + 1).also { intents += nuevo.copy(seq = it) }
        }
    }

    private fun ventasDelCajon() = drawerDao.events.values.filter { it.type == "CASH_SALE" }

    /**
     * D5 · B0 (Codex r1 #5): el `PAY_CASH` de la mesa provisional se GUARDA y algo posterior de la cola falla (los contadores). La
     * cajera ve error y toca «Reintentar»: tiene que quedar UN cobro, con la llave del cobro como id, y un solo movimiento de caja.
     */
    @Test fun `B0 mesa provisional - reintentar tras fallar despues de guardar deja un solo PAY_CASH con la llave del cobro`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        colaQueConservaElMismoId()
        var fallarTrasGuardar = true
        coEvery { intentDao.pendingCount(any()) } coAnswers {
            if (fallarTrasGuardar && intents.isNotEmpty()) { fallarTrasGuardar = false; throw IllegalStateException("contadores") }
            intents.size
        }
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        assertTrue("el primer intento termina en error", viewModel.state.value is PaymentFlowState.Error)
        assertEquals("el INSERT del primer intento sí entró", 1, intents.size)

        viewModel.retry(); finishCash()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals("un solo cobro en la cola de mesas", 1, intents.size)
        val cobro = intents.single()
        assertEquals("PAY_CASH", cobro.type)
        assertEquals(ColaDelCobro.Outbox(cobro.id), exito.colaDelCobro)
        val venta = ventasDelCajon().single()
        assertEquals("el id del cobro es la llave del cobro (la misma del cajón)", CashDrawerRepository.idDeLaVentaEnEfectivo(cobro.id), venta.id)
        assertEquals(4500, venta.amountCents)
    }

    /** D5 · B1: una mesa nacida en el SERVIDOR (id real). Sin la bandera es la mesa de hoy; con `cobroSinRed` (la prende B2b) va por la cola de mesas. */
    private fun mesaDelServidor(cobroSinRed: Boolean, versionVista: Int? = null) {
        tableSession.start(TableSession.Active("table-A", "5", null, "order-R", "R-7", 3, 4000,
            TableSession.Mode.PAYING, cobroSinRed = cobroSinRed, versionVista = versionVista))
        open(orderId = "order-R")
    }

    private fun recordCashPaymentDe(orderId: String, veces: Int) = coVerify(exactly = veces) {
        orderRepository.recordCashPayment(orderId, any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
    }

    @Test fun `B1 mesa del servidor con cobroSinRed sale por la cola de mesas con su orderId real`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        assertTrue(viewModel.cobroDeMesaSinRed())
        viewModel.processCashPayment(4500); finishCash()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertTrue("el éxito es «se sube solo»", exito.isQueued)
        val cobro = intents.single()
        assertEquals("PAY_CASH", cobro.type)
        assertEquals(ColaDelCobro.Outbox(cobro.id), exito.colaDelCobro)
        val payload = Json.parseToJsonElement(cobro.payloadJson).jsonObject
        assertEquals("el id real de la orden", "order-R", payload["orderId"]?.jsonPrimitive?.content)
        assertFalse(payload.containsKey("localOrderId"))
        assertEquals(4000, payload.getValue("amountCents").jsonPrimitive.int)
        assertEquals(500, payload.getValue("tipCents").jsonPrimitive.int)
        assertEquals("la caja de la venta", "drawer-A", payload["cashDrawerSessionId"]?.jsonPrimitive?.content)
        val captura = com.avoqado.pos.payment.data.ConciliacionDelCobro.leerCaptura(cobro.q15CaptureJson, "venue-1", cobro.id)!!
        assertEquals("order-R", captura.orderId)
        assertEquals("el saldo que la tablet espera tras el cobro (4000 − 4000)", 0, captura.restanteEsperadoCents)
        assertEquals("B2b: lo que la tablet creía que se debía ANTES del cobro (bloque P del SERVIDOR)", 4000,
            payload.getValue("expectedBalanceBeforeCents").jsonPrimitive.int)
        recordCashPaymentDe("order-R", 0)
        assertTrue("nada en la cola de cobros", rows.isEmpty())
        assertEquals("una venta en el cajón, con la llave del cobro", CashDrawerRepository.idDeLaVentaEnEfectivo(cobro.id), ventasDelCajon().single().id)
    }

    // MARK: - hz:0dc01bdd:D1 (Codex r5 #1): el SERVIDOR rechaza un cambio de la cuenta con el cobro ya abierto

    /** Otra caja cobró la cuenta: el «Recoger» que faltaba subir vuelve rechazado. [cuenta]: de cuál es el rechazo. */
    private fun rechazan(cuenta: String, tipo: String = "UPDATE_DETAILS") {
        coEvery { intentDao.sinResolver("venue-1") } returns listOf(com.avoqado.pos.core.data.local.database.IntentSinResolver(
            type = tipo, status = SyncIntentEntity.STATUS_REJECTED, payloadJson = """{"orderId":"$cuenta",${if (tipo == "PAY_CASH") "\"amountCents\":4500" else "\"orderType\":\"PICKUP\""}}"""))
        coEvery { intentDao.findForVenue(any(), any()) } coAnswers { intents.firstOrNull { it.id == secondArg<String>() } }
    }

    private fun noRecibioElEfectivo(motivo: String) {
        val lectura = viewModel.state.value as PaymentFlowState.LeyendoLaCuenta
        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA, lectura.paso)
        assertEquals(motivo, lectura.aviso)
        assertTrue("nada en la cola de mesas", intents.isEmpty())
        assertTrue("ni en el cajón", ventasDelCajon().isEmpty())
    }

    @Test fun `con un cambio de la cuenta rechazado ya con el cobro abierto, no recibe el efectivo y dice por qué`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        rechazan("order-R")
        viewModel.processCashPayment(4500); finishCash()

        noRecibioElEfectivo(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO)
        viewModel.salirDeLaLecturaMixta()
        assertFalse("se puede salir a la cuenta", viewModel.state.value is PaymentFlowState.LeyendoLaCuenta)
    }

    @Test fun `con otro cobro de la cuenta rechazado, el motivo es ése`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        rechazan("order-R", tipo = "PAY_CASH")
        viewModel.processCashPayment(4500); finishCash()
        noRecibioElEfectivo(com.avoqado.pos.tables.presentation.MESA_COBRO_POR_REVISAR)
    }

    /** El rechazo era de la cuenta que se juntó en ésta: el saldo que se está cobrando la incluye. */
    @Test fun `con un cambio rechazado de la cuenta que se juntó en ésta, tampoco recibe el efectivo`() = runTest {
        viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        viewModel = nuevoViewModel(mesas = mockk(relaxed = true) { coEvery { llavesEnLaCola("venue-1", "order-R") } returns setOf("order-R", "order-UNIDA") })
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        rechazan("order-UNIDA")
        viewModel.processCashPayment(4500); finishCash()
        noRecibioElEfectivo(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO)
    }

    @Test fun `si no se puede leer la cola, el efectivo de una cuenta con saldo guardado no se recibe`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        coEvery { intentDao.sinResolver("venue-1") } throws IllegalStateException("El disco no se puede leer")
        coEvery { intentDao.findForVenue(any(), any()) } returns null
        viewModel.processCashPayment(4500); finishCash()
        noRecibioElEfectivo(com.avoqado.pos.tables.presentation.MESA_COBROS_SIN_LEER)
    }

    /** Vecinas: el rechazo de OTRA cuenta no toca ésta, y la que se abrió sin internet recibe su dinero como hoy. */
    @Test fun `el rechazo de otra cuenta no detiene el efectivo de ésta`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = true)
        rechazan("order-OTRA")
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("PAY_CASH", intents.single().type)
    }

    @Test fun `la mesa abierta sin internet cobra como hoy aunque le rechacen un cambio`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        provisional()
        rechazan("local-A")
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("PAY_CASH", intents.single().type)
    }

    /** «Reintentar» de un efectivo que SÍ se guardó no se detiene: la fila ya está y el cajón tiene que saberlo. */
    @Test fun `reintentar un efectivo que ya se guardó lo termina aunque llegue un rechazo`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        colaQueConservaElMismoId()
        var fallarTrasGuardar = true
        coEvery { intentDao.pendingCount(any()) } coAnswers {
            if (fallarTrasGuardar && intents.isNotEmpty()) { fallarTrasGuardar = false; throw IllegalStateException("contadores") }
            intents.size
        }
        mesaDelServidor(cobroSinRed = true)
        viewModel.processCashPayment(4500); finishCash()
        assertTrue("el primer intento termina en error", viewModel.state.value is PaymentFlowState.Error)
        rechazan("order-R")
        viewModel.retry(); finishCash()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals(1, intents.size)
        assertEquals(1, ventasDelCajon().size)
    }

    /** hz:14c40593:D4: la cuenta separada sin internet todavía no tiene id del SERVIDOR: cobra con su llave y manda lo que la tablet creía que debía. */
    @Test fun `la cuenta separada sin internet cobra con su llave y dice cuánto debía`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        tableSession.start(TableSession.Active("table-A", "5", null, "k1", "LOCAL", 1, 4000, TableSession.Mode.PAYING,
            isProvisional = true, localOrderId = "k1", cobroSinRed = true))
        open(orderId = "k1")
        viewModel.processCashPayment(4500); finishCash()

        val payload = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals("k1", payload["localOrderId"]?.jsonPrimitive?.content)
        assertFalse(payload.containsKey("orderId"))
        assertEquals(4000, payload.getValue("amountCents").jsonPrimitive.int)
        assertEquals(4000, payload["expectedBalanceBeforeCents"]?.jsonPrimitive?.int)
    }

    // MARK: - hz:14c40593:D4 (A12): vuelve la red con el cobro abierto

    /** Se abre el cobro de una cuenta que sólo existe aquí. Como en el SERVIDOR, un `/pay` con su llave contesta 404 y eso no se encola. */
    private fun cobroConLlaveDeAqui(cobroSinRed: Boolean = true) {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        coEvery { orderRepository.recordCashPayment("k1", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.failure(OrderRepository.ServerException(404, "Order not found"))
        colaQueConservaElMismoId()
        tableSession.start(TableSession.Active("table-A", "5", null, "k1", "LOCAL", 1, 4000, TableSession.Mode.PAYING,
            isProvisional = true, localOrderId = "k1", cobroSinRed = cobroSinRed))
        open(orderId = "k1")
    }

    /** Su apertura o su separación sube: la sesión ya trae el id del SERVIDOR y lo que se volvió a leer de ella. */
    private fun sube() {
        online.value = true
        tableSession.promoteProvisional("k1", "order-K", "1002", 2)
        tableSession.updateRemaining(3900)
        assertEquals("order-K", tableSession.current()?.orderId)
    }

    /** Un solo cobro, por la cola de mesas y con lo que decía al abrirse: su llave, su importe y su saldo. Ningún `/pay`. */
    private fun cobradoConSuLlave(cobroSinRed: Boolean = true) {
        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Success && estado.isQueued)
        coVerify { orderRepository wasNot Called }
        assertTrue("nada en la cola de cobros", rows.isEmpty())
        val fila = intents.single()
        assertEquals("PAY_CASH", fila.type)
        val cobro = Json.parseToJsonElement(fila.payloadJson).jsonObject
        assertEquals("k1", cobro["localOrderId"]?.jsonPrimitive?.content)
        assertFalse(cobro.containsKey("orderId"))
        assertEquals(4000, cobro.getValue("amountCents").jsonPrimitive.int)
        assertEquals(4000.takeIf { cobroSinRed }, cobro["expectedBalanceBeforeCents"]?.jsonPrimitive?.int)
        assertFalse(cobro.containsKey("versionVista"))
        val captura = com.avoqado.pos.payment.data.ConciliacionDelCobro.leerCaptura(fila.q15CaptureJson, "venue-1", fila.id)!!
        assertEquals("k1" to 0, captura.localOrderId to captura.restanteEsperadoCents)
        assertEquals(CashDrawerRepository.idDeLaVentaEnEfectivo(fila.id), ventasDelCajon().single().id)
    }

    @Test fun `la separacion sube con el cobro abierto y Exacto cobra con su llave`() = runTest {
        cobroConLlaveDeAqui(); sube()
        viewModel.confirmCashPreset(4500); finishCash()
        cobradoConSuLlave()
    }

    @Test fun `la separacion sube con el cobro abierto y Personalizado cobra con su llave`() = runTest {
        cobroConLlaveDeAqui(); sube()
        viewModel.confirmCashCustom(5000); finishCash()
        cobradoConSuLlave()
    }

    @Test fun `la separacion sube despues de tocar el billete y antes de registrarlo`() = runTest {
        cobroConLlaveDeAqui()
        coEvery { cashDrawerRepository.getOpenSession() } coAnswers { if (tableSession.current()?.orderId == "k1") sube(); sesionLocal("drawer-A", openedAt = 1L) }
        viewModel.confirmCashPreset(4500); finishCash()
        assertEquals("order-K", tableSession.current()?.orderId)
        cobradoConSuLlave()
    }

    @Test fun `la separacion sube entre el error y Reintentar, y queda un solo cobro con la misma llave`() = runTest {
        cobroConLlaveDeAqui()
        var falla = true
        coEvery { intentDao.pendingCount(any()) } coAnswers { if (falla && intents.isNotEmpty()) { falla = false; error("contadores") }; intents.size }
        viewModel.confirmCashPreset(4500); finishCash()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)
        sube()
        viewModel.retry(); finishCash()
        cobradoConSuLlave()
    }

    @Test fun `aunque la cuenta ya no este abierta aqui, su cobro termina por la cola`() = runTest {
        cobroConLlaveDeAqui(); sube()
        tableSession.finalizar("venue-1", setOf("order-K"))
        assertNull(tableSession.current())
        viewModel.confirmCashPreset(4500); finishCash()
        cobradoConSuLlave()
    }

    @Test fun `la separacion sube con el cobro abierto y cobra con su llave`() = runTest {
        cobroConLlaveDeAqui(); sube()
        viewModel.confirmCashPreset(4500); finishCash()
        cobradoConSuLlave()
    }

    /** Lo mismo le pasaba a la mesa abierta sin internet, sin separar nada. */
    @Test fun `la mesa abierta sin internet sube con el cobro abierto y cobra con su llave`() = runTest {
        cobroConLlaveDeAqui(cobroSinRed = false); sube()
        viewModel.confirmCashPreset(4500); finishCash()
        cobradoConSuLlave(cobroSinRed = false)
    }

    /** hz:14c40593:D4 (A10): el SERVIDOR sabe si este cobro ya conocía lo que otra tablet separó. Sin lectura, no se inventa una versión. */
    @Test fun `el cobro de la mesa lleva el saldo y la version que se leyo, por las dos colas`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        fun enMesas() = Json.parseToJsonElement(intents.last().payloadJson).jsonObject.let { it["expectedBalanceBeforeCents"].toString() to it["versionVista"].toString() }
        fun enCobros() = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(rows.values.last(), "venue-1", esCobroDeOrden = true)).jsonObject
            .let { it["expectedBalanceBeforeCents"].toString() to it["versionVista"].toString() }

        mesaDelServidor(cobroSinRed = true, versionVista = 3)
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("4000" to "3", enMesas())
        mesaDelServidor(cobroSinRed = true)
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("4000" to "null", enMesas())

        mesaDelServidor(cobroSinRed = false, versionVista = 3)
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("4000" to "3", enCobros())
        assertEquals(2, intents.size)
    }

    /** hz:15ec4b14:D11: con una tarjeta de esta venta que nadie sabe si pasó, el efectivo dice cuál: en línea y al subir después. */
    private fun conTarjetaPorConfirmar() {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        every { terminalPaymentService.porConfirmarDe(any()) } returns listOf(
            com.avoqado.pos.payment.data.ContextoDeCobro("req-tarjeta", venueId = "venue-1", terminalId = "t1", orderId = null, amountCents = 4000, tipCents = 500))
    }
    private fun tarjetaEnLaCola(esDeOrden: Boolean) = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(rows.values.last(), "venue-1", esDeOrden))
        .jsonObject["tarjetaPorConfirmar"]?.jsonPrimitive?.content

    @Test fun `D11 el efectivo de una cuenta con su tarjeta sin confirmar dice cual, en linea y en la cola`() = runTest {
        conTarjetaPorConfirmar()
        open(orderId = "order-A"); viewModel.processCashPayment(4500); finishCash()
        assertEquals("req-tarjeta", tarjetaEnLaCola(esDeOrden = true))
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-A", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                lineasDelTicket = any(), tarjetaPorConfirmar = "req-tarjeta")
        }
    }

    /** Codex caja r1 #6: la tarjeta se aclaró entre guardar el cobro y mandarlo; los dos llevan la misma o nadie avisa del cobro doble. */
    @Test fun `D11 lo que se manda lleva la tarjeta que se guardo aunque ya se sepa que paso`() = runTest {
        conTarjetaPorConfirmar()
        every { terminalPaymentService.porConfirmarDe(any()) } answers {
            if (rows.isEmpty()) listOf(com.avoqado.pos.payment.data.ContextoDeCobro("req-tarjeta", venueId = "venue-1", terminalId = "t1", orderId = null))
            else emptyList()
        }
        open(orderId = "order-A"); viewModel.processCashPayment(4500); finishCash()
        assertEquals("req-tarjeta", tarjetaEnLaCola(esDeOrden = true))
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-A", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                lineasDelTicket = any(), tarjetaPorConfirmar = "req-tarjeta")
        }
    }

    /** Codex caja r2 #2: con dos en duda, la que se supo al guardar y mandar es justo la última; no se cambia por la otra. */
    @Test fun `D11 con dos tarjetas en duda se manda la que se guardo aunque quede la otra`() = runTest {
        conTarjetaPorConfirmar()
        fun tarjeta(id: String) = com.avoqado.pos.payment.data.ContextoDeCobro(id, venueId = "venue-1", terminalId = "t1", orderId = null)
        every { terminalPaymentService.porConfirmarDe(any()) } answers { if (rows.isEmpty()) listOf(tarjeta("req-A"), tarjeta("req-B")) else listOf(tarjeta("req-A")) }
        open(orderId = "order-A"); viewModel.processCashPayment(4500); finishCash()
        assertEquals("req-B", tarjetaEnLaCola(esDeOrden = true))
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-A", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                lineasDelTicket = any(), tarjetaPorConfirmar = "req-B")
        }
    }

    @Test fun `D11 la venta rapida en efectivo con su tarjeta sin confirmar dice cual, en linea y en la cola`() = runTest {
        conTarjetaPorConfirmar()
        val enLinea = mutableListOf<String?>()
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                cashRoundingCents = any(), cashRoundingMode = any(), cajaDelCobro = any(), cashDrawerSessionId = any(), rating = any(),
                referralCode = any(), tarjetaPorConfirmar = captureNullable(enLinea))
        } returns Result.failure(IOException("sin red"))
        viewModel.startPaymentFlow(otroImporte(4500))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(4500); finishCash()
        assertEquals(listOf<String?>("req-tarjeta"), enLinea.toList())
        assertEquals("req-tarjeta", tarjetaEnLaCola(esDeOrden = false))
    }

    @Test fun `D11 sin tarjeta por confirmar el cuerpo del cobro no cambia`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        open(orderId = "order-A"); viewModel.processCashPayment(4500); finishCash()
        assertFalse(Json.parseToJsonElement(PaymentSyncService.buildReplayBody(rows.values.last(), "venue-1", true)).jsonObject.containsKey("tarjetaPorConfirmar"))
        assertEquals("", OrderRepository.campoDeLaTarjetaPorConfirmar(null))
        assertEquals(",\"tarjetaPorConfirmar\":\"r-1\"", OrderRepository.campoDeLaTarjetaPorConfirmar("r-1"))
    }

    /** B1, lo más importante: sin la bandera, la mesa del servidor cobra EXACTAMENTE como hoy (por `/pay`; sin red, su apartado). */
    @Test fun `B1 sin la bandera la mesa del servidor cobra como hoy y no toca la cola de mesas`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = false)
        assertFalse(viewModel.cobroDeMesaSinRed())
        viewModel.processCashPayment(4500); finishCash()

        assertTrue("la cola de mesas no se toca", intents.isEmpty())
        recordCashPaymentDe("order-R", 1)
        assertEquals("su apartado en la cola de cobros, como hoy", 1, rows.size)
    }

    @Test fun `B1 con cobroSinRed la tarjeta no se ofrece aunque haya red, sin la bandera si`() = runTest {
        online.value = true
        mesaDelServidor(cobroSinRed = true)
        viewModel.selectPaymentMethod(PaymentMethod.CARD); advanceUntilIdle()
        assertTrue("sigue en efectivo", viewModel.state.value is PaymentFlowState.CollectingCashAmount)

        mesaDelServidor(cobroSinRed = false)
        viewModel.selectPaymentMethod(PaymentMethod.CARD); advanceUntilIdle()
        assertFalse("hoy la tarjeta sí se intenta", viewModel.state.value is PaymentFlowState.CollectingCashAmount)
    }

    /** B0, vecina: dos cobros de la misma mesa provisional (dos partes) siguen siendo DOS `PAY_CASH`, cada uno con su llave. */
    @Test fun `B0 mesa provisional - dos cobros de la misma mesa son dos PAY_CASH con llaves distintas`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        colaQueConservaElMismoId()
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        assertTrue(viewModel.state.value is PaymentFlowState.Success)

        assertEquals(2, intents.size)
        assertEquals(listOf("PAY_CASH", "PAY_CASH"), intents.map { it.type })
        assertNotEquals(intents[0].id, intents[1].id)
        // D5 · B2b: la mesa provisional queda como hoy, sin el saldo esperado ANTES del cobro (sólo el piloto lo manda).
        assertTrue(intents.none { Json.parseToJsonElement(it.payloadJson).jsonObject.containsKey("expectedBalanceBeforeCents") })
        assertEquals(intents.map { CashDrawerRepository.idDeLaVentaEnEfectivo(it.id) }.toSet(), ventasDelCajon().map { it.id }.toSet())
    }

    // MARK: - Varias cajas (hz:de3ca3e4:D1): la caja del APARATO se congela al EMPEZAR el cobro (vc-r3 #1)

    /** La caja vigente del aparato; el sondeo la cambia a media venta moviendo esta variable. */
    private var cajaVigente: com.avoqado.pos.cashdrawer.data.CajaDelAparato? = null
    private val barra = com.avoqado.pos.cashdrawer.data.CajaDelAparato(id = "caja-barra", nombre = "Barra")
    private val principal = com.avoqado.pos.cashdrawer.data.CajaDelAparato(id = null, nombre = "Caja principal")

    private fun conCajaDelAparato(caja: com.avoqado.pos.cashdrawer.data.CajaDelAparato?) {
        cajaVigente = caja
        every { cashDrawerRepository.cajaDelAparato } returns { cajaVigente }
    }

    @Test fun `P1 el PAY_CASH lleva la caja con que EMPEZO aunque el sondeo mueva el aparato antes de confirmar`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(barra)
        provisional()
        cajaVigente = principal // el sondeo pasa el aparato a la principal con la venta abierta
        viewModel.processCashPayment(4500); finishCash()
        val payload = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals("caja-barra", payload["cajaDelCobro"]?.jsonPrimitive?.content)
    }

    @Test fun `P1 dos cobros en la cola, antes y despues de cambiar de caja, llevan cada uno la suya`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        colaQueConservaElMismoId()
        conCajaDelAparato(barra)
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        cajaVigente = principal
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        assertEquals(listOf("caja-barra", "PRINCIPAL"),
            intents.map { Json.parseToJsonElement(it.payloadJson).jsonObject["cajaDelCobro"]?.jsonPrimitive?.content })
    }

    @Test fun `P1 la venta encolada sin red guarda en su fila la caja con que EMPEZO`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(barra)
        open()
        cajaVigente = com.avoqado.pos.cashdrawer.data.CajaDelAparato(nombre = "Ninguna", ninguna = true)
        viewModel.processCashPayment(4500); finishCash()
        assertEquals("caja-barra", rows.values.single().cajaDelCobro)
    }

    /**
     * vc-r3-final #6: **CAJERA** empieza un cobro con el aparato en «Ninguna» → **DUEÑO** lo pasa a la principal, ya abierta → ella
     * termina con «Efectivo» del catálogo. El pago va sin caja, y la anotación local tampoco suma los $45 a la principal.
     */
    @Test fun `P1 la venta del catalogo que empezo en Ninguna no suma a la principal aunque el aparato cambie a media venta`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(com.avoqado.pos.cashdrawer.data.CajaDelAparato(nombre = "Ninguna", ninguna = true))
        open()
        cajaVigente = principal
        viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(true)))
        finishCash()
        assertTrue("la principal no recibe la venta de un cobro sin caja", ventasDelCajon().isEmpty())
        assertEquals("NINGUNA", rows.values.single().cajaDelCobro)
    }

    @Test fun `sin caja conocida (SERVIDOR viejo) ni la fila ni el PAY_CASH llevan el campo`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(null)
        provisional()
        viewModel.processCashPayment(4500); finishCash()
        assertFalse(Json.parseToJsonElement(intents.single().payloadJson).jsonObject.containsKey("cajaDelCobro"))
    }

    // MARK: - Task 16: la gaveta del cobro es la de la caja con que EMPEZÓ, y la puerta antes de cobrar

    /**
     * vc-r3 #1 (sección 2 de la revisión de la Task 15): la CAJERA toca «Cobrar» con el aparato en la principal (s1); el DUEÑO lo pasa a
     * Barra (s2) y llega el sondeo; la CAJERA confirma «Efectivo» → el cobro lleva `PRINCIPAL` y la gaveta s1, nunca s2.
     */
    @Test fun `P1 el cobro termina en la caja con que empezo - la gaveta de la principal aunque el aparato ya este en Barra`() = runTest {
        coEvery { puerta.sesionDelCobro("PRINCIPAL") } returns "s1"
        coEvery { puerta.sesionDelCobro("caja-barra") } returns "s2"
        conCajaDelAparato(principal)
        provisional()
        cajaVigente = barra
        viewModel.processCashPayment(4500); finishCash()
        val payload = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals("PRINCIPAL", payload["cajaDelCobro"]?.jsonPrimitive?.content)
        assertEquals("s1", payload["cashDrawerSessionId"]?.jsonPrimitive?.content)
        coVerify(exactly = 0) { puerta.sesionDelCobro("caja-barra") }
    }

    /**
     * M1 (revisión de la Task 15): el efectivo de la venta A sigue vivo (leyendo su gaveta) cuando empieza la venta B con OTRA caja.
     * La fila de A se escribe con la caja de A, no con la de la pantalla.
     */
    @Test fun `M1 el efectivo de la venta anterior se guarda con SU caja aunque ya empezo otra con otra caja`() = runTest {
        val leyendo = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>().also { compuertasPropias += it }
        coEvery { puerta.sesionDelCobro(any()) } coAnswers { leyendo.complete(Unit); soltar.await(); "drawer-A" }
        conCajaDelAparato(barra)
        open()
        viewModel.processCashPayment(4500)
        try {
            leyendo.await()
            cajaVigente = principal
            viewModel.startPaymentFlow(otroImporte(9900), resumeOrderId = "order-B")
        } finally { soltar.complete(Unit) }
        finishCash()
        assertEquals("caja-barra", rows.values.single().cajaDelCobro)
    }

    private val pedirAbrir = com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
        "PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.PedirAbrir("Caja principal"),
    )

    /**
     * La caja está cerrada y la CAJERA puede abrirla: sale «Abrir caja «Caja principal»», no se crea orden ni pago; girar la pantalla
     * (la misma apertura otra vez) no la pide dos veces; al abrir, el cobro vuelve a arrancar y pasa con el mismo carrito.
     */
    @Test fun `P1 con la caja cerrada pide abrirla, no crea nada, no pregunta dos veces y al abrir la venta sigue`() = runTest {
        coEvery { puerta.revisar() } returns pedirAbrir
        coEvery { puerta.abrir(any(), any()) } just Runs
        assertFalse(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        val hoja = viewModel.puertaDeLaCajaEnPantalla.value as com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado.Pidiendo
        assertEquals("Abrir caja «Caja principal»", hoja.titulo)
        assertNull("prellenado: ninguno (D6 quitó el recordatorio)", hoja.antes)
        assertFalse("girar la pantalla", viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        advanceUntilIdle()
        // Salida A (r2 #3): la hoja le vuelve a preguntar a la puerta UNA vez al llegar lo de `/current`; girar no agrega otra.
        coVerify(exactly = 2) { puerta.revisar() }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertTrue(rows.isEmpty())

        coEvery { puerta.revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision("PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa)
        viewModel.abrirCajaDesdeElCobro(50_000, com.avoqado.pos.cashdrawer.SIN_PAPEL)
        advanceUntilIdle()
        coVerify(exactly = 1) { puerta.abrir(50_000, com.avoqado.pos.cashdrawer.SIN_PAPEL) }
        assertEquals("la pantalla vuelve a arrancar el cobro", 1, viewModel.cajaAbiertaDesdeElCobro.value)
        assertNull(viewModel.puertaDeLaCajaEnPantalla.value)
        assertTrue(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
    }

    /** hz:f240839f:D18: subió el efectivo guardado de la mesa mientras salía «Abrir caja»; al abrir, el cobro seguía con el importe y sin la cuenta. */
    @Test fun `P1 la mesa que se cerro mientras se abria la caja ya no esta cobrandose`() = runTest {
        val mesa = TableSession.Active("table-A", "5", null, "order-R", "R-7", 3, 4000, TableSession.Mode.PAYING)
        tableSession.sincronizarContexto("staff-1", "venue-1")
        tableSession.start(mesa)
        assertEquals(mesa, viewModel.mesaPorCobrar())
        tableSession.finalizar("venue-1", mesa.idsDeLaOrden)
        assertNull(viewModel.mesaPorCobrar())
        tableSession.start(mesa.copy(mode = TableSession.Mode.ORDERING))
        assertNull(viewModel.mesaPorCobrar())
    }

    @Test fun `P1 si no se pudo guardar la apertura la hoja lo dice y no arranca el cobro`() = runTest {
        coEvery { puerta.revisar() } returns pedirAbrir
        coEvery { puerta.abrir(any(), any()) } throws com.avoqado.pos.cashdrawer.data.AperturaNoGuardada()
        assertFalse(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        viewModel.abrirCajaDesdeElCobro(50_000, com.avoqado.pos.cashdrawer.SIN_PAPEL)
        advanceUntilIdle()
        val hoja = viewModel.puertaDeLaCajaEnPantalla.value as com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado.Pidiendo
        assertEquals("No se pudo guardar la apertura. Intenta de nuevo.", hoja.error)
        assertEquals(0, viewModel.cajaAbiertaDesdeElCobro.value)
    }

    @Test fun `P1 cerrar la hoja sin abrir no crea orden ni pago`() = runTest {
        coEvery { puerta.revisar() } returns pedirAbrir
        assertFalse(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        viewModel.cerrarPuertaDeLaCaja()
        assertNull(viewModel.puertaDeLaCajaEnPantalla.value)
        coVerify(exactly = 0) { puerta.abrir(any(), any()) }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertTrue(rows.isEmpty())
        assertEquals(0, viewModel.cajaAbiertaDesdeElCobro.value)
    }

    /** vc-r1 #14: un MESERO (sin «Caja» en «Más») con la caja cerrada recibe el aviso, nunca la hoja. */
    @Test fun `P1 el mesero con la caja cerrada recibe el aviso con el texto exacto y no se cobra`() = runTest {
        coEvery { puerta.revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
            "PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.AvisarCerrada("Caja principal"),
        )
        assertFalse(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        val aviso = viewModel.puertaDeLaCajaEnPantalla.value as com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado.Avisando
        assertEquals("La caja «Caja principal» está cerrada. Pide a un gerente o a la cajera que la abra.", aviso.texto)
    }

    /** La caja con la que la puerta dejó pasar es la que el cobro congela, aunque el sondeo la cambie entre la puerta y el arranque. */
    @Test fun `la caja que reviso la puerta es la que congela el cobro`() = runTest {
        coEvery { puerta.revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision("caja-barra", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa)
        conCajaDelAparato(principal)
        assertTrue(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        viewModel.startPaymentFlow(otroImporte(), apertura = "apertura-1")
        assertEquals("caja-barra", viewModel.cajaDelAparatoDelCobro)
    }

    /**
     * vc-r5 #4 (founder, ronda 6: «B, un solo dueño en cada cruce»): **CAJERA** vende una tarjeta con el aparato en «Caja principal»
     * (su puerta pasó ahí) → **DUEÑO** pasa el aparato a «Ninguna» → ella toca «Cobrar» en la cuenta. El cobro usa la caja que el
     * aparato tiene AL COBRAR, como Square: cae en «Sin caja» (límite declarado) y nada truena.
     */
    @Test fun `P1 venta empezada en la principal con el aparato cambiado a Ninguna cobra sin caja y nada truena`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(principal)
        coEvery { puerta.revisar() } answers {
            com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(cajaVigente?.paraElCobro, com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa)
        }
        coEvery { puerta.sesionDelCobro("NINGUNA") } returns null // como la puerta de verdad: «Ninguna» no lleva gaveta
        cajaVigente = com.avoqado.pos.cashdrawer.data.CajaDelAparato(nombre = "Ninguna", ninguna = true)
        assertTrue(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        coVerify(exactly = 0) { puerta.revisar(any()) }
        viewModel.setSplitConfig("CUSTOMAMOUNT", customAmountCents = 4000)
        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "p40", type = CartItemType.ProductItem("product-40"), name = "Producto A", unitPrice = 4000),
        )), customerId = "customer-A", apertura = "apertura-1")
        viewModel.submitTip(0)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        assertEquals("NINGUNA", viewModel.cajaDelAparatoDelCobro)
        viewModel.processCashPayment(4000); finishCash()
        assertEquals("NINGUNA", rows.values.single().cajaDelCobro)
        assertNull("sin gaveta", rows.values.single().cashDrawerSessionId)
        assertTrue("la principal no recibe la venta", ventasDelCajon().isEmpty())
    }

    // MARK: - vc-r6 #3 (founder, ronda 7: «A»): la venta de tarjetas lee la caja al tocar «Efectivo», no al abrir la pantalla de pago

    private val ningunaCaja = com.avoqado.pos.cashdrawer.data.CajaDelAparato(nombre = "Ninguna", ninguna = true)

    /**
     * La cuenta de una venta de tarjetas de $500, como la cobran «Pedidos» y el cobro directo de «Vender tarjeta» (los dos entran por
     * la cuenta con `cuentaDeTarjetas`). [alEntrarAEfectivo] corre con la pantalla de pago abierta, antes de tocar «Efectivo»;
     * [antesDeConfirmar], ya en «Efectivo», antes de confirmar el importe. La puerta deja pasar con la caja que el aparato tiene. El
     * POST del cobro se cae en este arnés: lo que se revisa es la fila apartada antes de la red, que es la que viaja al reintentar.
     */
    private suspend fun TestScope.cobrarVentaDeTarjetas(alEntrarAEfectivo: () -> Unit = {}, antesDeConfirmar: () -> Unit = {}) {
        viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        every { red.isConnected } returns MutableStateFlow(true)
        every { red.isServerReachable } returns MutableStateFlow(true)
        viewModel = nuevoViewModel(red)
        coEvery { puerta.revisar() } answers {
            com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(cajaVigente?.paraElCobro, com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa)
        }
        coEvery { puerta.sesionDelCobro("NINGUNA") } returns null // como la puerta de verdad: «Ninguna» no lleva gaveta
        assertTrue(viewModel.pasaLaPuertaDeLaCaja("apertura-1"))
        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "tarjetas", type = CartItemType.CustomAmount, name = "Tarjetas de regalo", unitPrice = 50_000),
        )), resumeOrderId = "order-tarjetas", apertura = "apertura-1", cuentaDeTarjetas = true)
        alEntrarAEfectivo()
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        antesDeConfirmar()
        viewModel.processCashPayment(50_000); finishCash()
    }

    /**
     * El caso de Codex: **CAJERA** prepara una tarjeta de regalo de $500 → entra a la pantalla de pago con «Caja principal» → el
     * **DUEÑO** pasa el aparato a «Ninguna» y llega el sondeo → ella toca «Efectivo». El pago sale con NINGUNA y sin gaveta (límite
     * declarado: «Sin caja» en el Cierre del día): los $500 no van a la gaveta de la principal.
     */
    @Test fun `P1 venta de tarjetas que entro con la principal y el sondeo cambia a Ninguna cobra sin caja al tocar Efectivo`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(principal)
        cobrarVentaDeTarjetas(alEntrarAEfectivo = { cajaVigente = ningunaCaja })
        val fila = rows.values.single()
        assertEquals("NINGUNA", fila.cajaDelCobro)
        assertNull("sin gaveta: la principal no recibe los \$500", fila.cashDrawerSessionId)
    }

    /**
     * Y al revés: entra con el aparato en «Ninguna» → ya en «Efectivo», el **DUEÑO** lo pasa a «Caja principal» (abierta) y llega el
     * sondeo → ella confirma los $500. El pago sale con PRINCIPAL y en su gaveta.
     */
    @Test fun `P1 venta de tarjetas que entro con Ninguna y el sondeo cambia a la principal cobra en la principal al confirmar`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        conCajaDelAparato(ningunaCaja)
        cobrarVentaDeTarjetas(antesDeConfirmar = { cajaVigente = principal })
        val fila = rows.values.single()
        assertEquals("PRINCIPAL", fila.cajaDelCobro)
        assertEquals("la gaveta de la principal", "drawer-A", fila.cashDrawerSessionId)
    }

    // MARK: - vc-r7 #2 (founder, ronda 8: «A»): el envío EN LÍNEA de /pay y /fast lleva la gaveta capturada al tocar

    /** La gaveta abierta según el cajón; cambia a drawer-B en cuanto el cobro traduce la suya (el sondeo ya trae la nueva). */
    private var gavetaAbierta = "drawer-A"

    /**
     * La gaveta que la puerta da al tocar es drawer-A; en cuanto el cobro la traduce al id del servidor, el **GERENTE** firma drawer-A y
     * abre drawer-B. El cuerpo que sale con ese argumento lo prueban `CajaDeLaVentaEnElReplayTest` (`/pay` y `/fast`).
     */
    private fun conGavetaQueCambiaAlEnviar() {
        coEvery { cashDrawerRepository.getOpenSession() } answers { sesionLocal(gavetaAbierta, openedAt = 1L) }
        every { cashDrawerRepository.idDeCajaParaElServidor(any(), any()) } answers { gavetaAbierta = "drawer-B"; firstArg() }
        every { cashDrawerRepository.cajaDelCobroParaElServidor(any(), any()) } answers { gavetaAbierta = "drawer-B"; firstArg() }
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = any(), cashRoundingMode = any(), expectedRemainingCents = any(), cajaDelCobro = any())
        } returns Result.failure(IOException("sin red"))
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                cashRoundingCents = any(), cashRoundingMode = any(), cajaDelCobro = any(), cashDrawerSessionId = any())
        } returns Result.failure(IOException("sin red"))
    }

    private fun fastCon(caja: String, gaveta: String?) = coVerify(exactly = 1) {
        orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
            cashRoundingCents = any(), cashRoundingMode = any(), cajaDelCobro = caja, cashDrawerSessionId = gaveta)
    }

    /**
     * **CAJERA** confirma $45 en «Efectivo» de la cuenta abierta (la gaveta abierta es drawer-A) → antes de que salga el primer envío
     * el **GERENTE** firma drawer-A y abre drawer-B → el `/pay` en línea lleva drawer-A: el SERVIDOR no la suma a la apertura nueva.
     */
    @Test fun `P1 el pay en linea lleva la gaveta capturada al tocar aunque el sondeo ya cambio de gaveta`() = runTest {
        conGavetaQueCambiaAlEnviar()
        conCajaDelAparato(principal)
        open(orderId = "order-A")
        viewModel.processCashPayment(4500); finishCash()
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-A", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = false, lineasDelTicket = any(), cashDrawerSessionId = "drawer-A",
                cashRoundingCents = any(), cashRoundingMode = any(), expectedRemainingCents = any(), cajaDelCobro = "PRINCIPAL")
        }
    }

    /** Lo mismo en la venta rápida: el `/fast` en línea lleva la gaveta del toque (drawer-A), no la que abrió el GERENTE después. */
    @Test fun `P1 el fast en linea lleva la gaveta capturada al tocar aunque el sondeo ya cambio de gaveta`() = runTest {
        conGavetaQueCambiaAlEnviar()
        conCajaDelAparato(principal)
        viewModel.startPaymentFlow(otroImporte(4500))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(4500); finishCash()
        fastCon("PRINCIPAL", "drawer-A")
    }

    /** Con el aparato en «Ninguna» no hay gaveta: el `/fast` en línea no la lleva (sí su `cajaDelCobro`). */
    @Test fun `con la caja Ninguna el fast en linea no lleva gaveta`() = runTest {
        conGavetaQueCambiaAlEnviar()
        conCajaDelAparato(ningunaCaja)
        coEvery { puerta.sesionDelCobro("NINGUNA") } returns null
        viewModel.startPaymentFlow(otroImporte(4500))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(4500); finishCash()
        fastCon("NINGUNA", null)
    }

    @Test fun `provisional legacy manual keeps method without fabricated tender`() = runTest {
        provisional()
        val manual = ManualPaymentMethod.values().first()
        viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(manual)); finishCash()
        val body = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals(manual.serverMethod, body.getValue("method").jsonPrimitive.content)
        assertFalse(body.containsKey("tenderTypeId")); assertFalse(body.containsKey("tenderRevision"))
        assertDrawer(0)
    }

    /** Rediseño r9: con apartado, la venta la anota su salida de `EN_VUELO` (aquí, al encolar sin red), sin el POST de compatibilidad (N3). */
    @Test fun `plain cash still creates one drawer event from its EN_VUELO exit and no compatibility push`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        open(); viewModel.processCashPayment(4500); finishCash(); assertDrawer(1, pushes = 0)
        assertEquals("drawer-A", drawerDao.events.values.single().sessionId)
    }

    @Test fun `catalog physical explicit true creates one drawer event`() = runTest {
        open(); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(true)))
        finishCash(); assertDrawer(1)
    }

    @Test fun `catalog non physical explicit false creates no drawer event or push`() = runTest {
        open(); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false)))
        finishCash(); assertDrawer(0)
        assertEquals("tender-A", rows.values.single().tenderTypeId)
    }

    @Test fun `old server absent physical flag uses SYSTEM CASH fallback only`() = runTest {
        open(); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(null, true, "CASH")))
        finishCash(); assertDrawer(1)
    }

    @Test fun `old server custom tender without physical flag creates no drawer event`() = runTest {
        open(); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(null)))
        finishCash(); assertDrawer(0)
    }

    @Test fun `catalog false overrides even SYSTEM CASH`() = runTest {
        open(); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false, true, "CASH")))
        finishCash(); assertDrawer(0)
    }

    @Test fun `held order post keeps non physical captured tender after selection changes to cash`() = runTest {
        val hold = CompletableDeferred<Unit>().also { compuertasPropias += it }
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } coAnswers {
            hold.await(); Result.failure(IOException("sin red"))
        }
        open(orderId = "order-A")
        viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false))); runCurrent()
        assertEquals("tender-A", rows.values.single().tenderTypeId) // EN_VUELO snapshot before POST
        try { viewModel.confirmCashPreset(4500) } // isProcessing prevents second payment, selector changes
        finally { hold.complete(Unit) }
        finishCash(); assertDrawer(0)
        val row = rows.values.single()
        assertEquals("tender-A", row.tenderTypeId); assertEquals(7, row.tenderRevision)
        val body = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(row, row.venueId, true)).jsonObject
        assertEquals("tender-A", body.getValue("tenderTypeId").jsonPrimitive.content)
        assertFalse(body.containsKey("method"))
        coVerify(exactly = 1) { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) }
    }

    @Test fun `held cash post still records physical cash after later noncash selection`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        val hold = CompletableDeferred<Unit>().also { compuertasPropias += it }
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } coAnswers {
            hold.await(); Result.failure(IOException("sin red"))
        }
        open(orderId = "order-A"); viewModel.processCashPayment(4500); runCurrent()
        try { viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false))) }
        finally { hold.complete(Unit) }
        finishCash(); assertDrawer(1, pushes = 0) // rediseño r9: la anota su salida de `EN_VUELO`, sin POST de compatibilidad
        assertNull(rows.values.single().tenderTypeId)
    }

    /**
     * Rediseño r9: el 2xx de A llega con B ya abierta. La venta de A la anota su salida de `EN_VUELO` con los datos de SU fila (negocio,
     * orden, la caja capturada) y la cajera que el flujo de A capturó (agregado 2 de la ronda corta), no el ViewModel con los de la
     * pantalla. Sin POST de compatibilidad (N3).
     */
    @Test fun `physical sale A held POST keeps venue order and actor after opening sale B`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        val hold = CompletableDeferred<Unit>().also { compuertasPropias += it }
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } coAnswers {
            hold.await()
            // Lo que hace el `OrderRepository` de verdad con un 2xx comprobado (`guardarRespuestaDeCaptura`).
            val llave = arg<String>(5)
            salida.salir(llave, conDosXx = true, delFlujo = true, importe = { 4500 }) { rows[llave] = rows.getValue(llave).copy(syncStatus = "SYNCED"); true }
            Result.success(OrderRepository.CashPayResult("payment-A", null))
        }
        every { secureStorage.userFirstName } returns "Ana"
        every { secureStorage.userLastName } returns "Original"
        open(orderId = "order-A"); viewModel.processCashPayment(4500); runCurrent()
        try {
            drawerDao.sessions["drawer-B"] = sesionLocal("drawer-B", openedAt = 2L).copy(venueId = "venue-B")
            every { secureStorage.venueId } returns "venue-B"
            every { secureStorage.userId } returns "actor-B"
            every { secureStorage.userFirstName } returns "Bea"
            every { secureStorage.userLastName } returns "Nueva"
            viewModel.startPaymentFlow(otroImporte(), resumeOrderId = "order-B")
        } finally { hold.complete(Unit) }
        finishCash()
        val event = drawerDao.events.values.single { it.type == "CASH_SALE" }
        assertEquals("venue-1", event.venueId); assertEquals("drawer-A", event.sessionId)
        assertEquals("order-A", event.orderId); assertEquals("user-456", event.staffId)
        assertEquals("la cajera de A, aunque la sesión ya sea de Bea", "Ana Original", event.staffName); assertEquals(4500, event.amountCents)
        assertTrue(drawerDao.events.values.none { it.venueId == "venue-B" })
        assertTrue("sin el POST de compatibilidad (N3)", drawerPushes.isEmpty())
        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
    }
    @Test fun `zero cash still creates no event or push`() = runTest {
        viewModel.processCashPayment(0); finishCash(); assertDrawer(0)
    }
    @Test fun `held failing POST preserves reservation payment and replay A after opening B`() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>().also { compuertasPropias += it }
        val sent = CopyOnWriteArrayList<okhttp3.Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); sent += request
            started.complete(Unit)
            kotlinx.coroutines.runBlocking { release.await() }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(503).message("respuesta perdida").body("{}".toResponseBody()).build()
        }.build()
        val realOrders = OrderRepository(secureStorage, client)
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), lineasDelTicket = any()) } coAnswers {
            realOrders.recordCashPayment(firstArg(), arg(1), arg(2), arg(3), arg(4), arg(5), arg(6), arg(7), arg(8))
        }
        open(orderId = "order-A")
        viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false)))
        viewModel.processCashPayment(4500)
        val reserved = try {
            started.await()
            val row = writes.single { it.syncStatus == "EN_VUELO" }
            assertEquals("venue-1", row.venueId); assertEquals("order-A", row.orderId)
            assertEquals(4000, row.amountCents); assertEquals(500, row.tipCents)
            every { secureStorage.venueId } returns "venue-B"
            every { secureStorage.userId } returns "actor-B"
            viewModel.startPaymentFlow(otroImporte(9900), customerId = "customer-B", resumeOrderId = "order-B")
            row
        } finally { release.complete(Unit) }
        pendingWritten.await(); finishCash()
        val pending = rows.values.single { it.syncStatus == "PENDING" }
        assertEquals(reserved.id, pending.id); assertEquals("venue-1", pending.venueId)
        assertEquals("order-A", pending.orderId); assertEquals("user-456", pending.staffId)
        assertEquals("customer-A", pending.customerId); assertEquals("CUSTOMAMOUNT", pending.splitType)
        assertEquals(4000, pending.amountCents); assertEquals(500, pending.tipCents)
        assertEquals("tender-A", pending.tenderTypeId); assertEquals(7, pending.tenderRevision)
        assertEquals(reserved.orderRequestJson, pending.orderRequestJson)
        val originalOrder = Json.parseToJsonElement(requireNotNull(pending.orderRequestJson)).jsonObject
        assertEquals(10000, originalOrder.getValue("subtotal").jsonPrimitive.int)
        assertEquals(10500, originalOrder.getValue("total").jsonPrimitive.int)
        assertEquals(2, originalOrder.getValue("items").jsonArray.size)
        assertEquals("customer-A", originalOrder.getValue("customerId").jsonPrimitive.content)
        assertTrue(rows.values.none { it.venueId == "venue-B" })
        val original = sent.single(); assertTrue(original.url.encodedPath.endsWith("/venues/venue-1/orders/order-A/pay"))
        val buffer = okio.Buffer(); original.body!!.writeTo(buffer)
        val originalBody = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals(reserved.id, originalBody.getValue("idempotencyKey").jsonPrimitive.content)
        val replay = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(pending, pending.venueId, true)).jsonObject
        assertEquals("venue-1", replay.getValue("venueId").jsonPrimitive.content)
        assertEquals(reserved.id, replay.getValue("idempotencyKey").jsonPrimitive.content)
        assertEquals(4000, replay.getValue("amount").jsonPrimitive.int)
        assertEquals(500, replay.getValue("tip").jsonPrimitive.int)
        assertEquals("tender-A", replay.getValue("tenderTypeId").jsonPrimitive.content)
        val replayed = CompletableDeferred<Unit>()
        coEvery { sql.getPendingPayments(any()) } returns listOf(pending)
        every { sql.getPendingCount() } returns flowOf(1)
        every { sql.getFailedCount() } returns flowOf(0)
        coEvery { sql.incrementRetry(pending.id, any()) } coAnswers { replayed.complete(Unit); Unit }
        val work = mockk<SyncOutbox>(relaxed = true)
        coEvery { work.trabajoSinResolverDeLaOrden("venue-1", setOf("order-A")) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        every { red.isConnected } returns MutableStateFlow(true)
        every { red.isServerReachable } returns MutableStateFlow(true)
        val replayService = PaymentSyncService(dao, secureStorage, client, red, cashDrawerRepository, work, io.mockk.mockk<com.avoqado.pos.payment.data.CashPaymentRepository>(relaxed = true))
        replayService.usarContextoDeSincronizacion(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            replayService.start(); replayed.await()
            assertEquals(2, sent.size)
            val replayRequest = sent.last()
            assertTrue(replayRequest.url.encodedPath.endsWith("/venues/venue-1/orders/order-A/pay"))
            val bytes = okio.Buffer(); replayRequest.body!!.writeTo(bytes)
            assertEquals(replay, Json.parseToJsonElement(bytes.readUtf8()).jsonObject)
        } finally { replayService.stop() }
        assertDrawer(0)
    }

    @Test fun `reservation await cannot move the original order request payment or tenant to B`() = runTest {
        val reserved = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>().also { compuertasPropias += it }
        coEvery { sql.insertRawSqlQ16(any()) } coAnswers {
            val row = firstArg<PendingPaymentEntity>(); rows[row.id] = row; writes += row
            if (row.syncStatus == "PENDING") pendingWritten.complete(Unit)
            if (row.syncStatus == "EN_VUELO") { reserved.complete(Unit); release.await() }
        }
        val sent = CopyOnWriteArrayList<okhttp3.Request>()
        val finished = CompletableDeferred<Unit>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); sent += request; finished.complete(Unit)
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(503).message("respuesta perdida").body("{}".toResponseBody()).build()
        }.build()
        val realOrders = OrderRepository(secureStorage, client)
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), lineasDelTicket = any()) } coAnswers {
            realOrders.recordCashPayment(firstArg(), arg(1), arg(2), arg(3), arg(4), arg(5), arg(6), arg(7), arg(8))
        }
        open(orderId = "order-A"); viewModel.confirmManualChoice(ManualPaymentChoice.Tender(tender(false)))
        viewModel.processCashPayment(4500)
        try {
            reserved.await()
            assertEquals("La escritura de reserva bloqueada debe impedir el POST", 0, sent.size)
            every { secureStorage.venueId } returns "venue-B"; every { secureStorage.userId } returns "actor-B"
            viewModel.startPaymentFlow(otroImporte(9900), customerId = "customer-B", resumeOrderId = "order-B")
        } finally { release.complete(Unit) }
        finished.await(); pendingWritten.await(); finishCash()
        assertEquals("Filas: ${rows.map { (key, value) -> "$key/${value.venueId}/${value.orderId}/${value.syncStatus}" }}", 1, rows.values.count { it.syncStatus == "PENDING" })
        val row = rows.values.single { it.syncStatus == "PENDING" }
        assertEquals("venue-1", row.venueId); assertEquals("order-A", row.orderId)
        assertEquals("customer-A", row.customerId); assertEquals("user-456", row.staffId)
        assertEquals(writes.first().orderRequestJson, row.orderRequestJson)
        assertEquals(writes.first().id, row.id)
        assertTrue(sent.single().url.encodedPath.endsWith("/venues/venue-1/orders/order-A/pay"))
        assertDrawer(0)
    }

    @Test fun `explicit missing tenant cannot become the later selected tenant`() = runTest {
        every { secureStorage.venueId } returns "venue-B"
        val request = com.avoqado.pos.payment.data.model.CreateOrderRequest(
            subtotal = 10000, total = 10000, tip = 0, items = emptyList(), paymentMethod = "CASH",
        )
        val queued = runCatching {
            cashPaymentRepository.queueCashPayment(request, "actor-A", 4500, 0, null,
                idempotencyKey = "missing-venue", amountCents = 4000, tipCents = 500, venueId = "")
        }
        assertTrue(queued.isFailure); assertTrue(rows.isEmpty())
        val reserved = runCatching {
            cashPaymentRepository.reservarCobro(request, "actor-A", 4500, 0, null,
                idempotencyKey = "missing-reservation", amountCents = 4000, tipCents = 500, venueId = "")
        }
        assertTrue(reserved.isFailure); assertTrue(rows.isEmpty())
        val posts = CopyOnWriteArrayList<okhttp3.Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            posts += chain.request()
            throw IOException("must not reach transport")
        }.build()
        val actual = OrderRepository(secureStorage, client)
        assertTrue(actual.recordCashPayment("order-A", 4000, "actor-A", capturedVenueId = "").isFailure)
        assertTrue(actual.recordFastCashPayment(4000, "actor-A", capturedVenueId = "").isFailure)
        assertTrue(actual.createOrder(request, "actor-A", capturedVenueId = "").isFailure)
        assertTrue(posts.isEmpty())
    }


    // hz:b0c28cec:D14: una cuenta abierta SIN red en ESTE aparato (provisional) se cobra en efectivo sin red. Su papel imprimía UN
    // renglón «Cuenta X» y el folio cortado del id local («12e4»), cuando la caja ya conoce sus productos (las rondas en cola) y su
    // folio (el de la comanda).
    private fun cuentaDeMesa(etiqueta: String, renglones: List<CartItem>) = CartState(
        items = listOf(CartItem(id = "mesa", type = CartItemType.CustomAmount, name = "Cuenta $etiqueta", unitPrice = 5000)),
        renglonesDelPapel = renglones,
    )
    private val aguaYCafe = listOf(
        CartItem(id = "agua", type = CartItemType.ProductItem("p-agua"), name = "Agua", unitPrice = 2000),
        CartItem(id = "cafe", type = CartItemType.ProductItem("p-cafe"), name = "Cafe", unitPrice = 3000),
    )

    private suspend fun TestScope.cobrarEnEfectivoSinRedEImprimir(cart: CartState): com.avoqado.pos.printing.data.model.ReceiptData {
        viewModel.startPaymentFlow(cart, mesa = viewModel.mesaPorCobrar())
        viewModel.submitTip(0)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000); finishCash()
        assertTrue("montaje: cobrado sin red", (viewModel.state.value as? PaymentFlowState.Success)?.isQueued == true)
        val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(impreso)) } returns PrinterService.PrintOutcome.Printed(1)
        viewModel.reprintReceipt(); advanceUntilIdle()
        return impreso.captured
    }

    private fun cuentaSinRed() = TableSession.Active("table-A", "Barra 1", null, "local-12e4", "86-004", 0, 5000,
        TableSession.Mode.PAYING, isProvisional = true, localOrderId = "local-12e4", esFicha = true, nombreDeCuenta = "Cliente")

    @Test fun `D14 cuenta abierta sin red cobrada sin red imprime sus productos y su folio`() = runTest {
        tableSession.start(cuentaSinRed())
        val papel = cobrarEnEfectivoSinRedEImprimir(cuentaDeMesa("Cliente", aguaYCafe))

        assertEquals(listOf("Agua" to 2000, "Cafe" to 3000), papel.items.map { it.name to it.totalPrice })
        assertEquals("el folio de la comanda, no el id cortado", "86-004", papel.orderNumber)
        assertEquals(5000, papel.subtotal)
        assertEquals(5000, papel.total)
        assertNull("sin descuento inventado", papel.discountAmount)
        // El dinero no cambia: un PAY_CASH de $50 a la cuenta local.
        val payload = Json.parseToJsonElement(intents.single().payloadJson).jsonObject
        assertEquals(5000, payload.getValue("amountCents").jsonPrimitive.int)
    }

    /** hz:28d26371:D2: con un 10 % puesto sin red ya no sumaban lo cobrado y el papel volvía a «Cuenta Cliente». */
    @Test fun `D2 el papel de una cuenta sin red lleva sus productos y su cobro por servicio en su renglon`() = runTest {
        tableSession.start(cuentaSinRed().copy(serviceChargeCents = 455))
        val pan = CartItem(id = "pan", type = CartItemType.ProductItem("p-pan"), name = "Pan", unitPrice = 4545)
        val papel = cobrarEnEfectivoSinRedEImprimir(cuentaDeMesa("Cliente", listOf(pan)))

        assertEquals(listOf("Pan" to 4545), papel.items.map { it.name to it.totalPrice })
        assertEquals(4545, papel.subtotal)
        assertEquals(455, papel.serviceChargeAmount)
        assertEquals(5000, papel.total)
        assertNull("sin descuento inventado", papel.discountAmount)
    }

    /** hz:3d4be3d8:D3: con un descuento automático en la ronda por subir, el papel trae el producto a su precio, lo rebajado y lo cobrado. */
    @Test fun `D3 el papel de una cuenta sin red lleva sus productos y el nombre de su descuento automatico`() = runTest {
        tableSession.start(cuentaSinRed())
        val limonada = CartItem(id = "limonada", type = CartItemType.ProductItem("p-limonada"), name = "Limonada", unitPrice = 6250,
            automatico = com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1", "Hora feliz", 20.0, "firma-hora", "2026-12-29T00:30:00Z"))
        val papel = cobrarEnEfectivoSinRedEImprimir(CartState(
            items = listOf(CartItem(id = "mesa", type = CartItemType.CustomAmount, name = "Cuenta Cliente", unitPrice = 6250)),
            renglonesDelPapel = listOf(limonada),
            descuentosDelPapel = listOf(com.avoqado.pos.printing.receiptlayout.ReceiptDiscount("Hora feliz", 1250)),
            orderDiscount = com.avoqado.pos.pos.data.model.Discount(id = "order-discount", name = "Hora feliz", value = 12.5, type = "FIXED"),
        ))

        assertEquals(listOf("Limonada" to 6250), papel.items.map { it.name to it.totalPrice })
        assertEquals(6250, papel.subtotal)
        assertEquals(1250, papel.discountAmount)
        assertEquals(listOf("Hora feliz" to 1250), papel.discounts?.map { it.name to it.cents.toInt() })
        assertEquals(5000, papel.total)
        // El dinero no cambia: un PAY_CASH de $50 a la cuenta local.
        assertEquals(5000, Json.parseToJsonElement(intents.single().payloadJson).jsonObject.getValue("amountCents").jsonPrimitive.int)
    }

    /** Codex r1 #3: un combo sale como en cualquier ticket (nombre del combo con su precio y las piezas debajo en $0). */
    @Test fun `D14 un combo de la cuenta sin red sale agrupado en el papel`() = runTest {
        tableSession.start(cuentaSinRed())
        val combo = listOf(
            CartItem(id = "c1", type = CartItemType.ProductItem("p-hamb"), name = "Hamburguesa", unitPrice = 3500,
                promotionInstanceId = "inst-1", promotionId = "promo-1", promotionName = "Combo comida"),
            CartItem(id = "c2", type = CartItemType.ProductItem("p-refr"), name = "Refresco", unitPrice = 1500,
                promotionInstanceId = "inst-1", promotionId = "promo-1", promotionName = "Combo comida"),
        )
        val papel = cobrarEnEfectivoSinRedEImprimir(cuentaDeMesa("Cliente", combo))

        assertEquals(listOf("Combo comida" to 5000, "Hamburguesa" to 0, "Refresco" to 0), papel.items.map { it.name to it.totalPrice })
        assertEquals(5000, papel.total)
    }

    /** Codex r2 #1: si el acuse de la apertura llega antes de armar el papel, el SERVIDOR ya la conoce: vuelve «Cuenta X» (D4). */
    @Test fun `D14 cuenta sin red promovida antes del papel vuelve a un renglon`() = runTest {
        tableSession.start(cuentaSinRed())
        viewModel.startPaymentFlow(cuentaDeMesa("Cliente", aguaYCafe), mesa = viewModel.mesaPorCobrar())
        viewModel.submitTip(0)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        tableSession.promoteProvisional("local-12e4", "order-real", "ORD-0099", 2)
        viewModel.processCashPayment(5000); finishCash()
        assertTrue("montaje: cobrado", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("cobrada por la cola, con su llave", "local-12e4",
            Json.parseToJsonElement(intents.single().payloadJson).jsonObject["localOrderId"]?.jsonPrimitive?.content)
        coVerify { orderRepository wasNot Called }
        val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(impreso)) } returns PrinterService.PrintOutcome.Printed(1)
        viewModel.reprintReceipt(); advanceUntilIdle()

        assertEquals(listOf("Cuenta Cliente" to 5000), impreso.captured.items.map { it.name to it.totalPrice })
    }

    /** D4 de mesas40 se queda: una cuenta del SERVIDOR cobrada sin red sigue con «Cuenta Mesa N» (otra caja pudo cambiarla), con su folio. */
    @Test fun `D14 cuenta del servidor cobrada sin red sigue con un renglon y lleva su folio`() = runTest {
        tableSession.start(TableSession.Active("table-A", "5", null, "order-A", "ORD-0041", 0, 5000, TableSession.Mode.PAYING))
        val papel = cobrarEnEfectivoSinRedEImprimir(cuentaDeMesa("Mesa 5", aguaYCafe))

        assertEquals(listOf("Cuenta Mesa 5" to 5000), papel.items.map { it.name to it.totalPrice })
        assertEquals("ORD-0041", papel.orderNumber)
    }

    // MARK: - hz:0dc01bdd:D1 (Codex r7 #2): el cobro de siempre («Monto personalizado») con el tipo de la cuenta por subir

    private fun tipoPorSubir(cuenta: String) = coEvery { intentDao.sinResolver("venue-1") } returns listOf(com.avoqado.pos.core.data.local.database.IntentSinResolver(
        type = "UPDATE_DETAILS", status = "PENDING", payloadJson = """{"orderId":"$cuenta","orderType":"PICKUP"}"""))

    @Test fun `con el tipo por subir el efectivo no se le adelanta, queda guardado detras`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = false)
        tipoPorSubir("order-R")
        viewModel.processCashPayment(4500); finishCash()

        recordCashPaymentDe("order-R", 0)
        assertTrue((viewModel.state.value as PaymentFlowState.Success).isQueued)
        val cobro = rows.values.single()
        assertEquals("PENDING", cobro.syncStatus)
        assertEquals("order-R", cobro.orderId)
        assertEquals(1, ventasDelCajon().size)
    }

    @Test fun `sin nada por subir, o por subir de otra cuenta, el efectivo sale directo como siempre`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = false)
        tipoPorSubir("order-OTRA")
        viewModel.processCashPayment(4500); finishCash()
        recordCashPaymentDe("order-R", 1)
    }

    @Test fun `con el tipo rechazado y el cobro de siempre abierto, no recibe el efectivo y no aparta nada`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns sesionLocal("drawer-A", openedAt = 1L)
        mesaDelServidor(cobroSinRed = false)
        rechazan("order-R")
        viewModel.processCashPayment(4500); finishCash()

        noRecibioElEfectivo(com.avoqado.pos.tables.presentation.MESA_CAMBIO_RECHAZADO)
        assertTrue("ni en la cola de cobros", rows.isEmpty())
        recordCashPaymentDe("order-R", 0)
        viewModel.salirDeLaLecturaMixta()
        assertFalse("se puede salir a la cuenta", viewModel.state.value is PaymentFlowState.LeyendoLaCuenta)
    }
}
