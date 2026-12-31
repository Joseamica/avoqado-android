package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.CancelacionesDeCobroEnTexto
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.ContextoDeCobro
import com.avoqado.pos.payment.data.FaseDeCancelacion
import com.avoqado.pos.payment.data.IntentoDeCobroEnVuelo
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.RespuestaDeCancelacion
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ResultadoDeCancelarOrden
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.presentation.AvisoDeOtroCobro
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * «Cancelar» en «Cobrar en terminal» — la cancelación DURABLE (diseño §C.4, 11-sep).
 *
 * Semántica única: se cancela el COBRO y, sólo cuando consta que no se cobró, se cancela la
 * ORDEN si la creó este mismo flujo. Nunca la cuenta de una mesa ni la de un split existente.
 * La intención se guarda en disco ANTES de tocar la red y la reproduce un coordinador que no
 * muere con la pantalla; el borrado de la orden es barrera y nunca sale antes del desenlace.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaymentFlowCancelacionDurableTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val kdsRepository = mockk<KDSRepository>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val tableSession = TableSession()
    private val syncOutbox = mockk<com.avoqado.pos.core.data.sync.SyncOutbox>(relaxed = true)

    private val almacen = AlmacenQuePuedeFallar()
    private val store = CancelacionesDeCobroEnTexto(almacen)
    private val transporte = CancelacionTransportFalso()
    private lateinit var coordinador: CancelacionDeCobroCoordinator
    private lateinit var viewModel: PaymentFlowViewModel

    private val cancelado = ChargeStatusProbe.Known("CANCELLED", inProgress = false, cancelDisposition = "ACCEPTED")

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1")))
        // Sin cobro pendiente propio ni de otras ventas, salvo donde la prueba diga (25-sep: la tarjeta pregunta por los dos).
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns emptyList()
        every { terminalPaymentService.intentoEnVuelo() } returns null
        // Como el servicio real: el envío le dice a su venta con qué solicitud salió (hz:f240839f:D15).
        every { terminalPaymentService.antesDelProximoEnvio = any() } answers {
            terminalPaymentService.intentoEnVuelo()?.requestId?.let { firstArg<((String) -> Boolean)?>()?.invoke(it) }
        }
        every { terminalPaymentService.contextoDe(any()) } returns null
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery { printerService.autoPrintReceipt(any()) } returns Unit
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-456"
        every { secureStorage.userFirstName } returns "Ana"
        every { secureStorage.venueId } returns "venue-1"
        every { areaTicketRepository.session.current() } returns null
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        // Un `Result<Unit>` de un mock relajado no es `Result.success(Unit)`: su `fold` revienta
        // con ClassCastException al cerrar la venta.
        coEvery { kdsRepository.createOrder(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null

        // El coordinador REAL, con disco en memoria y transporte falso, corriendo en el despachador
        // de pruebas (Main). Sin `start()`: sin reloj de fondo que haga girar a `advanceUntilIdle`.
        coordinador = CancelacionDeCobroCoordinator(
            store = store,
            transporte = transporte,
            conectado = MutableStateFlow(true),
            servidorAlcanzable = MutableStateFlow(true),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            reloj = { 0L },
            esperasDeSondeo = listOf(1_000L, 2_000L),
        )

        val comandaDispatcher = ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
            printerService,
        ).enElHiloDeLaPrueba()
        viewModel = PaymentFlowViewModel(
            tableSession = tableSession,
            syncOutbox = syncOutbox,
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk<PaymentSyncService>(relaxed = true),
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = kdsRepository,
            kdsOrderBus = mockk<KDSOrderBus>(relaxed = true),
            printerService = printerService,
            secureStorage = secureStorage,
            comandaDispatcher = comandaDispatcher,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = coordinador,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }

    private fun cardCart() = CartState(
        items = listOf(CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Pizza", unitPrice = 1500)),
    )

    private fun stubOrdenCreada(id: String = "order-1") {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = id)))
    }

    /** El cobro sale y queda EN VUELO (la terminal todavía no contesta). */
    private fun cobroEnVuelo(resultadoTardio: TerminalPaymentResult = TerminalPaymentResult.Undetermined("x", "req-1")) {
        // Una mesa manda además lo que faltaba según la pantalla (hz:1df30f99:D1).
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any())
        } coAnswers {
            kotlinx.coroutines.delay(600_000)
            resultadoTardio
        }
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", "venue-1")
    }

    private fun cobrarConTarjeta(cart: CartState = cardCart()) {
        viewModel.startPaymentFlow(cart, mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
    }

    // MARK: - D9 (hz:cf6cbc51:D9): el PIN de cuenta que gastó una orden anulada

    /** D9: la venta lleva el 10 % del catálogo con el PIN del gerente que pidió al tocarlo (D21: de ESTE carrito y ESTE valor). */
    private fun cartConPinDeCuenta(): CartState {
        val diez = com.avoqado.pos.pos.data.model.Discount(
            id = "cmn3a6xr8000kn227eg8zeh50", name = "10%", value = 10.0, type = "PERCENTAGE", scope = "ORDER",
        )
        val cart = cardCart().copy(orderDiscount = diez)
        return cart.copy(
            autorizacionDeCuenta = com.avoqado.pos.pos.data.model.AutorizacionDeCuenta("tok-cuenta", diez.id, cart.identidadDeVenta, "p100000"),
        )
    }

    @Test
    fun `D9 - anular con el cobro en vuelo y constar que no se cobro suelta el PIN de cuenta que gasto la orden`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(cancelado)
        val cart = cartConPinDeCuenta()
        assertEquals("tok-cuenta", cart.autorizacionQueViaja)

        cobrarConTarjeta(cart)
        advanceTimeBy(1_000)
        assertNull("con el cobro en vuelo todavía no se suelta", viewModel.pinDeCuentaGastado())
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        // D1: la terminal aceptó el cancel; la venta se conserva y el PIN no se suelta hasta «Cancelar venta».
        assertNull(viewModel.pinDeCuentaGastado())
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(viewModel.debeSalir.value)
        assertEquals("tok-cuenta", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D9 r1 1 - una cancelacion que no consta y Salir (queda pendiente) NO sueltan el PIN gastado`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta(cartConPinDeCuenta())
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        viewModel.salirDejandoPendiente()

        assertTrue(viewModel.debeSalir.value)
        assertNull("la tarjeta todavía puede aprobarse: el SERVIDOR sigue frenando otra orden", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D9 r1 1 - desde Cobro sin confirmar, Salir (queda pendiente) NO suelta el PIN gastado`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecisionMessage, "req-1")

        cobrarConTarjeta(cartConPinDeCuenta())
        advanceUntilIdle()
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        assertTrue(viewModel.debeSalir.value)
        assertNull(viewModel.pinDeCuentaGastado())
    }

    /** D9 r2 #1 y #2: el SERVIDOR no borra la orden; [salir] = la cajera se va con la cancelación pendiente. */
    private fun kotlinx.coroutines.test.TestScope.anularSinQueSeBorre(borrado: ResultadoDeCancelarOrden) {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(cancelado)
        transporte.programarBorrados(borrado)

        cobrarConTarjeta(cartConPinDeCuenta())
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        // D1: la venta se conservó; la cajera elige «Cancelar venta».
        assertEquals(conservada, viewModel.state.value)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        if (!viewModel.debeSalir.value) viewModel.salirDejandoPendiente()
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `D9 r2 1 - el SERVIDOR rechaza borrar la orden (sin permiso) - el PIN gastado se queda`() = runTest {
        anularSinQueSeBorre(ResultadoDeCancelarOrden.RechazoDeNegocio(http = 403, code = "FORBIDDEN", mensaje = "Sin permiso"))

        assertNull("la orden sigue abierta: el SERVIDOR sigue frenando otra orden", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D9 r2 2 - la cuenta ya tenia dinero (400) - el PIN gastado se queda`() = runTest {
        anularSinQueSeBorre(ResultadoDeCancelarOrden.RechazoDeNegocio(http = 400, code = "ORDER_PAID", mensaje = "Esta cuenta ya está pagada"))

        assertNull(viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D9 - sin PIN de cuenta en la venta, anular no suelta nada`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(cancelado)

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        viewModel.cancelarVenta() // D1: «Cancelar venta»
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(viewModel.debeSalir.value)
        assertNull(viewModel.pinDeCuentaGastado())
    }

    // MARK: - La intención se guarda ANTES de la red, y el borrado es barrera

    @Test
    fun `P1 cancelar con el cobro en vuelo guarda la intencion antes de la red y no borra la orden en paralelo`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        val gate = CompletableDeferred<Unit>()
        var guardadaAntesDelCancel = false
        transporte.antesDeContestarCancel = {
            guardadaAntesDelCancel = store.leer("req-1") != null
            gate.await()
        }
        transporte.programarEstados(noCobrado) // D1: el cancel aceptado ahora conserva la venta

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        runCurrent()

        assertTrue("la intención se escribió en disco antes del POST del cancel", guardadaAntesDelCancel)
        verify { terminalPaymentService.marcarCancelacionPedida("req-1") }
        assertEquals(listOf("CANCEL:req-1"), transporte.llamadas)
        assertTrue(viewModel.state.value is PaymentFlowState.CancelandoCobro)
        // El ViewModel ya no borra la orden por su cuenta: eso lo hace el coordinador, DESPUÉS.
        coVerify(exactly = 0) { orderRepository.cancelOrder(any(), any(), any()) }

        gate.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("CANCEL:req-1", "GET:req-1", "DELETE:order-1"), transporte.llamadas)
        assertTrue("con la orden cancelada, el flujo se cierra", viewModel.debeSalir.value)
        val intencionCerrada = store.leer("req-1")
        assertNull(intencionCerrada)
    }

    @Test
    fun `P1 la intencion registra la venta con la orden que creo este flujo`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarCancels(RespuestaDeCancelacion(http = null)) // sin red: se queda en disco

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        runCurrent()

        val intencion = store.leer("req-1")!!
        assertEquals("req-1", intencion.requestId)
        assertEquals("t1", intencion.terminalId)
        assertEquals("venue-1", intencion.venueId)
        assertEquals("order-1", intencion.orderId)
        assertTrue("la orden la creó este flujo", intencion.borrarOrden)
        assertEquals("user-456", intencion.actorStaffId)
        assertEquals("hz:7f6c365e:D1: quién tenía la sesión", listOf("user-456", "Ana"), listOf(intencion.operadorId, intencion.operadorNombre))
        assertEquals(FaseDeCancelacion.PEDIR_CANCEL, intencion.faseActual)
    }

    @Test
    fun `P1 si no se puede guardar la intencion no sale ninguna peticion y la pantalla lo dice`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        almacen.fallarAlEscribir = true

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        runCurrent()

        assertTrue("ninguna petición sin la intención en disco", transporte.llamadas.isEmpty())
        verify(exactly = 0) { terminalPaymentService.marcarCancelacionPedida(any()) }
        assertEquals(CancelacionDeCobro.NO_SE_PUDO_GUARDAR, viewModel.cancelFailure.value)
        assertTrue("el cobro sigue en la pantalla de siempre", viewModel.state.value is PaymentFlowState.SentToTerminal)
    }

    @Test
    fun `P1 un doble toque en Cancelar manda UN solo cancel`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        val gate = CompletableDeferred<Unit>()
        transporte.antesDeContestarCancel = { gate.await() }

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        viewModel.cancelarVenta()
        runCurrent()

        assertEquals(1, transporte.llamadasCancel.size)
        assertEquals(1, store.todas().size)
        gate.complete(Unit)
    }

    // MARK: - La carrera de «Procesando pago…»

    @Test
    fun `P1 cancelar mientras se crea la orden no envia el cobro y cancela esa orden`() = runTest {
        val orden = CompletableDeferred<Result<CreateOrderResponse>>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers { orden.await() }

        cobrarConTarjeta()
        runCurrent()
        assertTrue(viewModel.state.value is PaymentFlowState.Processing)

        viewModel.cancelarVenta()
        assertTrue(viewModel.state.value is PaymentFlowState.CancelandoCobro)

        orden.complete(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1"))))
        advanceUntilIdle()

        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) }
        assertEquals(listOf("DELETE:order-1"), transporte.llamadas)
        assertTrue(viewModel.debeSalir.value)
    }

    /**
     * 🔴 Actualizada a D2 v6/v7 (punto 5, 24-oct). Antes: «Cancelar» mientras se creaba la orden de un cobro en EFECTIVO
     * cancelaba esa orden y no registraba el pago. Ahora, mientras el efectivo viaja (crear la orden o el POST del pago) no hay
     * «Cancelar»: la pantalla no lo ofrece y el ViewModel lo ignora, como iOS en `.processing`. Borrar el apartado no detiene un
     * cobro que puede llegar al servidor; al terminar, la cajera decide con el desenlace a la vista.
     */
    @Test
    fun `P1 cancelar mientras se crea la orden en efectivo se ignora y el cobro sigue`() = runTest {
        val orden = CompletableDeferred<Result<CreateOrderResponse>>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers { orden.await() }
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null))

        viewModel.startPaymentFlow(cardCart())
        viewModel.confirmCashPreset(2_000)
        runCurrent()
        assertTrue((viewModel.state.value as PaymentFlowState.Processing).efectivoEnVuelo)
        viewModel.cancelarVenta()
        assertTrue("se ignora: sigue procesando", viewModel.state.value is PaymentFlowState.Processing)

        orden.complete(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1"))))
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.recordCashPayment("order-1", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) }
        assertTrue(transporte.llamadas.isEmpty())
        assertFalse(viewModel.debeSalir.value)
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    @Test
    fun `cancelar mientras se crea una orden que al final no se creo solo sale`() = runTest {
        val orden = CompletableDeferred<Result<CreateOrderResponse>>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers { orden.await() }

        cobrarConTarjeta()
        runCurrent()
        viewModel.cancelarVenta()
        orden.complete(Result.failure(OrderRepository.ServerException(400, "Producto inválido")))
        advanceUntilIdle()

        assertTrue(transporte.llamadas.isEmpty())
        assertTrue(viewModel.debeSalir.value)
    }

    // MARK: - «Cobro sin confirmar»: dos salidas distintas

    @Test
    fun `P1 desde Cobro sin confirmar, Salir queda pendiente y no borra nada`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecisionMessage, "req-1")

        cobrarConTarjeta()
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)

        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        assertTrue(transporte.llamadas.isEmpty())
        assertTrue(store.todas().isEmpty())
        coVerify(exactly = 0) { orderRepository.cancelOrder(any(), any(), any()) }
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 desde Cobro sin confirmar, Cancelar la venta crea la intencion con el contexto de la llave`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecisionMessage, "req-1")
        every { terminalPaymentService.contextoDe("req-1") } returns
            ContextoDeCobro(requestId = "req-1", venueId = "venue-original", terminalId = "t1", orderId = "order-1")
        transporte.programarEstados(cancelado)

        cobrarConTarjeta()
        advanceUntilIdle()
        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertEquals(listOf("CANCEL:req-1", "GET:req-1", "DELETE:order-1"), transporte.llamadas)
        assertEquals("el cancel viaja al venue del COBRO, no al actual", "venue-original", transporte.venues.first())
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `desde un cobro sin confirmar de una venta ANTERIOR no se ofrece cancelar esa orden`() = runTest {
        // 🔴 25-sep: el pendiente de otra venta ya no frena la tarjeta; el cajero lo abre con «Revisar» desde el aviso.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            ContextoDeCobro(requestId = "req-vieja", venueId = "venue-1", terminalId = "t1", orderId = "orden-vieja",
                amountCents = 1500, tipCents = 0, desdeMillis = System.currentTimeMillis()),
        )
        coEvery { terminalPaymentService.resolveOutcome("req-vieja") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-vieja")
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)

        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertTrue("una venta anterior no es de este flujo: no se toca su orden", transporte.llamadas.isEmpty())
        assertTrue(store.todas().isEmpty())
        assertTrue(viewModel.debeSalir.value)
    }

    // MARK: - Mesas y split: la cuenta existente nunca se borra

    @Test
    fun `P1 la cuenta de una mesa nunca se borra al cancelar el cobro`() = runTest {
        tableSession.start(
            TableSession.Active(
                tableId = "mesa-1",
                tableNumber = "4",
                areaName = null,
                orderId = "orden-mesa",
                orderNumber = "0042",
                version = 1,
                totalCents = 1500,
                mode = TableSession.Mode.PAYING,
            ),
        )
        cobroEnVuelo()
        transporte.programarEstados(cancelado)

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        val intencion = transporte.llamadas
        assertTrue("jamás DELETE de la cuenta de la mesa: $intencion", transporte.llamadasBorrar.isEmpty())
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 la orden de un split que ya existia nunca se borra`() = runTest {
        cobroEnVuelo()
        transporte.programarEstados(cancelado)

        viewModel.startPaymentFlow(cardCart(), resumeOrderId = "orden-split")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(transporte.llamadasBorrar.isEmpty())
        assertFalse(store.todas().any { it.borrarOrden })
    }

    // MARK: - Se cobró al final

    @Test
    fun `P1 si la terminal si cobro, la venta queda pagada con el aviso y la orden no se borra`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("COMPLETED", false, paymentId = "pay-1"))
        coEvery { terminalPaymentService.resolveOutcome("req-1") } returns
            TerminalPaymentResult.Success(paymentId = "pay-1", requestId = "req-1")

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Success)
        estado as PaymentFlowState.Success
        assertEquals("pay-1", estado.paymentId)
        assertTrue("la pantalla dice que sí se cobró", estado.cobroTrasCancelar)
        assertTrue(transporte.llamadasBorrar.isEmpty())
        assertNotNull("la venta pagada consume el carrito", viewModel.consumeCompletion())
        assertFalse(viewModel.debeSalir.value)
    }

    @Test
    fun `D9 si el cobro que si paso se confirma con otra venta en pantalla, no paga la venta nueva`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("COMPLETED", false, paymentId = "pay-1"))
        // La consulta del desenlace tarda: mientras tanto el cajero sale y abre la venta B.
        coEvery { terminalPaymentService.resolveOutcome("req-1") } coAnswers {
            kotlinx.coroutines.delay(10_000)
            TerminalPaymentResult.Success(paymentId = "pay-1", requestId = "req-1")
        }
        every { terminalPaymentService.aplicarDesenlaceTardio(any(), any(), any()) } returns true

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        viewModel.startPaymentFlow(
            CartState(items = listOf(CartItem(id = "line-b", type = CartItemType.ProductItem("prod-b"), name = "Café", unitPrice = 900))),
        )
        advanceTimeBy(20_000)
        runCurrent()

        assertFalse("la venta B no queda pagada con el dinero de A", viewModel.state.value is PaymentFlowState.Success)
        assertNull("la venta B no consume el carrito", viewModel.consumeCompletion())
        io.mockk.verify { terminalPaymentService.aplicarDesenlaceTardio("req-1", any(), any()) }
    }

    // hz:f240839f:D15 (Codex r1 #1): la tarjeta de la cuenta A se confirma cuando la cajera ya cobra la B. Su solicitud no es «la última» de B:
    // al cancelar B antes de mandarla no se pregunta por A, y B nunca sale pagada con ese dinero.
    @Test
    fun `D15 cancelar una cuenta antes de mandarla no toma la tarjeta tardia de la cuenta anterior`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            kotlinx.coroutines.delay(600_000)
            TerminalPaymentResult.Success(paymentId = "pay-a", requestId = "req-1")
        }
        transporte.programarEstados(ChargeStatusProbe.Known("COMPLETED", false, paymentId = "pay-a"))
        coEvery { terminalPaymentService.resolveOutcome("req-1") } returns TerminalPaymentResult.Success(paymentId = "pay-a", requestId = "req-1")
        every { terminalPaymentService.aplicarDesenlaceTardio(any(), any(), any()) } returns true

        viewModel.startPaymentFlow(cardCart(), resumeOrderId = "cuenta-a")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        viewModel.salirDejandoPendiente()
        viewModel.startPaymentFlow(
            CartState(items = listOf(CartItem(id = "line-b", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 900))),
            resumeOrderId = "cuenta-b",
        )
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceTimeBy(600_000) // contesta la terminal: A sí se cobró
        runCurrent()
        io.mockk.verify { terminalPaymentService.aplicarDesenlaceTardio("req-1", any(), any()) }

        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertFalse("la cuenta B no queda pagada con el dinero de A", viewModel.state.value is PaymentFlowState.Success)
        assertNull(viewModel.consumeCompletion())
        assertTrue("no se cancela el cobro de A desde B", store.todas().isEmpty())
        assertTrue(viewModel.debeSalir.value)
    }

    // hz:f240839f:D15 (Codex r2): lo mismo si B se cancela en «Procesando pago…», antes de mandarla: el envío que sigue en el aire es de A.
    @Test
    fun `D15 cancelar una venta que aun no se manda no cancela ni adopta la tarjeta en vuelo de la anterior`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            kotlinx.coroutines.delay(600_000)
            TerminalPaymentResult.Success(paymentId = "pay-a", requestId = "req-1")
        }
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", "venue-1")
        transporte.programarEstados(ChargeStatusProbe.Known("COMPLETED", false, paymentId = "pay-a"))
        coEvery { terminalPaymentService.resolveOutcome("req-1") } returns TerminalPaymentResult.Success(paymentId = "pay-a", requestId = "req-1")
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers {
            kotlinx.coroutines.delay(60_000)
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-b")))
        }

        viewModel.startPaymentFlow(cardCart(), resumeOrderId = "cuenta-a")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        assertTrue(viewModel.state.value is PaymentFlowState.SentToTerminal)
        viewModel.salirDejandoPendiente()

        cobrarConTarjeta(CartState(items = listOf(CartItem(id = "line-b", type = CartItemType.ProductItem("prod-b"), name = "Café", unitPrice = 900))))
        advanceTimeBy(1_000)
        assertTrue("B todavía no se manda", viewModel.state.value is PaymentFlowState.Processing)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertFalse("la venta B no queda pagada con el dinero de A", viewModel.state.value is PaymentFlowState.Success)
        assertNull(viewModel.consumeCompletion())
        io.mockk.verify(exactly = 0) { terminalPaymentService.marcarCancelacionPedida("req-1") }
        advanceTimeBy(70_000) // vuelve la creación de B: sólo se cancela B
        runCurrent()
        assertEquals(listOf("DELETE:order-b"), transporte.llamadas.filter { it.startsWith("DELETE") || it.startsWith("CANCEL") })
        assertTrue(viewModel.debeSalir.value)
    }

    // Codex r3: B ya estaba abierta (otra pestaña) cuando salió la tarjeta de A. Ser distinta de la que había no prueba que sea suya.
    @Test
    fun `D15 cancelar una venta abierta antes no toma la tarjeta que otra venta mando despues`() = runTest {
        coEvery { terminalPaymentService.resolveOutcome("req-1") } returns TerminalPaymentResult.Success(paymentId = "pay-a", requestId = "req-1")
        transporte.programarEstados(ChargeStatusProbe.Known("COMPLETED", false, paymentId = "pay-a"))
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers {
            kotlinx.coroutines.delay(60_000)
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-b")))
        }

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", "venue-1") // la mandó otra pestaña
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        assertTrue("B todavía no se manda", viewModel.state.value is PaymentFlowState.Processing)
        viewModel.cancelarVenta()
        advanceTimeBy(70_000)
        runCurrent()

        assertFalse("la venta B no queda pagada con el dinero de A", viewModel.state.value is PaymentFlowState.Success)
        io.mockk.verify(exactly = 0) { terminalPaymentService.marcarCancelacionPedida("req-1") }
        assertEquals(listOf("DELETE:order-b"), transporte.llamadas.filter { it.startsWith("DELETE") || it.startsWith("CANCEL") })
    }

    // Codex r4: dos terminales a la vez. La otra terminó primero y el servicio ya no recuerda ésta: «Cancelar» sí.
    @Test
    fun `D15 cancelar un importe rapido pide cancelar su tarjeta aunque otra terminal haya terminado antes`() = runTest {
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))
        cobrarConTarjeta(CartState(items = listOf(CartItem(id = "line-b", type = CartItemType.CustomAmount, name = "Importe", unitPrice = 900))))
        advanceTimeBy(1_000)
        assertTrue("montaje: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SentToTerminal)
        every { terminalPaymentService.intentoEnVuelo() } returns null

        viewModel.cancelarVenta()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue("${transporte.llamadas}", "CANCEL:req-1" in transporte.llamadas)
    }

    // MARK: - Pendiente: ámbar, con salida

    @Test
    fun `P1 una cancelacion que no consta queda pendiente y se puede salir sin perderla`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        val estado = viewModel.state.value
        assertEquals(PaymentFlowState.CancelacionPendiente(totalAmount = 1500, sinRed = false), estado)

        viewModel.salirDejandoPendiente()

        assertTrue(viewModel.debeSalir.value)
        assertEquals("la intención sigue viva para el coordinador", 1, store.todas().size)
        assertTrue(transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `P1 sin red en la tablet la cancelacion lo dice`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarCancels(RespuestaDeCancelacion(http = null))

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        runCurrent()

        assertEquals(PaymentFlowState.CancelacionPendiente(totalAmount = 1500, sinRed = true), viewModel.state.value)
    }

    @Test
    fun `volver a consultar reintenta en el momento`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        val antes = transporte.llamadasEstado.size

        transporte.programarEstados(noCobrado) // D1: el cancel aceptado ahora conserva la venta
        viewModel.volverAConsultarCancelacion()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(antes + 1, transporte.llamadasEstado.size)
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 un resultado tardio del cobro tras constar que no se cobro no vuelve a armar la llave`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo(resultadoTardio = TerminalPaymentResult.Undetermined("x", "req-1"))
        transporte.programarEstados(cancelado)

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceUntilIdle() // llega el resultado tardío del POST

        // El rezagado decide sobre SU cobro, y de él ya consta que no se cobró: la única llamada SUELTA la entrada.
        verify(exactly = 1) { terminalPaymentService.aplicarDesenlaceTardio(any(), any(), any()) }
        verify {
            terminalPaymentService.aplicarDesenlaceTardio(
                "req-1", CardChargeOutcome.NotCharged(CardChargeDecision.CANCEL_ALREADY_RESOLVED_MESSAGE, sinCobroNiRechazo = true), aunSiFueDeclarado = false, // D58
            )
        }
    }

    // MARK: - Desde «Error»

    @Test
    fun `P1 tras un rechazo que prueba que el cobro no se creo, cancelar borra la orden sin esperar a la terminal`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error(CancelacionDeCobro.RECHAZO_TERMINAL_NO_CONECTADA, requestId = "req-1", noSeCreo = true)

        cobrarConTarjeta()
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)

        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadas)
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 tras un rechazo sin evidencia, cancelar pasa por la terminal antes de borrar`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.", requestId = "req-1")
        every { terminalPaymentService.contextoDe("req-1") } returns
            ContextoDeCobro(requestId = "req-1", venueId = "venue-1", terminalId = "t1", orderId = "order-1")
        transporte.programarEstados(ChargeStatusProbe.Known("FAILED", false)) // servidor viejo: no alcanza

        cobrarConTarjeta()
        advanceUntilIdle()
        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertEquals(listOf("CANCEL:req-1", "GET:req-1"), transporte.llamadas)
        assertTrue(viewModel.state.value is PaymentFlowState.CancelacionPendiente)
    }

    @Test
    fun `cancelar sin nada que cancelar sale de inmediato`() = runTest {
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()

        viewModel.cancelarVenta()

        assertTrue(viewModel.debeSalir.value)
        assertTrue(transporte.llamadas.isEmpty())
        assertTrue(store.todas().isEmpty())
    }

    @Test
    fun `una venta nueva empieza sin avisos ni salida pendientes de la anterior`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        almacen.fallarAlEscribir = true
        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        assertNotNull(viewModel.cancelFailure.value)

        viewModel.startPaymentFlow(cardCart())

        assertNull(viewModel.cancelFailure.value)
        assertFalse(viewModel.debeSalir.value)
    }

    // MARK: - C2 (22-oct): «Cancelación pendiente» con «Ya revisé la terminal: no se cobró»
    //
    // Amaena, 20-oct: la Nexgo se trabó 35 min con un cobro que la tablet había pedido cancelar. La pantalla «Cancelación
    // pendiente» sólo ofrecía «Volver a consultar» y «Salir»: el cajero no tenía cómo decir lo que veía en la terminal.

    private val noCobrado = ChargeStatusProbe.Known("FAILED", inProgress = false, outcome = "NOT_CHARGED")

    /**
     * Deja al ViewModel en «Cancelación pendiente» del cobro `req-1`, cuya orden `order-1` creó este flujo.
     *
     * @param venueDelCobro el venue con el que salió el cobro (el que guarda la intención). La sesión siempre es `venue-1`.
     * @param venueDelContexto el venue que dice el contexto durable del cobro.
     */
    private fun kotlinx.coroutines.test.TestScope.enCancelacionPendiente(
        venueDelCobro: String = "venue-1",
        venueDelContexto: String = "venue-1",
    ) {
        stubOrdenCreada()
        cobroEnVuelo()
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", venueDelCobro)
        every { terminalPaymentService.contextoDe("req-1") } returns ContextoDeCobro(
            requestId = "req-1", venueId = venueDelContexto, terminalId = "t1", orderId = "order-1", amountCents = 1500, tipCents = 0,
        )
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue("montaje: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.CancelacionPendiente)
        assertNotNull("montaje: la intención sigue viva", store.leer("req-1"))
        assertTrue("montaje: la orden no se ha tocado", transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `P1 desde Cancelacion pendiente declarar no cobrado cancela la orden y cierra el flujo`() = runTest {
        // Fix 1, m3: tres venues distintos (sesión `venue-1`, cobro y contexto), para fijar que manda el de la INTENCIÓN.
        enCancelacionPendiente(venueDelCobro = "venue-del-cobro", venueDelContexto = "venue-del-contexto")
        assertEquals("montaje: la intención guarda el venue del cobro", "venue-del-cobro", store.leer("req-1")!!.venueId)
        val antes = transporte.llamadas.toList()
        // El botón se ofrece sobre ESE cobro: su id, el venue de la intención y el importe de su contexto durable.
        assertEquals(
            com.avoqado.pos.payment.data.model.ObjetivoDeLaDeclaracion(
                requestId = "req-1", venueId = "venue-del-cobro", montoCentavos = 1500,
            ),
            viewModel.objetivoDeLaDeclaracionDeCancelacion(),
        )
        coEvery { terminalPaymentService.declararNoCobrado(any(), any()) } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada
        // Tras la declaración, el servidor ya dice que no se cobró.
        transporte.programarEstados(noCobrado)

        viewModel.declararDesdeCancelacion()
        advanceTimeBy(5_000)
        runCurrent()

        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any()) }
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1", "venue-del-cobro") }
        // 🔴 El ViewModel NO borra la orden por su cuenta: el coordinador vuelve a preguntar y, sólo porque CONSTA que no
        // se cobró, cancela la orden. Es la misma barrera de siempre (cancel → desenlace → borrado).
        assertEquals(antes + listOf("GET:req-1", "DELETE:order-1"), transporte.llamadas)
        coVerify(exactly = 0) { orderRepository.cancelOrder(any(), any(), any()) }
        assertNull("la intención se cerró", store.leer("req-1"))
        assertTrue("con la orden cancelada, el flujo se cierra", viewModel.debeSalir.value)
    }

    @Test
    fun `P1 una intencion solo de orden (requestId null) no ofrece declarar`() = runTest {
        // Un rechazo correlacionado prueba que el cobro no se creó: la intención es SÓLO de la orden. Hoy una intención así
        // no llega a «Cancelación pendiente» (el coordinador la da por «no se cobró, falta la orden»); la guarda es para
        // que nunca se declare sobre un cobro que no existe. Se mira con el borrado en vuelo.
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error(CancelacionDeCobro.RECHAZO_TERMINAL_NO_CONECTADA, requestId = "req-1", noSeCreo = true)
        val borrado = CompletableDeferred<Unit>()
        transporte.antesDeContestarBorrar = { borrado.await() }

        cobrarConTarjeta()
        advanceUntilIdle()
        viewModel.cancelarVenta()
        runCurrent()

        val intencion = store.leer("orden:order-1")
        assertNotNull("montaje: la intención observada es la de la orden", intencion)
        assertNull("montaje: no hubo cobro", intencion!!.requestId)
        assertEquals(listOf("DELETE:order-1"), transporte.llamadas)

        assertNull("sin cobro no hay nada que declarar: el botón no se ofrece", viewModel.objetivoDeLaDeclaracionDeCancelacion())
        viewModel.declararDesdeCancelacion()
        runCurrent()
        coVerify(exactly = 0) { terminalPaymentService.declararNoCobrado(any(), any()) }

        borrado.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P2 un rechazo de la declaracion se queda en Cancelacion pendiente con el motivo`() = runTest {
        enCancelacionPendiente()
        val antes = transporte.llamadas.toList()
        val delServidor = "Este cobro sí tiene señales de haber pasado. No lo declares: consulta su resultado."
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(mensaje = delServidor, code = "POSITIVE_EVIDENCE_EXISTS")

        viewModel.declararDesdeCancelacion()
        advanceTimeBy(5_000)
        runCurrent()

        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.CancelacionPendiente)
        estado as PaymentFlowState.CancelacionPendiente
        // 🔴 El texto lo escribe el SERVIDOR (cada código tiene el suyo) y se ve en la MISMA pantalla.
        assertEquals(delServidor, estado.avisoDeDeclaracion)
        assertFalse("se puede volver a consultar", estado.checking)
        // Nada se resolvió: ni consulta nueva del coordinador ni borrado, y la intención sigue viva.
        assertEquals(antes, transporte.llamadas)
        assertNotNull(store.leer("req-1"))
        assertFalse(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 sin red la declaracion desde Cancelacion pendiente no invita al efectivo y no se encola`() = runTest {
        enCancelacionPendiente()
        var declaraciones = 0
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } coAnswers {
            declaraciones++
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.SinConexion
        }

        viewModel.declararDesdeCancelacion()
        advanceTimeBy(5_000)
        runCurrent()

        val estado = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        // La duda es de ESTA venta (su propio cobro): nunca «puedes cobrar en efectivo».
        assertEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, estado.avisoDeDeclaracion)
        assertFalse(estado.checking)
        assertNotNull("la intención sigue viva", store.leer("req-1"))
        assertTrue(transporte.llamadasBorrar.isEmpty())
        // 🔴 Online-only A PROPÓSITO: se intentó una vez y no queda en ninguna cola.
        assertEquals(1, declaraciones)
        coVerify(exactly = 0) {
            syncOutbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // MARK: - C2, fix round 1 (revisión de tarea)

    @Test
    fun `P1 con el coordinador consultando la declaracion sale una vez y su respuesta se aplica`() = runTest {
        // I1: el cajero abre el diálogo; mientras lo lee, el coordinador corre solo (su reloj o al reconectar) y la
        // pantalla pasa a «consultando». Su «Sí, no se cobró» NO puede perderse por eso.
        enCancelacionPendiente()
        val consulta = CompletableDeferred<Unit>()
        transporte.antesDeContestarEstado = { consulta.await() }
        coordinador.procesarAhora("req-1")
        runCurrent()
        assertTrue(
            "montaje: el coordinador está consultando",
            (viewModel.state.value as PaymentFlowState.CancelacionPendiente).checking,
        )
        val delServidor = "Este cobro sí tiene señales de haber pasado. No lo declares: consulta su resultado."
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(mensaje = delServidor, code = "POSITIVE_EVIDENCE_EXISTS")

        viewModel.declararDesdeCancelacion()
        runCurrent()

        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1", "venue-1") }
        assertEquals(delServidor, (viewModel.state.value as PaymentFlowState.CancelacionPendiente).avisoDeDeclaracion)

        // La corrida del coordinador termina sin desenlace: el motivo sigue a la vista (es la respuesta a lo que hizo el
        // cajero, y sólo él la reemplaza con otra consulta o declaración).
        consulta.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()
        val fin = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertFalse(fin.checking)
        assertFalse(fin.declarando)
        assertEquals(delServidor, fin.avisoDeDeclaracion)
        assertNotNull(store.leer("req-1"))
    }

    @Test
    fun `P1 con la declaracion en vuelo un pendiente del coordinador no deja declarar otra vez`() = runTest {
        // Carrera 2 del reporte: el coordinador publica «pendiente» mientras la declaración va en vuelo. El botón sigue
        // apagado y un segundo toque no manda otra declaración.
        enCancelacionPendiente()
        val respuesta = CompletableDeferred<com.avoqado.pos.payment.data.ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } coAnswers { respuesta.await() }

        viewModel.declararDesdeCancelacion()
        runCurrent()
        coordinador.procesarAhora("req-1") // corre solo y vuelve a publicar «pendiente»
        advanceTimeBy(5_000)
        runCurrent()

        val enVuelo = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertTrue("la declaración sigue en vuelo: el botón sigue apagado", enVuelo.declarando)
        viewModel.declararDesdeCancelacion()
        runCurrent()
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any()) }

        respuesta.complete(com.avoqado.pos.payment.data.ResultadoDeDeclaracion.SinConexion)
        runCurrent()
        val fin = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertFalse(fin.declarando)
        assertEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, fin.avisoDeDeclaracion)
    }

    // F1 (QA en la N86, 3-nov): el aviso «Sin conexión…» no se queda cuando el coordinador ya habló con el servidor.
    @Test
    fun `F1 el aviso de sin conexion se va cuando el coordinador ya hablo con el servidor`() = runTest {
        enCancelacionPendiente()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.SinConexion
        viewModel.declararDesdeCancelacion()
        runCurrent()
        assertEquals(
            "montaje",
            CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA,
            (viewModel.state.value as PaymentFlowState.CancelacionPendiente).avisoDeDeclaracion,
        )

        // Sigue sin red: el aviso sigue, es verdad.
        transporte.programarEstados(ChargeStatusProbe.Unreachable, ChargeStatusProbe.Known("UNKNOWN", false))
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        val sinRed = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertTrue("montaje: el coordinador tampoco tuvo red", sinRed.sinRed)
        assertEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, sinRed.avisoDeDeclaracion)

        // Volvió: el coordinador ya habló con el servidor.
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        val fin = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertFalse("montaje: el coordinador ya tuvo red", fin.sinRed)
        assertNull(fin.avisoDeDeclaracion)
    }

    // D6 (QA en la N86, 3-nov): la terminal ya se soltó y la pantalla seguía diciendo que no confirma y que «se libera sola».
    @Test
    fun `D6 con la terminal ya libre la pantalla lo dice, se va el aviso de que se libera sola y la orden no se toca`() = runTest {
        enCancelacionPendiente()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(mensaje = "Todavía no.", code = "EXECUTION_STILL_ACTIVE")
        viewModel.declararDesdeCancelacion()
        runCurrent()
        assertEquals(
            "montaje",
            CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR,
            (viewModel.state.value as PaymentFlowState.CancelacionPendiente).avisoDeDeclaracion,
        )

        // Aún no se suelta: el aviso sigue, es verdad.
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        val antes = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertFalse(antes.terminalLibre)
        assertEquals(CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR, antes.avisoDeDeclaracion)

        transporte.programarEstados(
            ChargeStatusProbe.Known("TIMED_OUT", false, failureCode = "AUTO_RELEASED", outcome = "UNRESOLVED"),
        )
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        val fin = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertTrue(fin.terminalLibre)
        assertNull(fin.avisoDeDeclaracion)
        assertTrue("libera el aparato, no la venta", transporte.llamadasBorrar.isEmpty())
        assertFalse(viewModel.debeSalir.value)
    }

    @Test
    fun `D6 sin red manda el texto de sin red, aunque la ultima consulta dijera terminal libre`() = runTest {
        enCancelacionPendiente()
        transporte.programarEstados(
            ChargeStatusProbe.Known("TIMED_OUT", false, failureCode = "AUTO_RELEASED", outcome = "UNRESOLVED"),
        )
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue("montaje", (viewModel.state.value as PaymentFlowState.CancelacionPendiente).terminalLibre)

        transporte.programarEstados(ChargeStatusProbe.Unreachable)
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        val fin = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertTrue(fin.sinRed)
        assertFalse(fin.terminalLibre)
    }

    @Test
    fun `P2 si una corrida vieja del coordinador contesta pendiente tras liberar se vuelve a preguntar y la orden se cancela`() = runTest {
        // m1: la declaración vuelve «liberada» mientras una corrida del coordinador tiene el candado (su `procesarAhora` se
        // pierde), y esa corrida contesta con lo que vio ANTES de la liberación.
        enCancelacionPendiente()
        val antes = transporte.llamadas.toList()
        val respuesta = CompletableDeferred<com.avoqado.pos.payment.data.ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } coAnswers { respuesta.await() }
        val consulta = CompletableDeferred<Unit>()
        transporte.antesDeContestarEstado = { consulta.await() }
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false), noCobrado)

        viewModel.declararDesdeCancelacion()
        runCurrent()
        coordinador.procesarAhora("req-1") // la corrida vieja: su GET queda retenido
        runCurrent()
        respuesta.complete(com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada)
        runCurrent()
        consulta.complete(Unit) // contesta lo de antes: «no consta»
        advanceTimeBy(5_000)
        runCurrent()

        // 🔴 Se vuelve a preguntar UNA vez; recién con NOT_CHARGED se cancela la orden.
        assertEquals(antes + listOf("GET:req-1", "GET:req-1", "DELETE:order-1"), transporte.llamadas)
        assertNull(store.leer("req-1"))
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P1 tras liberar la pantalla sigue en Cancelacion pendiente hasta que el coordinador cierre`() = runTest {
        // m4 (a) y m2: el ViewModel no cierra nada por su cuenta, y el motivo de un rechazo anterior no se queda al lado
        // de «Consultando…».
        enCancelacionPendiente()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(mensaje = "Todavía no.", code = "EXECUTION_STILL_ACTIVE")
        viewModel.declararDesdeCancelacion()
        runCurrent()
        // C4 (P5): con `EXECUTION_STILL_ACTIVE` la pantalla dice el texto honesto, también desde «Cancelación pendiente».
        assertEquals("montaje: un primer intento rechazado", CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR,
            (viewModel.state.value as PaymentFlowState.CancelacionPendiente).avisoDeDeclaracion)

        val consulta = CompletableDeferred<Unit>()
        transporte.antesDeContestarEstado = { consulta.await() }
        transporte.programarEstados(noCobrado)
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada
        viewModel.declararDesdeCancelacion()
        runCurrent()

        val intermedio = viewModel.state.value
        assertTrue("sigue en la cancelación: $intermedio", intermedio is PaymentFlowState.CancelacionPendiente)
        intermedio as PaymentFlowState.CancelacionPendiente
        assertTrue("consultando mientras el coordinador pregunta", intermedio.checking)
        assertNull("el rechazo viejo ya no se muestra", intermedio.avisoDeDeclaracion)
        assertFalse(viewModel.debeSalir.value)
        assertTrue("la orden todavía no se toca", transporte.llamadasBorrar.isEmpty())

        consulta.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `P2 una sesion vencida al declarar desde Cancelacion pendiente pide confirmar otra vez`() = runTest {
        // m4 (b): la red funcionó; decir «sin conexión» sería falso. La declaración no se reenvió sola.
        enCancelacionPendiente()
        val antes = transporte.llamadas.toList()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.SesionRenovada

        viewModel.declararDesdeCancelacion()
        runCurrent()

        val estado = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertEquals(CancelacionDeCobro.DECLARACION_SESION_RENOVADA, estado.avisoDeDeclaracion)
        assertFalse(estado.declarando)
        assertEquals(antes, transporte.llamadas)
        assertNotNull(store.leer("req-1"))
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any()) }
    }

    @Test
    fun `P2 una respuesta de la declaracion que llega con la cancelacion ya cerrada no repinta la pantalla`() = runTest {
        // m4 (c): mientras la declaración va en vuelo, la terminal confirma sola y el coordinador cierra la cancelación.
        // La generación no cambió: lo que impide repintar es que la pantalla ya no observa ESA cancelación.
        enCancelacionPendiente()
        val respuesta = CompletableDeferred<com.avoqado.pos.payment.data.ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } coAnswers { respuesta.await() }
        viewModel.declararDesdeCancelacion()
        runCurrent()

        transporte.programarEstados(noCobrado) // D1: el cancel aceptado ahora conserva la venta
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue("montaje: el coordinador cerró y el flujo sale", viewModel.debeSalir.value)
        val tras = viewModel.state.value
        val llamadas = transporte.llamadas.toList()

        respuesta.complete(com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(mensaje = "tarde", code = null))
        runCurrent()

        assertEquals("la respuesta tardía no repinta nada", tras, viewModel.state.value)
        assertFalse(viewModel.state.value is PaymentFlowState.CancelacionPendiente)
        assertEquals(llamadas, transporte.llamadas)
    }

    @Test
    fun `P2 una respuesta de la declaracion que llega despues de Salir no repinta la pantalla`() = runTest {
        // m4 (c), el caso que nombró la revisión: el cajero sale con la declaración en vuelo.
        enCancelacionPendiente()
        val respuesta = CompletableDeferred<com.avoqado.pos.payment.data.ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1") } coAnswers { respuesta.await() }
        viewModel.declararDesdeCancelacion()
        runCurrent()

        viewModel.salirDejandoPendiente()
        val tras = viewModel.state.value
        val llamadas = transporte.llamadas.toList()
        respuesta.complete(com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada)
        runCurrent()

        assertEquals(tras, viewModel.state.value)
        assertTrue(viewModel.debeSalir.value)
        assertEquals("la intención sigue para el coordinador", 1, store.todas().size)
        assertEquals(llamadas, transporte.llamadas)
    }

    // MARK: - C4 (22-oct, P4): el MESERO declara desde «Cancelación pendiente» con el PIN de un gerente
    //
    // El PIN entra en el camino ÚNICO de la declaración (`declarar`), así que vale igual aquí que en «Cobro sin confirmar».
    // La bandera propia (`declarando`) se respeta mientras se pide el PIN y se repite la declaración.

    private val pideGerente = com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada(
        mensaje = "Pide a un gerente que ingrese su PIN para confirmar que este cobro no pasó.",
        code = "SUPERVISOR_AUTHORIZATION_REQUIRED",
    )

    @Test
    fun `P1 mesero en Cancelacion pendiente - PIN, declara y el coordinador cancela la orden`() = runTest {
        enCancelacionPendiente()
        val antes = transporte.llamadas.toList()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1", null) } returns pideGerente
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1", "1234") } returns
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada
        // Tras la declaración, el servidor ya dice que no se cobró.
        transporte.programarEstados(noCobrado)

        viewModel.declararDesdeCancelacion()
        runCurrent()

        val peticion = viewModel.pidiendoPinDeGerente.value
        assertNotNull("el servidor pidió gerente: se abre el teclado", peticion)
        assertEquals(com.avoqado.pos.payment.data.model.OrigenDeLaDeclaracion.CANCELACION_PENDIENTE, peticion!!.origen)
        assertTrue(
            "la bandera propia se respeta mientras se pide el PIN",
            (viewModel.state.value as PaymentFlowState.CancelacionPendiente).declarando,
        )
        viewModel.declararDesdeCancelacion() // un segundo toque no manda otra declaración
        runCurrent()
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any(), any()) }
        assertEquals("nada se resolvió todavía", antes, transporte.llamadas)

        viewModel.enviarPinDeGerente("1234")
        advanceTimeBy(5_000)
        runCurrent()

        assertNull("con el PIN aceptado el teclado se cierra", viewModel.pidiendoPinDeGerente.value)
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1", "venue-1", "1234") }
        // 🔴 Igual que con la declaración del cajero: el ViewModel NO borra la orden. El coordinador vuelve a preguntar y,
        // sólo porque CONSTA que no se cobró, la cancela.
        assertEquals(antes + listOf("GET:req-1", "DELETE:order-1"), transporte.llamadas)
        coVerify(exactly = 0) { orderRepository.cancelOrder(any(), any(), any()) }
        assertNull("la intención se cerró", store.leer("req-1"))
        assertTrue("con la orden cancelada, el flujo se cierra", viewModel.debeSalir.value)
    }

    @Test
    fun `P1 cerrar el teclado del PIN sin teclear deja el boton vivo y la bandera en falso`() = runTest {
        enCancelacionPendiente()
        val antes = transporte.llamadas.toList()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1", null) } returns pideGerente
        viewModel.declararDesdeCancelacion()
        runCurrent()
        val peticion = viewModel.pidiendoPinDeGerente.value
        assertNotNull("montaje: el teclado está abierto", peticion)

        viewModel.cerrarTecladoDelPin(peticion!!.id)
        runCurrent()

        assertNull(viewModel.pidiendoPinDeGerente.value)
        val estado = viewModel.state.value as PaymentFlowState.CancelacionPendiente
        assertFalse("el teclado cerrado no deja muerto el botón", estado.declarando)
        // Cerrar = cancelar: la declaración falla como fallaba antes de C4, con el motivo del SERVIDOR.
        assertEquals(pideGerente.mensaje, estado.avisoDeDeclaracion)
        assertEquals(antes, transporte.llamadas)
        assertNotNull("la intención sigue viva", store.leer("req-1"))

        // La bandera volvió a falso: un toque nuevo SÍ declara.
        viewModel.declararDesdeCancelacion()
        runCurrent()
        coVerify(exactly = 2) { terminalPaymentService.declararNoCobrado("req-1", "venue-1", null) }
        assertNotNull("y el servidor vuelve a pedir el PIN", viewModel.pidiendoPinDeGerente.value)
    }

    @Test
    fun `P2 si la cancelacion se resuelve sola con el teclado abierto el teclado se va y un PIN tardio no declara`() = runTest {
        enCancelacionPendiente()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", "venue-1", null) } returns pideGerente
        viewModel.declararDesdeCancelacion()
        runCurrent()
        assertNotNull("montaje: el teclado está abierto", viewModel.pidiendoPinDeGerente.value)

        // La terminal confirma sola: el coordinador cierra la cancelación.
        transporte.programarEstados(noCobrado) // D1: el cancel aceptado ahora conserva la venta
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue("montaje: el coordinador cerró y el flujo sale", viewModel.debeSalir.value)
        assertNull("ya no hay nada que declarar: el teclado se va", viewModel.pidiendoPinDeGerente.value)
        viewModel.enviarPinDeGerente("1234")
        runCurrent()
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any(), any()) }
    }

    // MARK: - D1 (hz:34b8fc6d:D1): la terminal aceptó el cancel, la venta se conserva para «Reintentar tarjeta»

    private val conservada = PaymentFlowState.Error(CancelacionDeCobro.TEXTO_CANCELADO_REINTENTAR, PaymentErrorSource.CANCELADO)

    /** Cada `orderId` con que salió un cobro a la terminal; todos quedan en vuelo. */
    private val ordenesEnviadas = mutableListOf<String?>()

    /** Cobra con tarjeta, cancela con el cobro en vuelo y la terminal acepta el cancel: queda la venta conservada. */
    private fun kotlinx.coroutines.test.TestScope.ventaConservada(cart: CartState = cartConPinDeCuenta()) {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            ordenesEnviadas += arg<String?>(4)
            kotlinx.coroutines.delay(600_000)
            TerminalPaymentResult.Undetermined("x", "req-1")
        }
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", "venue-1")
        transporte.programarEstados(cancelado)

        cobrarConTarjeta(cart)
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("montaje", conservada, viewModel.state.value)
    }

    @Test
    fun `D1 - cancelar en vuelo con cancel aceptado muestra Reintentar tarjeta y no borra la orden`() = runTest {
        ventaConservada()

        assertEquals(listOf("CANCEL:req-1", "GET:req-1"), transporte.llamadas)
        assertTrue("la orden no se borra", transporte.llamadasBorrar.isEmpty())
        assertFalse("la pantalla se queda", viewModel.debeSalir.value)
        assertNull("el PIN de cuenta no se suelta", viewModel.pinDeCuentaGastado())
        assertTrue("la intención salió del disco", store.todas().isEmpty())
    }

    @Test
    fun `D1 - Reintentar tarjeta cobra la MISMA orden sin crear orden ni pedir PIN`() = runTest {
        ventaConservada()
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-2", "t1", "venue-1")

        viewModel.retry()
        runCurrent()
        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SelectingTerminal)
        viewModel.selectTerminalAndPay("t1")
        runCurrent()

        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SentToTerminal)
        assertEquals(listOf<String?>("order-1", "order-1"), ordenesEnviadas)
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertNull(viewModel.pinDeCuentaGastado())
        assertTrue(transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `D1 - Cancelar venta borra la orden directo y suelta el PIN`() = runTest {
        ventaConservada()
        var intencionDelBorrado: com.avoqado.pos.payment.data.IntencionDeCancelarCobro? = null
        transporte.antesDeContestarBorrar = { intencionDelBorrado = store.leer("orden:order-1") }

        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("sin otro cancel del cobro ya cancelado", listOf("CANCEL:req-1", "GET:req-1", "DELETE:order-1"), transporte.llamadas)
        assertNotNull("borra con la intención de sólo-orden", intencionDelBorrado)
        assertNull(intencionDelBorrado!!.requestId)
        assertTrue(viewModel.debeSalir.value)
        assertEquals("tok-cuenta", viewModel.pinDeCuentaGastado())
        assertFalse(viewModel.state.value == conservada)
    }

    @Test
    fun `D1 - cancelar el reintento en Procesando antes de enviar borra como hoy`() = runTest {
        ventaConservada()
        val caja = CompletableDeferred<Unit>()
        coEvery { cashDrawerRepository.getOpenSession() } coAnswers { caja.await(); null }
        viewModel.retry()
        runCurrent()
        viewModel.selectTerminalAndPay("t1")
        runCurrent()
        assertTrue("montaje: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Processing)
        val antes = transporte.llamadas.toList()

        // El servicio todavía nombra al cobro ya cancelado: es el conservado, así que no se vuelve a cancelar.
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        caja.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("sólo se borra la orden", antes + listOf("DELETE:order-1"), transporte.llamadas)
        assertEquals("no sale un cobro nuevo", listOf<String?>("order-1"), ordenesEnviadas)
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `D1 - cancelar desde el selector de terminales tras Reintentar tarjeta borra sin volver a cancelar el cobro`() = runTest {
        ventaConservada()
        // El POST viejo por fin contesta: el último intento de este flujo es el cobro conservado.
        advanceTimeBy(600_000)
        runCurrent()
        viewModel.retry()
        runCurrent()
        assertTrue("montaje: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SelectingTerminal)

        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("CANCEL:req-1", "GET:req-1", "DELETE:order-1"), transporte.llamadas)
        assertTrue(viewModel.debeSalir.value)
        assertEquals("tok-cuenta", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D1 - con vales no se pone la marca`() = runTest {
        val sesion = com.avoqado.pos.areatickets.data.AreaTicketCheckout(
            id = "checkout-vales", status = "MATERIALIZED", version = 2,
            expiresAt = "2026-10-21T00:00:00.000Z", createdAt = "2026-10-20T00:00:00.000Z",
            order = com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder(
                id = "order-vales", orderNumber = "AREA-77", paymentStatus = "PENDING", status = "OPEN",
                paidAmount = "0.00", total = "3.00", remainingBalance = "3.00",
            ),
            tickets = listOf(
                com.avoqado.pos.areatickets.data.AreaTicket(
                    id = "vale-a", code = "947a", status = "CLAIMED",
                    fulfillmentArea = com.avoqado.pos.areatickets.data.AreaTicketArea(id = "cocina", name = "Cocina", fulfillmentMode = "PICKUP"),
                    subtotal = "3.00", total = "3.00", issuedAt = "2026-10-20T00:00:00.000Z",
                    lines = listOf(
                        com.avoqado.pos.areatickets.data.AreaTicketLine(
                            id = "a", clientLineId = "c-a", productNameSnapshot = "Torta", quantity = "1", unitPrice = "3.00", total = "3.00",
                        ),
                    ),
                ),
            ),
            totals = com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals(subtotal = "3.00", discountAmount = "0.00", total = "3.00"),
        )
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            kotlinx.coroutines.delay(600_000)
            TerminalPaymentResult.Undetermined("x", "req-1")
        }
        every { terminalPaymentService.intentoEnVuelo() } returns IntentoDeCobroEnVuelo("req-1", "t1", "venue-1")
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))
        val vale = CartItem(
            id = "area-ticket:vale-a:a", type = CartItemType.CustomAmount, name = "Torta", unitPrice = 300,
            areaTicketId = "vale-a", areaTicketLineId = "a", locked = true,
        )

        cobrarConTarjeta(CartState(items = listOf(vale)))
        advanceTimeBy(1_000)
        assertTrue("montaje: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SentToTerminal)
        viewModel.cancelarVenta()
        runCurrent()

        assertEquals(false, store.leer("req-1")?.conservarSiCancelAceptado)
    }

    @Test
    fun `D1 - Salir queda pendiente apaga la marca y al constar borra`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))
        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue("montaje", store.leer("req-1")!!.conservarSiCancelAceptado)

        viewModel.salirDejandoPendiente()
        assertFalse(store.leer("req-1")!!.conservarSiCancelAceptado)
        transporte.programarEstados(cancelado)
        coordinador.procesarAhora("req-1")
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(store.todas().isEmpty())
    }

    @Test
    fun `D1 - Revisar otro cobro que no se realizo cierra el flujo y borra la venta conservada`() = runTest {
        ventaConservada()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            ContextoDeCobro(requestId = "req-vieja", venueId = "venue-1", terminalId = "t1", orderId = "orden-vieja",
                amountCents = 1500, tipCents = 0, desdeMillis = System.currentTimeMillis()),
        )
        coEvery { terminalPaymentService.resolveOutcome("req-vieja") } returns
            TerminalPaymentResult.Error("No se cobró.", requestId = "req-vieja")
        viewModel.retry()
        advanceUntilIdle()

        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("montaje: el flujo se cierra", "El cobro anterior no se realizó", viewModel.previousChargeResolved.value)
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
    }

    @Test
    fun `D1 - Reintentar tarjeta con Cancelar venta en curso no abre el selector ni cobra`() = runTest {
        ventaConservada()
        var estadoTrasReintentar: PaymentFlowState? = null
        // Toque viejo de «Reintentar tarjeta» que llega con el borrado ya en curso.
        transporte.antesDeContestarBorrar = {
            viewModel.retry()
            estadoTrasReintentar = viewModel.state.value
        }

        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue("$estadoTrasReintentar", estadoTrasReintentar is PaymentFlowState.CancelandoCobro)
        assertEquals("no sale un cobro nuevo", listOf<String?>("order-1"), ordenesEnviadas)
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
        assertEquals("tok-cuenta", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D1 - Salir queda pendiente al revisar otro cobro con la venta conservada la borra`() = runTest {
        ventaConservada()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            ContextoDeCobro(requestId = "req-vieja", venueId = "venue-1", terminalId = "t1", orderId = "orden-vieja",
                amountCents = 1500, tipCents = 0, desdeMillis = System.currentTimeMillis()),
        )
        coEvery { terminalPaymentService.resolveOutcome("req-vieja") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-vieja")
        viewModel.retry()
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        assertTrue("montaje", (viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)

        viewModel.salirDejandoPendiente()
        advanceTimeBy(5_000)
        runCurrent()

        assertTrue(viewModel.debeSalir.value)
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
    }

    @Test
    fun `D1 - la X con la venta conservada la borra`() = runTest {
        ventaConservada()
        viewModel.retry()
        runCurrent()

        viewModel.alSalirSinCobrar()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
    }

    @Test
    fun `D1 - una venta nueva con la venta anterior conservada borra la anterior`() = runTest {
        ventaConservada()

        viewModel.startPaymentFlow(cardCart())
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        // La venta nueva no hereda la conservada: al salir no borra nada más.
        viewModel.alSalirSinCobrar()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
    }

    @Test
    fun `D1 - cobrar en efectivo la venta conservada la paga y al salir no la borra`() = runTest {
        ventaConservada()
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null))

        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        runCurrent()
        viewModel.confirmCashPreset(2_000)
        advanceUntilIdle()
        viewModel.alSalirSinCobrar()
        advanceTimeBy(5_000)
        runCurrent()

        coVerify(exactly = 1) { orderRepository.recordCashPayment("order-1", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) }
        assertTrue("la venta pagada nunca se borra", transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `D1 - cierre por silencio borra y sale como hoy`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(
            ChargeStatusProbe.Known("FAILED", inProgress = false, outcome = "NOT_CHARGED", outcomeEvidence = "NO_EVIDENCE_AFTER_WINDOW"),
        )

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
    }

    @Test
    fun `D1 - pago dividido con cancel aceptado borra como hoy, sin la marca`() = runTest {
        stubOrdenCreada()
        cobroEnVuelo()
        transporte.programarEstados(cancelado)
        var marca: Boolean? = null
        transporte.antesDeContestarCancel = { marca = store.leer("req-1")?.conservarSiCancelAceptado }
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("sin la marca", false, marca)
        assertEquals("borra como hoy", listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
        assertFalse(viewModel.state.value == conservada)
    }

    @Test
    fun `D1 - Cancelar desde el rechazo del banco no lleva la marca`() = runTest {
        stubOrdenCreada()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.", requestId = "req-1")
        every { terminalPaymentService.contextoDe("req-1") } returns
            ContextoDeCobro(requestId = "req-1", venueId = "venue-1", terminalId = "t1", orderId = "order-1")
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta()
        advanceUntilIdle()
        viewModel.cancelarVenta()
        runCurrent()

        assertEquals(false, store.leer("req-1")?.conservarSiCancelAceptado)
    }

    @Test
    fun `D1 - la cuenta de una mesa no lleva la marca`() = runTest {
        tableSession.start(
            TableSession.Active(
                tableId = "mesa-1", tableNumber = "4", areaName = null, orderId = "orden-mesa", orderNumber = "0042",
                version = 1, totalCents = 1500, mode = TableSession.Mode.PAYING,
            ),
        )
        cobroEnVuelo()
        transporte.programarEstados(ChargeStatusProbe.Known("UNKNOWN", false))

        cobrarConTarjeta()
        advanceTimeBy(1_000)
        viewModel.cancelarVenta()
        runCurrent()

        assertEquals(false, store.leer("req-1")?.conservarSiCancelAceptado)
    }

    // MARK: - hz:afea9bc6:D5 · con tarjeta, la venta salió más cara de lo que enseñaba la pantalla

    /** «3 por $100» con $10 de descuento: la pantalla dice $90. Sin el paquete, a precio de lista son $110. */
    private fun cartConPaquete(cupon: String? = null) = CartState(
        items = listOf(
            CartItem(
                id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Pan", unitPrice = 10_000,
                promotionInstanceId = "inst-1", promotionName = "3 por $100", promotionId = "promo-1", promotionGroupId = "g1", promotionOptionId = "o1",
            ),
        ),
        orderDiscount = com.avoqado.pos.pos.data.model.Discount(id = "d1", name = "Diez pesos", type = "FIXED", value = 10.0, couponCode = cupon),
    )

    private val cobradoEnLaTerminal = mutableListOf<Pair<Int, String?>>()

    /** Con un premio, el alta lleva también cuál es y cuánto se esperaba que restara. */
    private fun elServidorRegistra(venta: OrderData) {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), stampRewardId = any(), stampRewardExpectedDiscount = any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = venta))
    }

    private fun elServidorRegistra(pesos: Double) {
        elServidorRegistra(OrderData(id = "order-1", orderNumber = "77", total = pesos))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } answers {
            cobradoEnLaTerminal += secondArg<Int>() to args.firstOrNull { it == "order-1" } as String?
            TerminalPaymentResult.Error("Terminal offline")
        }
    }

    private val seDetuvo = "Un precio de la cuenta cambió. El total es $110.00. No se cobró nada."

    @Test
    fun `P1 D5 - el paquete termino a media venta - no va a la terminal, se dice el total y el segundo toque cobra ESA venta`() = runTest {
        elServidorRegistra(110.0)
        assertEquals("montaje: la pantalla dice 90", 9_000, cartConPaquete().totalCents)

        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()

        assertEquals("a la terminal no le llega un importe que nadie vio", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
        assertEquals(seDetuvo, viewModel.avisoDePrecio.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_000), viewModel.state.value)

        viewModel.descartarAvisoDePrecio()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("una sola vez, sobre la misma venta", listOf<Pair<Int, String?>>(11_000 to "order-1"), cobradoEnLaTerminal)
        assertNull("el total ya se vio: no se vuelve a detener", viewModel.avisoDePrecio.value)
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `P1 D5 - lo mismo si el cupon cambio de valor`() = runTest {
        elServidorRegistra(95.0)
        cobrarConTarjeta(cartConPaquete(cupon = "BIENVENIDA"))
        advanceUntilIdle()

        assertEquals(emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
        assertEquals("Un precio de la cuenta cambió. El total es $95.00. No se cobró nada.", viewModel.avisoDePrecio.value)
    }

    /** hz:afea9bc6:D8 (Codex r3 #1): el SERVIDOR no compara el total de una venta con premio si trae un paquete. La pantalla dice $90 + $5. */
    @Test
    fun `P1 D8 - el paquete termino y hay un premio - tampoco va a la terminal sin volver a elegir`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        elServidorRegistra(115.0)
        elServidorRegistra(
            OrderData(
                id = "order-1", orderNumber = "77", total = 115.0,
                items = listOf(com.avoqado.pos.payment.data.model.CreatedOrderItemData(orderPromotionId = "op1", total = 120.0)),
                promotions = listOf(com.avoqado.pos.payment.data.model.OrderPromotionData(id = "op1", instanceId = "inst-1")),
                stampReward = com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = true, discountAmount = 10.0),
            ),
        )
        val cart = cartConPaquete().copy(
            orderDiscount = null,
            pendingStampReward = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "rw1", etiqueta = "Diez", tipo = "FIXED_AMOUNT", valor = 10.0),
        )
        assertEquals("montaje: la pantalla dice 90", 9_000, cart.totalCents)
        viewModel.startPaymentFlow(cart)
        viewModel.submitTip(500)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("a la terminal no le llega un importe que nadie vio", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
        assertEquals("Un precio de la cuenta cambió. El total es $115.00. No se cobró nada.", viewModel.avisoDePrecio.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_500), viewModel.state.value)

        viewModel.descartarAvisoDePrecio()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals("una sola vez, sobre la misma venta", listOf<Pair<Int, String?>>(11_000 to "order-1"), cobradoEnLaTerminal)
        coVerify(exactly = 1) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), stampRewardId = "rw1", stampRewardExpectedDiscount = 1_000, capturedVenueId = any())
        }
    }

    /**
     * Codex r4 y r5 #1: con un premio de 10 %, el paquete cambia y el premio ya no cuadra: el SERVIDOR no lo aplica. Suba un centavo ($100.04 a
     * $100.05) o baje ($100 a $99), el total queda más alto de lo que vio la cajera, y tampoco si el paquete no cambió y sólo se cayó el premio.
     */
    @Test
    fun `P1 D8 - el paquete cambio y por eso se cayo el premio - tampoco va a la terminal, suba o baje el paquete`() = runTest {
        for ((visto, cobrado, premioDeAhora) in listOf(Triple(10_004, 100.05, 10.01), Triple(10_000, 99.0, 9.9), Triple(10_000, 100.0, 12.0))) {
            val caso = "paquete $visto -> $cobrado"
            setup()
            cobradoEnLaTerminal.clear()
            elServidorRegistra(cobrado)
            elServidorRegistra(
                OrderData(
                    id = "order-1", orderNumber = "77", total = cobrado,
                    items = listOf(com.avoqado.pos.payment.data.model.CreatedOrderItemData(orderPromotionId = "op1", total = cobrado)),
                    promotions = listOf(com.avoqado.pos.payment.data.model.OrderPromotionData(id = "op1", instanceId = "inst-1")),
                    stampReward = com.avoqado.pos.payment.data.model.StampRewardOnOrder(
                        applied = false, code = "STAMP_REWARD_AMOUNT_CHANGED", discount = premioDeAhora,
                    ),
                ),
            )
            val base = cartConPaquete()
            val carrito = base.copy(
                items = base.items.map { it.copy(unitPrice = visto) },
                orderDiscount = null,
                pendingStampReward = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "rw1", etiqueta = "10 %", tipo = "PERCENTAGE", valor = 10.0),
            )
            assertEquals("$caso, montaje: la pantalla ya resta el premio", visto - 1_000, carrito.totalCents)
            viewModel.startPaymentFlow(carrito)
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            viewModel.selectTerminalAndPay("t1")
            advanceUntilIdle()

            assertEquals("$caso: a la terminal no le llega un importe que nadie vio", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
            val pesos = String.format(java.util.Locale.US, "%.2f", cobrado)
            assertEquals(caso, "Un precio de la cuenta cambió. El total es $$pesos. No se cobró nada.", viewModel.avisoDePrecio.value)

            viewModel.descartarAvisoDePrecio()
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            viewModel.selectTerminalAndPay("t1")
            advanceUntilIdle()
            assertEquals("$caso: una sola vez, sobre la misma venta", listOf<Pair<Int, String?>>(Math.round(cobrado * 100).toInt() to "order-1"), cobradoEnLaTerminal)
        }
    }

    @Test
    fun `P1 D5 - la propina ya elegida va en el total que se dice y se cobra aparte`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        elServidorRegistra(115.0) // el SERVIDOR devuelve el total con la propina que se le mandó
        viewModel.startPaymentFlow(cartConPaquete())
        viewModel.submitTip(500)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_500), viewModel.state.value)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals(listOf<Pair<Int, String?>>(11_000 to "order-1"), cobradoEnLaTerminal)
    }

    @Test
    fun `D5 - si sale igual, mas barata o por un centavo de redondeo va directo, como hoy`() = runTest {
        for ((pesos, cobra) in listOf(90.0 to 9_000, 80.0 to 8_000, 90.01 to 9_001)) {
            cobradoEnLaTerminal.clear()
            elServidorRegistra(pesos)
            cobrarConTarjeta(cartConPaquete())
            advanceUntilIdle()
            assertEquals("$pesos", listOf<Pair<Int, String?>>(cobra to "order-1"), cobradoEnLaTerminal)
            assertNull("$pesos", viewModel.avisoDePrecio.value)
        }
    }

    @Test
    fun `P1 D5 - salir con la X tras el aviso cancela esa venta, sin cuenta por cobrar, y suelta el PIN que gasto`() = runTest {
        elServidorRegistra(110.0)
        // El 10 % del catálogo con el PIN del gerente: de $100 a $90, como el fijo.
        val cart = cartConPinDeCuenta().let { it.copy(items = cartConPaquete().items) }
        assertEquals("montaje", "tok-cuenta" to 9_000, cart.autorizacionQueViaja to cart.totalCents)
        cobrarConTarjeta(cart)
        advanceUntilIdle()

        assertTrue("la venta ya existe y nadie la ha cobrado", viewModel.ventaCreadaSinCobrar())
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
        assertEquals("el SERVIDOR ya gastó ese PIN: el siguiente «Cobrar» pide otro", "tok-cuenta", viewModel.pinDeCuentaGastado())
    }

    @Test
    fun `D5 - un descuento que se puso solo no dispara el aviso - el SERVIDOR respeta el que vio el cliente`() = runTest {
        elServidorRegistra(125.0)
        val limonada = CartItem(
            id = "line-2", type = CartItemType.ProductItem("prod-2"), name = "Limonada", unitPrice = 5_000,
            automatico = com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1", "Hora feliz", 30.0, "firma-1", "2026-12-29T00:30:00Z"),
        )
        val cart = cartConPaquete().let { it.copy(items = it.items + limonada) }
        assertEquals("montaje: 100 + 35 − 10", 12_500, cart.totalCents)
        cobrarConTarjeta(cart)
        advanceUntilIdle()

        assertEquals(listOf<Pair<Int, String?>>(12_500 to "order-1"), cobradoEnLaTerminal)
        assertNull(viewModel.avisoDePrecio.value)
    }

    /** El mismo hueco, en el camino hermano: el efectivo no alcanzó, la venta ya existe y la cajera sale con la X. */
    @Test
    fun `P1 D5 - efectivo que no alcanzo con el cupon - la X tambien cancela esa venta`() = runTest {
        elServidorRegistra(95.0)
        viewModel.startPaymentFlow(cartConPaquete(cupon = "BIENVENIDA"))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        assertFalse("todavía no se crea nada", viewModel.ventaCreadaSinCobrar())
        viewModel.processCashPayment(9_000)
        advanceUntilIdle()

        assertEquals("montaje: vuelve a elegir", PaymentFlowState.SelectingPaymentMethod(9_500), viewModel.state.value)
        assertTrue(viewModel.ventaCreadaSinCobrar())
    }

    @Test
    fun `P1 D5 - con la venta ya creada no se divide - abriria otra`() = runTest {
        elServidorRegistra(110.0)
        viewModel.startPaymentFlow(cartConPaquete())
        assertNull("antes de crearla, como hoy", viewModel.motivoSinDividir())
        assertFalse(viewModel.ventaCreadaSinCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals("Para dividir, cierra el cobro y vuelve a tocar «Cobrar»", viewModel.motivoSinDividir())

        viewModel.startPaymentFlow(cartConPaquete())
        assertNull("la venta siguiente no lo hereda", viewModel.motivoSinDividir())
        assertFalse(viewModel.ventaCreadaSinCobrar())
    }

    @Test
    fun `P1 D5 - si despues del aviso paga en efectivo, se registra sobre la misma venta por el total nuevo`() = runTest {
        elServidorRegistra(110.0)
        every { cashPaymentRepository.processCashPayment(any(), any()) } answers { CashPaymentResult.Success(changeCents = secondArg<Int>() - firstArg<Int>()) }
        val registrado = mutableListOf<Pair<Any?, Any?>>()
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
        } answers { registrado += args[0] to args[1]; Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null)) }
        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()

        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        assertTrue("la X desde el efectivo también la cancela", viewModel.ventaCreadaSinCobrar())
        viewModel.processCashPayment(20_000)
        advanceUntilIdle()

        assertEquals(listOf<Pair<Any?, Any?>>("order-1" to 11_000), registrado)
        assertEquals(9_000, (viewModel.state.value as PaymentFlowState.Success).changeAmount)
        assertFalse("ya cobrada: nada que cancelar", viewModel.ventaCreadaSinCobrar())
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    /** Otra venta dejó un cobro en duda en esta tableta: el selector de terminal lo avisa con «Revisar». */
    private fun hayOtroCobroEnDuda() {
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            ContextoDeCobro(requestId = "req-vieja", venueId = "venue-1", terminalId = "t1", orderId = "orden-vieja",
                amountCents = 1500, tipCents = 0, desdeMillis = System.currentTimeMillis()),
        )
        coEvery { terminalPaymentService.resolveOutcome("req-vieja", any(), any()) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-vieja")
    }

    @Test
    fun `P1 D5 - con la venta ya creada el aviso de otro cobro va sin Revisar - de ahi no se regresa a ella`() = runTest {
        elServidorRegistra(110.0)
        hayOtroCobroEnDuda()
        assertTrue("antes de crearla, como siempre", viewModel.puedeRevisarOtroCobro())
        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()
        viewModel.descartarAvisoDePrecio()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertNotNull("el aviso se sigue leyendo", viewModel.avisoDeOtroCobro.value)
        assertFalse(viewModel.puedeRevisarOtroCobro())
        viewModel.revisarCobroDeOtraVenta("req-vieja") // un toque que ya venía en camino
        advanceUntilIdle()
        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SelectingTerminal)

        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertEquals("nada llegó a la terminal", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
    }

    // Codex r3: dos toques casi juntos; el segundo sale de la pantalla anterior, cuando el cobro ya cambió de paso.

    @Test
    fun `P1 D5 - un toque atrasado en la terminal no manda el total nuevo sin volver a elegir`() = runTest {
        elServidorRegistra(110.0)
        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()

        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("nadie eligió pagar 110", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_000), viewModel.state.value)
    }

    @Test
    fun `P1 D5 - Revisar y F4 juntos - con la revision de otro cobro abierta el toque atrasado no cobra`() = runTest {
        elServidorRegistra(110.0)
        hayOtroCobroEnDuda()
        viewModel.startPaymentFlow(cartConPaquete(), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta("req-vieja")

        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertEquals(emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
    }

    @Test
    fun `P1 D5 - F4 y Esc juntos - cerrar mientras se abre el selector de terminal tambien cancela la venta`() = runTest {
        elServidorRegistra(110.0)
        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)

        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SelectingTerminal)
        assertTrue("la ✕ pasa por la cancelación durable", viewModel.ventaCreadaSinCobrar())
    }

    /** Codex r4: el orden inverso. La X ya mandó borrar la venta y llega [toque] de la pantalla anterior: la cancelación manda. */
    private fun kotlinx.coroutines.test.TestScope.trasLaXNoCobra(antes: () -> Unit, toque: () -> Unit) {
        elServidorRegistra(110.0)
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        cobrarConTarjeta(cartConPaquete())
        advanceUntilIdle()
        antes()
        runCurrent()
        val borrado = CompletableDeferred<Unit>()
        transporte.antesDeContestarBorrar = { borrado.await() }

        viewModel.cancelarVenta()
        toque()
        runCurrent()

        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.CancelandoCobro)
        borrado.complete(Unit)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("a la terminal no le llega nada", emptyList<Pair<Int, String?>>(), cobradoEnLaTerminal)
        verify(exactly = 0) { cashPaymentRepository.processCashPayment(any(), any()) }
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue("la cancelación termina y cierra el cobro", viewModel.debeSalir.value)
    }

    @Test
    fun `P1 D5 - Esc y F4 juntos - con la venta cancelandose la terminal elegida tarde no cobra`() = runTest {
        trasLaXNoCobra(antes = { viewModel.selectPaymentMethod(PaymentMethod.CARD) }) { viewModel.selectTerminalAndPay("t1") }
    }

    @Test
    fun `P1 D5 - con la venta cancelandose, elegir tarjeta tarde no vuelve a abrir el selector`() = runTest {
        trasLaXNoCobra(antes = {}) { viewModel.selectPaymentMethod(PaymentMethod.CARD) }
    }

    @Test
    fun `P1 D5 - con la venta cancelandose, el billete tecleado tarde no se registra`() = runTest {
        trasLaXNoCobra(antes = { viewModel.selectPaymentMethod(PaymentMethod.CASH) }) { viewModel.processCashPayment(20_000) }
    }

    @Test
    fun `P1 D5 - con la venta cancelandose, Ya pago de otra forma tarde no se registra`() = runTest {
        trasLaXNoCobra(antes = {}) {
            viewModel.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        }
    }

    @Test
    fun `P1 D5 - mientras se crea la venta no se entra a Revisar otro cobro - su respuesta cerraria esta`() = runTest {
        val alta = CompletableDeferred<Result<CreateOrderResponse>>()
        elServidorRegistra(110.0)
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers { alta.await() }
        hayOtroCobroEnDuda()
        coEvery { terminalPaymentService.resolveOutcome("req-vieja", any(), any()) } coAnswers {
            alta.await()
            kotlinx.coroutines.delay(1_000)
            TerminalPaymentResult.Error("No se cobró")
        }
        cobrarConTarjeta(cartConPaquete())
        runCurrent()

        viewModel.revisarCobroDeOtraVenta("req-vieja")
        alta.complete(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", orderNumber = "77", total = 110.0))))
        advanceUntilIdle()

        assertNull("el cobro no se cierra por el otro", viewModel.previousChargeResolved.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_000), viewModel.state.value)
        assertTrue(viewModel.ventaCreadaSinCobrar())
    }

    // MARK: - D10 (hz:afea9bc6:D10): de «Revisar ese cobro» se regresa a la venta que ya nació

    /** La terminal está ocupada por [ocupante]; el siguiente envío ya pasa. La venta de la cajera ya nació. */
    private fun cobrarConLaTerminalOcupada(alcance: String = "TERMINAL", tardaElCobro: Long = 0, cart: CartState = cardCart()) {
        stubOrdenCreada()
        cobradoEnLaTerminal.clear()
        var envios = 0
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } coAnswers {
            if (envios++ == 0) {
                TerminalPaymentResult.Error("Terminal ocupada", requestId = "req-1", noSeCreo = true,
                    bloqueador = com.avoqado.pos.payment.data.BloqueadorDeCobro("req-otra", alcance))
            } else {
                cobradoEnLaTerminal += (args[1] as Int) to (args[4] as String?)
                kotlinx.coroutines.delay(tardaElCobro)
                TerminalPaymentResult.Success(paymentId = "pago-1", requestId = "req-2")
            }
        }
        cobrarConTarjeta(cart)
    }

    private fun elOtroCobro(desenlace: TerminalPaymentResult) {
        coEvery { terminalPaymentService.resolveOutcome("req-otra", any(), any()) } returns desenlace
    }

    private val otroEnDuda = TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-otra")

    private fun regresoASuVenta() {
        assertEquals("regresa a cobrar ESTA venta", PaymentFlowState.SelectingTerminal(1500), viewModel.state.value)
        assertNull("el cobro no se cierra", viewModel.previousChargeResolved.value)
        assertFalse(viewModel.debeSalir.value)
        assertTrue("sin borrarla a escondidas: ${transporte.llamadasBorrar}", transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `P1 D10 - el otro cobro SI paso - regresa a esta venta y se cobra la misma, una sola`() = runTest {
        elOtroCobro(TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra"))
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El cobro de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.", viewModel.avisoDeLoRevisado.value?.texto)
        viewModel.descartarAvisoDeOtroCobro("req-otra")
        assertNull("«Entendido» lo quita", viewModel.avisoDeLoRevisado.value)
        verify(exactly = 1) { terminalPaymentService.reconocerCobro("req-otra") }

        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals(listOf<Pair<Int, String?>>(1500 to "order-1"), cobradoEnLaTerminal)
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `P1 D10 - el otro cobro no se realizo - regresa a esta venta y Cancelar la cancela`() = runTest {
        elOtroCobro(TerminalPaymentResult.Error("No se cobró"))
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El otro cobro no se realizó. Ya puedes cobrar esta venta.", viewModel.avisoDeLoRevisado.value?.texto)
        viewModel.cancelarVenta()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("DELETE:order-1"), transporte.llamadasBorrar)
        assertTrue(viewModel.debeSalir.value)
    }

    /** D10 con hz:15ec4b14:D11: nadie contestó del otro cobro. No es «no se realizó», y menos si es de este mismo carrito. */
    @Test
    fun `P1 D11 - del otro cobro nadie contesto - al regresar a esta venta dice que revise la terminal, no que no se realizo`() = runTest {
        val nadie = TerminalPaymentResult.Error(CardChargeDecision.NADIE_CONTESTO_MENSAJE, requestId = "req-otra", nadieContesto = true)
        val deOtra = pendienteDeAqui("req-otra", 3_000)
        for (loSupoElSelector in listOf(false, true)) for (deEstaVenta in listOf(false, true)) {
            val caso = "loSupoElSelector=$loSupoElSelector · deEstaVenta=$deEstaVenta"
            setup()
            elOtroCobro(if (loSupoElSelector) otroEnDuda else nadie)
            val carrito = cardCart()
            cobrarConLaTerminalOcupada(cart = carrito)
            advanceUntilIdle()
            val suyo = if (deEstaVenta) deOtra.copy(venta = carrito.llaveParaLaMaquina) else deOtra
            esteAparatoGuarda(suyo)
            viewModel.revisarCobroQueOcupa()
            advanceUntilIdle()
            if (loSupoElSelector) {
                every { terminalPaymentService.loteDeRevision(any()) } returns listOf(suyo)
                elOtroCobro(nadie)
                viewModel.salirDejandoPendiente()
                advanceUntilIdle()
            }

            regresoASuVenta()
            val texto = viewModel.avisoDeLoRevisado.value!!.texto
            assertTrue("$caso: $texto", texto.startsWith("Quedó un cobro de \$30.00 ${if (deEstaVenta) "de esta venta " else ""}sin confirmar"))
            assertFalse(caso, viewModel.avisoDeLoRevisado.value!!.yaCobrado)

            // Otra consulta de esta caja (el carrito, la cancelación) supo después que SÍ pasó: la línea cambia sola.
            every { terminalPaymentService.contextoDe("req-otra") } returns suyo.copy(cobrado = true)
            viewModel.releerAvisosDelSelector()
            assertTrue("$caso: lo que ya consta manda", viewModel.avisoDeLoRevisado.value!!.texto.contains("SÍ pasó"))
        }
    }

    @Test
    fun `P1 D10 - la cajera dice No se cobro - regresa a esta venta`() = runTest {
        elOtroCobro(otroEnDuda)
        coEvery { terminalPaymentService.declararNoCobrado("req-otra", any(), any()) } returns com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Liberada
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        viewModel.declararNoCobrado()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El otro cobro no se realizó. Ya puedes cobrar esta venta.", viewModel.avisoDeLoRevisado.value?.texto)
    }

    @Test
    fun `P1 D10 - salir sin saber como quedo el otro - regresa a esta venta y la consulta tardia no la mueve`() = runTest {
        elOtroCobro(otroEnDuda)
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        assertFalse("en «Terminal ocupada» todavía no se revisa nada", viewModel.salirRegresaAEstaVenta())
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        assertTrue("el botón dice a dónde lleva", viewModel.salirRegresaAEstaVenta())

        coEvery { terminalPaymentService.resolveOutcome("req-otra", any(), any()) } coAnswers {
            kotlinx.coroutines.delay(2_000)
            TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra")
        }
        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        regresoASuVenta()
        val aviso = viewModel.avisoDeLoRevisado.value
        assertEquals("Quedó un cobro sin confirmar en otra venta. Si es esta misma venta, no la cobres otra vez.", aviso?.texto)
        viewModel.descartarAvisoDeOtroCobro("req-otra")
        assertNull("«Entendido» quita la línea", viewModel.avisoDeLoRevisado.value)
        verify(exactly = 0) { terminalPaymentService.reconocerCobro("req-otra") } // y no lo da por confirmado
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals(listOf<Pair<Int, String?>>(1500 to "order-1"), cobradoEnLaTerminal)
    }

    /** Codex r1 #2: la respuesta (o el primer toque) ya regresó a la venta y el botón de la pantalla anterior todavía alcanza a tocarse. */
    @Test
    fun `P1 D10 - Volver a esta venta tocado justo cuando contesta, o dos veces - la venta sigue ahi`() = runTest {
        elOtroCobro(TerminalPaymentResult.Error("No se cobró"))
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        val dicho = viewModel.avisoDeLoRevisado.value
        repeat(2) { viewModel.salirDejandoPendiente() }
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("y sigue diciendo cómo quedó el otro", dicho, viewModel.avisoDeLoRevisado.value)
    }

    /** Codex r2 #2: los dos botones de «Terminal ocupada» casi a la vez. El segundo toque no saca la revisión: su respuesta cerraba la venta. */
    @Test
    fun `P1 D10 - Revisar y Reintentar casi a la vez - la respuesta del otro regresa a esta venta`() = runTest {
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        coEvery { terminalPaymentService.resolveOutcome("req-otra", any(), any()) } coAnswers {
            kotlinx.coroutines.delay(2_000)
            TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra")
        }
        viewModel.revisarCobroQueOcupa()
        viewModel.retry()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals(true, viewModel.avisoDeLoRevisado.value?.yaCobrado)
    }

    private val respuestasDelOtro = listOf(
        TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra"), TerminalPaymentResult.Error("No se cobró"), otroEnDuda,
    )

    /** «Revisar ese cobro»: el SERVIDOR contesta [respuesta] a los 2 s; «Ya revisé la terminal», a los 4. */
    private fun revisarElOtro(respuesta: TerminalPaymentResult) {
        coEvery { terminalPaymentService.resolveOutcome("req-otra", any(), any()) } coAnswers { kotlinx.coroutines.delay(2_000); respuesta }
        coEvery { terminalPaymentService.declararNoCobrado("req-otra", any(), any()) } coAnswers {
            kotlinx.coroutines.delay(4_000)
            com.avoqado.pos.payment.data.ResultadoDeDeclaracion.Rechazada("Este cobro sí tiene señales de haber pasado.", "POSITIVE_EVIDENCE_EXISTS")
        }
        viewModel.revisarCobroQueOcupa()
    }

    /**
     * La familia completa (r1 #2, r2 #2, r3 #2 y #3, r4 #7): «Revisar ese cobro» y CUALQUIER otro botón de esas pantallas, tocado antes o después de
     * que conteste, con cada respuesta. Siempre se regresa a esta venta diciendo cómo quedó el otro, se cobra una vez, y nada de la revisión
     * que conteste tarde mueve el cobro ya mandado (con «Volver a esta venta» tocado antes, la respuesta llega con ese cobro en curso).
     * «Elegir terminal» es el paso final de todos; «otra forma de pago» no se ofrece ahí. «Cancelar» va en la siguiente.
     */
    @Test
    fun `P1 D10 - Revisar y cualquier otro boton, con cualquier respuesta - la venta sigue viva y se cobra una vez`() = runTest {
        val botones: Map<String, () -> Unit> = mapOf(
            "Reintentar" to { viewModel.retry() },
            "Revisar ese cobro" to { viewModel.revisarCobroQueOcupa() },
            "Volver a consultar" to { viewModel.recheckCardCharge() },
            "Ya revisé la terminal" to { viewModel.declararNoCobrado() },
            "Volver a esta venta" to { viewModel.salirDejandoPendiente() },
            // La pantalla vuelve a preguntar sola cada 5 s: esa respuesta llega con el cobro de esta venta ya en la terminal.
            "La consulta sola y Volver" to {
                coEvery { terminalPaymentService.resolveOutcome("req-otra", any(), any()) } coAnswers {
                    kotlinx.coroutines.delay(4_000)
                    TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra")
                }
                viewModel.recheckCardCharge(automatica = true)
                runCurrent()
                viewModel.salirDejandoPendiente()
            },
        )
        for (yaContesto in listOf(false, true)) for ((boton, tocar) in botones) for (respuesta in respuestasDelOtro) {
            val caso = "$boton · ${respuesta::class.simpleName} · yaContesto=$yaContesto"
            setup()
            io.mockk.clearMocks(orderRepository, answers = false)
            cobrarConLaTerminalOcupada(tardaElCobro = 10_000)
            advanceUntilIdle()
            revisarElOtro(respuesta)
            if (yaContesto) { advanceTimeBy(2_500); runCurrent() }
            tocar()
            runCurrent()
            if (viewModel.state.value !is PaymentFlowState.SelectingTerminal) { advanceTimeBy(2_500); runCurrent() }
            if (viewModel.state.value is PaymentFlowState.Undetermined) viewModel.salirDejandoPendiente() // sigue en duda: ella regresa
            assertEquals(caso, PaymentFlowState.SelectingTerminal(1500), viewModel.state.value)
            // Si se regresó antes de que contestara, no se sabe: la respuesta tardía ya no manda aquí.
            val seSupo = respuesta.takeIf { yaContesto || "Volver" !in boton || boton == "Volver a consultar" }
            val dice = when (seSupo) {
                is TerminalPaymentResult.Success -> "El cobro de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez."
                is TerminalPaymentResult.Error -> "El otro cobro no se realizó. Ya puedes cobrar esta venta."
                else -> "Quedó un cobro sin confirmar en otra venta. Si es esta misma venta, no la cobres otra vez."
            }
            assertEquals("$caso: dice cómo quedó", AvisoDeOtroCobro("req-otra", dice, yaCobrado = seSupo is TerminalPaymentResult.Success),
                viewModel.avisoDeLoRevisado.value)
            assertNull(caso, viewModel.previousChargeResolved.value)
            assertFalse(caso, viewModel.debeSalir.value)

            viewModel.selectTerminalAndPay("t1")
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("$caso: lo tardío no mueve el cobro en curso: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SentToTerminal)
            advanceUntilIdle()
            assertTrue(caso, viewModel.state.value is PaymentFlowState.Success)
            assertEquals(caso, listOf<Pair<Int, String?>>(1500 to "order-1"), cobradoEnLaTerminal)
            coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
            assertTrue(caso, transporte.llamadasBorrar.isEmpty())
        }
    }

    /** «Cancelar» de «Terminal ocupada» casi a la vez que «Revisar», o ya de regreso: cancela ESTA venta y no la cobra. */
    @Test
    fun `P1 D10 - Revisar y Cancelar, con cualquier respuesta - esta venta se cancela y no se cobra`() = runTest {
        for (yaContesto in listOf(false, true)) for (respuesta in respuestasDelOtro) {
            if (yaContesto && respuesta === otroEnDuda) continue // sigue en la revisión, que no ofrece «Cancelar»
            val caso = "${respuesta::class.simpleName} · yaContesto=$yaContesto"
            setup()
            transporte.llamadas.clear()
            cobrarConLaTerminalOcupada()
            advanceUntilIdle()
            revisarElOtro(respuesta)
            if (yaContesto) { advanceTimeBy(2_500); runCurrent() }
            viewModel.cancelarVenta()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(caso, listOf("DELETE:order-1"), transporte.llamadasBorrar)
            assertTrue(caso, viewModel.debeSalir.value)
            assertTrue(caso, cobradoEnLaTerminal.isEmpty())
        }
    }

    private fun pendienteDeAqui(id: String, centavos: Int) = ContextoDeCobro(
        requestId = id, venueId = "venue-1", terminalId = "t1", orderId = "orden-$id",
        amountCents = centavos, tipCents = 0, desdeMillis = System.currentTimeMillis(),
    )

    /** Lo que este aparato guarda de otros cobros: la lista de avisos y, aunque un cobro ya haya salido de ella, su importe. */
    private fun esteAparatoGuarda(vararg cobros: ContextoDeCobro) {
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns cobros.toList()
        cobros.forEach { every { terminalPaymentService.contextoDe(it.requestId) } returns it }
    }

    /** Codex r2 #3: este aparato guarda dos dudas y la pantalla sólo pinta la más nueva. La que se fue a revisar también se dice. */
    @Test
    fun `P1 D10 - salir sin saber, con otra duda mas nueva en este aparato - se nombra la que se reviso`() = runTest {
        elOtroCobro(otroEnDuda)
        esteAparatoGuarda(pendienteDeAqui("req-nueva", 5_000), pendienteDeAqui("req-otra", 3_000))
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("req-otra", viewModel.avisoDeLoRevisado.value?.requestId)
        assertTrue("con su importe", viewModel.avisoDeLoRevisado.value!!.texto.startsWith("Quedó un cobro de \$30.00 sin confirmar"))
        assertEquals("la otra duda sigue a la vista", "req-nueva", viewModel.avisoDeOtroCobro.value?.requestId)
    }

    /** Codex r2 #3: la consulta que hace el selector sí supo cómo quedó: su línea lo dice, no desaparece. */
    @Test
    fun `P1 D10 - salir sin saber y el selector averigua que no se cobro - la linea lo dice`() = runTest {
        val suyo = pendienteDeAqui("req-otra", 3_000)
        elOtroCobro(otroEnDuda)
        esteAparatoGuarda(suyo)
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        every { terminalPaymentService.loteDeRevision(any()) } returns listOf(suyo)
        elOtroCobro(TerminalPaymentResult.Error("No se cobró"))
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El otro cobro no se realizó. Ya puedes cobrar esta venta.", viewModel.avisoDeLoRevisado.value?.texto)
        assertNull(viewModel.avisoDeOtroCobro.value)
    }

    /** Codex r3 #1: y si averigua que SÍ pasó, la línea conserva el importe con que la cajera lo reconoce. */
    @Test
    fun `P1 D10 - salir sin saber y el selector averigua que SI paso - la linea conserva su importe`() = runTest {
        val suyo = pendienteDeAqui("req-otra", 3_000)
        elOtroCobro(otroEnDuda)
        esteAparatoGuarda(suyo)
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        every { terminalPaymentService.loteDeRevision(any()) } returns listOf(suyo)
        elOtroCobro(TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra"))
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El cobro de \$30.00 de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.", viewModel.avisoDeLoRevisado.value?.texto)
    }

    /** Codex r4 #5 y r5 #4: la consulta ya guardó que SÍ pasó, pero espera a otra duda y «Reintentar» la deja sin decirlo: manda lo guardado. */
    @Test
    fun `P1 D10 - Reintentar cuando ya se guardo que el otro SI paso - la linea lo dice, no la duda`() = runTest {
        val suyo = pendienteDeAqui("req-otra", 3_000)
        val nueva = pendienteDeAqui("req-nueva", 5_000)
        elOtroCobro(otroEnDuda)
        esteAparatoGuarda(nueva, suyo)
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()
        assertEquals("montaje", false, viewModel.avisoDeLoRevisado.value?.yaCobrado)

        // Se confirmó más de 10 min después de hecho: la lista de avisos ya no lo trae, el cobro guardado sí (Codex r5 #4).
        esteAparatoGuarda(nueva)
        every { terminalPaymentService.contextoDe("req-otra") } returns suyo.copy(cobrado = true)
        viewModel.retry()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El cobro de \$30.00 de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.", viewModel.avisoDeLoRevisado.value?.texto)
        assertEquals(true, viewModel.avisoDeLoRevisado.value?.yaCobrado)
    }

    /** Codex r4 #6: se confirmó más de 10 min después: ya salió de la lista de avisos y aun así se dice de cuánto era. */
    @Test
    fun `P1 D10 - el otro SI paso y ya salio de la lista por viejo - la linea dice su importe`() = runTest {
        val suyo = pendienteDeAqui("req-otra", 3_000)
        elOtroCobro(TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "req-otra"))
        esteAparatoGuarda(suyo)
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns emptyList()
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        regresoASuVenta()
        assertEquals("El cobro de \$30.00 de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.", viewModel.avisoDeLoRevisado.value?.texto)
    }

    @Test
    fun `P1 D10 - si lo que ocupaba era un cobro de ESTA venta y SI paso, no se vuelve a ofrecer la terminal`() = runTest {
        elOtroCobro(TerminalPaymentResult.Success(paymentId = "pay-esta", requestId = "req-otra"))
        cobrarConLaTerminalOcupada(alcance = CardChargeDecision.SCOPE_ORDER)
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        assertFalse(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        assertTrue(transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `P1 D10 - un cobro de ESTA venta en duda - salir la deja pendiente, como siempre`() = runTest {
        elOtroCobro(otroEnDuda)
        cobrarConLaTerminalOcupada(alcance = CardChargeDecision.SCOPE_ORDER)
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        assertFalse(viewModel.salirRegresaAEstaVenta())
        viewModel.salirDejandoPendiente()
        advanceUntilIdle()

        assertTrue(viewModel.debeSalir.value)
        assertTrue(transporte.llamadasBorrar.isEmpty())
    }

    @Test
    fun `P1 D10 - un cobro de ESTA venta que no se realizo - regresa a cobrarla`() = runTest {
        elOtroCobro(TerminalPaymentResult.Error("No se cobró"))
        cobrarConLaTerminalOcupada(alcance = CardChargeDecision.SCOPE_ORDER)
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        regresoASuVenta()
    }

    @Test
    fun `D10 - lo que se dijo del otro cobro sigue al recargar la lista, y se quita al volver de otro intento`() = runTest {
        elOtroCobro(TerminalPaymentResult.Error("No se cobró"))
        cobrarConLaTerminalOcupada()
        advanceUntilIdle()
        viewModel.revisarCobroQueOcupa()
        advanceUntilIdle()
        val dicho = viewModel.avisoDeLoRevisado.value
        assertNotNull(dicho)

        viewModel.retry() // vuelve a pedir la lista de terminales
        advanceUntilIdle()
        assertEquals(dicho, viewModel.avisoDeLoRevisado.value)

        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), expectedRemainingCents = any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada", requestId = "req-2", noSeCreo = true)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.retry()
        advanceUntilIdle()
        assertEquals(PaymentFlowState.SelectingTerminal(1500), viewModel.state.value)
        assertNull(viewModel.avisoDeLoRevisado.value)
    }

    private companion object {
        const val CardChargeDecisionMessage = "Estamos confirmando el cobro. No vuelvas a pasar la tarjeta."
    }
}
