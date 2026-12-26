package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.IntencionDeCancelarCobro
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.checkout.textoDeVaciarCarrito
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO. hz:62375354:D2: **CAJERA** cobra una clase que ya se pagó en otra cuenta → elegía «Efectivo», recibía el billete y hasta el
 * final salía «Error en el pago · Esta cita ya se pagó…». Ahora la app lo pregunta al abrir el cobro y, si el SERVIDOR dice que no, sale
 * «No se cobró» antes de recibir nada. La revisión corre aparte: nunca hace esperar, nunca frena un cobro que ya empezó y, sin una
 * respuesta clara, se cobra como siempre (quien decide es el alta de la venta).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AvisoDeCitaAntesDeCobrarTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val yaPagada = "Esta cita ya se pagó en la cuenta RES-1: no se cobra otra vez. Si vendes algo más, hazlo en una venta nueva."
    private val noQuedo = "Si ya recibiste el dinero, no quedó registrado."
    private val laOtraCuenta = "ord-otra"
    private val no = OrderRepository.RechazoDeLaCita(yaPagada, "RESERVATION_ORDER_EXISTS")

    /** El aviso temprano: sin nada que reintentar, cancelar ni perder. */
    private val aviso = PaymentFlowState.Error(yaPagada, PaymentErrorSource.RECHAZADO, soloVolverAlCarrito = true)
    private val yoga = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Yoga", unitPrice = 10000)
    private val propina = CartItem(id = "l2", type = CartItemType.CustomAmount, name = "Importe", unitPrice = 10000)
    private val clase = CartState(items = listOf(yoga), reservationId = "res-1")

    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val efectivo = mockk<CashPaymentRepository>(relaxed = true)
    private val terminales = mockk<TerminalPaymentService>(relaxed = true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true)
    private val sesion = mockk<SecureStorage>(relaxed = true)
    private val vales = mockk<AreaTicketRepository>(relaxed = true)
    private val roles = mockk<RoleManager>(relaxed = true)
    private val cancelaciones = mockk<CancelacionDeCobroCoordinator>(relaxed = true)
    private val porCancelar = MutableStateFlow<List<IntencionDeCancelarCobro>>(emptyList())
    private var aperturas = 0

    /** La respuesta de la revisión, cuando la prueba la suelte. */
    private val respuesta = CompletableDeferred<OrderRepository.RechazoDeLaCita?>()
    private lateinit var vm: PaymentFlowViewModel

    @Before
    fun setup() {
        every { ajustes.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { ajustes.managerPinOverrideEnabled } returns MutableStateFlow(true)
        coEvery { terminales.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)))
        every { efectivo.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        every { sesion.venueId } returns "venue-1"
        every { sesion.userId } returns "cajera-1"
        every { sesion.selectedStaffIdForCurrentVenue } returns "cajera-1"
        every { vales.session.current() } returns null
        every { roles.canCompOrders } returns true
        every { roles.canApproveDiscounts } returns true
        every { cancelaciones.pendientes } returns porCancelar
        coEvery { ordenes.motivoParaNoCobrarLaCita(any(), any(), any()) } coAnswers { respuesta.await() }
        vm = PaymentFlowViewModel(
            orderRepository = ordenes,
            cashPaymentRepository = efectivo,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminales,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = sesion,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = vales,
            cancelacionDeCobro = cancelaciones,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            rolesDeSaldo = roles,
            managerOverrideCoordinator = mockk(relaxed = true),
        )
    }

    private fun altaContesta(r: Result<CreateOrderResponse>) {
        coEvery { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns r
    }

    private fun altaDice(code: Int, codigo: String?, texto: String) =
        altaContesta(Result.failure(OrderRepository.ServerException(code, texto, codigo = codigo)))

    /** «Cobrar»: cada toque trae su propia apertura. */
    private fun abrir(carrito: CartState, resumeOrderId: String? = null) =
        vm.startPaymentFlow(carrito, resumeOrderId = resumeOrderId, apertura = "apertura-${++aperturas}")

    private fun noSePregunto() = coVerify(exactly = 0) { ordenes.motivoParaNoCobrarLaCita(any(), any(), any()) }

    // MARK: - El aviso temprano

    @Test
    fun `P1 la cita ya se pago en otra cuenta - sale No se cobro sin crear la venta ni recibir dinero`() = runTest {
        abrir(clase)
        advanceUntilIdle()
        assertTrue("el cobro abre sin esperar la respuesta", vm.state.value is PaymentFlowState.SelectingPaymentMethod)

        respuesta.complete(no)
        advanceUntilIdle()

        assertEquals(aviso, vm.state.value)
        coVerify { ordenes.motivoParaNoCobrarLaCita("res-1", any(), any()) }
        coVerify(exactly = 0) { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `Volver al carrito cierra el aviso sin cancelar ninguna cuenta, y el siguiente Cobrar vuelve a preguntar`() = runTest {
        abrir(clase)
        respuesta.complete(no)
        advanceUntilIdle()

        vm.cancelarVenta()
        advanceUntilIdle()

        assertTrue(vm.debeSalir.value)
        io.mockk.verify(exactly = 0) { cancelaciones.registrar(any()) }
        abrir(clase)
        advanceUntilIdle()
        coVerify(exactly = 2) { ordenes.motivoParaNoCobrarLaCita("res-1", any(), any()) }
    }

    @Test
    fun `P1 con el aviso en pantalla ningun toque que venia en camino elige, abre una hoja ni cobra (Codex r2 #1)`() = runTest {
        abrir(clase)
        respuesta.complete(no)
        advanceUntilIdle()

        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.confirmCashPreset(10000)
        vm.retry()
        val antes = vm.toqueActual
        val abrioLaHoja = vm.abrirHojaDeSaldo()
        advanceUntilIdle()

        assertEquals(aviso, vm.state.value)
        assertFalse(abrioLaHoja)
        assertEquals("la hoja ni siquiera contó como toque", antes, vm.toqueActual)
        coVerify(exactly = 0) { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }

        abrir(CartState(items = listOf(yoga)))
        assertTrue("la siguiente venta se cobra normal", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    @Test
    fun `una cita que se puede cobrar, o sin respuesta clara, se queda donde iba`() = runTest {
        abrir(clase)
        respuesta.complete(null)
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    // MARK: - Nunca estorba un cobro legítimo

    @Test
    fun `P1 con el cobro ya en camino la respuesta tardia no lo pisa - podria estar viendo SU propia cuenta`() = runTest {
        val alta = CompletableDeferred<Result<CreateOrderResponse>>()
        coEvery { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { alta.await() }
        abrir(clase)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(10000)
        advanceUntilIdle()
        val cobrando = vm.state.value
        assertTrue(cobrando is PaymentFlowState.Processing)

        respuesta.complete(no)
        advanceUntilIdle()

        assertEquals(cobrando, vm.state.value)
        coVerify(exactly = 1) { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 desde que la cajera toca una forma de pago ya no sale encima - hoja, PIN de gerente o importe a medias (Codex r1 #1 y #2)`() = runTest {
        for (toque in listOf<() -> Unit>({ vm.toqueDeLaCajera() }, { vm.selectPaymentMethod(PaymentMethod.CASH) }, { vm.selectPaymentMethod(PaymentMethod.CARD) })) {
            val contesta = CompletableDeferred<OrderRepository.RechazoDeLaCita?>()
            coEvery { ordenes.motivoParaNoCobrarLaCita(any(), any(), any()) } coAnswers { contesta.await() }
            abrir(clase)
            toque()
            advanceUntilIdle()
            val eligiendo = vm.state.value
            contesta.complete(no)
            advanceUntilIdle()
            assertEquals(eligiendo, vm.state.value)
        }
    }

    @Test
    fun `la respuesta de una venta no se pinta en la siguiente ni en un cobro que ya se cerro`() = runTest {
        abrir(clase)
        abrir(CartState(items = listOf(yoga)))
        respuesta.complete(no)
        advanceUntilIdle()
        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    @Test
    fun `la X cierra el cobro y la respuesta tardia ya no cambia nada (ni la pantalla del cliente)`() = runTest {
        abrir(clase)
        val alSalir = vm.state.value
        vm.alSalirSinCobrar()
        respuesta.complete(no)
        advanceUntilIdle()
        assertEquals(alSalir, vm.state.value)
    }

    @Test
    fun `sin cita, contra una cuenta que ya existe o un importe suelto no se pregunta - ninguno crea la venta de la cita`() = runTest {
        abrir(CartState(items = listOf(yoga)))
        abrir(clase, resumeOrderId = "orden-1")
        abrir(CartState(items = listOf(propina), reservationId = "res-1"))
        advanceUntilIdle()
        noSePregunto()
    }

    @Test
    fun `consultar una tarjeta de regalo no es abrir el cobro - no pregunta ni cierra Cobrar con esta (Codex r3 #3)`() = runTest {
        vm.startPaymentFlow(clase) // sin apertura: así arranca «Consultar» desde el carrito
        advanceUntilIdle()
        noSePregunto()
    }

    /**
     * Decisión A (17-dic, Codex r4): si la cuenta que estorba es la de una venta que esta caja está cancelando en ese momento, el aviso
     * sale igual. Es cierto en ese instante, no mueve dinero y la cajera vuelve a cobrar con un toque; callarlo trajo 4 rondas de huecos.
     */
    @Test
    fun `una cancelacion de esta caja en curso no calla el aviso (aceptado)`() = runTest {
        porCancelar.value = listOf(
            IntencionDeCancelarCobro(id = "c1", venueId = "venue-1", orderId = laOtraCuenta, borrarOrden = true, creadaEn = 0L, intentos = 0),
        )
        abrir(clase)
        respuesta.complete(no)
        advanceUntilIdle()
        assertEquals(aviso, vm.state.value)
    }

    // MARK: - El rechazo que llega tarde (otra caja ganó en ese segundo)

    private fun cobrar(metodo: PaymentMethod) {
        abrir(clase)
        vm.selectPaymentMethod(metodo)
        if (metodo == PaymentMethod.CARD) vm.selectTerminalAndPay("t1") else vm.processCashPayment(10000)
    }

    @Test
    fun `P1 el rechazo tardio por la cita dice No se cobro, en efectivo y con tarjeta`() = runTest {
        for (codigo in listOf(
            "RESERVATION_ORDER_EXISTS", "RESERVATION_ORDER_MERGED", "RESERVATION_PREPAYMENT_NEEDS_CHECK_IN", "DEPOSIT_ALREADY_SETTLED",
        )) {
            assertTrue(codigo, PaymentFlowViewModel.seCobraEnOtraCuenta(codigo))
            for (metodo in listOf(PaymentMethod.CASH, PaymentMethod.CARD)) {
                altaDice(409, codigo, yaPagada)
                cobrar(metodo)
                advanceUntilIdle()
                // En efectivo el billete ya puede estar en la mano de la cajera; con tarjeta la terminal nunca llegó a pedirla.
                val texto = if (metodo == PaymentMethod.CASH) "$yaPagada $noQuedo" else yaPagada
                assertEquals("$codigo · $metodo", PaymentFlowState.Error(texto, PaymentErrorSource.RECHAZADO), vm.state.value)
            }
        }
    }

    // MARK: - hz:539f3754:D1 · las personas de la cita

    @Test
    fun `P1 la revision manda con cuantas personas se armo el carrito y cuantos lugares trae hoy`() = runTest {
        abrir(clase.copy(items = listOf(yoga.copy(quantity = 2)), productoDeLaCita = "p1", personasDeLaCita = 1))
        advanceUntilIdle()
        coVerify { ordenes.motivoParaNoCobrarLaCita("res-1", any(), 1 to 2) }
    }

    @Test
    fun `un carrito viejo, sin las personas, pregunta como antes`() = runTest {
        abrir(clase)
        advanceUntilIdle()
        coVerify { ordenes.motivoParaNoCobrarLaCita("res-1", any(), null) }
    }

    @Test
    fun `P1 el rechazo tardio porque la reserva ya dice otras personas tambien es No se cobro`() = runTest {
        val texto = "La reserva de Ana ahora es de 2 personas y el carrito trae 1. Ajusta el carrito y vuelve a cobrar."
        for (metodo in listOf(PaymentMethod.CASH, PaymentMethod.CARD)) {
            altaDice(409, "RESERVATION_PARTY_SIZE_CHANGED", texto)
            cobrar(metodo)
            advanceUntilIdle()
            val esperado = if (metodo == PaymentMethod.CASH) "$texto $noQuedo" else texto
            assertEquals("$metodo", PaymentFlowState.Error(esperado, PaymentErrorSource.RECHAZADO), vm.state.value)
        }
    }

    @Test
    fun `regresion - cualquier otro rechazo del alta sigue diciendo Error en el pago con Reintentar`() = runTest {
        for (metodo in listOf(PaymentMethod.CASH, PaymentMethod.CARD)) {
            altaDice(400, "OTRA_COSA", "Producto inválido")
            cobrar(metodo)
            advanceUntilIdle()
            assertEquals(PaymentFlowState.Error("Producto inválido", PaymentErrorSource.SERVER), vm.state.value)
        }
    }
    // MARK: - hz:62375354:D5 · «¿Vaciar carrito?» con la cita que se cobra en otra cuenta

    private val enOtra = PaymentFlowViewModel.CitaEnOtraCuenta("res-1", yaPagada)

    @Test
    fun `D5 el aviso le deja dicho al carrito que la cita se cobra en otra cuenta, y sigue tras Volver al carrito`() = runTest {
        coEvery { ordenes.motivoParaNoCobrarLaCita(any(), any(), any()) } returnsMany listOf(no, null)
        abrir(clase)
        advanceUntilIdle()
        assertEquals(enOtra, vm.citaEnOtraCuenta.value)

        vm.cancelarVenta()
        advanceUntilIdle()
        assertEquals("«Volver al carrito» no lo borra: el carrito lo usa al vaciar", enOtra, vm.citaEnOtraCuenta.value)

        abrir(clase) // el siguiente «Cobrar» vuelve a preguntar; ahora sí se puede
        advanceUntilIdle()
        assertEquals(null, vm.citaEnOtraCuenta.value)
    }

    @Test
    fun `D5 el rechazo tardio por la cita tambien se lo deja dicho al carrito, sin el texto del dinero en mano`() = runTest {
        respuesta.complete(null)
        altaDice(409, "RESERVATION_ORDER_EXISTS", yaPagada)
        cobrar(PaymentMethod.CASH)
        advanceUntilIdle()
        assertEquals(enOtra, vm.citaEnOtraCuenta.value)
    }

    @Test
    fun `D5 regresion - otro rechazo del alta no dice nada de la cita`() = runTest {
        respuesta.complete(null)
        altaDice(400, "OTRA_COSA", "Producto inválido")
        cobrar(PaymentMethod.CASH)
        advanceUntilIdle()
        assertEquals(null, vm.citaEnOtraCuenta.value)
    }

    @Test
    fun `P1 D1 la reserva cambio de personas - no es otra cuenta, al vaciar la clase si queda SIN cobro`() = runTest {
        val texto = "La reserva de Ana ahora es de 2 personas y el carrito trae 1. Ajusta el carrito y vuelve a cobrar."
        respuesta.complete(OrderRepository.RechazoDeLaCita(texto, "RESERVATION_PARTY_SIZE_CHANGED"))
        abrir(clase)
        advanceUntilIdle()
        assertEquals(PaymentFlowState.Error(texto, PaymentErrorSource.RECHAZADO, soloVolverAlCarrito = true), vm.state.value)
        assertEquals("aviso temprano", null, vm.citaEnOtraCuenta.value)

        coEvery { ordenes.motivoParaNoCobrarLaCita(any(), any(), any()) } returns null
        altaDice(409, "RESERVATION_PARTY_SIZE_CHANGED", texto)
        cobrar(PaymentMethod.CASH)
        advanceUntilIdle()
        assertEquals("rechazo del alta", null, vm.citaEnOtraCuenta.value)
    }

    @Test
    fun `D5 el texto de Vaciar carrito`() {
        val sinCobro = "Este carrito tiene una clase con inscripción activa. Al vaciarlo, la inscripción se mantiene SIN cobro — cóbrala después o cancélala desde el calendario."
        assertEquals("Se quitarán todos los productos del carrito.", textoDeVaciarCarrito(null, enOtra))
        assertEquals(sinCobro, textoDeVaciarCarrito("res-1", null))
        assertEquals("de otra cita, se avisa como siempre", sinCobro, textoDeVaciarCarrito("res-2", enOtra))
        assertEquals("$yaPagada\n\nAl vaciar el carrito, la inscripción se mantiene y no se pierde nada.", textoDeVaciarCarrito("res-1", enOtra))
    }

    /** hz:427d8cf9:D4. */
    @Test
    fun `P1 el texto de Vaciar carrito de una venta a medio cobrar dice cuanto falta y donde queda debiendo`() {
        val aMedias = "Esta venta ya tiene un cobro parcial y faltan $170.10. Si la vacías, quedará debiendo en Más › Cuentas y desde ahí no " +
            "podrás cobrar lo que falta. Cobra primero su saldo pendiente."
        assertEquals(aMedias, textoDeVaciarCarrito(null, null, faltaPorCobrarCents = 17_010))
        assertEquals("con clase, también lo de su inscripción", "$aMedias\n\n" + textoDeVaciarCarrito("res-1", null), textoDeVaciarCarrito("res-1", null, 17_010))
        assertEquals("con el cobro detenido por la parte sin red no manda a cobrar", aMedias.removeSuffix(" Cobra primero su saldo pendiente."),
            textoDeVaciarCarrito(null, null, 17_010, cobroDetenido = true))
        // Por qué lo dice así: si «Cuentas» ya deja cobrar una venta con un pago, este texto miente y hay que cambiarlo.
        val conUnPago = com.avoqado.pos.orders.data.model.OrderDetail("A",
            payments = listOf(com.avoqado.pos.orders.data.model.OrderPaymentInfo("p1", status = "COMPLETED")))
        assertFalse(com.avoqado.pos.orders.data.model.puedeCobrarseDesdeLaLista(null, conUnPago))
    }
}
