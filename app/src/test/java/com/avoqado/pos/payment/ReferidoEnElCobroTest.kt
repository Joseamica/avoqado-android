package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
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
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.REFERRAL_DISCOUNT_SOURCE
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * hz:f0195707:D2: cada cobro que crea la venta manda el código de quien recomendó con la clienta y con quien vendió: efectivo, tarjeta
 * (POS → TPV), sin red y dividida. Y ningún cobro que hoy pasa se queda sin poder cobrarse por llevar un referido.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReferidoEnElCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val corte = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Corte", unitPrice = 10000)
    private val tinte = CartItem(id = "l2", type = CartItemType.ProductItem("p2"), name = "Tinte", unitPrice = 20000)
    private val importe = CartItem(id = "o1", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 10000)

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val roles = mockk<RoleManager>(relaxed = true)
    private val coordinador = mockk<ManagerOverrideCoordinator>(relaxed = true)
    private val conexion = mockk<ConnectivityMonitor>(relaxed = true)
    private val enLinea = MutableStateFlow(true)
    private val pedidos = mutableListOf<CreateOrderRequest>()

    private lateinit var vm: PaymentFlowViewModel

    private fun venta(vararg lineas: CartItem = arrayOf(corte), porcentaje: Int = 15) = CartState(
        items = lineas.toList(),
        selectedStaffId = "staff-A",
        orderDiscount = if (porcentaje == 0) null else Discount(id = "referral_x", name = "Referido por Ana", value = porcentaje.toDouble(), source = REFERRAL_DISCOUNT_SOURCE),
        referido = ReferidoDeLaVenta("ANA-2026", "Ana", porcentaje),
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
        every { secureStorage.userId } returns "mesero-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "mesero-1"
        every { areaTicketRepository.session.current() } returns null
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        every { conexion.isConnected } returns enLinea
        every { conexion.isServerReachable } returns enLinea
        permisos()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 0.0)))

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
                ReintentoDeComanda(mockk<ComandaPrinter>(relaxed = true), reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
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
            managerOverrideCoordinator = coordinador,
        )
    }

    /** De fábrica quien cobra crea órdenes y aplica descuentos; la cortesía es de gerentes. */
    private fun permisos(crear: Boolean = true, descuentos: Boolean = true, cortesia: Boolean = false) {
        every { roles.hasVenuePermission("orders:create") } returns crear
        every { roles.canApplyDiscounts } returns descuentos
        every { roles.canCompOrders } returns cortesia
        every { roles.canApproveDiscounts } returns false
    }

    private fun enEfectivo(carrito: CartState) {
        vm.startPaymentFlow(carrito, customerId = "cli-1", customerName = "Luz")
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(0)
    }

    /** Sin orden ni PIN, y con el código (o sin él) dentro del cobro. */
    private fun salioComoCobroRapido(codigo: String? = "ANA-2026") {
        assertEquals("no crea orden", 0, pedidos.size)
        coVerify(exactly = 1) {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), customerId = "cli-1", capturedVenueId = any(),
                referralCode = codigo)
        }
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `efectivo en linea - la venta se crea con el codigo, la clienta y quien vendio`() = runTest {
        enEfectivo(venta())
        advanceUntilIdle()

        assertEquals("ANA-2026", pedidos.single().referralCode)
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), customerId = "cli-1", any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `efectivo - antes de tocar la red el apartado ya lleva el codigo, por si la app muere`() = runTest {
        enEfectivo(venta())
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                match { it.referralCode == "ANA-2026" }, any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
                restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
            )
        }
    }

    @Test
    fun `efectivo sin respuesta - la venta que se queda en la cola lleva el codigo`() = runTest {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("se cayó la red"))
        enEfectivo(venta())
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(match { it.referralCode == "ANA-2026" }, any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `con tarjeta en la terminal - la orden nace con el codigo antes de mandar el cobro`() = runTest {
        vm.startPaymentFlow(venta(), customerId = "cli-1", customerName = "Luz")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("ANA-2026", pedidos.single().referralCode)
    }

    @Test
    fun `dividida - la parte que crea la orden lleva el codigo, con las tres formas de dividir`() = runTest {
        for ((tipo, elegidos) in listOf("EQUALPARTS" to emptyList(), "CUSTOMAMOUNT" to emptyList(), "BYPRODUCT" to listOf("l1"))) {
            pedidos.clear()
            vm.setSplitConfig(type = tipo, numberOfParts = 2, customAmountCents = 5000, selectedItemIds = elegidos)
            enEfectivo(venta(corte, tinte))
            advanceUntilIdle()
            assertEquals(tipo, "ANA-2026", pedidos.single().referralCode)
            assertEquals(tipo, pedidos.single().splitType)
        }
    }

    @Test
    fun `dividida - la parte siguiente le abona a la misma orden y no crea otra`() = runTest {
        vm.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        vm.startPaymentFlow(venta(), customerId = "cli-1", customerName = "Luz", resumeOrderId = "order-1")
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(0)
        advanceUntilIdle()

        assertTrue(pedidos.isEmpty())
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-1", any(), any(), any(), "EQUALPARTS", any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `venta en 0 - con permiso de cortesia la orden de 0 lleva el codigo`() = runTest {
        permisos(cortesia = true)
        enEfectivo(venta(porcentaje = 100))
        advanceUntilIdle()

        assertEquals("ANA-2026", pedidos.single().referralCode)
        assertEquals(0, pedidos.single().total)
    }

    // MARK: - Venta de puros importes: un cobro rápido, sin orden

    /**
     * La regla de la promesa: un referido nunca frena un cobro. Codex r1 #1: con orden, un efectivo sin red se quedaba sin subir si le
     * quitaban «Crear órdenes»; #2: le pedía un PIN que `/fast` no pide. El código viaja en el mismo cobro rápido de siempre.
     */
    @Test
    fun `puros importes en efectivo - el cobro rapido de siempre, con el codigo dentro`() = runTest {
        enEfectivo(venta(importe))
        advanceUntilIdle()
        salioComoCobroRapido()
    }

    @Test
    fun `puros importes en efectivo - antes de tocar la red el apartado ya lleva el codigo y no pide orden`() = runTest {
        enEfectivo(venta(importe))
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                match { it.referralCode == "ANA-2026" && !OrderRepository.aceptaCrearOrden(it) },
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
                restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
            )
        }
    }

    /** Codex r1 #4: también con un programa en 0 % y sin permiso de aplicar descuentos. */
    @Test
    fun `puros importes en efectivo sin permisos - el codigo va igual`() = runTest {
        permisos(crear = false, descuentos = false)
        enEfectivo(venta(importe, porcentaje = 0))
        advanceUntilIdle()
        salioComoCobroRapido()
    }

    private fun conTarjeta(carrito: CartState) {
        vm.startPaymentFlow(carrito, customerId = "cli-1", customerName = "Luz")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
    }

    /**
     * La terminal registra su propio cobro y no conoce el código: viaja en la petición, como la clienta, y el SERVIDOR lo toma de ahí. Sin
     * crear una orden antes: dejaba una cuenta de más si se perdía la respuesta y pedía permisos que el cobro no pide (Codex r2 #2 y #4).
     */
    @Test
    fun `puros importes con tarjeta en la terminal - el codigo va en la peticion y no crea orden, con o sin permisos`() = runTest {
        for (puede in listOf(true, false)) for (porcentaje in listOf(15, 0)) {
            permisos(crear = puede, descuentos = puede)
            conTarjeta(venta(importe, porcentaje = porcentaje))
            advanceUntilIdle()
        }
        assertTrue(pedidos.isEmpty())
        coVerify(exactly = 4) {
            terminalPaymentService.sendPaymentToTerminal("t1", any(), any(), any(), orderId = null, any(), customerId = "cli-1", referralCode = "ANA-2026")
        }
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `con productos y tarjeta - el codigo ya fue en la orden y no se repite en la peticion a la terminal`() = runTest {
        conTarjeta(venta())
        advanceUntilIdle()
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal("t1", any(), any(), any(), orderId = "order-1", any(), customerId = "cli-1", referralCode = null)
        }
    }

    @Test
    fun `puros importes que el referido deja en 0, sin permiso de cortesia - se cobra como hoy, sin orden ni PIN`() = runTest {
        enEfectivo(venta(importe, porcentaje = 100))
        advanceUntilIdle()
        salioComoCobroRapido()
    }

    @Test
    fun `puros importes con un renglon regalado, sin permiso de cortesia - se cobra como hoy, sin orden ni PIN`() = runTest {
        enEfectivo(venta(importe, importe.copy(id = "o2", isCortesia = true)))
        advanceUntilIdle()
        salioComoCobroRapido()
    }

    @Test
    fun `puros importes sin referido - sigue siendo un cobro rapido`() = runTest {
        enEfectivo(venta(importe).copy(referido = null))
        advanceUntilIdle()
        salioComoCobroRapido(codigo = null)
    }
}
