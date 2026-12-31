package com.avoqado.pos.payment.presentation

import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketException
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.NormalCheckoutItem
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.di.NetworkModule
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.PromotionRefRequest
import com.avoqado.pos.payment.data.model.PromotionSelectionRequest
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 🔴 DINERO (hz:afea9bc6:D2) · un vale de un área y, en la misma venta, un combo, un precio rebajado o una cortesía. La caja cobraba el precio
 * del combo y armaba la cuenta con los productos sueltos a precio de lista: la cuenta quedaba debiendo la diferencia. Ahora los renglones
 * salen del mismo mapeo que Cobrar y, si la cuenta recién armada debe otra cosa que el carrito, se cobra lo que debe la cuenta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ValesConComboTest {
    private val dispatcher = StandardTestDispatcher()
    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val vales = mockk<AreaTicketRepository>(relaxed = true)
    private val efectivo = mockk<CashPaymentRepository>(relaxed = true)
    private val terminal = mockk<TerminalPaymentService>(relaxed = true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true)
    private val pantallaDelCliente by lazy { com.avoqado.pos.customerdisplay.CustomerDisplayState() } // usa `Dispatchers.Main`, que pone el setUp
    private val impresora = mockk<com.avoqado.pos.printing.data.PrinterService>(relaxed = true)
    private lateinit var vm: PaymentFlowViewModel

    private val delVale = CartItem(
        id = "area-ticket:v1:l1", type = CartItemType.CustomAmount, name = "Jamón", unitPrice = 5_000,
        areaTicketId = "v1", areaTicketLineId = "l1", locked = true,
    )
    /** «3 por $100» de panes de $40, como lo deja «Agregar» en el carrito. */
    private fun combo(instancia: String) = CartItem(
        id = "c-$instancia", type = CartItemType.ProductItem("pan"), name = "Pan", unitPrice = 10_000,
        promotionInstanceId = instancia, promotionId = "3x100", promotionGroupId = "g1", promotionOptionId = "o1",
    )
    private val refresco = CartItem(
        id = "r1", type = CartItemType.ProductItem("refresco"), name = "Refresco", unitPrice = 3_000, catalogAt = "2026-12-29T10:00:00Z",
    )

    /** La cuenta que arma el SERVIDOR: un vale de $50 y lo que [debe] entera. */
    private fun cuenta(debe: String) = AreaTicketCheckout(
        id = "apartado", status = "MATERIALIZED", version = 2, expiresAt = "2099-01-01T00:00:00.000Z", createdAt = "2026-12-29T10:00:00.000Z",
        order = AreaTicketCheckoutOrder(
            id = "orden-1", orderNumber = "77", paymentStatus = "PENDING", status = "CONFIRMED", paidAmount = "0.00", total = debe, remainingBalance = debe,
        ),
        tickets = listOf(
            AreaTicket(
                id = "v1", code = "9471", status = "CLAIMED", fulfillmentArea = AreaTicketArea("a", "Cremería", "HOLD_UNTIL_PAID"),
                subtotal = "50.00", total = "50.00", issuedAt = "2026-12-29T10:00:00.000Z",
                lines = listOf(AreaTicketLine("l1", "c1", productNameSnapshot = "Jamón", quantity = "1", unitPrice = "50.00", total = "50.00")),
            ),
        ),
        totals = AreaTicketCheckoutTotals(subtotal = debe, discountAmount = "0.00", total = debe),
    )
    private val enviados = slot<List<NormalCheckoutItem>>()

    private fun alArmar(debe: String) {
        val sesion = cuenta(debe)
        every { vales.session.current() } returns sesion.copy(status = "OPEN", order = null)
        coEvery { vales.materialize(capture(enviados), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "venue-1"
        every { storage.userId } returns "cajera-1"
        coEvery { ordenes.pagoDeValesPorLlave(any(), any(), any()) } returns null
        every { ajustes.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { ajustes.cashRoundingMode } returns MutableStateFlow(null)
        every { terminal.pendienteDeLaVenta(any()) } returns null
        every { efectivo.processCashPayment(any(), any()) } answers {
            CashPaymentResult.Success(changeCents = secondArg<Int>() - firstArg<Int>())
        }
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Terminal offline")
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
            printerService = impresora,
            secureStorage = storage,
            comandasPendientesStore = mockk(relaxed = true),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = pantallaDelCliente,
            areaTicketRepository = vales,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun carrito(vararg items: CartItem) = CartState(items = listOf(delVale) + items)

    private fun pagarEnEfectivo(cart: CartState, recibido: Int) {
        vm.startPaymentFlow(cart)
        vm.confirmCashCustom(recibido)
    }

    private fun registradoEnEfectivo(centavos: Int) = coVerify(exactly = 1) {
        ordenes.recordCashPayment("orden-1", centavos, any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
    }

    private fun nadaRegistrado() = coVerify(exactly = 0) {
        ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
    }

    // MARK: - Lo que viaja

    @Test
    fun `P1 dos combos junto con un vale viajan como dos promociones, sin precio ni producto, y el vale no entra a la lista`() = runTest {
        alArmar("250.00")
        pagarEnEfectivo(carrito(combo("i1"), combo("i2")), 25_000)
        advanceUntilIdle()

        fun ref(instancia: String) = NormalCheckoutItem(
            productId = null, quantity = 1,
            promotionRef = PromotionRefRequest("3x100", instancia, listOf(PromotionSelectionRequest("g1", "o1"))),
        )
        assertEquals(listOf(ref("i1"), ref("i2")), enviados.captured)
        registradoEnEfectivo(25_000)
    }

    @Test
    fun `P1 junto con un vale el combo tambien dice cuando se agrego (hz afea9bc6 D8)`() = runTest {
        alArmar("150.00")
        pagarEnEfectivo(carrito(combo("i1").copy(promotionAddedAt = "2026-12-30T18:00:00Z")), 15_000)
        advanceUntilIdle()

        assertEquals("2026-12-30T18:00:00Z", enviados.captured.single().promotionRef?.addedAt)
    }

    @Test
    fun `el precio rebajado a mano viaja con su motivo y con el precio que vio el cliente`() = runTest {
        alArmar("70.00")
        val rebajado = refresco.copy(discountReason = "Golpeado").also { it.priceAdjustment = 2_000 }
        pagarEnEfectivo(carrito(rebajado), 7_000)
        advanceUntilIdle()

        val renglon = enviados.captured.single()
        assertEquals("refresco", renglon.productId)
        assertNull("el precio de un producto lo pone el SERVIDOR", renglon.unitPrice)
        assertEquals(2_000, renglon.adjustedUnitPrice)
        assertEquals("Golpeado", renglon.discountReason)
        assertEquals(3_000 to "2026-12-29T10:00:00Z", renglon.displayedUnitPrice to renglon.catalogAt)
    }

    @Test
    fun `el precio de cada extra que vio el cliente viaja con el del producto`() = runTest {
        alArmar("85.00")
        val conExtra = refresco.copy(selectedModifiers = listOf(SelectedModifier(modifierId = "hielo", modifierName = "Hielo", groupId = "g", groupName = "G", priceInCents = 500)))
        pagarEnEfectivo(carrito(conExtra), 8_500)
        advanceUntilIdle()

        assertEquals(mapOf("hielo" to 500), enviados.captured.single().displayedModifierPrices)
    }

    @Test
    fun `la cortesia de un producto y la de un importe viajan como cortesia con su razon`() = runTest {
        alArmar("50.00")
        val regalado = refresco.copy(isCortesia = true, cortesiaReason = "Cliente frecuente")
        val bolsa = CartItem(id = "b", type = CartItemType.CustomAmount, name = "Bolsa", unitPrice = 500, isCortesia = true, cortesiaReason = "Regalo")
        pagarEnEfectivo(carrito(regalado, bolsa), 5_000)
        advanceUntilIdle()

        assertEquals(listOf(true to "Cliente frecuente", true to "Regalo"), enviados.captured.map { it.isCortesia to it.cortesiaReason })
        assertEquals("el SERVIDOR registra cuánto se regaló", 500, enviados.captured.last().unitPrice)
    }

    @Test
    fun `P1 un paquete de clases junto con un vale viaja con su precio - sin el, la cuenta saldria sin cobrarlo`() = runTest {
        alArmar("550.00")
        pagarEnEfectivo(carrito(CartItem(id = "k", type = CartItemType.CreditPack("pack-8"), name = "8 clases", unitPrice = 50_000)), 55_000)
        advanceUntilIdle()

        val renglon = enviados.captured.single()
        assertEquals(Triple(null, "8 clases", 50_000), Triple(renglon.productId, renglon.name, renglon.unitPrice))
        registradoEnEfectivo(55_000)
    }

    @Test
    fun `un producto sin nada especial viaja como antes, sin llaves nuevas`() {
        val json = NetworkModule.provideJson().encodeToString(NormalCheckoutItem(productId = "p", quantity = 1))
        listOf("promotionRef", "adjustedUnitPrice", "isCortesia", "cortesiaReason", "displayedUnitPrice", "displayedModifierPrices", "catalogAt")
            .forEach { assertFalse("$it en $json", json.contains(it)) }
    }

    // MARK: - Lo que se cobra: lo que debe la cuenta

    private fun cobrarConTarjeta() {
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
    }

    private fun mandadoALaTerminal(veces: Int, centavos: Int) = coVerify(exactly = veces) {
        terminal.sendPaymentToTerminal(
            terminalId = "t1", amountCents = centavos, tipCents = any(), rating = any(), orderId = "orden-1",
            processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = centavos,
        )
    }

    @Test
    fun `P1 con tarjeta, si la cuenta salio por mas de lo que se veia, primero se avisa y nada va a la terminal`() = runTest {
        alArmar("170.00") // el dueño retiró el combo: entró a precio de lista
        vm.startPaymentFlow(carrito(combo("i1")))
        cobrarConTarjeta()
        advanceUntilIdle()

        // Codex r3 #2: el cliente autorizaba $20 más de lo que había visto, sin que nadie se lo dijera.
        mandadoALaTerminal(0, 17_000)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(17_000), vm.state.value)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("$170.00"))

        cobrarConTarjeta()
        advanceUntilIdle()
        mandadoALaTerminal(1, 17_000)
    }

    @Test
    fun `P1 con tarjeta, si la cuenta salio por menos se cobra lo que debe, sin pasos de mas`() = runTest {
        alArmar("145.00")
        vm.startPaymentFlow(carrito(combo("i1")))
        cobrarConTarjeta()
        advanceUntilIdle()

        mandadoALaTerminal(1, 14_500)
    }

    @Test
    fun `P1 con el efectivo en la mano no hay «Cancelar» mientras se arma la cuenta, como en Cobrar`() = runTest {
        // Codex r1 #2, r2 #1 y r3 #1: salir a media armada dejaba el efectivo de esta venta sin nadie que viera el cambio correcto.
        alArmar("150.00")
        coEvery { vales.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        pagarEnEfectivo(carrito(combo("i1")), 20_000)
        advanceUntilIdle()

        assertTrue((vm.state.value as PaymentFlowState.Processing).efectivoEnVuelo)
    }

    @Test
    fun `P1 con la cuenta de los vales ya armada no se divide - se dice que hacer`() = runTest {
        // Codex r3 #3: dividir abría otro cobro con el total viejo y cancelaba la cuenta después de recibir la primera parte.
        alArmar("170.00")
        every { vales.session.cobroQueLaArmo } returns null
        vm.startPaymentFlow(carrito(combo("i1")))
        assertNull("antes de armarla sí se puede dividir", vm.motivoSinDividir())

        val armada = cuenta("170.00")
        every { vales.session.current() } returns armada
        assertEquals(VALES_YA_ARMADOS, vm.motivoSinDividir())
        every { vales.session.current() } returns armada.copy(order = null)
        every { vales.session.cobroQueLaArmo } returns "este" // se pidió y se perdió la respuesta: también se cancelaría
        assertEquals(VALES_YA_ARMADOS, vm.motivoSinDividir())
        every { vales.session.current() } returns armada.copy(order = armada.order?.copy(paidAmount = "50.00", paymentStatus = "PARTIAL"))
        assertNull("con un abono la venta sigue por su saldo", vm.motivoSinDividir())
    }

    @Test
    fun `P1 en efectivo, si alcanza se cobra lo que debe la cuenta y se dice el cambio correcto`() = runTest {
        alArmar("170.00")
        pagarEnEfectivo(carrito(combo("i1")), 20_000)
        advanceUntilIdle()

        registradoEnEfectivo(17_000)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("30.00"))
    }

    @Test
    fun `P1 en efectivo, si no alcanza no se registra un cobro corto - se vuelve a elegir con el total real`() = runTest {
        alArmar("170.00")
        pagarEnEfectivo(carrito(combo("i1")), 15_000)
        advanceUntilIdle()

        nadaRegistrado()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(17_000), vm.state.value)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("20.00"))
        assertNull("no hay ningún premio en esta venta", vm.avisoDelPremio.value)
        // El «Desglose» y la pantalla del cliente suman lo que se va a cobrar (visto en la D3: «Subtotal $150.00 · Total $170.00»).
        val desglose = vm.buildPaymentContext()
        assertEquals(17_000 to 17_000, desglose.subtotalCents to desglose.totalCents)
        val cliente = pantallaDelCliente.content.value as com.avoqado.pos.customerdisplay.CustomerContent.Total
        assertEquals(17_000 to 17_000, cliente.subtotalCents to cliente.totalCents)
        // Codex r1 #3: y los RENGLONES también, con la diferencia a la vista.
        assertEquals("Cambio de precio" to 2_000, desglose.items.last().let { it.name to it.lineTotal })
        assertEquals(17_000, desglose.items.sumOf { it.lineTotal })
        assertEquals("no es un producto más (Codex r2 #4)", 2 to 0, desglose.items.sumOf { it.quantity } to cliente.renglones.last().cantidad)
        assertEquals("Cambio de precio" to 2_000, cliente.renglones.last().let { it.nombre to it.precioCents })
        assertEquals(17_000, cliente.renglones.sumOf { it.precioCents ?: 0 })

        vm.confirmCashCustom(17_000)
        advanceUntilIdle()
        registradoEnEfectivo(17_000)
    }

    @Test
    fun `la cuenta debe menos que el carrito - se cobra lo que debe`() = runTest {
        alArmar("145.00")
        pagarEnEfectivo(carrito(combo("i1")), 15_000)
        advanceUntilIdle()

        registradoEnEfectivo(14_500)
    }

    @Test
    fun `P1 el ticket en papel suma lo cobrado - de mas y de menos`() = runTest {
        listOf("170.00" to 2_000, "145.00" to -500).forEach { (debe, cambio) ->
            val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
            coEvery { impresora.autoPrintReceipt(capture(impreso)) } returns Unit
            alArmar(debe)
            pagarEnEfectivo(carrito(combo("i1")), 20_000)
            advanceUntilIdle()

            val cobrado = 15_000 + cambio
            assertEquals(cobrado, impreso.captured.total)
            assertEquals(cobrado, impreso.captured.subtotal)
            assertEquals("Cambio de precio" to cambio, impreso.captured.items.last().let { it.name to it.totalPrice })
            assertEquals(cobrado, impreso.captured.items.sumOf { it.totalPrice })
        }
    }

    @Test
    fun `P1 lo que ya pago por fuera se registra completo aunque la cuenta salga por otro total, y se dice la diferencia`() = runTest {
        // Codex r1 #1: con la transferencia de $150 ya hecha, registrar $145 y pedir $5 de cambio esconde dinero que sí entró.
        listOf("145.00" to "de más", "170.00" to "faltan $20.00").forEach { (debe, aviso) ->
            io.mockk.clearMocks(ordenes, answers = false)
            alArmar(debe)
            vm.startPaymentFlow(carrito(combo("i1")))
            vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
            advanceUntilIdle()

            registradoEnEfectivo(15_000)
            assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains(aviso))
            assertFalse(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("ambio de")) // nunca «Devuelve … de cambio»
        }
    }

    @Test
    fun `P1 una parte pagada por fuera que pasa de lo que debe la cuenta se registra completa y se dice cuanto sobra`() = runTest {
        // Codex r2 #2: ya transfirió $140 de $150 y la cuenta salió en $130.
        alArmar("130.00")
        vm.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 14_000)
        vm.startPaymentFlow(carrito(combo("i1")))
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        registradoEnEfectivo(14_000)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("$10.00 de más"))
    }

    @Test
    fun `lo pagado por fuera no avisa de una parte que cabe ni de un centavo que el SERVIDOR da por pagado`() = runTest {
        listOf("150.01" to null, "170.00" to 5_000).forEach { (debe, parte) ->
            alArmar(debe)
            if (parte != null) vm.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = parte)
            vm.startPaymentFlow(carrito(combo("i1")))
            vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
            advanceUntilIdle()
            assertNull(vm.avisoDePrecio.value)
        }
    }

    @Test
    fun `P1 si ya hay otra venta en pantalla, se registra lo que vio la cajera con el cambio que ya dio, como en Cobrar`() = runTest {
        // Codex r2 #1: con $200 en la mano la caja dijo «Cambio: $50.00». En el cajón quedaron $150; registrar $170 inventaba un faltante.
        alArmar("170.00")
        val armada = kotlinx.coroutines.CompletableDeferred<AreaTicketCheckout>()
        coEvery { vales.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { armada.await() }
        pagarEnEfectivo(carrito(combo("i1")), 20_000)
        advanceUntilIdle()
        vm.startPaymentFlow(CartState(items = listOf(refresco)))
        val deLaOtra = vm.state.value
        armada.complete(cuenta("170.00"))
        advanceUntilIdle()

        registradoEnEfectivo(15_000)
        assertEquals("la otra venta no se entera", deLaOtra, vm.state.value)
        assertNull(vm.avisoDePrecio.value)
        assertEquals(3_000, vm.buildPaymentContext().totalCents)
    }

    @Test
    fun `dividida, la parte la eligio el cajero y no cambia mientras quepa en lo que debe la cuenta`() = runTest {
        alArmar("170.00")
        vm.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5_000)
        pagarEnEfectivo(carrito(combo("i1")), 5_000)
        advanceUntilIdle()

        registradoEnEfectivo(5_000)
    }

    @Test
    fun `P1 si se pierde la respuesta del pago corregido, Reintentar manda el mismo importe con la misma llave`() = runTest {
        alArmar("170.00")
        val importes = mutableListOf<Int>()
        val llaves = mutableListOf<String>()
        coEvery {
            ordenes.recordCashPayment(any(), capture(importes), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
        } answers {
            if (llaves.size == 1) Result.failure(java.io.IOException("unexpected end of stream"))
            else Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null))
        }
        pagarEnEfectivo(carrito(combo("i1")), 20_000)
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()

        assertEquals(listOf(17_000, 17_000), importes)
        assertEquals("la misma llave: el SERVIDOR no cobra dos veces", 1, llaves.distinct().size)
    }

    // MARK: - Lo que el SERVIDOR no deja

    @Test
    fun `sin permiso para rebajar no se cobra, no ofrece reintentar y los vales siguen en la cuenta`() = runTest {
        val texto = "No tienes permiso para aplicar descuentos"
        alArmar("70.00")
        coEvery { vales.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            AreaTicketException("PERMISSION_DENIED", texto, false, status = 403)
        pagarEnEfectivo(carrito(refresco.copy().also { it.priceAdjustment = 2_000 }), 7_000)
        advanceUntilIdle()

        nadaRegistrado()
        val error = vm.state.value as PaymentFlowState.Error
        assertEquals(Triple(texto, PaymentErrorSource.RECHAZADO, true), Triple(error.message, error.source, error.soloVolverAlCarrito))
        vm.cancelarVenta() // «Volver al carrito»
        advanceUntilIdle()
        coVerify(exactly = 0) { vales.cancel(any()) }
    }
}
