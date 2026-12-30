package com.avoqado.pos.payment.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketException
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.NormalCheckoutItem
import com.avoqado.pos.areatickets.presentation.intentoDeVale
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba
import com.avoqado.pos.tables.presentation.tresConDiezMenos
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * El automático (hz:3d4be3d8:D3) en un cobro que no es de una sola pieza: con un vale viaja en el suelto y nunca en el vale; dividido, la
 * orden nace completa con la primera parte.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PagoMixtoAutomaticoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val efectivo = mockk<CashPaymentRepository>(relaxed = true)
    private val terminal = mockk<TerminalPaymentService>(relaxed = true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true)
    private val storage = mockk<SecureStorage>(relaxed = true)
    private val vales = mockk<AreaTicketRepository>(relaxed = true)

    private val limonada = CartItem(
        id = "l1", type = CartItemType.ProductItem("p1"), name = "Limonada", unitPrice = 10_000,
        automatico = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z"),
    )
    private val delVale = CartItem(
        id = "area-ticket:v:a", type = CartItemType.CustomAmount, name = "Torta", unitPrice = 100,
        areaTicketId = "v", areaTicketLineId = "a", locked = true,
    )
    private val sesion = AreaTicketCheckout(
        id = "checkout", status = "OPEN", version = 1, expiresAt = "2099-01-01T00:00:00.000Z", createdAt = "2026-12-29T00:00:00.000Z",
        tickets = listOf(
            AreaTicket(
                id = "v", code = "9000000000017", status = "CLAIMED",
                fulfillmentArea = AreaTicketArea(id = "cocina", name = "Cocina", fulfillmentMode = "PICKUP"),
                subtotal = "1.00", total = "1.00", issuedAt = "2026-12-29T00:00:00.000Z",
                lines = listOf(AreaTicketLine(id = "a", clientLineId = "c", productNameSnapshot = "Torta", quantity = "1", unitPrice = "1.00", total = "1.00")),
            ),
        ),
        totals = AreaTicketCheckoutTotals(subtotal = "1.00", discountAmount = "0.00", total = "1.00"),
    )

    private lateinit var vm: PaymentFlowViewModel

    @Before
    fun setup() {
        coEvery { ordenes.pagoDeValesPorLlave(any(), any(), any()) } returns null
        every { ajustes.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { efectivo.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        every { terminal.pendienteDeLaVenta(any()) } returns null
        every { storage.venueId } returns "venue-1"
        every { storage.userId } returns "cajera-1"
        every { vales.session.current() } returns sesion
        vm = PaymentFlowViewModel(
            orderRepository = ordenes,
            cashPaymentRepository = efectivo,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminal,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = storage,
            comandasPendientesStore = mockk(relaxed = true),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = vales,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }

    @Test
    fun `P1 el suelto manda su automatico y el vale no entra a la lista`() = runTest {
        val enviados = slot<List<NormalCheckoutItem>>()
        coEvery { vales.materialize(capture(enviados), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion

        vm.startPaymentFlow(CartState(items = listOf(delVale, limonada, limonada.copy(id = "l2", automaticoQuitado = true))))
        vm.confirmCashCustom(18_600)
        advanceUntilIdle()

        assertEquals(listOf("p1", "p1"), enviados.captured.map { it.productId })
        assertEquals(listOf(AutoDiscountRequest("firma-1", "2026-12-29T00:30:00Z"), null), enviados.captured.map { it.autoDiscount })
    }

    @Test
    fun `una firma que el SERVIDOR no reconoce no cobra y ensena su texto`() = runTest {
        val texto = "Un descuento de esta venta no se pudo comprobar. Quítalo y vuelve a cobrar."
        coEvery { vales.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            AreaTicketException("AUTO_DISCOUNT_INVALIDO", texto, false)

        vm.startPaymentFlow(CartState(items = listOf(delVale, limonada)))
        vm.confirmCashCustom(8_600)
        advanceUntilIdle()

        val error = vm.state.value as PaymentFlowState.Error
        assertEquals(texto to PaymentErrorSource.RECHAZADO, error.message to error.source)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }

        vm.cancelarVenta() // «Volver al carrito»
        advanceUntilIdle()
        assertTrue(vm.debeSalir.value)
        coVerify(exactly = 0) { vales.cancel(any()) } // el vale sigue en la cuenta: no se vuelve a escanear
    }

    @Test
    fun `P1 dividir por importe o por producto - la primera parte crea la orden con el automatico`() = runTest {
        every { vales.session.current() } returns null
        val pan = CartItem(id = "l2", type = CartItemType.ProductItem("p2"), name = "Pan", unitPrice = 2_000)
        val carrito = CartState(items = listOf(limonada, pan))
        val pedidos = mutableListOf<CreateOrderRequest>()
        coEvery { ordenes.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "orden-1", total = 105.0)))

        vm.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5_000)
        vm.startPaymentFlow(carrito)
        vm.confirmCashCustom(5_000)
        advanceUntilIdle()

        // La parte que se cobra no es la que trae el descuento: la orden lo lleva igual.
        vm.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("l2"))
        vm.startPaymentFlow(carrito)
        vm.confirmCashCustom(2_000)
        advanceUntilIdle()

        assertEquals(2, pedidos.size)
        pedidos.forEach { pedido ->
            assertEquals(listOf("p1", "p2"), pedido.items.map { it.productId })
            assertEquals(listOf(AutoDiscountRequest("firma-1", "2026-12-29T00:30:00Z"), null), pedido.items.map { it.autoDiscount })
        }
    }

    // «$10 menos» en 3 cafés de $50 (hz:2eb4740a:D14): el efectivo recibe los $120 del carrito y la orden, las 3 piezas con su firma.
    private val firmado = AutoDiscountRequest("firma-diez", HoraFelizDePrueba.AGREGADO)

    @Test
    fun `P1 un monto en 3 piezas junto a un vale cobra 120 mas el vale`() = runTest {
        val sueltos = slot<List<NormalCheckoutItem>>()
        coEvery { vales.materialize(capture(sueltos), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion

        vm.startPaymentFlow(CartState(items = listOf(delVale, tresConDiezMenos)))
        vm.confirmCashCustom(12_100)
        advanceUntilIdle()

        verify(exactly = 1) { efectivo.processCashPayment(100 + 12_000, 12_100) }
        assertEquals(listOf(3 to firmado), sueltos.captured.map { it.quantity to it.autoDiscount })
    }

    @Test
    fun `P1 un monto en 3 piezas al dividir por producto paga 120`() = runTest {
        every { vales.session.current() } returns null
        val pedido = slot<CreateOrderRequest>()
        coEvery { ordenes.createOrder(capture(pedido), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "orden-1", total = 205.0)))

        vm.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf(tresConDiezMenos.id))
        vm.startPaymentFlow(CartState(items = listOf(limonada, tresConDiezMenos)))
        vm.confirmCashCustom(12_000)
        advanceUntilIdle()

        verify(exactly = 1) { efectivo.processCashPayment(12_000, 12_000) }
        assertEquals(3 to firmado, pedido.captured.items.single { it.productId == "cafe" }.let { it.quantity to it.autoDiscount })
    }

    @Test
    fun `sin automatico el suelto se escribe como antes, y con el lo lleva`() {
        val json = Json { encodeDefaults = true }
        assertFalse(json.encodeToString(NormalCheckoutItem(productId = "p", quantity = 1)).contains("autoDiscount"))
        assertEquals(
            """{"firma":"f","addedAt":"h"}""",
            json.encodeToString(NormalCheckoutItem(productId = "p", quantity = 1, autoDiscount = AutoDiscountRequest("f", "h")))
                .substringAfter("\"autoDiscount\":").removeSuffix("}"),
        )
    }

    @Test
    fun `emitir un vale nunca manda el automatico`() {
        val items = listOf(limonada, tresConDiezMenos)
        val cuerpo = Json { encodeDefaults = true }.encodeToString(intentoDeVale(CartState(items = items)))
        // En ningún campo: `discountId` también rebajaría el vale.
        val delAutomatico = items.flatMap { it.automatico!!.run { listOf(id, nombre, firma) } }
        assertEquals(cuerpo, emptyList<String>(), (delAutomatico + "autoDiscount").filter { it in cuerpo })
    }
}
