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
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_PIDE_PIN
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_SIN_RED
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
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
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * D4 (hz:f34960c5:D4, founder «B»): en el POS de ANDROID, un % o fijo con «Requiere aprobación» lo aplica directo quien tiene
 * `tpv-orders:discount`; a quien no, se le pide el PIN de un gerente ANTES de crear la venta y de apartar el efectivo (el cobro es
 * `FAIL_FAST`, así que el token viaja a mano). Sin red no entra para nadie y lo dice. PIN apagado: lo dice y no sale nada.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescuentoConAprobacionCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val playera = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)
    private val gerencial = Discount(id = "d-gerente", name = "10% gerencial", value = 10.0, requiresApproval = true)
    private fun conGerencial() = CartState(items = listOf(playera), orderDiscount = gerencial)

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
    private val coordinador = mockk<ManagerOverrideCoordinator>(relaxed = true)
    private val conexion = mockk<ConnectivityMonitor>(relaxed = true)
    private val pinPrendido = MutableStateFlow(true)
    private val enLinea = MutableStateFlow(true)

    private lateinit var vm: PaymentFlowViewModel

    private fun creada() = Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 0.0)))

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { tpvSettingsRepository.managerPinOverrideEnabled } returns pinPrendido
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
        every { roles.canCompOrders } returns false
        every { conexion.isConnected } returns enLinea
        every { conexion.isServerReachable } returns enLinea
        every { roles.canApproveDiscounts } returns false
        // D6: la cajera de estas pruebas sí tiene «Aplicar descuentos» (de fábrica); las de D6 se lo quitan.
        every { roles.canApplyDiscounts } returns true
        every { roles.hasVenuePermission("orders:create") } returns true
        coEvery { coordinador.preauthorize("orders:comp") } returns true
        every { coordinador.tomarPreautorizado("orders:comp") } returns "token-cortesia"
        coEvery { coordinador.preauthorize("tpv-orders:discount", any(), any()) } returns true
        every { coordinador.tomarPreautorizado("tpv-orders:discount") } returns "token-aprobacion"
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()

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
            managerOverrideCoordinator = coordinador,
        )
    }

    private fun cobrarEnEfectivo(carrito: CartState) {
        vm.startPaymentFlow(carrito)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(0)
    }

    private fun nadaSeAparto() = coVerify(exactly = 0) {
        cashPaymentRepository.reservarCobro(
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
            restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
        )
    }

    private fun nadaSeEncolo() = coVerify(exactly = 0) {
        cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
    }

    private fun nadaSeCreo() = coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }

    @Test
    fun `cajera sin permiso - PIN de un gerente antes de crear, la venta lleva su token y la etiqueta del descuento`() = runTest {
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", null, "Descuento: 10% gerencial") }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-aprobacion") }
        // El importe no cambia: la etiqueta sólo hace que el SERVIDOR revise y guarde quién aprobó.
        assertEquals("d-gerente", pedidos.single().descuentoDeCatalogoId)
        assertEquals(1000, pedidos.single().discount)
    }

    @Test
    fun `gerente en sesion - no pide PIN y sale directo`() = runTest {
        every { roles.canApproveDiscounts } returns true
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), null) }
    }

    @Test
    fun `sin red no entra para nadie - ni para el gerente - y no crea, no aparta ni encola`() = runTest {
        every { roles.canApproveDiscounts } returns true
        enLinea.value = false
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `Codex r2 #1 - la red cae al crear la venta - no se encola, lo dice (aunque ya hubo PIN o sea el gerente)`() = runTest {
        every { roles.canApproveDiscounts } returns true
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("se cayó la red"))
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeEncolo()
    }

    /** El apartado de esta venta: sólo uno, y con la marca que dice si se da por cobrado solo. */
    private fun seAparto(seDaPorCobrada: Boolean) = coVerify(exactly = 1) {
        cashPaymentRepository.reservarCobro(
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
            restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = seDaPorCobrada,
        )
    }

    @Test
    fun `encargo 1afe04 Codex r2 #2 y r3 - con aprobacion el apartado se guarda pero NO se da por cobrado solo`() = runTest {
        every { roles.canApproveDiscounts } returns true
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("se cayó la red"))
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        // Si la app muere, el efectivo no se pierde (queda «sin confirmar»); al reiniciar no se sube como cobrado sin aprobar.
        seAparto(seDaPorCobrada = false)
        nadaSeEncolo()
    }

    @Test
    fun `regresion - sin aprobacion el apartado se da por cobrado como siempre`() = runTest {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(CartState(items = listOf(playera)))
        advanceUntilIdle()
        seAparto(seDaPorCobrada = true)
    }

    @Test
    fun `encargo 1afe04 - un Ajuste de precio de la cajera sin permiso pide el PIN y el teclado dice que es un ajuste`() = runTest {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(CartState(items = listOf(playera.copy(priceAdjustment = playera.unitPrice - 1000))))
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", null, "Descuento: Ajuste de precio") }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-aprobacion") }
        seAparto(seDaPorCobrada = false)
    }

    @Test
    fun `encargo 1afe04 - Ajuste de precio sin red no se cobra ni se aparta ni se encola`() = runTest {
        every { roles.canApproveDiscounts } returns true
        enLinea.value = false
        cobrarEnEfectivo(CartState(items = listOf(playera.copy(priceAdjustment = playera.unitPrice - 1000))))
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `Codex r3 - el SERVIDOR pidio la aprobacion (catalogo viejo) y luego la red cae - tampoco se encola`() = runTest {
        every { roles.canApproveDiscounts } returns true
        val sinMarca = gerencial.copy(id = "cmn3a6xr8000kn227eg8zeh50", requiresApproval = false)
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(OrderRepository.ServerException(403, "Permission 'tpv-orders:discount' required", requerido = "tpv-orders:discount")),
            Result.failure(java.io.IOException("se cayó la red")),
        )
        cobrarEnEfectivo(CartState(items = listOf(playera), orderDiscount = sinMarca))
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeEncolo()
    }

    @Test
    fun `PIN apagado - lo dice y no sale nada`() = runTest {
        pinPrendido.value = false
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE, (vm.state.value as PaymentFlowState.Error).message)
        // D14: no es un error del cobro: sale en gris y sin «Reintentar».
        assertEquals(com.avoqado.pos.payment.data.model.PaymentErrorSource.SOLO_GERENTE, (vm.state.value as PaymentFlowState.Error).source)
        nadaSeCreo()
        nadaSeAparto()
    }

    @Test
    fun `cancelar el PIN - no sale nada ni se guarda nada`() = runTest {
        coEvery { coordinador.preauthorize("tpv-orders:discount", any(), any()) } returns false
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()

        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `descuento por producto que pide aprobacion - tambien pide el PIN (sin etiqueta de cuenta)`() = runTest {
        val conDescuentoDeRenglon = playera.copy(
            itemDiscountId = "d-renglon", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 20.0,
            itemDiscountName = "$20 gerencial", itemDiscountPideAprobacion = true,
        )
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(CartState(items = listOf(conDescuentoDeRenglon)))
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-aprobacion") }
        assertEquals(null, pedidos.single().descuentoDeCatalogoId)
    }

    @Test
    fun `cortesia de cuenta y aprobacion en la misma venta - dos PIN, uno tras otro, y los dos tokens viajan (Codex r1 #4)`() = runTest {
        val regalaYPideAprobacion = CartState(
            items = listOf(playera.copy(itemDiscountId = "d-renglon", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 20.0,
                itemDiscountName = "$20 gerencial", itemDiscountPideAprobacion = true)),
            orderDiscount = Discount(id = "d", name = "Descuento", value = 100.0),
        )
        cobrarEnEfectivo(regalaYPideAprobacion)
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("orders:comp") }
        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", any(), any()) }
        coVerify(exactly = 1) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-cortesia,token-aprobacion")
        }
    }

    @Test
    fun `permisos guardados viejos - el 403 de aprobacion del servidor manda y el siguiente toque pide el PIN`() = runTest {
        every { roles.canApproveDiscounts } returns true
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(OrderRepository.ServerException(403, "Permission 'tpv-orders:discount' required", requerido = "tpv-orders:discount")),
            creada(),
        )
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()
        assertEquals(DESCUENTO_CON_APROBACION_PIDE_PIN, (vm.state.value as PaymentFlowState.Error).message)
        // D14: el siguiente cobro pide el PIN: sale en gris con «Volver a cobrar».
        assertEquals(com.avoqado.pos.payment.data.model.PaymentErrorSource.PIDE_PIN, (vm.state.value as PaymentFlowState.Error).source)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }

        vm.retry()
        advanceUntilIdle()
        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", any(), any()) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-aprobacion") }
    }

    @Test
    fun `regresion - un descuento sin aprobacion no pide nada ni manda etiqueta`() = runTest {
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(CartState(items = listOf(playera), orderDiscount = gerencial.copy(requiresApproval = false)))
        advanceUntilIdle()

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), null) }
        assertEquals(null, pedidos.single().descuentoDeCatalogoId)
    }

    @Test
    fun `venta rapida de puros importes con un descuento que pide aprobacion - crea su orden y nunca va por FAST`() = runTest {
        val otroImporte = CartItem(id = "o1", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 10000)
        cobrarEnEfectivo(CartState(items = listOf(otroImporte), orderDiscount = gerencial))
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("tpv-orders:discount", any(), any()) }
        coVerify(exactly = 0) {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        }
    }

    // MARK: - D6 (hz:1d10e3f9:D6): descuento de cuenta sin «Aplicar descuentos»

    private val diezDelCatalogo = Discount(id = "cmn3a6xr8000kn227eg8zeh50", name = "10%", value = 10.0)
    private val otroImporte = CartItem(id = "o1", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 10000)

    @Test
    fun `D6 con el PIN que se pidio al tocar no pide otro, viaja en el cuerpo y se da por cobrado como siempre`() = runTest {
        every { roles.canApplyDiscounts } returns false
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        val conPin = conPinDelGerente(listOf(playera))
        cobrarEnEfectivo(conPin)
        advanceUntilIdle()

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        assertEquals("tok-tocar", pedidos.single().autorizacionDelDescuento)
        // D21: con el carrito que lo pidió.
        assertEquals(conPin.identidadDeVenta, pedidos.single().ventaDelDescuento)
        seAparto(seDaPorCobrada = true)
    }

    @Test
    fun `D6 un PIN de 6 dias ya no viaja (el SERVIDOR lo vence a los 7)`() = runTest {
        every { roles.canApplyDiscounts } returns false
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        val conPin = conPinDelGerente(listOf(playera))
        val viejo = conPin.autorizacionDeCuenta!!.copy(
            token = "tok-viejo", emitidoEnMs = System.currentTimeMillis() - com.avoqado.pos.pos.data.model.PIN_DE_CUENTA_VIGENCIA_MS,
        )
        cobrarEnEfectivo(conPin.copy(autorizacionDeCuenta = viejo))
        advanceUntilIdle()

        assertNull(pedidos.single().autorizacionDelDescuento)
        assertNull(pedidos.single().ventaDelDescuento)
    }

    @Test
    fun `D6 Teclado con el descuento que autorizo un gerente crea su orden (no va por FAST)`() = runTest {
        every { roles.canApplyDiscounts } returns false
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(conPinDelGerente(listOf(otroImporte)))
        advanceUntilIdle()

        coVerify(exactly = 0) {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        }
        assertEquals(1000, pedidos.single().discount)
        assertTrue(pedidos.single().descuentoDeCuentaCreaOrden)
    }

    @Test
    fun `D6 Teclado sin Crear ordenes sigue por FAST como hoy`() = runTest {
        every { roles.hasVenuePermission("orders:create") } returns false
        cobrarEnEfectivo(conPinDelGerente(listOf(otroImporte)))
        advanceUntilIdle()

        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D6 Teclado con el permiso propio sigue por FAST como hoy (quien tiene el permiso no nota nada)`() = runTest {
        cobrarEnEfectivo(CartState(items = listOf(otroImporte), orderDiscount = diezDelCatalogo))
        advanceUntilIdle()

        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // MARK: - hz:6944c202:D1: «Otro importe» con descuento de cuenta y motivo: la MISMA regla en línea y en la cola

    private fun conMotivo(vararg items: CartItem = arrayOf(otroImporte)) =
        CartState(items = items.toList(), orderDiscount = diezDelCatalogo, orderDiscountReason = "Queja del cliente")

    private fun nadaPorFast() = coVerify(exactly = 0) {
        orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
    }

    @Test
    fun `D1 Teclado con motivo - en efectivo crea su cuenta con el motivo, no va por FAST`() = runTest {
        val pedidos = mutableListOf<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(conMotivo())
        advanceUntilIdle()

        nadaPorFast()
        // Lo que se APARTA en el aparato antes de mandar es la misma cuenta: si la app muere, la cola no la guarda como cobro rápido.
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                match { OrderRepository.aceptaCrearOrden(it) && it.orderDiscountReason == "Queja del cliente" },
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
                restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
            )
        }
        assertEquals("Queja del cliente", pedidos.single().orderDiscountReason)
        assertEquals(1000, pedidos.single().discount)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `D1 Teclado con motivo y la respuesta perdida - la cola guarda la MISMA cuenta con la MISMA llave`() = runTest {
        val llaves = mutableListOf<String>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), any(), any()) } returns
            Result.failure(java.io.IOException("se cayó la red"))
        cobrarEnEfectivo(conMotivo())
        advanceUntilIdle()

        nadaPorFast()
        val llave = llaves.single()
        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(match { OrderRepository.aceptaCrearOrden(it) }, any(), any(), any(), any(), any(),
                orderExternalId = llave, customerId = any(), idempotencyKey = llave, manualMethod = any(), tenderType = any(),
                any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
    }

    private fun cobrarConTarjeta(carrito: CartState) {
        vm.startPaymentFlow(carrito)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
    }

    private fun mandadoALaTerminal(orden: String?) = coVerify(exactly = 1) {
        terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), orden, any())
    }

    @Test
    fun `D1 Teclado con motivo - con tarjeta sigue directo a la terminal, sin crear una cuenta que pueda quedar abierta`() = runTest {
        cobrarConTarjeta(conMotivo())
        advanceUntilIdle()

        nadaSeCreo()
        mandadoALaTerminal(orden = null)
    }

    @Test
    fun `D1 Teclado con motivo - la tarjeta no paso y paga en efectivo, una sola cuenta`() = runTest {
        cobrarConTarjeta(conMotivo())
        advanceUntilIdle()
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(9000)
        advanceUntilIdle()

        nadaPorFast()
        coVerify(exactly = 1) { orderRepository.createOrder(match { it.orderDiscountReason == "Queja del cliente" }, any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D1 Teclado con el PIN del gerente y motivo - con tarjeta crea su cuenta como hoy`() = runTest {
        cobrarConTarjeta(conPinDelGerente(listOf(otroImporte)).copy(orderDiscountReason = "Queja del cliente"))
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        mandadoALaTerminal(orden = "order-1")
    }

    @Test
    fun `D1 Teclado con motivo sin Crear ordenes - FAST en linea y FAST en la cola, nunca una de cada una`() = runTest {
        every { roles.hasVenuePermission("orders:create") } returns false
        cobrarEnEfectivo(conMotivo())
        advanceUntilIdle()

        nadaSeCreo()
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                match { !OrderRepository.aceptaCrearOrden(it) }, any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
                restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
            )
        }
    }

    @Test
    fun `D1 cortesia de la cuenta con su razon en Teclado - pide la cortesia como con productos`() = runTest {
        val cortesia = Discount(id = "cortesia_1", name = "Cortesía", value = 100.0)
        cobrarEnEfectivo(CartState(items = listOf(otroImporte), orderDiscount = cortesia, orderDiscountReason = "Cliente frecuente"))
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("orders:comp") }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-cortesia") }
        nadaPorFast()
    }

    @Test
    fun `D9 - una venta cobrada con el PIN del gerente no tiene PIN que soltar (no se anulo)`() = runTest {
        every { roles.canApplyDiscounts } returns false
        cobrarEnEfectivo(conPinDelGerente(listOf(playera)))
        advanceUntilIdle()

        assertNull(vm.pinDeCuentaGastado())
    }

    @Test
    fun `D9 - si la venta no se creo, o no llevaba el PIN, el cobro no gasto ninguno`() = runTest {
        every { roles.canApplyDiscounts } returns false
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(IllegalStateException("403 del SERVIDOR"))
        cobrarEnEfectivo(conPinDelGerente(listOf(playera)))
        advanceUntilIdle()
        assertNull(vm.pinDeCuentaGastado())

        every { roles.canApplyDiscounts } returns true
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns creada()
        cobrarEnEfectivo(CartState(items = listOf(playera), orderDiscount = diezDelCatalogo))
        advanceUntilIdle()
        assertNull(vm.pinDeCuentaGastado())
    }

    /** El carrito con el 10 % del catálogo y el PIN que pidió al tocarlo (D21: de ESE carrito y ESE valor). */
    private fun conPinDelGerente(items: List<CartItem>) = CartState(items = items, orderDiscount = diezDelCatalogo).let {
        it.copy(autorizacionDeCuenta = com.avoqado.pos.pos.data.model.AutorizacionDeCuenta("tok-tocar", diezDelCatalogo.id, it.identidadDeVenta, "p100000"))
    }
}
