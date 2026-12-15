package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TenderTypeRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * 🔴 DINERO — D27 (hz:a029cb6b:D27). «Ya pagó de otra forma» con un tipo del negocio «sin propina» (`captureTip = false`) borraba la
 * propina del cliente sin decirlo: venta de $100 + $10 de propina ⇒ se registraban $100. El SERVIDOR rechaza propina en ese tipo, así que
 * quitarla es correcto, pero sólo después de que la cajera lo acepte (`ManualPaymentChoice.Tender.sinPropina`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PropinaConTipoSinPropinaTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val vale = TenderTypeOption("tender-vale", 1, "Vale", false, "OTHER", captureTip = false, "PRIMARY", 1, opensCashDrawer = false)
    private val spei = vale.copy(id = "tender-spei", name = "SPEI", baseMethod = "BANK_TRANSFER", captureTip = true)

    private val venta = CartState(
        items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 10_000, catalogAt = "2026-12-15T10:00:00.000Z")),
    )

    /** Lo que sale hacia el SERVIDOR: cada venta creada y cada cobro (importe sin propina, propina, tipo). */
    private val pedidos = mutableListOf<CreateOrderRequest>()
    private val importes = mutableListOf<Int>()
    private val propinas = mutableListOf<Int>()
    private val tipos = mutableListOf<TenderTypeOption?>()

    private fun cobros() = importes.indices.map { Triple(importes[it], propinas[it], tipos[it]?.name) }

    private fun crea(respuesta: Result<CreateOrderResponse>) {
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        } returns respuesta
    }

    private fun ventaConPropina(cart: CartState = venta, propina: Int = 1_000) {
        vm.startPaymentFlow(cart)
        vm.submitTip(propina)
    }

    private fun TestScope.toca(tipo: TenderTypeOption, sinPropina: Boolean = false) {
        vm.confirmManualChoice(ManualPaymentChoice.Tender(tipo, sinPropina))
        advanceUntilIdle()
    }

    private fun nadaGuardadoEnElAparato() {
        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = any(),
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = any(), tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                enLugarDe = any(), lineasDelTicket = any(), restanteEsperadoCents = any(), antesDeGuardar = any(),
                seDaPorCobradaAlAbandonar = any(), cashRoundingCents = any(), cashRoundingMode = any(), cambioEnsenadoCents = any(),
                cajaDelAparato = any(),
            )
        }
        seEncola(veces = 0)
    }

    private fun seEncola(veces: Int, importe: Int? = null, propina: Int? = null) = coVerify(exactly = veces) {
        cashPaymentRepository.queueCashPayment(
            orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = any(),
            orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(),
            tenderType = if (importe == null) any() else vale, amountCents = if (importe == null) any() else importe,
            tipCents = if (propina == null) any() else propina, splitType = any(), venueId = any(), capturadaEn = any(),
            cajaDelCobro = any(), lineasDelTicket = any(), restanteEsperadoCents = any(), cashRoundingCents = any(),
            cashRoundingMode = any(), cajaDelAparato = any(),
        )
    }

    @Test
    fun `P1 con propina, un tipo sin propina no registra nada ni borra la propina hasta confirmar`() = runTest {
        ventaConPropina()
        toca(vale)

        assertTrue("no crea la venta: $pedidos", pedidos.isEmpty())
        assertTrue("no cobra: ${cobros()}", importes.isEmpty())
        nadaGuardadoEnElAparato()
        assertEquals("la propina sigue", 1_000, vm.buildPaymentContext().tipCents)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11_000), vm.state.value)
    }

    @Test
    fun `P1 al confirmar registra el total sin la propina, con su tipo`() = runTest {
        ventaConPropina()
        toca(vale, sinPropina = true)

        assertEquals(listOf(Triple(10_000, 0, "Vale")), cobros())
        assertEquals(0, pedidos.single().tip)
        assertEquals(10_000, pedidos.single().total)
        assertEquals(10_000, (vm.state.value as? PaymentFlowState.Success)?.totalAmount)
    }

    @Test
    fun `P1 «Elegir otra forma» conserva la propina y la siguiente forma la registra`() = runTest {
        ventaConPropina()
        toca(vale)
        // «Elegir otra forma» sólo cierra el aviso: no hay nada que deshacer en el cobro.
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(Triple(10_000, 1_000, null)), cobros())
        assertEquals(1_000, pedidos.single().tip)
    }

    @Test
    fun `P1 doble toque en «Registrar sin propina» registra una sola vez`() = runTest {
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        } coAnswers {
            delay(1_000) // el segundo toque cae con la venta todavía en camino
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 100.0)))
        }
        ventaConPropina()
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale, sinPropina = true))
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale, sinPropina = true))
        advanceUntilIdle()

        assertEquals(1, pedidos.size)
        assertEquals(listOf(Triple(10_000, 0, "Vale")), cobros())
    }

    @Test
    fun `sin propina, un tipo sin propina se registra al primer toque`() = runTest {
        ventaConPropina(propina = 0)
        toca(vale)

        assertEquals(listOf(Triple(10_000, 0, "Vale")), cobros())
    }

    @Test
    fun `un tipo que lleva propina la registra al primer toque`() = runTest {
        ventaConPropina()
        toca(spei)

        assertEquals(listOf(Triple(10_000, 1_000, "SPEI")), cobros())
    }

    /**
     * Cupón que bajó de $5 a $2 entre validarlo y cobrar: el SERVIDOR crea la venta de $98 + $10 = $108 y el efectivo que dio el cliente
     * ($105) no alcanza, así que se vuelve a elegir con SU total. Ese total ya trae la propina: quitarla tiene que bajarlo.
     */
    @Test
    fun `P1 con el total que puso el SERVIDOR también se quita la propina del importe`() = runTest {
        crea(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 108.0))))
        ventaConPropina(venta.copy(orderDiscount = Discount(id = "coupon_c", name = "Cinco", value = 5.0, type = "FIXED", couponCode = "DESC5")))
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(10_500)
        advanceUntilIdle()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(10_800), vm.state.value)
        assertTrue(importes.isEmpty())

        toca(vale, sinPropina = true)

        assertEquals(listOf(Triple(9_800, 0, "Vale")), cobros())
    }

    @Test
    fun `P1 sin red tampoco se guarda nada hasta confirmar, y luego se encola el total sin la propina`() = runTest {
        crea(Result.failure(IOException("sin red")))
        ventaConPropina()
        toca(vale)
        nadaGuardadoEnElAparato()

        toca(vale, sinPropina = true)

        seEncola(veces = 1, importe = 10_000, propina = 0)
        assertEquals(true, (vm.state.value as? PaymentFlowState.Success)?.isQueued)
    }

    // MARK: - Andamiaje

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val tenderTypeRepository = mockk<TenderTypeRepository>(relaxed = true)
    private lateinit var vm: PaymentFlowViewModel

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        every { tpvSettingsRepository.cashRoundingMode } returns MutableStateFlow(null)
        every { cashPaymentRepository.processCashPayment(any(), any()) } answers {
            val cambio = secondArg<Int>() - firstArg<Int>()
            if (cambio >= 0) CashPaymentResult.Success(changeCents = cambio) else CashPaymentResult.InsufficientFunds(shortfall = -cambio)
        }
        every { tenderTypeRepository.tenderTypes } returns MutableStateFlow(listOf(vale, spei))
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { areaTicketRepository.session.current() } returns null
        crea(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 100.0))))
        coEvery {
            orderRepository.recordCashPayment(
                any(), capture(importes), any(), capture(propinas), any(), any(), any(), captureNullable(tipos), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = any(), cashRoundingMode = any(), expectedRemainingCents = any(), cajaDelCobro = any(),
            )
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        vm = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = tenderTypeRepository,
            terminalPaymentService = mockk(relaxed = true),
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }
}
