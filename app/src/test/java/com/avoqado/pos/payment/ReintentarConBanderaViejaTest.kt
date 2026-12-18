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
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.Companion.TARJETA_SIN_RED
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_PIDE_PIN
import com.avoqado.pos.payment.data.model.CORTESIA_DE_PRODUCTO_SIN_RED
import com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_SIN_RED
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.presentation.PLAZO_DE_LA_PREGUNTA_AL_SERVIDOR_MS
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
/**
 * hz:ca384958:D13: tras una caída, la bandera «sin servidor» del aparato sólo se apaga con una respuesta buena o con el ping de cada
 * 10 s. **CAJERA** cobra una venta con descuento que pide aprobación (o una cortesía con PIN) → «Sin conexión…» → vuelve la red →
 * toca «Reintentar» → antes le volvía a salir «Sin conexión…» sin intentar, hasta ~10 s. Ahora, cuando ELLA pide reintentar ESTA
 * venta y la bandera dice «sin red», se le pregunta UNA vez al SERVIDOR (la salud profunda): si contesta, el cobro sigue (PIN si
 * hace falta, y la venta); si no, el mismo aviso. El primer toque sigue decidiendo al instante con la bandera, como hoy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReintentarConBanderaViejaTest {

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
    /** La bandera «el SERVIDOR contesta» (la vieja tras una caída). */
    private val enLinea = MutableStateFlow(true)
    /** El aparato tiene WiFi o datos: sin ellos no hay a quién preguntarle. */
    private val conWifi = MutableStateFlow(true)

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
        // Ventas en efectivo: no hay cobro con tarjeta en vuelo (el doble relajado inventaría uno y «Cancelar» iría a cancelarlo).
        every { terminalPaymentService.intentoEnVuelo() } returns null
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "mesero-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "mesero-1"
        every { areaTicketRepository.session.current() } returns null
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        every { roles.canCompOrders } returns false
        every { conexion.isConnected } returns conWifi
        every { conexion.isServerReachable } returns enLinea
        every { roles.canApproveDiscounts } returns false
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

    private val helado = CartItem(
        id = "l2", type = CartItemType.ProductItem("p2"), name = "Helado de Vainilla", unitPrice = 5000,
        isCortesia = true, cortesiaReason = "Cortesía del administrador",
    )

    /** La salud contesta: igual que `ConnectivityMonitor.consultarSalud`, una respuesta buena apaga la bandera. */
    private fun elServidorVolvio() {
        coEvery { conexion.elServidorContestaEn(any(), any()) } answers { enLinea.value = true; true }
    }

    private fun cobrarConBanderaVieja(carrito: CartState) {
        enLinea.value = false
        cobrarEnEfectivo(carrito)
    }

    @Test
    fun `P1 aprobacion - el primer toque decide con la bandera y Reintentar le pregunta al servidor y cobra`() = runTest {
        every { roles.canApproveDiscounts } returns true
        elServidorVolvio()
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) { conexion.elServidorContestaEn(any(), any()) }

        vm.retry()
        advanceUntilIdle()

        // Con plazo TOTAL (Codex r1 #6) y aunque la última consulta se haya quedado sin respuesta.
        coVerify(exactly = 1) { conexion.elServidorContestaEn(PLAZO_DE_LA_PREGUNTA_AL_SERVIDOR_MS, true) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        // Lo que pase después de crear (apartar, registrar) no es de esta prueba: ya no es el aviso «sin red».
        assertNotEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as? PaymentFlowState.Error)?.message)
    }

    @Test
    fun `P1 cortesia con PIN - Reintentar pregunta, abre el PIN y la venta lleva su token`() = runTest {
        elServidorVolvio()
        // D15: el teclado dice qué regala («Cortesía: Helado de Vainilla»).
        coEvery { coordinador.preauthorize("orders:comp", any(), any()) } returns true
        cobrarConBanderaVieja(CartState(items = listOf(playera, helado)))
        advanceUntilIdle()
        assertEquals(CORTESIA_DE_PRODUCTO_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }

        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("orders:comp", any(), any()) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-cortesia") }
    }

    @Test
    fun `P1 sigue sin red de verdad - el mismo aviso, sin PIN, sin crear, sin apartar ni encolar`() = runTest {
        coEvery { conexion.elServidorContestaEn(any(), any()) } returns false
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { conexion.elServidorContestaEn(any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `mientras pregunta - se ve Procesando, otro toque no pregunta dos veces y Cancelar no deja salir la venta`() = runTest {
        // Venta en efectivo: no hay cobro con tarjeta en vuelo (el doble relajado inventaría uno y «Cancelar» iría a cancelarlo).
        every { terminalPaymentService.intentoEnVuelo() } returns null
        val respuesta = CompletableDeferred<Boolean>()
        coEvery { conexion.elServidorContestaEn(any(), any()) } coAnswers { respuesta.await().also { if (it) enLinea.value = true } }
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.Processing)
        vm.retry()
        advanceUntilIdle()
        coVerify(exactly = 1) { conexion.elServidorContestaEn(any(), any()) }

        vm.cancelarVenta()
        respuesta.complete(true)
        advanceUntilIdle()

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        nadaSeCreo()
        assertFalse(vm.state.value is PaymentFlowState.Processing)
    }

    @Test
    fun `regresion - con red no pregunta nada aunque toque Reintentar`() = runTest {
        every { roles.canApproveDiscounts } returns true
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(OrderRepository.ServerException(400, "Producto inválido")) andThen creada()
        cobrarEnEfectivo(conGerencial())
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 0) { conexion.elServidorContestaEn(any(), any()) }
        coVerify(exactly = 2) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin WiFi en el aparato - Reintentar no pregunta y el aviso sale al instante`() = runTest {
        conWifi.value = false
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 0) { conexion.elServidorContestaEn(any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeCreo()
    }

    @Test
    fun `Codex r1 1 - no contesto pero otra consulta encendio la bandera - el aviso, sin crear ni apartar`() = runTest {
        // CAJERA con el permiso: sin la pregunta, el cobro seguiría directo a crear y apartar el efectivo.
        every { roles.canApproveDiscounts } returns true
        coEvery { conexion.elServidorContestaEn(any(), any()) } answers { enLinea.value = true; false }
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()

        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `Codex r1 2 - doble toque - una sola pregunta y si no contesta vuelve el aviso, no se queda girando`() = runTest {
        val respuesta = CompletableDeferred<Boolean>()
        coEvery { conexion.elServidorContestaEn(any(), any()) } coAnswers { respuesta.await() }
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()

        vm.retry()
        vm.retry()
        advanceUntilIdle()
        respuesta.complete(false)
        advanceUntilIdle()

        coVerify(exactly = 1) { conexion.elServidorContestaEn(any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeCreo()
    }

    @Test
    fun `Codex r1 3 - otra venta mientras pregunta - la respuesta vieja no hace nada y el primer toque de la nueva sale`() = runTest {
        every { roles.canApproveDiscounts } returns true
        val respuesta = CompletableDeferred<Boolean>()
        coEvery { conexion.elServidorContestaEn(any(), any()) } coAnswers { respuesta.await() }
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.Processing)

        // La cajera se fue a otra venta (la bandeja, «Ver») y ya volvió la red.
        enLinea.value = true
        cobrarEnEfectivo(CartState(items = listOf(playera)))
        advanceUntilIdle()
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }

        respuesta.complete(true)
        advanceUntilIdle()
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `Codex r1 3 - la pantalla se va mientras pregunta - vuelve el aviso y la respuesta no cobra`() = runTest {
        every { roles.canApproveDiscounts } returns true
        val respuesta = CompletableDeferred<Boolean>()
        coEvery { conexion.elServidorContestaEn(any(), any()) } coAnswers { respuesta.await().also { if (it) enLinea.value = true } }
        cobrarConBanderaVieja(conGerencial())
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()

        vm.alSalirDeLaPantalla()
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        respuesta.complete(true)
        advanceUntilIdle()

        nadaSeCreo()
        nadaSeAparto()
    }

    @Test
    fun `Codex r1 4 - Reintentar la lista de terminales y luego efectivo - el efectivo no pregunta`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns TerminalListResult.Error("sin red", sinRed = true)
        enLinea.value = false
        vm.startPaymentFlow(conGerencial())
        vm.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()
        assertEquals(TARJETA_SIN_RED, (vm.state.value as? PaymentFlowState.SelectingTerminal)?.sinLista)

        vm.cancelarVenta()
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(0)
        advanceUntilIdle()

        coVerify(exactly = 0) { conexion.elServidorContestaEn(any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
    }

    @Test
    fun `Codex r1 5 - el gerente cierra el PIN - vuelve el aviso con Reintentar, no Procesando`() = runTest {
        elServidorVolvio()
        coEvery { coordinador.preauthorize("orders:comp", any(), any()) } returns false
        cobrarConBanderaVieja(CartState(items = listOf(playera, helado)))
        advanceUntilIdle()

        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { coordinador.preauthorize("orders:comp", any(), any()) }
        assertTrue(vm.state.value is PaymentFlowState.Error)
        nadaSeCreo()

        // Y otro «Reintentar» vuelve a abrir el PIN, ya sin preguntar (la bandera ya está al día).
        coEvery { coordinador.preauthorize("orders:comp", any(), any()) } returns true
        vm.retry()
        advanceUntilIdle()
        coVerify(exactly = 1) { conexion.elServidorContestaEn(any(), any()) }
        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), "token-cortesia") }
    }

    @Test
    fun `Codex r2 1 - le conceden la cortesia mientras pregunta y no contesta - el aviso, sin crear, apartar ni encolar`() = runTest {
        var concedida = false
        every { roles.canCompOrders } answers { concedida }
        // Mientras pregunta llega un refresco que le da el permiso y otra consulta enciende la bandera; la pregunta no contesta.
        coEvery { conexion.elServidorContestaEn(any(), any()) } answers { concedida = true; enLinea.value = true; false }
        cobrarConBanderaVieja(CartState(items = listOf(playera, helado)))
        advanceUntilIdle()
        assertEquals(CORTESIA_DE_PRODUCTO_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)

        vm.retry()
        advanceUntilIdle()

        assertEquals(CORTESIA_DE_PRODUCTO_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        nadaSeCreo()
        nadaSeAparto()
        nadaSeEncolo()
    }

    @Test
    fun `Codex r2 3 y 4 - con tarjeta Reintentar vuelve a pedir la lista y no arma la pregunta`() = runTest {
        enLinea.value = false
        vm.startPaymentFlow(conGerencial())
        vm.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)

        vm.retry()
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.SelectingTerminal)
        vm.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 0) { conexion.elServidorContestaEn(any(), any()) }
        assertEquals(DESCUENTO_CON_APROBACION_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)
        nadaSeCreo()
    }
}
