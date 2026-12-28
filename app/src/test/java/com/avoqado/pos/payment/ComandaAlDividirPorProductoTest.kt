package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.admiteNotaDeEntrega
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * hz:fb02e3e1:D6: al dividir «Por producto», el primer cobro ya manda a cocina TODA la venta. El siguiente mandaba otra comanda con lo
 * que faltaba por pagar, y la cocina podía prepararlo dos veces. Con el cobro y el carrito de verdad; sólo se captura lo que va a cocina.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComandaAlDividirPorProductoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val comandas = mockk<ComandaDispatcher>(relaxed = true)
    private val mesa = TableSession()

    /** Cada comanda que salió: producto → piezas. */
    private val aCocina = mutableListOf<Map<String, Int>>()
    private val notas = mutableListOf<List<String?>>()

    private lateinit var cobro: PaymentFlowViewModel
    private lateinit var carrito: CartViewModel

    private val pizza = Product(id = "pizza", name = "Pizza", priceValue = 100.0)
    private val flan = Product(id = "flan", name = "Flan", priceValue = 50.0)
    private val cafe = Product(id = "cafe", name = "Café", priceValue = 30.0)

    @Before
    fun setup() {
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        every { areaTicketRepository.session.current() } returns null
        every { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val lineas = thirdArg<List<ComandaDispatcher.Pedido>>().flatMap { it.lines }
            aCocina += lineas.associate { it.productName to it.quantity }
            notas += lineas.map { it.notes }
            Job()
        }
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        var ordenes = 0
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } answers {
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "orden-${++ordenes}")))
        }
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        val ajustes = mockk<TpvSettingsRepository>(relaxed = true)
        every { ajustes.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        val terminales = mockk<TerminalPaymentService>(relaxed = true)
        coEvery { terminales.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
        val caja = mockk<CashDrawerRepository>(relaxed = true)
        coEvery { caja.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null

        cobro = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminales,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = caja,
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = comandas,
            tableSession = mesa,
            syncOutbox = mockk(relaxed = true),
            customerDisplay = CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
        val productos = mockk<ProductsRepository>(relaxed = true)
        every { productos.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productos.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productos.isLoading } returns MutableStateFlow(false)
        val guardados = mockk<SavedCartsRepository>(relaxed = true)
        every { guardados.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        val descuentos = mockk<DiscountsRepository>(relaxed = true)
        every { descuentos.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        val sesion = mockk<AuthRepository>(relaxed = true)
        every { sesion.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val personal = mockk<StaffRepository>(relaxed = true)
        coEvery { personal.getActiveStaff() } returns Result.success(emptyList())
        carrito = CartViewModel(
            productsRepository = productos,
            discountsRepository = descuentos,
            savedCartsRepository = guardados,
            authRepository = sesion,
            secureStorage = secureStorage,
            activeCartState = mockk(relaxed = true),
            orderRepository = orderRepository,
            staffRepository = personal,
            classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
            validateReferralUseCase = mockk(relaxed = true),
            captureReferralUseCase = mockk(relaxed = true),
            planManager = PlanManager(secureStorage),
            tableSession = mesa,
            customerDisplay = CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            walletScanRepository = mockk(relaxed = true),
        )
    }

    private fun renglon(producto: Product) = carrito.cartState.value.items.single { it.name == producto.name }.id

    /** Un cobro en efectivo como lo hace la pantalla: cobra, entrega el resultado al carrito y deja viva la venta si falta algo. */
    private fun TestScope.cobrar(vararg elegidos: Product, comandaMandada: Boolean? = null) {
        val orden = carrito.resolvePendingSplitOrderForCharge()
        cobro.setSplitConfig(if (elegidos.isEmpty()) "FULLPAYMENT" else "BYPRODUCT", selectedItemIds = elegidos.map(::renglon))
        cobro.startPaymentFlow(carrito.getCartForPayment(), resumeOrderId = orden)
        cobro.selectPaymentMethod(PaymentMethod.CASH)
        cobro.processCashPayment(100_000)
        advanceUntilIdle()
        val listo = requireNotNull(cobro.consumeCompletion()) { "el cobro no terminó: ${cobro.state.value}" }
        carrito.aplicarCobroConfirmado(listo.splitType, listo.paidItemIds, listo.remainingBalanceCents, identidadDeVentaDelCobro = listo.identidadDeVenta,
            comandaMandada = comandaMandada ?: listo.comandaMandada)
        carrito.markPendingSplitOrder(listo.orderId?.takeIf { listo.remainingBalanceCents > 0 })
    }

    @Test
    fun `cobrar por producto en dos partes manda una sola comanda con todo`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza)
        cobrar()
        assertEquals(listOf(mapOf("Pizza" to 1, "Flan" to 1)), aCocina)
    }

    @Test
    fun `en tres partes tambien`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan); carrito.addProduct(cafe)
        cobrar(pizza); cobrar(flan); cobrar(cafe)
        assertEquals(listOf(mapOf("Pizza" to 1, "Flan" to 1, "Café" to 1)), aCocina)
    }

    @Test
    fun `la venta siguiente con el mismo producto si va a cocina`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza); cobrar()
        carrito.addProduct(flan)
        cobrar()
        assertEquals(mapOf("Flan" to 1), aCocina.last())
        assertEquals(2, aCocina.size)
    }

    @Test
    fun `si la primera parte no mando comanda, la segunda manda lo que falta`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza, comandaMandada = false) // la máquina de efectivo cobra sin comanda
        cobrar()
        assertEquals(mapOf("Flan" to 1), aCocina.last())
    }

    @Test
    fun `si a lo que falta se le agrega otra pieza y se cobra como venta nueva, va a cocina solo la pieza nueva`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza)
        carrito.addProduct(flan)
        assertNotNull(carrito.cartState.value.items.singleOrNull { it.name == "Flan" && it.quantity == 2 })
        carrito.markPendingSplitOrder(null)
        cobrar()
        assertEquals(mapOf("Flan" to 1), aCocina.last())
        assertEquals(2, aCocina.size)
    }

    /** hz:0dc01bdd:D3 (Codex r1 #7): el segundo flan se sumaba al que ya decía «Para llevar», y la cocina empacaba los dos. */
    @Test
    fun `otro flan despues de marcar uno Para llevar es otro renglon, y la cocina lee los dos distintos`() = runTest {
        carrito.addProduct(flan)
        carrito.updateItemNote(renglon(flan), "Para llevar")
        carrito.addProduct(flan)

        assertEquals(listOf("Para llevar" to 1, null to 1), carrito.cartState.value.items.map { it.itemNote to it.quantity })
        assertEquals(10_000, carrito.cartState.value.totalCents)
        carrito.addProduct(flan)
        assertEquals("el que no lleva nota sigue sumando", listOf(1, 2), carrito.cartState.value.items.map { it.quantity })
        cobrar()
        assertEquals(listOf("", "Para llevar"), notas.single().map { it.orEmpty() }.sorted())
    }

    /** hz:0dc01bdd:D3 (Codex r1 #8): cambiarle la nota a lo que ya fue a cocina lo mandaría otra vez: la pastilla ya no se ofrece ahí. */
    @Test
    fun `lo que ya fue a cocina no ofrece Para llevar, y cobrar el resto no lo manda otra vez`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        assertTrue(carrito.cartState.value.items.all { it.admiteNotaDeEntrega })
        cobrar(pizza)
        assertEquals(listOf("Flan" to false), carrito.cartState.value.items.map { it.name to it.admiteNotaDeEntrega })
        cobrar()
        assertEquals(1, aCocina.size)
    }

    @Test
    fun `una nota nueva en lo que falta vuelve a mandar ese producto con su nota`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza)
        carrito.updateItemNote(renglon(flan), "Sin nuez")
        cobrar()
        assertEquals(mapOf("Flan" to 1), aCocina.last())
        assertEquals(listOf<String?>("Sin nuez"), notas.last())
    }

    @Test
    fun `una nota que se escribe y se borra no repite la comanda ni deja la venta como cambiada`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza)
        val quedaba = carrito.cartState.value.items
        carrito.updateItemNote(renglon(flan), "Sin nuez"); carrito.updateItemNote(renglon(flan), null)
        // Con la primera parte guardada sin red, el cobro del resto sólo se abre si los renglones son EXACTAMENTE los que quedaron.
        assertEquals(quedaba, carrito.cartState.value.items)
        cobrar()
        assertEquals(1, aCocina.size)
    }

    @Test
    fun `una nota que ya fue con la primera parte no repite, y otra encima si`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan); carrito.addProduct(cafe)
        carrito.updateItemNote(renglon(flan), "Sin nuez")
        cobrar(pizza); cobrar(cafe)
        assertEquals(1, aCocina.size)
        carrito.updateItemNote(renglon(flan), "Sin nuez ni leche")
        cobrar()
        assertEquals(listOf(mapOf("Flan" to 1)), aCocina.drop(1))
        assertEquals(listOf<String?>("Sin nuez ni leche"), notas.last())
    }

    @Test
    fun `abrir la nota y dejarla igual no repite la comanda`() = runTest {
        carrito.addProduct(pizza); carrito.addProduct(flan)
        cobrar(pizza)
        carrito.updateItemNote(renglon(flan), "")
        cobrar()
        assertEquals(1, aCocina.size)
    }
}
