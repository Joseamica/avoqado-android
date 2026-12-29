package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO — Split de MOSTRADOR: la parte 2 se cobra contra la orden de la parte 1.
 *
 * El bug que cierra esta suite: al quedar saldo, `CheckoutScreen` sustituía el
 * carrito por una línea "Saldo pendiente" y `startPaymentFlow` borraba
 * `createdOrderId` SIEMPRE (sólo lo resembraba con sesión de mesa en `PAYING`).
 * Resultado: la parte 2 nacía sin orden → cobro rápido suelto o —peor, en
 * BYPRODUCT— una SEGUNDA orden con las líneas duplicadas. La venta quedaba
 * partida en dos, la orden original PARTIAL para siempre y **el stock nunca se
 * descontaba** (sólo se descuenta al llegar a PAID).
 *
 * La otra mitad del contrato, tan importante como la primera: el id **jamás**
 * se filtra a la venta siguiente. Un id que sobrevive de más cobra la venta
 * nueva contra la orden vieja — el mismo bug, con el signo cambiado.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitMostradorContinuidadTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val paymentSyncService = mockk<PaymentSyncService>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val kdsRepository = mockk<KDSRepository>(relaxed = true)
    private val kdsOrderBus = mockk<KDSOrderBus>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val tableSession = TableSession()

    private lateinit var viewModel: PaymentFlowViewModel

    /** El carrito de la parte 2 en EQUALPARTS/CUSTOMAMOUNT: sólo el saldo. */
    private fun carritoDeSaldo(cents: Int = 5000) = CartState(
        items = listOf(
            CartItem(
                id = "line-saldo",
                type = CartItemType.CustomAmount,
                name = "Saldo pendiente",
                unitPrice = cents,
            ),
        ),
    )

    /** Carrito con mercancía real (la parte 2 de un BYPRODUCT, o una venta nueva). */
    private fun carritoConProductos(id: String = "line-refresco", cents: Int = 3000) = CartState(
        items = listOf(
            CartItem(
                id = id,
                type = CartItemType.ProductItem("prod-refresco"),
                name = "Refresco",
                unitPrice = cents,
            ),
        ),
    )

    @Before
    fun setup() {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(showReviewScreen = false, showTipScreen = false)

        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(
            listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)),
        )
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        every { cashPaymentRepository.processCashPayment(any(), any()) } returns
            CashPaymentResult.Success(changeCents = 0)

        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-nueva")))
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        coEvery { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "fast-1", receiptAccessKey = null))

        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null
        coEvery { kdsRepository.createOrder(any(), any(), any(), any()) } returns Result.success(Unit)
        coEvery { kdsOrderBus.publish(any()) } returns Unit
        coEvery { printerService.autoPrintReceipt(any()) } returns Unit
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-456"
        every { secureStorage.venueId } returns "venue-1"
        every { areaTicketRepository.session.current() } returns null

        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        viewModel = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = paymentSyncService,
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = kdsRepository,
            kdsOrderBus = kdsOrderBus,
            printerService = printerService,
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            // Ronda de arreglo 1 (Task 4): `ComandaDispatcher` recibe `ReintentoDeComanda` por
            // Hilt ahora — construido aquí con el mismo `comandaPrinter` mockeado de siempre.
            comandaDispatcher = ComandaDispatcher(
                printConfigRepository,
                ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                printerService,
            ).enElHiloDeLaPrueba(),
            tableSession = tableSession,
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            // Esta prueba no cancela: el coordinador de cancelaciones va relajado.
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }

    // ── 1. Mostrador, split por importe: la parte 2 cobra contra la orden vieja ──

    @Test
    fun `parte 2 de un split de mostrador cobra contra la orden de la parte 1 y NO crea otra`() = runTest {
        viewModel.startPaymentFlow(carritoDeSaldo(5000), resumeOrderId = "order-parte-1")
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-parte-1", 5000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        // Ni una segunda orden ni un cobro suelto: los dos caminos por los que
        // hoy se parte la venta.
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `parte 2 con tarjeta manda a la terminal la orden de la parte 1`() = runTest {
        val orderIdSlot = slot<String>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), capture(orderIdSlot), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        viewModel.startPaymentFlow(carritoDeSaldo(5000), resumeOrderId = "order-parte-1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("order-parte-1", orderIdSlot.captured)
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    // ── 2. BYPRODUCT: el carrito conserva productos REALES ──────────────────────

    @Test
    fun `parte 2 por articulos NO crea una segunda orden con las lineas duplicadas`() = runTest {
        viewModel.startPaymentFlow(carritoConProductos(cents = 3000), resumeOrderId = "order-parte-1")
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(3000)
        advanceUntilIdle()

        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-parte-1", 3000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    // ── 3. El id NO se filtra a la venta siguiente ──────────────────────────────

    @Test
    fun `tras cerrar la venta, un cobro nuevo crea SU propia orden`() = runTest {
        val idsCobrados = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(idsCobrados), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        // Venta 1, parte 2 — contra la orden vieja.
        viewModel.startPaymentFlow(carritoDeSaldo(5000), resumeOrderId = "order-parte-1")
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        // Venta NUEVA: sin continuidad. La pantalla ya no manda resumeOrderId.
        viewModel.startPaymentFlow(carritoConProductos(cents = 3000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(3000)
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertEquals(listOf("order-parte-1", "order-nueva"), idsCobrados)
    }

    // ── 4. Regresión: cobro de mostrador NORMAL (sin split) ─────────────────────

    @Test
    fun `un cobro de mostrador normal sigue creando su orden como hoy`() = runTest {
        viewModel.startPaymentFlow(carritoConProductos(cents = 3000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(3000)
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-nueva", 3000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `una venta rapida de importe custom sigue yendo al cobro rapido`() = runTest {
        viewModel.startPaymentFlow(
            CartState(
                items = listOf(
                    CartItem(
                        id = "line-otro",
                        type = CartItemType.CustomAmount,
                        name = "Otro importe",
                        unitPrice = 2500,
                    ),
                ),
            ),
        )
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(2500)
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.recordFastCashPayment(2500, any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    // ── 5. Regresión mesa: el camino de mesa manda y no cambia ──────────────────

    @Test
    fun `con sesion de mesa PAYING se cobra la orden de la mesa, igual que hoy`() = runTest {
        tableSession.start(
            TableSession.Active(
                tableId = "mesa-1",
                tableNumber = "4",
                areaName = null,
                orderId = "order-mesa",
                orderNumber = "A-4",
                version = 1,
                totalCents = 5000,
                mode = TableSession.Mode.PAYING,
            ),
        )

        viewModel.startPaymentFlow(carritoDeSaldo(5000), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-mesa", 5000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `la orden de la mesa gana sobre cualquier continuidad de mostrador`() = runTest {
        tableSession.start(
            TableSession.Active(
                tableId = "mesa-1",
                tableNumber = "4",
                areaName = null,
                orderId = "order-mesa",
                orderNumber = "A-4",
                version = 1,
                totalCents = 5000,
                mode = TableSession.Mode.PAYING,
            ),
        )

        viewModel.startPaymentFlow(carritoDeSaldo(5000), resumeOrderId = "order-mostrador-viejo", mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-mesa", 5000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    // hz:f240839f:D15: la mesa recién cobrada sigue «cobrando» mientras su «liberar» va por la red (o si se rechaza). Lo que la
    // cajera elige en «Más › Cuentas» se cobra a ESA cuenta, nunca a la mesa.
    private fun mesaQueSigueCobrando() = tableSession.start(
        TableSession.Active(
            tableId = "mesa-1", tableNumber = "4", areaName = null, orderId = "order-mesa", orderNumber = "A-4",
            version = 1, totalCents = 5000, mode = TableSession.Mode.PAYING, localOrderId = "local-mesa",
        ),
    )

    @Test
    fun `D15 en efectivo, la cuenta elegida en Cuentas se cobra a ella y no a la mesa que sigue cobrando`() = runTest {
        mesaQueSigueCobrando()

        viewModel.startPaymentFlow(carritoDeSaldo(7000), resumeOrderId = "cuenta-elegida")
        assertFalse(viewModel.cobroDeMesa)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(7000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("cuenta-elegida", 7000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment("order-mesa", any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertEquals("order-mesa", tableSession.current()?.orderId) // la mesa la suelta su propio «liberar», no este cobro
    }

    // hz:f240839f:D18: en «Cobrar» nunca se cobra una mesa, aunque todavía no se haya soltado (F12 al llegar, Codex r1 #2).
    @Test
    fun `D18 lo que se cobra en Cobrar no se le paga a la mesa que sigue cobrando`() = runTest {
        mesaQueSigueCobrando()

        viewModel.startPaymentFlow(carritoDeSaldo(7000), resumeOrderId = "order-mostrador")
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(7000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-mostrador", 7000, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        viewModel.startPaymentFlow(carritoDeSaldo(7000)) // una venta nueva, sin orden todavía
        assertFalse(viewModel.cobroDeMesa)
    }

    @Test
    fun `D18 la mesa que se leyo al empezar es la que se cobra, aunque se cierre enseguida`() = runTest {
        mesaQueSigueCobrando()
        val mesa = viewModel.mesaPorCobrar()
        tableSession.clear()

        viewModel.startPaymentFlow(carritoDeSaldo(5000), mesa = mesa)

        assertTrue(viewModel.cobroDeMesa)
    }

    @Test
    fun `D15 con tarjeta, a la terminal va la cuenta elegida en Cuentas`() = runTest {
        mesaQueSigueCobrando()
        val orden = slot<String>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), capture(orden), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        viewModel.startPaymentFlow(carritoDeSaldo(7000), resumeOrderId = "cuenta-elegida")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("cuenta-elegida", orden.captured)
    }

    @Test
    fun `D15 si la cuenta elegida ES la de la mesa que cobra, sigue siendo cobro de mesa`() = runTest {
        for (id in listOf("order-mesa", "local-mesa")) {
            mesaQueSigueCobrando()
            viewModel.startPaymentFlow(carritoDeSaldo(5000), resumeOrderId = id)
            assertTrue(viewModel.cobroDeMesa)
        }
    }

    // ── 6. El saldo AUTORITATIVO lo dice el server cuando lo manda ──────────────

    @Test
    fun `buildCompletion prefiere el remainingBalance del server sobre la aritmetica local`() = runTest {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1",
                    receiptAccessKey = null,
                    // El server dice que quedan $42.00 — el carrito diría $50.00.
                    remainingBalanceCents = 4200,
                ),
            )

        // Split en 2 partes sobre $100: la aritmética local daría 5000 de resto.
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        assertEquals(4200, viewModel.buildCompletion().remainingBalanceCents)
    }

    @Test
    fun `buildCompletion cae al calculo local cuando el server no manda remainingBalance`() = runTest {
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        assertEquals(5000, viewModel.buildCompletion().remainingBalanceCents)
    }

    // hz:08ce1314:D1: «Partes iguales» volvía a empezar en 2 en cada cobro; el cobro dice cuántas personas faltan.
    private suspend fun faltanTrasCobrar(tipo: String, partes: Int?, saldo: Int?): Int? {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null, remainingBalanceCents = saldo))
        viewModel.setSplitConfig(type = tipo, numberOfParts = partes, customAmountCents = 10000)
        viewModel.startPaymentFlow(carritoConProductos(cents = 40000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(10000)
        return viewModel.buildCompletion().personasQueFaltan
    }

    @Test
    fun `una parte de cuatro deja tres personas por pagar`() = runTest { assertEquals(3, faltanTrasCobrar("EQUALPARTS", 4, 30000)) }

    @Test
    fun `una parte de dos deja a una persona`() = runTest { assertEquals(1, faltanTrasCobrar("EQUALPARTS", 2, 20000)) }

    @Test
    fun `con la cuenta pagada no falta nadie`() = runTest {
        assertEquals(null, faltanTrasCobrar("EQUALPARTS", 4, 0))
    }

    @Test
    fun `un monto personalizado no deja personas por pagar`() = runTest { assertEquals(null, faltanTrasCobrar("CUSTOMAMOUNT", 4, 30000)) }

    @Test
    fun `buildCompletion conserva los articulos pagados aunque el server mande el saldo`() = runTest {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1",
                    receiptAccessKey = null,
                    // 🔴 DISTINTO del resto local ($30 del Agua) a propósito: con
                    // 3000 el test pasaba aunque se borrara la preferencia del
                    // server, porque la aritmética local da lo mismo.
                    remainingBalanceCents = 2500,
                ),
            )

        val cart = CartState(
            items = listOf(
                CartItem(id = "pagado-1", type = CartItemType.ProductItem("p1"), name = "Taco", unitPrice = 2000),
                CartItem(id = "pendiente-1", type = CartItemType.ProductItem("p2"), name = "Agua", unitPrice = 3000),
            ),
        )
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("pagado-1"))
        viewModel.startPaymentFlow(cart, resumeOrderId = null)
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(2000)
        advanceUntilIdle()

        val completion = viewModel.buildCompletion()
        assertEquals(2500, completion.remainingBalanceCents)
        assertEquals(setOf("pagado-1"), completion.paidItemIds)
    }

    /**
     * 🔴 EL ESTADO MANDA, NO EL MONTO. El server tolera hasta un centavo, así que
     * puede dejar la orden **PAID con un residuo**. Creerle al número dejaría un
     * "Saldo pendiente" que ya nadie puede cobrar —la orden está cerrada— y la
     * venta jamás cerraría.
     */
    @Test
    fun `una orden PAID no deja saldo aunque el numero diga otra cosa`() = runTest {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1",
                    receiptAccessKey = null,
                    // A propósito NO es un centavo: así este test aísla el guard
                    // del ESTADO y no lo tapa el perdón del residuo de abajo.
                    // Si el server cerró la orden, cobrarle más la rechazaría y
                    // el cajero se quedaría con una venta que no cierra.
                    remainingBalanceCents = 250,
                    orderPaymentStatus = "PAID",
                ),
            )

        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()

        assertEquals(0, viewModel.buildCompletion().remainingBalanceCents)
    }

    /** Cobra un split de 2 partes sobre $100 y devuelve el resto que quedó. */
    private suspend fun saldoTrasCobrarMitad(resultado: OrderRepository.CashPayResult): Int {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(resultado)

        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        return viewModel.buildCompletion().remainingBalanceCents
    }

    /**
     * 🔴 EL MONTO NO DISTINGUE. El mismo "1 centavo" significa dos cosas opuestas
     * según de qué resta salga, y sólo el ESTADO las separa:
     *
     *     50.00 − 49.99 = 0.00999999999999801  → PAID
     *     35.70 − 35.69 = 0.010000000000005116 → PARTIAL
     *
     * Por eso el perdón del residuo sólo vale con un server viejo, que no manda
     * estado y donde no hay forma de distinguirlos.
     */
    /**
     * 🔴 `orderPaymentStatus` es un `String` libre y la normalización vive en el
     * extractor: un `"paid"` armado por otro camino (cola offline, un mock) haría
     * fallar el guard EN SILENCIO y dejaría un saldo fantasma imposible de cobrar.
     * Clase de bug ya vista 3 veces en el workspace.
     */
    @Test
    fun `el estado PAID se reconoce sin importar mayusculas`() = runTest {
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 250,
                orderPaymentStatus = "paid",
            ),
        )
        advanceUntilIdle()

        assertEquals(0, saldo)
    }

    @Test
    fun `un residuo de un centavo se perdona SOLO si el server no manda el estado`() = runTest {
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 1,
                orderPaymentStatus = null,
            ),
        )
        advanceUntilIdle()

        assertEquals(0, saldo)
    }

    @Test
    fun `con PARTIAL explicito, un centavo SI es deuda y se conserva`() = runTest {
        // 🔴 Perdonarlo aquí cerraría el carrito con la orden abierta y **el stock
        // sin descontar** — el bug que esta tarea cierra, a escala de un centavo.
        // Y sería regresión: la aritmética local dejaba "Saldo pendiente $0.01" y
        // el cajero lo cobraba, cerrando la orden.
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 1,
                orderPaymentStatus = "PARTIAL",
            ),
        )
        advanceUntilIdle()

        assertEquals(1, saldo)
    }

    @Test
    fun `con PENDING explicito tampoco se perdona el centavo`() = runTest {
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 1,
                orderPaymentStatus = "PENDING",
            ),
        )
        advanceUntilIdle()

        assertEquals(1, saldo)
    }

    @Test
    fun `dos centavos SI son deuda — el perdon es de uno, no de cualquier resto`() = runTest {
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 2,
                orderPaymentStatus = null,
            ),
        )
        advanceUntilIdle()

        assertEquals(2, saldo)
    }

    @Test
    fun `noventa y nueve centavos son deuda, con estado o sin el`() = runTest {
        val saldo = saldoTrasCobrarMitad(
            OrderRepository.CashPayResult(
                paymentId = "pay-1",
                receiptAccessKey = null,
                remainingBalanceCents = 99,
                orderPaymentStatus = null,
            ),
        )
        advanceUntilIdle()

        assertEquals(99, saldo)
    }

    // ── El saldo del server NO manda en el pago COMPLETO ────────────────────────

    /**
     * 🔴 Acotado a propósito a las ramas de split. En pago completo preferirlo
     * (a) revertiría la decisión de cobrar el estimado local cuando el efectivo no
     * alcanza —"en vez de dejar al cajero pidiendo centavos de vuelta"— y (b)
     * desviaría el commit a la rama de saldo pendiente, donde `pendingPackGrant`
     * NO se otorga: un cliente pagaría su membresía y no recibiría un solo crédito.
     */
    @Test
    fun `en pago completo el saldo del server NO se usa`() = runTest {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1",
                    receiptAccessKey = null,
                    remainingBalanceCents = 1100,
                    orderPaymentStatus = "PARTIAL",
                ),
            )

        viewModel.setSplitConfig(type = "FULLPAYMENT")
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(10000)
        advanceUntilIdle()

        assertEquals(0, viewModel.buildCompletion().remainingBalanceCents)
    }

    @Test
    fun `el saldo del server de una venta NO se arrastra a la siguiente`() = runTest {
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1",
                    receiptAccessKey = null,
                    remainingBalanceCents = 4200,
                ),
            )

        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 10000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(5000)
        advanceUntilIdle()
        assertEquals(4200, viewModel.buildCompletion().remainingBalanceCents)

        // Venta nueva, sin cobrar todavía: el saldo de la anterior no puede seguir
        // puesto. Sigue siendo un SPLIT a propósito — en pago completo el saldo del
        // server no se usa y el 0 saldría solo, sin probar que se limpió.
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoConProductos(cents = 4000))
        // Aritmética local pura: $40 de carrito − $20 de la primera parte.
        assertEquals(2000, viewModel.buildCompletion().remainingBalanceCents)
    }

    // ── 7. Venta rápida DIVIDIDA (D2 etapa 2): la parte 1 crea la orden «Otro importe» y le abona ──

    /** Importe tecleado sin productos: lo que deja el teclado de Cobrar. */
    private fun carritoDeVentaRapida(cents: Int = 1000) = CartState(
        items = listOf(CartItem(id = "line-otro", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = cents)),
    )

    @Test
    fun `venta rapida dividida en partes iguales - la parte 1 crea la orden con Otro importe y le abona`() = runTest {
        val pedido = slot<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery { orderRepository.createOrder(capture(pedido), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-nueva", orderNumber = "ORD-7")))

        viewModel.setSplitConfig("EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoDeVentaRapida(1000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(500)
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        val linea = pedido.captured.items.single()
        org.junit.Assert.assertNull(linea.productId)
        assertEquals("Otro importe", linea.name)
        assertEquals(1000, linea.unitPrice)
        assertEquals("EQUALPARTS", pedido.captured.splitType)
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-nueva", 500, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        val completion = viewModel.buildCompletion()
        assertEquals("order-nueva", completion.orderId)
        assertEquals(500, completion.remainingBalanceCents)
    }

    @Test
    fun `venta rapida dividida con tarjeta - la parte 1 crea la orden y la manda a la terminal`() = runTest {
        val orderIdSlot = slot<String>()
        val montoSlot = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(montoSlot), any(), any(), capture(orderIdSlot), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        viewModel.setSplitConfig("EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoDeVentaRapida(1000))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        assertEquals("order-nueva", orderIdSlot.captured)
        assertEquals(500, montoSlot.captured)
    }

    /**
     * Cancelar mientras se crea la orden sigue la MISMA regla que con productos (el efectivo en la mano se conserva, PR #60);
     * lo que esta etapa fija es que la parte nunca cae al cobro rápido suelto.
     */
    @Test
    fun `cancelar mientras se crea la orden de la venta rapida dividida nunca la manda como cobro rapido`() = runTest {
        val espera = kotlinx.coroutines.CompletableDeferred<Result<CreateOrderResponse>>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } coAnswers { espera.await() }

        viewModel.setSplitConfig("EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoDeVentaRapida(1000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(500)
        runCurrent()
        viewModel.cancelarVenta()
        espera.complete(Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-nueva"))))
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `venta rapida de una sola parte con tarjeta sigue sin orden`() = runTest {
        val ordenes = mutableListOf<String?>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), captureNullable(ordenes), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        viewModel.startPaymentFlow(carritoDeVentaRapida(1000))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), ordenes)
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `mesa PAYING dividida sigue cobrando la orden de la mesa sin crear otra`() = runTest {
        tableSession.start(
            TableSession.Active(
                tableId = "mesa-1", tableNumber = "4", areaName = null, orderId = "order-mesa", orderNumber = "A-4",
                version = 1, totalCents = 5000, mode = TableSession.Mode.PAYING,
            ),
        )

        viewModel.setSplitConfig("EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoDeSaldo(5000), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(2500)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-mesa", 2500, any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    /** Codex plan-r2 #2: la parte 2 sólo recibe el id de la orden; su ticket debe decir el MISMO folio que el de la parte 1. */
    @Test
    fun `el ticket de cada parte lleva el folio de la orden aunque la parte 2 solo traiga el id`() = runTest {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-nueva", orderNumber = "ORD-7")))
        val impresos = mutableListOf<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(impresos)) } returns mockk(relaxed = true)

        viewModel.setSplitConfig("EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(carritoDeVentaRapida(1000))
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(500)
        advanceUntilIdle()
        viewModel.reprintReceipt()
        advanceUntilIdle()

        viewModel.startPaymentFlow(carritoDeSaldo(500), resumeOrderId = "order-nueva")
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        viewModel.processCashPayment(500)
        advanceUntilIdle()
        viewModel.reprintReceipt()
        advanceUntilIdle()

        assertEquals(2, impresos.size)
        org.junit.Assert.assertNotSame("la parte 2 imprime SU recibo, no el de la parte 1", impresos[0], impresos[1])
        assertEquals(listOf("ORD-7", "ORD-7"), impresos.map { it.orderNumber })
    }
}
