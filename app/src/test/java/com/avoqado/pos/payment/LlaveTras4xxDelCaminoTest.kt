package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * hz:ca384958:D14: **CAJERA** cobra → el SERVIDOR crea la orden A y la respuesta se pierde → «Reintentar» → un intermediario contesta
 * 408 (o 429, o un 404 en JSON sin la marca del SERVIDOR) → «Error al crear orden» → otro «Reintentar». Antes ese segundo intento
 * salía con llave NUEVA: el SERVIDOR creaba y cobraba la orden B y A quedaba abierta (con el premio canjeado, si lo llevaba). Ahora la
 * llave se conserva y la creación sigue «incierta»: el reintento la deduplica contra A. Un «no» de NUESTRA API sigue estrenando llave
 * (combo que no se pudo aplicar, ver `estrenarLlaveTrasRechazoDeOrden`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LlaveTras4xxDelCaminoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val playera = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)
    private val carrito = CartState(items = listOf(playera))

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val roles = mockk<RoleManager>(relaxed = true)
    private val conexion = mockk<ConnectivityMonitor>(relaxed = true)
    private val enLinea = MutableStateFlow(true)

    private lateinit var vm: PaymentFlowViewModel
    private val llaves = mutableListOf<String>()
    private val resueltas = mutableListOf<String>()

    private fun creada() = Result.success(CreateOrderResponse(success = true, data = OrderData(id = "orden-A", total = 100.0)))

    /** Lo que llega al crear cuando NO lo contestó nuestra API (`rechazoDeLaApi = false`). */
    private fun delCamino(code: Int) = Result.failure<CreateOrderResponse>(
        OrderRepository.ServerException(code, "Error al crear orden ($code)", rechazoDeLaApi = false),
    )

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { tpvSettingsRepository.managerPinOverrideEnabled } returns MutableStateFlow(true)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Terminal timeout")
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "cajera-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "cajera-1"
        every { areaTicketRepository.session.current() } returns null
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        every { roles.canCompOrders } returns true
        every { roles.canApproveDiscounts } returns true
        every { conexion.isConnected } returns enLinea
        every { conexion.isServerReachable } returns enLinea

        vm = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = ComandaDispatcher(
                printConfigRepository,
                ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                mockk(relaxed = true),
            ).enElHiloDeLaPrueba(),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            connectivityMonitor = conexion,
            rolesDeSaldo = roles,
            managerOverrideCoordinator = mockk(relaxed = true),
        )
    }

    private fun respuestas(r: List<Result<CreateOrderResponse>>) {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), any(), any()) } returnsMany r
    }

    private fun empezar() = vm.startPaymentFlow(carrito, onCreacionResuelta = { resueltas += it })

    private fun cobrarEnEfectivo() {
        empezar()
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(0)
    }

    @Test
    fun `P1 efectivo - 408 del camino y Reintentar sale con la MISMA llave`() = runTest {
        respuestas(listOf(delCamino(408), creada()))
        cobrarEnEfectivo()
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        assertTrue("la creación sigue incierta: nadie dijo que A no exista", resueltas.isEmpty())

        vm.retry()
        advanceUntilIdle()

        assertEquals(2, llaves.size)
        assertEquals("el reintento deduplica contra la orden A que pudo crearse", llaves[0], llaves[1])
    }

    @Test
    fun `P1 efectivo - 429 y 404 en JSON de un intermediario tampoco estrenan llave`() = runTest {
        respuestas(listOf(delCamino(429), delCamino(404), creada()))
        cobrarEnEfectivo()
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()
        assertTrue(resueltas.isEmpty())
        vm.retry()
        advanceUntilIdle()

        assertEquals(3, llaves.size)
        assertEquals(1, llaves.distinct().size)
    }

    @Test
    fun `P1 tarjeta - 404 del camino al crear y el siguiente intento conserva la llave`() = runTest {
        respuestas(listOf(delCamino(404), creada()))
        empezar()
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        assertTrue(resueltas.isEmpty())

        vm.retry()
        advanceUntilIdle()
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(2, llaves.size)
        assertEquals(llaves[0], llaves[1])
    }

    @Test
    fun `un no de NUESTRA API sigue estrenando llave y resuelve la creacion (como hoy)`() = runTest {
        respuestas(listOf(Result.failure(OrderRepository.ServerException(400, "Producto inválido")), creada()))
        cobrarEnEfectivo()
        advanceUntilIdle()
        assertEquals("el «no» de la API resuelve la creación", 1, resueltas.size)
        // D2 v7: un «no» cualquiera no borra lo apartado; eso lo decide la cajera.
        coVerify(exactly = 0) { cashPaymentRepository.descartarReservaRechazada(any()) }

        vm.retry()
        advanceUntilIdle()

        assertEquals(2, llaves.size)
        assertNotEquals("el combo que no se pudo aplicar no debe reusar la llave de una orden anulada", llaves[0], llaves[1])
        assertEquals(llaves[0], resueltas[0])
    }

    /**
     * hz:3d4be3d8:D3: no se cobra ni queda nada guardado, se enseña el texto del SERVIDOR sin «Reintentar» (daría lo mismo) y el siguiente
     * cobro (ya sin el descuento) estrena llave.
     */
    @Test
    fun `una firma de descuento que el SERVIDOR no reconoce no cobra y ensena su texto, en efectivo y con tarjeta`() = runTest {
        val texto = "Un descuento de esta venta no se pudo comprobar. Quítalo y vuelve a cobrar."
        val no = { Result.failure<CreateOrderResponse>(OrderRepository.ServerException(400, texto, codigo = "AUTO_DISCOUNT_INVALIDO")) }
        respuestas(listOf(no(), no(), creada()))

        cobrarEnEfectivo()
        advanceUntilIdle()
        assertEquals(PaymentFlowState.Error(texto, PaymentErrorSource.RECHAZADO), vm.state.value)
        coVerify(exactly = 1) { cashPaymentRepository.descartarReservaRechazada(llaves[0]) }
        vm.cancelarVenta() // «Volver al carrito»
        advanceUntilIdle()
        assertTrue(vm.debeSalir.value)

        empezar()
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals(PaymentFlowState.Error(texto, PaymentErrorSource.RECHAZADO), vm.state.value)

        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())
        }
        cobrarEnEfectivo()
        advanceUntilIdle()
        assertEquals("cada intento con su llave", 3, llaves.distinct().size)
    }
}
