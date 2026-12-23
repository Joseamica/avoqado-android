package com.avoqado.pos.pos

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketModuleSettings
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketSettingsData
import com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities
import com.avoqado.pos.areatickets.data.ScaleIntegrationSettings
import com.avoqado.pos.areatickets.data.VariableWeightBarcodeSettings
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.pos.data.model.buildOrderItemRequests
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.referrals.domain.usecase.CaptureReferralUseCase
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * «Se cobra el precio que vio el cliente» (Task 7): cada línea que nació del catálogo lleva al pedido el precio de
 * catálogo que la caja mostró, la hora (`catalogAt`) del catálogo con que se agregó y su identidad (`externalId`
 * = `CartItem.id`). Lo que no viene del catálogo viaja como siempre. Gemela de iOS (Task 8), mismos nombres.
 */
class PrecioMostradoEnElPedidoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val cat = "2026-10-17T15:00:00.000Z"
    private val cat2 = "2026-10-17T15:05:00.000Z"
    /** 73 h antes de [cat]: fuera de la ventana de 72 h. */
    private val catViejo = "2026-10-14T14:00:00.000Z"

    // MARK: - El pedido

    private fun pedido(vararg lineas: CartItem, isOfflineReplay: Boolean = false, createdAtLocal: Long? = null): JsonObject {
        val request = CreateOrderRequest(items = buildOrderItemRequests(lineas.toList()), subtotal = 0, total = 0, paymentMethod = "CASH")
        return Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(request, "staff", isOfflineReplay = isOfflineReplay, createdAtLocal = createdAtLocal),
        ).jsonObject
    }

    private fun JsonObject.linea(i: Int = 0): JsonObject = getValue("items").jsonArray[i].jsonObject

    @Test
    fun `una línea del catálogo manda su precio, su hora y su identidad`() {
        val l = pedido(CartItem(id = "e1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 4500, quantity = 2, catalogAt = cat)).linea()
        assertEquals(4500, l.getValue("displayedUnitPrice").jsonPrimitive.int)
        assertEquals(cat, l.getValue("catalogAt").jsonPrimitive.content)
        assertEquals("e1", l.getValue("externalId").jsonPrimitive.content)
        assertEquals(2, l.getValue("quantity").jsonPrimitive.int)
        // Como hoy: una línea de producto no manda `unitPrice` (el servidor usa su catálogo).
        assertFalse(l.containsKey("unitPrice"))
    }

    @Test
    fun `con precio manual viaja el del catálogo`() {
        val l = pedido(CartItem(id = "e1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 4500, priceAdjustment = 4000, catalogAt = cat)).linea()
        assertEquals(4500, l.getValue("displayedUnitPrice").jsonPrimitive.int)
    }

    // MARK: - D7 (hz:ca384958:D7): el precio de cada EXTRA que vio el cliente

    private fun cafeConExtras(catalogAt: String? = cat) = CartItem(
        id = "e1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 4500, catalogAt = catalogAt,
        selectedModifiers = listOf(
            SelectedModifier("g1", "Leche", "m-avena", "Avena", 100),
            SelectedModifier("g2", "Extra", "m-shot", "Shot", 0),
            SelectedModifier("g3", "Sin id", "", "Sin id", 700),
        ),
    )

    /** El alta del mostrador con premio (`createOrder`): con o sin el total, manda el precio de los extras (v14). */
    private fun pedidoConPremio(linea: CartItem, total: Int? = 4600, isOfflineReplay: Boolean = false, delMostrador: Boolean = true): JsonObject {
        val request = CreateOrderRequest(
            items = buildOrderItemRequests(listOf(linea)), subtotal = 0, total = 0, paymentMethod = "CASH", stampRewardExpectedTotal = total,
        )
        return Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request, "staff", stampRewardId = "rw1", stampRewardExpectedDiscount = 500, isOfflineReplay = isOfflineReplay,
                preciosDeExtras = delMostrador,
            ),
        ).jsonObject
    }

    @Test
    fun `D7 la venta con premio manda el precio de cada extra que mostró, con y sin el total (r12 #1)`() {
        for (total in listOf(4600, null)) {
            val precios = pedidoConPremio(cafeConExtras(), total = total).linea().getValue("displayedModifierPrices").jsonObject
            assertEquals(setOf("m-avena", "m-shot"), precios.keys)
            assertEquals(100, precios.getValue("m-avena").jsonPrimitive.int)
            assertEquals(0, precios.getValue("m-shot").jsonPrimitive.int)
        }
    }

    @Test
    fun `D7 sin premio, fuera del mostrador, en la cola, sin catalogAt o sin extras no viaja la llave (el pedido sale como hoy)`() {
        assertFalse(pedido(cafeConExtras()).linea().containsKey("displayedModifierPrices"))
        assertFalse("saldo de regalo, «Pagar después», máquina", pedidoConPremio(cafeConExtras(), delMostrador = false).linea().containsKey("displayedModifierPrices"))
        assertFalse(pedidoConPremio(cafeConExtras(), isOfflineReplay = true).linea().containsKey("displayedModifierPrices"))
        assertFalse(pedidoConPremio(cafeConExtras(catalogAt = null)).linea().containsKey("displayedModifierPrices"))
        assertFalse(pedidoConPremio(cafeConExtras().copy(selectedModifiers = emptyList())).linea().containsKey("displayedModifierPrices"))
    }

    @Test
    fun `D7 v16 (A-T8) con el total viaja lo que valía cada renglón, sin el total, en la cola o en cortesía no`() {
        val conDescuento = cafeConExtras().copy(itemDiscountId = "d1", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 5.0)
        assertEquals(conDescuento.totalPrice, pedidoConPremio(conDescuento).linea().getValue("displayedLineTotal").jsonPrimitive.int)
        assertFalse(pedidoConPremio(conDescuento, total = null).linea().containsKey("displayedLineTotal"))
        assertFalse(pedidoConPremio(conDescuento, isOfflineReplay = true).linea().containsKey("displayedLineTotal"))
        assertFalse(pedidoConPremio(conDescuento.copy(isCortesia = true)).linea().containsKey("displayedLineTotal"))
        assertFalse("nunca se serializa por su nombre", pedidoConPremio(conDescuento).linea().containsKey("lineaQueVioElCliente"))
        // r22: el mismo extra dos veces y «Otro importe» también dicen lo que valían (el carrito los cobra así).
        val dobleExtra = cafeConExtras().let { it.copy(selectedModifiers = it.selectedModifiers + it.selectedModifiers.first()) }
        assertEquals(dobleExtra.totalPrice, pedidoConPremio(dobleExtra).linea().getValue("displayedLineTotal").jsonPrimitive.int)
        val otroImporte = CartItem(id = "o1", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 2135,
            itemDiscountId = "d10", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0)
        assertEquals(1921, pedidoConPremio(otroImporte).linea().getValue("displayedLineTotal").jsonPrimitive.int)
    }

    @Test
    fun `D7 r13 #1 por el alta real, los extras viajan sólo si el pedido los pide (cobrado por fuera no)`() = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "venue-A"
            every { storage.accessToken } returns "token-QA"
            val repository = OrderRepository(storage, okhttp3.OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }
            for (enLaCaja in listOf(true, false)) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(201).setBody("""{"success":true,"data":{"id":"orden-A","total":46}}"""))
                val request = CreateOrderRequest(
                    items = buildOrderItemRequests(listOf(cafeConExtras())), subtotal = 4600, total = 4600, paymentMethod = "CASH",
                    preciosDeExtras = enLaCaja,
                )
                repository.createOrder(request, "staff-A", externalId = "venta-$enLaCaja", stampRewardId = "rw1", stampRewardExpectedDiscount = 500)
                val linea = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("items").jsonArray[0].jsonObject
                assertEquals("en la caja = $enLaCaja", enLaCaja, linea.containsKey("displayedModifierPrices"))
            }
        } finally { server.shutdown() }
    }

    // MARK: - hz:nube0000:nba5c5af: los EXTRAS que vio el cliente en la venta normal, con internet y guardada sin él

    /** El cuerpo que de verdad sale por la red al crear una venta normal (sin premio) en Cobrar. */
    private fun altaNormal(linea: CartItem): JsonObject = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "venue-A"
            every { storage.accessToken } returns "token-QA"
            val repository = OrderRepository(storage, okhttp3.OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(201).setBody("""{"success":true,"data":{"id":"orden-A","total":46}}"""))
            val request = CreateOrderRequest(items = buildOrderItemRequests(listOf(linea)), subtotal = 4600, total = 4600, paymentMethod = "CASH")
            repository.createOrder(request, "staff-A", externalId = "venta-1")
            Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        } finally { server.shutdown() }
    }

    /** El pedido que la caja guarda en el aparato (la cola sin red y el apartado del efectivo son la misma fila). */
    private fun filaSinRed(linea: CartItem): JsonObject = kotlinx.coroutines.runBlocking {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "venue-A"
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>(relaxed = true)
        val filas = mutableListOf<com.avoqado.pos.core.data.local.database.PendingPaymentEntity>()
        coEvery { dao.insert(capture(filas)) } returns Unit
        val request = CreateOrderRequest(items = buildOrderItemRequests(listOf(linea)), subtotal = 4600, total = 4600, paymentMethod = "CASH")
        com.avoqado.pos.payment.data.CashPaymentRepository(storage, dao).queueCashPayment(request, "staff-A", null, null, null)
        Json.parseToJsonElement(filas.single().orderRequestJson!!).jsonObject
    }

    private fun JsonObject.extras(): Map<String, Int> =
        linea().getValue("displayedModifierPrices").jsonObject.mapValues { it.value.jsonPrimitive.int }

    @Test
    fun `P1 la venta normal manda el precio de cada extra que vio el cliente, con internet y guardada sin él`() {
        for ((camino, cuerpo) in listOf("con internet" to altaNormal(cafeConExtras()), "sin internet" to filaSinRed(cafeConExtras()))) {
            assertEquals(camino, mapOf("m-avena" to 100, "m-shot" to 0), cuerpo.extras())
            assertEquals(camino, cat, cuerpo.linea().getValue("catalogAt").jsonPrimitive.content)
        }
    }

    @Test
    fun `un extra elegido varias veces va una sola vez, por unidad`() {
        val doble = cafeConExtras().let { it.copy(selectedModifiers = it.selectedModifiers + it.selectedModifiers.first()) }
        for (cuerpo in listOf(altaNormal(doble), filaSinRed(doble))) {
            assertEquals(mapOf("m-avena" to 100, "m-shot" to 0), cuerpo.extras())
            assertEquals(listOf("m-avena", "m-shot", "m-avena"), cuerpo.linea().getValue("modifierIds").jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun `P1 un extra con dos precios en el mismo renglón no se manda (el SERVIDOR sólo sabe uno)`() {
        val dosPrecios = cafeConExtras().let { it.copy(selectedModifiers = it.selectedModifiers + it.selectedModifiers.first().copy(priceInCents = 150)) }
        for (cuerpo in listOf(altaNormal(dosPrecios), filaSinRed(dosPrecios))) assertEquals(mapOf("m-shot" to 0), cuerpo.extras())
    }

    @Test
    fun `sin extras o sin hora de catálogo la venta normal sale como siempre`() {
        for (linea in listOf(cafeConExtras().copy(selectedModifiers = emptyList()), cafeConExtras(catalogAt = null))) {
            for (cuerpo in listOf(altaNormal(linea), filaSinRed(linea))) assertFalse(cuerpo.linea().containsKey("displayedModifierPrices"))
        }
    }

    // MARK: - D12: el «Ajuste de precio» viaja como adjustedUnitPrice

    private fun playera(
        ajuste: Int? = 8000,
        precio: Int = 10000,
        cortesia: Boolean = false,
        tipo: CartItemType = CartItemType.ProductItem("playera"),
        catalogAt: String? = cat,
    ) = CartItem(
        id = "p1", type = tipo, name = "Playera", unitPrice = precio, priceAdjustment = ajuste,
        isCortesia = cortesia, catalogAt = catalogAt,
    )

    @Test
    fun `el ajuste de un producto viaja como adjustedUnitPrice`() {
        val l = pedido(playera()).linea()
        assertEquals(8000, l.getValue("adjustedUnitPrice").jsonPrimitive.int)
        // El precio mostrado sigue siendo el del catálogo, no el ajustado.
        assertEquals(10000, l.getValue("displayedUnitPrice").jsonPrimitive.int)
        assertFalse(l.containsKey("unitPrice"))
    }

    @Test
    fun `sin ajuste no viaja la llave`() {
        assertFalse(pedido(playera(ajuste = null)).linea().containsKey("adjustedUnitPrice"))
    }

    @Test
    fun `un ajuste igual o mayor al precio no viaja`() {
        assertFalse(pedido(playera(ajuste = 10000)).linea().containsKey("adjustedUnitPrice"))
        assertFalse(pedido(playera(ajuste = 12000)).linea().containsKey("adjustedUnitPrice"))
    }

    @Test
    fun `una cortesía no lo manda`() {
        val l = pedido(playera(cortesia = true)).linea()
        assertFalse(l.containsKey("adjustedUnitPrice"))
        assertTrue(l.getValue("isCortesia").jsonPrimitive.boolean)
    }

    @Test
    fun `un Otro importe no lo manda y sigue con unitPrice`() {
        val l = pedido(playera(tipo = CartItemType.CustomAmount, catalogAt = null)).linea()
        assertFalse(l.containsKey("adjustedUnitPrice"))
        assertEquals(8000, l.getValue("unitPrice").jsonPrimitive.int)
    }

    @Test
    fun `en la cola sin red (isOfflineReplay) también viaja`() {
        val l = pedido(playera(), isOfflineReplay = true, createdAtLocal = 1_760_000_000_000L).linea()
        assertEquals(8000, l.getValue("adjustedUnitPrice").jsonPrimitive.int)
    }

    @Test
    fun `por peso viaja el precio por kg ajustado`() {
        val l = pedido(
            CartItem(id = "w1", type = CartItemType.ProductItem("jamon"), name = "Jamón", unitPrice = 42000,
                priceAdjustment = 40000, weightKg = 0.435, catalogAt = cat),
        ).linea()
        assertEquals(40000, l.getValue("adjustedUnitPrice").jsonPrimitive.int)
        assertEquals(42000, l.getValue("displayedUnitPrice").jsonPrimitive.int)
        assertEquals(0.435, l.getValue("weightQuantity").jsonPrimitive.double, 0.0)
    }

    @Test
    fun `venta por peso manda el precio por kilo`() {
        val l = pedido(CartItem(id = "w1", type = CartItemType.ProductItem("jamon"), name = "Jamón", unitPrice = 42000, weightKg = 0.435, catalogAt = cat)).linea()
        assertEquals(42000, l.getValue("displayedUnitPrice").jsonPrimitive.int)
        assertEquals(0.435, l.getValue("weightQuantity").jsonPrimitive.double, 0.0)
        assertEquals(cat, l.getValue("catalogAt").jsonPrimitive.content)
    }

    @Test
    fun `sin hora de catálogo no viaja nada nuevo`() {
        val p = pedido(
            // Promoción degradada (sin `promotionId`): viaja como producto suelto, con el precio estimado del combo.
            CartItem(id = "promo", type = CartItemType.ProductItem("cerveza"), name = "Cerveza", unitPrice = 2500, quantity = 2,
                promotionInstanceId = "inst-1", promotionName = "2x1"),
            CartItem(id = "libre", type = CartItemType.CustomAmount, name = "Importe libre", unitPrice = 1234),
            CartItem(id = "area-ticket:t1:l1", type = CartItemType.CustomAmount, name = "Pan", unitPrice = 3000,
                areaTicketId = "t1", areaTicketLineId = "l1", locked = true),
            // Un carrito guardado por una versión vieja (sin hora) con preparación v1: su identidad viaja como hoy.
            CartItem(id = "v1", type = CartItemType.ProductItem("p3"), name = "Sopa", unitPrice = 9000,
                serviceCourse = ServiceCourseSnapshot("immediate", "Inmediato", "IMMEDIATE", preparationVersion = 1)),
        )
        for (i in 0..3) {
            val l = p.linea(i)
            assertFalse("línea $i", l.containsKey("displayedUnitPrice"))
            assertFalse("línea $i", l.containsKey("catalogAt"))
        }
        assertFalse(p.linea(0).containsKey("externalId"))
        assertFalse(p.linea(1).containsKey("externalId"))
        assertFalse(p.linea(2).containsKey("externalId"))
        assertEquals("v1", p.linea(3).getValue("externalId").jsonPrimitive.content)
    }

    @Test
    fun `isOfflineReplay y createdAtLocal sólo cuando se piden`() {
        val linea = CartItem(id = "e1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 4500, catalogAt = cat)
        val enLinea = pedido(linea)
        assertFalse(enLinea.containsKey("isOfflineReplay"))
        assertFalse(enLinea.containsKey("createdAtLocal"))
        // La hora sola, sin `isOfflineReplay`, no viaja (contrato: sólo con la cola).
        val soloHora = pedido(linea, createdAtLocal = 1_760_000_000_000L)
        assertFalse(soloHora.containsKey("isOfflineReplay"))
        assertFalse(soloHora.containsKey("createdAtLocal"))
        val cola = pedido(linea, isOfflineReplay = true, createdAtLocal = 1_760_000_000_000L)
        assertTrue(cola.getValue("isOfflineReplay").jsonPrimitive.boolean)
        assertEquals(1_760_000_000_000L, cola.getValue("createdAtLocal").jsonPrimitive.long)
    }

    // MARK: - El carrito (fixture de CartViewModelWeightTest)

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow(extraBufferCapacity = 1)
        every { classCheckoutSeed.consume() } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        coEvery { staffRepository.getActiveStaff() } returns Result.success(listOf(StaffMember(id = "staff-99", firstName = "Jose", lastName = "Tester")))
        coEvery { areaTicketRepository.settings() } returns AreaTicketSettingsData(
            venueId = "venue-1",
            areaTickets = AreaTicketModuleSettings(entitled = true, enabled = true),
            terminal = AreaTicketTerminalCapabilities(id = "terminal-1", name = "Caja"),
            scaleIntegration = ScaleIntegrationSettings(entitled = false, enabled = false),
            variableWeightBarcode = VariableWeightBarcodeSettings(entitled = false, enabled = false, prefix = "20"),
        )
    }

    private fun carrito(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = savedCartsRepository,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = mockk<OrderRepository>(relaxed = true),
        staffRepository = staffRepository,
        classCheckoutSeed = classCheckoutSeed,
        validateReferralUseCase = mockk<ValidateReferralUseCase>(relaxed = true),
        captureReferralUseCase = mockk<CaptureReferralUseCase>(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
    )

    private val cafe45 = Product(id = "cafe", name = "Café", priceValue = 45.0, catalogAt = cat)

    @Test
    fun `otra unidad tras un refresco no hereda lo viejo`() {
        val vm = carrito()
        val cafe50 = cafe45.copy(priceValue = 50.0, catalogAt = cat2)
        vm.addProduct(cafe45)
        vm.addProduct(cafe50)
        vm.addProduct(cafe50)
        assertEquals(
            listOf(Triple(4500, cat, 1), Triple(5000, cat2, 2)),
            vm.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) },
        )
    }

    /**
     * Ajuste del controlador (17-oct): con el refresco cada 5 min, exigir la MISMA hora partiría «Café ×1, Café ×1» en
     * carrito, ticket y cocina. Mismo precio de catálogo ⇒ un renglón con la hora MÁS NUEVA: ese precio era real en la
     * lista más nueva (y la unidad nueva no hereda una fecha vieja que cruzó las 72 h).
     */
    @Test
    fun `mismo precio con otra fecha (73 h contra ahora) es un renglón con la hora más nueva`() {
        val vm = carrito()
        vm.addProduct(cafe45.copy(catalogAt = catViejo))
        vm.addProduct(cafe45)
        assertEquals(listOf(Triple(4500, cat, 2)), vm.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) })
        // Una unidad que llega con la hora vieja no le quita la nueva.
        vm.addProduct(cafe45.copy(catalogAt = catViejo))
        assertEquals(listOf(Triple(4500, cat, 3)), vm.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) })
    }

    @Test
    fun `al fusionar, una hora nula pierde contra la que sí hay`() {
        val sinHora = cafe45.copy(catalogAt = null)
        val vm = carrito()
        vm.addProduct(sinHora)
        vm.addProduct(cafe45)
        assertEquals(listOf(Triple(4500, cat, 2)), vm.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) })
        vm.addProduct(sinHora)
        assertEquals(listOf(Triple(4500, cat, 3)), vm.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) })
        val soloNulas = carrito()
        soloNulas.addProduct(sinHora)
        soloNulas.addProduct(sinHora)
        assertEquals(listOf(Triple(4500, null, 2)), soloNulas.cartState.value.items.map { Triple(it.unitPrice, it.catalogAt, it.quantity) })
    }

    /**
     * Regla de fusión de la hora (controlador, 17-oct; igual en iOS): una hora válida le gana a nula o ilegible; entre dos
     * válidas, la más nueva (como `Instant`); si ninguna es válida, se queda la que YA estaba. Nunca se inventa una hora
     * a partir de basura: una `catalogAt` ilegible haría que el servidor no reconozca el precio mostrado.
     */
    @Test
    fun `al fusionar, una hora ilegible nunca gana ni inventa una`() {
        fun fusion(existente: String?, nueva: String?): String? {
            val vm = carrito()
            vm.addProduct(cafe45.copy(catalogAt = existente))
            vm.addProduct(cafe45.copy(catalogAt = nueva))
            val renglon = vm.cartState.value.items.single()
            assertEquals(2, renglon.quantity)
            return renglon.catalogAt
        }
        assertEquals(cat, fusion(cat, "basura"))
        assertEquals(null, fusion(null, "basura"))
        assertEquals(cat2, fusion(cat, cat2))
        assertEquals(cat2, fusion(cat2, cat))
        assertEquals(cat2, fusion("basura", cat2))
        assertEquals("basura", fusion("basura", "otra basura"))
    }

    @Test
    fun `las tres altas copian la hora del catálogo del producto`() {
        val vm = carrito()
        vm.addProduct(cafe45)
        vm.addProductWithModifiers(cafe45.copy(catalogAt = cat2), modifiers = emptyList())
        vm.addProductByWeight(Product(id = "jamon", name = "Jamón", priceValue = 420.0, soldByWeight = true, catalogAt = catViejo), 0.435)
        assertEquals(listOf(cat, cat2, catViejo), vm.cartState.value.items.map { it.catalogAt })
    }

    @Test
    fun `el carrito guardado conserva la hora`() {
        val guardados = mutableListOf<SavedCart>()
        every { savedCartsRepository.saveCart(any()) } answers { guardados += firstArg<SavedCart>(); true }
        val vm = carrito()
        vm.addProduct(cafe45)
        assertTrue(vm.saveCurrentCart("Mesa 1"))
        assertEquals(cat, guardados.single().items.single().catalogAt)
        vm.restoreSavedCart(guardados.single())
        assertEquals(cat, vm.cartState.value.items.single().catalogAt)
    }

    // MARK: - El catálogo (arreglo de ProductsRepositoryCambioDeNegocioTest)

    private val almacen = mockk<SecureStorage> {
        every { venueId } returns "venue-a"
        every { accessToken } returns "token"
        // D7: la carga toma la sesión al empezar (el «no» del menú de «Etiquetas de precio» es de quien la pidió).
        every { generacion } returns 0L
        // D16: la carga prende y apaga «cargando» bajo el candado del relevo; aquí nadie entra ni sale (sesión 0).
        every { siSigueLaGeneracion(any(), any()) } answers { (firstArg<Long>() == 0L).also { if (it) secondArg<() -> Unit>()() } }
    }

    private fun cliente(body: String?): OkHttpClient {
        val call = mockk<Call>()
        every { call.execute() } answers {
            body ?: throw java.io.IOException("sin red")
            Response.Builder()
                .request(Request.Builder().url("https://api.avoqado.io/test").build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        return mockk { every { newCall(any()) } returns call }
    }

    @Test
    fun `el catálogo sellado llega a cada producto y sobrevive al caché`() = runTest {
        val cache = mockk<PayloadCache>(relaxed = true) { coEvery { load(any(), any()) } returns null }
        val repo = ProductsRepository(almacen, cliente("""{"catalogAt":"$cat","data":[{"id":"pa","name":"Pan","price":12.5},{"id":"pb","name":"Bolillo","price":3}]}"""), cache)
        repo.fetchProducts()
        assertEquals(listOf(cat, cat), repo.products.value.map { it.catalogAt })

        val enDisco = slot<String>()
        coVerify { cache.save(PayloadCache.TYPE_PRODUCTS, "venue-a", capture(enDisco)) }
        // Otro arranque, sin red: el caché trae la hora con la que se mostraron esos precios.
        val cacheDelArranque = mockk<PayloadCache>(relaxed = true) {
            coEvery { load(PayloadCache.TYPE_PRODUCTS, "venue-a") } returns PayloadCache.Cached(enDisco.captured, 0L)
        }
        val sinRed = ProductsRepository(almacen, cliente(null), cacheDelArranque)
        sinRed.fetchProducts()
        assertEquals(listOf("pa", "pb"), sinRed.products.value.map { it.id })
        assertEquals(listOf(cat, cat), sinRed.products.value.map { it.catalogAt })
    }
}
