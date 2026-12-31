package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.PromotionGroup
import com.avoqado.pos.pos.data.model.PromotionOption
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
import com.avoqado.pos.pos.presentation.promotions.estimadoDePromocion
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Promociones en el carrito: cómo entra un combo, cómo se quita y cuánto se
 * cobra por él.
 *
 * 🔴 Esto NO es cosmético. En la venta rápida el importe que se cobra sale del
 * carrito (`PaymentFlowViewModel.currentBaseAmount()` → `cartState.totalCents`),
 * así que si las líneas de la promoción se quedaran a precio de lista, el 2x1
 * cobraría las dos cervezas. Por eso hay aserciones de dinero, no sólo de forma.
 *
 * Plan: .superpowers/sdd/2026-08-15-promociones-pos-cliente/task-6-brief.md
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CartPromotionTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    internal val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val activeCartState = mockk<ActiveCartState>(relaxed = true)
    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val validateReferralUseCase = mockk<ValidateReferralUseCase>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)

    private val venueSwitchedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { savedCartsRepository.saveCart(any()) } returns true
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns venueSwitchedFlow
        every { classCheckoutSeed.consume() } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { secureStorage.selectedStaffNameForCurrentVenue } returns "Jose Tester"
        coEvery { staffRepository.getActiveStaff() } returns Result.success(
            listOf(StaffMember(id = "staff-99", firstName = "Jose", lastName = "Tester")),
        )
    }

    internal fun createViewModel(
        repo: SavedCartsRepository = savedCartsRepository,
        staff: StaffRepository = staffRepository,
        terminal: com.avoqado.pos.payment.data.TerminalPaymentService? = null,
        tableSession: com.avoqado.pos.tables.data.TableSession = com.avoqado.pos.tables.data.TableSession(),
    ): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = repo,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = activeCartState,
        orderRepository = orderRepository,
        staffRepository = staff,
        classCheckoutSeed = classCheckoutSeed,
        validateReferralUseCase = validateReferralUseCase,
        planManager = PlanManager(secureStorage),
        tableSession = tableSession,
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
        terminalPaymentService = terminal,
    )

    // MARK: - Fixtures

    /** 2x1 de cerveza: entran 2, se cobra 1. Un solo grupo con una sola opción. */
    private val dosPorUno = Promotion(
        id = "promo-2x1",
        name = "2x1 Cervezas",
        pricingMode = "PER_UNIT",
        groups = listOf(
            PromotionGroup(
                id = "g-cerveza",
                name = "Cerveza",
                options = listOf(
                    PromotionOption(
                        id = "o-cerveza",
                        productId = "p-cerveza",
                        quantity = 2,
                        chargedQuantity = 1,
                        productName = "Cerveza",
                        productPriceCents = 5000,
                    ),
                ),
            ),
        ),
    )

    /** Combo de $99: elige plato (uno con +$15) y bebida. */
    private val combo = Promotion(
        id = "promo-combo",
        name = "Combo del día",
        pricingMode = "FIXED_TOTAL",
        priceCents = 9900,
        groups = listOf(
            PromotionGroup(
                id = "g-plato",
                name = "Plato fuerte",
                options = listOf(
                    PromotionOption(
                        id = "o-hamburguesa",
                        productId = "p-hamburguesa",
                        productName = "Hamburguesa",
                        productPriceCents = 12000,
                    ),
                    PromotionOption(
                        id = "o-ensalada",
                        productId = "p-ensalada",
                        priceDeltaCents = 1500,
                        productName = "Ensalada de la casa",
                        productPriceCents = 11000,
                    ),
                ),
            ),
            PromotionGroup(
                id = "g-bebida",
                name = "Bebida",
                options = listOf(
                    PromotionOption(
                        id = "o-refresco",
                        productId = "p-refresco",
                        productName = "Refresco",
                        productPriceCents = 3000,
                    ),
                    PromotionOption(
                        id = "o-agua",
                        productId = "p-agua",
                        productName = "Agua",
                        productPriceCents = 2500,
                    ),
                ),
            ),
        ),
    )

    private val eleccionEnsaladaConRefresco = mapOf(
        "g-plato" to "o-ensalada",
        "g-bebida" to "o-refresco",
    )

    private val burger = Product(id = "burger", name = "Hamburguesa suelta", priceValue = 150.0)

    // MARK: - Tests del brief

    @Test
    fun `aplicar un 2x1 agrega UNA linea con la cantidad que entra`() {
        val vm = createViewModel()

        assertTrue(vm.aplicarPromocion(dosPorUno, emptyMap()))

        val linea = vm.cartState.value.items.single()
        // UNA línea de cantidad 2 (no dos líneas de 1): la deducción de
        // inventario del server multiplica por esta cantidad.
        assertEquals(2, linea.quantity)
        assertEquals("p-cerveza", (linea.type as com.avoqado.pos.pos.data.model.CartItemType.ProductItem).productId)
        assertNotNull(linea.promotionInstanceId)
        assertEquals("2x1 Cervezas", linea.promotionName)
        // 💰 Se cobra UNA cerveza, no dos.
        assertEquals(5000, linea.totalPrice)
        assertEquals(5000, vm.cartState.value.totalCents)
    }

    @Test
    fun `aplicar un combo agrega una linea por opcion elegida, todas con el mismo instanceId`() {
        val vm = createViewModel()

        assertTrue(vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco))

        val items = vm.cartState.value.items
        assertEquals(2, items.size)
        assertEquals(1, items.mapNotNull { it.promotionInstanceId }.distinct().size)
        assertEquals(listOf("p-ensalada", "p-refresco"), items.map { (it.type as com.avoqado.pos.pos.data.model.CartItemType.ProductItem).productId })
        // Lo que la Task 8 necesita para armar `promotionRef` sin volver al catálogo.
        assertEquals(listOf("promo-combo", "promo-combo"), items.map { it.promotionId })
        assertEquals(listOf("g-plato", "g-bebida"), items.map { it.promotionGroupId })
        assertEquals(listOf("o-ensalada", "o-refresco"), items.map { it.promotionOptionId })
    }

    @Test
    fun `quitar CUALQUIER linea de una promocion quita la promocion completa`() {
        val vm = createViewModel()
        vm.addProduct(burger)
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)

        val segundaLineaDelCombo = vm.cartState.value.items.last { it.isPromotionLine }
        vm.removeItem(segundaLineaDelCombo.id)

        val restantes = vm.cartState.value.items
        assertEquals(1, restantes.size)
        assertNull(restantes.single().promotionInstanceId)
        assertEquals("Hamburguesa suelta", restantes.single().name)
    }

    @Test
    fun `dos combos iguales son dos instanceId distintos`() {
        val vm = createViewModel()

        repeat(3) { vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco) }

        val items = vm.cartState.value.items
        assertEquals(6, items.size)
        assertEquals(3, items.mapNotNull { it.promotionInstanceId }.distinct().size)
        // 🔴 NUNCA quantity: 3 — el server responde 400 con `quantity ≠ 1`
        // junto a `promotionRef`.
        assertTrue(items.all { it.quantity == 1 })
        assertEquals(3 * 11400, vm.cartState.value.totalCents)
    }

    @Test
    fun `el estimado local usa productPriceCents y priceDeltaCents`() {
        // Combo $99 + opción con +$15 -> estimado $114. Es SÓLO para mostrar…
        assertEquals(11400, estimadoDePromocion(combo, eleccionEnsaladaConRefresco))

        // …y las líneas que entran al carrito suman exactamente ese estimado,
        // porque es el importe que el cajero va a cobrar.
        val vm = createViewModel()
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        assertEquals(11400, vm.cartState.value.items.sumOf { it.totalPrice })
    }

    // MARK: - Dinero y bordes que el brief no nombra pero cuestan pesos

    @Test
    fun `sin elegir todos los grupos no entra nada al carrito`() {
        val vm = createViewModel()

        // Media promoción no se agrega: el server la resolvería incompleta.
        assertFalse(vm.aplicarPromocion(combo, mapOf("g-plato" to "o-ensalada")))
        assertTrue(vm.cartState.value.items.isEmpty())
    }

    @Test
    fun `la cantidad de una linea de promocion no se edita desde el carrito`() {
        val vm = createViewModel()
        vm.aplicarPromocion(dosPorUno, emptyMap())
        val linea = vm.cartState.value.items.single()

        vm.updateQuantity(linea.id, 3)

        // 3 combos = 3 instancias, nunca una línea con cantidad 3.
        assertEquals(2, vm.cartState.value.items.single().quantity)
        assertEquals(5000, vm.cartState.value.totalCents)
    }

    @Test
    fun `una linea de promocion no se puede dar de cortesia ni cambiarle el precio`() {
        val vm = createViewModel()
        vm.aplicarPromocion(dosPorUno, emptyMap())
        val linea = vm.cartState.value.items.single()

        vm.updateItemCortesia(linea.id, true, "Cortesia del administrador")
        vm.updateItemPriceAdjustment(linea.id, 1)

        // El server cobra la promoción; regalarla o reprecificarla aquí sería
        // cobrar algo distinto de lo que queda registrado en la orden.
        val despues = vm.cartState.value.items.single()
        assertFalse(despues.isCortesia)
        assertNull(despues.priceAdjustment)
        assertEquals(5000, vm.cartState.value.totalCents)
    }

    @Test
    fun `un carrito guardado conserva la promocion al restaurarse`() {
        val vm = createViewModel()
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        val guardados = mutableListOf<SavedCart>()
        every { savedCartsRepository.saveCart(any()) } answers { guardados += firstArg<SavedCart>(); true }

        assertTrue(vm.saveCurrentCart("Mesa 5"))
        vm.restoreSavedCart(guardados.single())

        val items = vm.cartState.value.items
        assertEquals(2, items.size)
        assertEquals(1, items.mapNotNull { it.promotionInstanceId }.distinct().size)
        assertEquals(listOf("promo-combo", "promo-combo"), items.map { it.promotionId })
        assertEquals(listOf("o-ensalada", "o-refresco"), items.map { it.promotionOptionId })
        // 💰 Restaurar no puede convertir el combo en dos productos a precio de lista.
        assertEquals(11400, vm.cartState.value.totalCents)
    }

    /** hz:15ec4b14:D11 (Codex caja r2 #1): «Quitar combo» no pasa por el renglón suelto; el siguiente cliente heredaba la tarjeta. */
    @Test
    fun `D11 quitar el unico combo de una venta con la tarjeta en duda es otra venta, y sin duda es la misma`() {
        val terminal = mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = createViewModel(terminal = terminal)
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        val venta = vm.cartState.value.llaveParaLaMaquina
        vm.quitarPromocion(vm.cartState.value.items.first().promotionInstanceId!!)
        assertEquals(venta, vm.cartState.value.llaveParaLaMaquina)
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        every { terminal.hayDudaDe(venta) } returns true
        vm.quitarPromocion(vm.cartState.value.items.first().promotionInstanceId!!)
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(venta != vm.cartState.value.llaveParaLaMaquina)
    }

    /** hz:15ec4b14:D12 (Codex r2 #4): quitar el último combo de una venta que sí se cobró es «Vaciar», como quitar el último producto. */
    @Test
    fun `quitar el combo de una venta ya cobrada empieza otra venta`() {
        val cobradas = mutableSetOf<String>()
        val terminal = mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        every { terminal.ventaYaCobrada(any()) } answers { firstArg<String>() in cobradas }
        every { terminal.ventaCobradaEn(any()) } answers { 1_000L.takeIf { firstArg<String>() in cobradas } }
        val vm = createViewModel(terminal = terminal)
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        cobradas += vm.cartState.value.llaveParaLaMaquina
        assertEquals(1_000L, vm.yaCobradoConTarjeta())

        vm.quitarPromocion(vm.cartState.value.items.first().promotionInstanceId!!)
        vm.aplicarPromocion(dosPorUno, emptyMap())

        assertEquals("la venta siguiente se puede cobrar", null, vm.yaCobradoConTarjeta())
    }

    @Test
    fun `P1 el combo guarda la hora en que entro y el carrito guardado la conserva (hz afea9bc6 D8)`() {
        val vm = createViewModel()
        val antes = java.time.Instant.now()
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        val hora = vm.cartState.value.items.map { it.promotionAddedAt }.distinct().single()
        assertFalse(java.time.Instant.parse(hora!!).isBefore(antes))
        assertFalse(java.time.Instant.parse(hora).isAfter(java.time.Instant.now()))

        val guardados = mutableListOf<SavedCart>()
        every { savedCartsRepository.saveCart(any()) } answers { guardados += firstArg<SavedCart>(); true }
        assertTrue(vm.saveCurrentCart("Mesa 5"))
        val json = kotlinx.serialization.json.Json
        vm.restoreSavedCart(json.decodeFromString(SavedCart.serializer(), json.encodeToString(SavedCart.serializer(), guardados.single())))

        assertEquals(listOf(hora), vm.cartState.value.items.map { it.promotionAddedAt }.distinct())
    }

    @Test
    fun `quitar una promocion no toca a las demas`() {
        val vm = createViewModel()
        vm.aplicarPromocion(combo, eleccionEnsaladaConRefresco)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        val instanciaDelCombo = vm.cartState.value.items.first().promotionInstanceId!!

        vm.quitarPromocion(instanciaDelCombo)

        val restantes = vm.cartState.value.items
        assertEquals(1, restantes.size)
        assertEquals("2x1 Cervezas", restantes.single().promotionName)
    }

    @Test
    fun `tocar el producto suelto no se fusiona con la linea de la promocion`() {
        // 🔴 El caso diario: 2x1 aplicado y el cliente pide una cerveza más.
        // Fusionarla dejaría la línea de la PROMOCIÓN en cantidad 3 → $75 en vez
        // de $100 (el local pierde $25), `quantity = 3` viajando junto a
        // `promotionRef` (400 del server) y 3 unidades descontadas bajo un 2x1.
        val vm = createViewModel()
        val cervezaSuelta = Product(id = "p-cerveza", name = "Cerveza", priceValue = 50.0)

        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.addProduct(cervezaSuelta)

        val items = vm.cartState.value.items
        assertEquals(2, items.size)
        val promo = items.single { it.isPromotionLine }
        val suelta = items.single { !it.isPromotionLine }
        assertEquals(2, promo.quantity)
        assertEquals(5000, promo.totalPrice)
        assertEquals(1, suelta.quantity)
        assertEquals(5000, suelta.totalPrice)
        // 💰 $50 del 2x1 + $50 de la suelta.
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `el producto suelto agregado ANTES tampoco absorbe la promocion`() {
        val vm = createViewModel()
        val cervezaSuelta = Product(id = "p-cerveza", name = "Cerveza", priceValue = 50.0)

        vm.addProduct(cervezaSuelta)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.addProduct(cervezaSuelta)

        val items = vm.cartState.value.items
        assertEquals(2, items.size)
        // La suelta fusiona con la suelta (comportamiento normal), no con la promo.
        assertEquals(2, items.single { !it.isPromotionLine }.quantity)
        assertEquals(2, items.single { it.isPromotionLine }.quantity)
        assertEquals(10000 + 5000, vm.cartState.value.totalCents)
    }

    @Test
    fun `una promocion gratis se cobra en cero, no a precio de lista`() {
        // 🔴 `validatePromotionForPublish` sólo rechaza `priceCents < 0`, así que
        // una promo a $0 SE PUBLICA y el server deja todas sus líneas en cero.
        // Tratar el 0 como "no sé el precio" cobraría $150 por una orden de $0.
        val gratis = combo.copy(priceCents = 0)
        val sinSobreprecio = mapOf("g-plato" to "o-hamburguesa", "g-bebida" to "o-refresco")
        val vm = createViewModel()

        assertEquals(0, estimadoDePromocion(gratis, sinSobreprecio))
        assertTrue(vm.aplicarPromocion(gratis, sinSobreprecio))
        // $150 de catálogo (hamburguesa + refresco) regalados: se cobra $0.
        assertEquals(0, vm.cartState.value.totalCents)

        // Y si la opción elegida trae sobreprecio, se cobra ESE sobreprecio —
        // que es justo la prueba de que el 0 es un precio y no un "no sé".
        assertEquals(1500, estimadoDePromocion(gratis, eleccionEnsaladaConRefresco))
    }

    @Test
    fun `un chargedQuantity de cero es un regalo y se cobra en cero`() {
        // 🔴 El regalo EXPLÍCITO de un PER_UNIT: entran 2, se cobran 0, con precio
        // de catálogo REAL ($50). Es el otro camino por el que un 0 legítimo se
        // puede confundir con "no sé el precio" — y confundirlo aquí cobraría
        // $100 por lo que el server registra en $0. El código ya era correcto;
        // hasta ahora nada lo protegía. (Agregado desde la Task 7 de iOS, donde
        // vive el mismo test: `CartPromotionTests.swift`.)
        val regalo = Promotion(
            id = "promo-regalo",
            name = "Segunda cerveza de cortesía",
            pricingMode = "PER_UNIT",
            groups = listOf(
                PromotionGroup(
                    id = "g-cerveza",
                    name = "Cerveza",
                    options = listOf(
                        PromotionOption(
                            id = "o-cerveza",
                            productId = "p-cerveza",
                            quantity = 2,
                            chargedQuantity = 0,
                            productName = "Cerveza",
                            productPriceCents = 5000,
                        ),
                    ),
                ),
            ),
        )
        val vm = createViewModel()

        assertEquals(0, estimadoDePromocion(regalo, emptyMap()))
        assertTrue(vm.aplicarPromocion(regalo, emptyMap()))

        val linea = vm.cartState.value.items.single()
        assertEquals(2, linea.quantity) // entran 2 unidades al inventario
        assertEquals(0, linea.unitPrice)
        assertEquals(0, vm.cartState.value.totalCents) // 💰 y se cobran 0
    }

    @Test
    fun `un PER_UNIT sin precios de producto vale cero, igual que en el server`() {
        // Bruto 0 ⇒ el server resuelve neto 0 (descuento = max(0, 0−objetivo)).
        // `priceCents` NUNCA se usa en un PER_UNIT: mostrarlo sería inventar.
        val sinPrecios = dosPorUno.copy(
            priceCents = 9900,
            groups = listOf(
                dosPorUno.groups.single().copy(
                    options = listOf(dosPorUno.groups.single().options.single().copy(productPriceCents = 0)),
                ),
            ),
        )
        val vm = createViewModel()

        assertEquals(0, estimadoDePromocion(sinPrecios, emptyMap()))
        vm.aplicarPromocion(sinPrecios, emptyMap())
        assertEquals(0, vm.cartState.value.totalCents)
    }

    @Test
    fun `un pricingMode desconocido no inventa precio y cobra el catalogo pelon`() {
        // Único caso de "no sé": un modo que esta versión de la app no conoce.
        // La línea entra a precio de CATÁLOGO, sin sumarle `priceDeltaCents` —
        // una promoción nunca puede cobrar MÁS que el catálogo.
        val modoNuevo = combo.copy(pricingMode = "TIERED_SOMETHING")
        val vm = createViewModel()

        assertNull(estimadoDePromocion(modoNuevo, eleccionEnsaladaConRefresco))
        vm.aplicarPromocion(modoNuevo, eleccionEnsaladaConRefresco)
        // Ensalada $110 (NO $125: el +$15 no se suma) + refresco $30.
        assertEquals(listOf(11000, 3000), vm.cartState.value.items.map { it.totalPrice })
        assertEquals(14000, vm.cartState.value.totalCents)
    }

    // MARK: - Los números del server, fijados (si el reparto cambia, esto truena)

    @Test
    fun `el split de un FIXED_TOTAL reproduce el reparto del server`() {
        // Caso pineado del server: neto 10000 sobre brutos 20000 / 10000 / 5000
        // → [5714, 2857, 1429] (proporcional al bruto, sobrante al mayor residuo,
        // `allocateByWeights`). Con cantidad 1 el unitario ES la parte.
        val tresLineas = Promotion(
            id = "promo-3",
            name = "Combo grande",
            pricingMode = "FIXED_TOTAL",
            priceCents = 10000,
            groups = listOf(
                grupoDeUnaOpcion("g-a", "o-a", "p-a", "Plato", 20000),
                grupoDeUnaOpcion("g-b", "o-b", "p-b", "Postre", 10000),
                grupoDeUnaOpcion("g-c", "o-c", "p-c", "Bebida", 5000),
            ),
        )
        val vm = createViewModel()

        assertEquals(10000, estimadoDePromocion(tresLineas, emptyMap()))
        vm.aplicarPromocion(tresLineas, emptyMap())

        assertEquals(listOf(5714, 2857, 1429), vm.cartState.value.items.map { it.unitPrice })
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    /** Un solo renglón de [piezas] piezas: «3 por $100» (FIXED_TOTAL) o un 3×2 (PER_UNIT). */
    private fun paquete(piezas: Int, precioDePieza: Int, total: Int? = null, cobradas: Int = piezas) = Promotion(
        id = "promo-$piezas-$precioDePieza",
        name = "Paquete",
        pricingMode = if (total != null) "FIXED_TOTAL" else "PER_UNIT",
        priceCents = total ?: 0,
        groups = listOf(
            PromotionGroup(
                id = "g-paquete",
                name = "Paquete",
                options = listOf(
                    PromotionOption(
                        id = "o-paquete", productId = "p-paquete", quantity = piezas, chargedQuantity = cobradas,
                        productName = "Cerveza", productPriceCents = precioDePieza,
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `un 3x2 se cobra en lo que calcula el SERVIDOR, no en tres veces su unitario redondeado (D4)`() {
        val tresPorDos = paquete(piezas = 3, precioDePieza = 5000, cobradas = 2)
        val vm = createViewModel()

        vm.aplicarPromocion(tresPorDos, emptyMap())

        val linea = vm.cartState.value.items.single()
        assertEquals("el unitario que se enseña sí va redondeado", 3333, linea.unitPrice)
        assertEquals(10000, estimadoDePromocion(tresPorDos, emptyMap()))
        assertEquals(10000, linea.totalPrice)
        assertEquals(10000L, linea.brutoSinTope)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `dos paquetes de 3 por 100 pesos son 200 pesos, tambien al restaurar el carrito (D4)`() {
        val tresPorCien = paquete(piezas = 3, precioDePieza = 4000, total = 10000)
        val vm = createViewModel()
        vm.aplicarPromocion(tresPorCien, emptyMap())
        vm.aplicarPromocion(tresPorCien, emptyMap())
        assertEquals(20000, vm.cartState.value.totalCents)

        val guardados = mutableListOf<SavedCart>()
        every { savedCartsRepository.saveCart(any()) } answers { guardados += firstArg<SavedCart>(); true }
        assertTrue(vm.saveCurrentCart("Mesa 5"))
        // Por el mismo JSON con que se guarda en el aparato: el campo tiene que viajar, no sólo copiarse en memoria.
        val json = kotlinx.serialization.json.Json
        vm.restoreSavedCart(json.decodeFromString(SavedCart.serializer(), json.encodeToString(SavedCart.serializer(), guardados.single())))

        assertEquals(2, vm.cartState.value.items.size)
        assertEquals(20000, vm.cartState.value.totalCents)
    }

    @Test
    fun `un 2x1 de precio impar no cobra un centavo de mas (D4)`() {
        val vm = createViewModel()
        vm.aplicarPromocion(paquete(piezas = 2, precioDePieza = 2135, cobradas = 1), emptyMap())
        assertEquals(2135, vm.cartState.value.totalCents)
    }

    @Test
    fun `los extras se suman por pieza encima del importe exacto del paquete (D4)`() {
        val vm = createViewModel()
        val queso = com.avoqado.pos.pos.data.model.SelectedModifier("ge", "Extras", "queso", "Queso", 1500)
        vm.aplicarPromocion(
            paquete(piezas = 3, precioDePieza = 4000, total = 10000), emptyMap(), emptyMap(),
            extras = mapOf("g-paquete" to listOf(queso)), piezasConExtras = setOf("g-paquete"),
        )
        assertEquals(10000 + 3 * 1500, vm.cartState.value.totalCents)
        assertEquals(14500L, vm.cartState.value.items.single().brutoSinTope)
    }

    @Test
    fun `cualquier promocion entra al carrito por su estimado exacto (D4)`() {
        val azar = kotlin.random.Random(4)
        val vm = createViewModel()
        repeat(400) { n ->
            val fija = azar.nextBoolean()
            val promo = Promotion(
                id = "promo-$n", name = "Promo $n",
                pricingMode = if (fija) "FIXED_TOTAL" else "PER_UNIT",
                priceCents = azar.nextInt(0, 60_000),
                groups = List(azar.nextInt(1, 5)) { g ->
                    val piezas = azar.nextInt(1, 8)
                    PromotionGroup(
                        id = "g$g", name = "Grupo $g",
                        options = listOf(
                            PromotionOption(
                                id = "o$g", productId = "p$g", quantity = piezas, chargedQuantity = azar.nextInt(0, piezas + 1),
                                priceDeltaCents = if (azar.nextInt(3) == 0) 1500 else 0,
                                productName = "Producto $g", productPriceCents = azar.nextInt(0, 30_000),
                            ),
                        ),
                    )
                },
            )
            val antes = vm.cartState.value.totalCents
            assertTrue(vm.aplicarPromocion(promo, emptyMap()))
            assertEquals("promo $n: $promo", estimadoDePromocion(promo, emptyMap()), vm.cartState.value.totalCents - antes)
        }
    }

    private fun grupoDeUnaOpcion(
        grupoId: String,
        opcionId: String,
        productId: String,
        nombre: String,
        precioCents: Int,
    ) = PromotionGroup(
        id = grupoId,
        name = nombre,
        options = listOf(
            PromotionOption(
                id = opcionId,
                productId = productId,
                productName = nombre,
                productPriceCents = precioCents,
            ),
        ),
    )

    // MARK: - D13 (IVA por producto, plan 7a): «Agregar impuesto» desaparece

    private fun guardadoConImpuesto(id: String = "s1", impuesto: Int? = 16) = SavedCart(
        id = id,
        name = "Mesa 5",
        items = listOf(SavedCartItem(productId = "p-cafe", name = "Café", unitPrice = 5000, quantity = 1)),
        orderTaxPercent = impuesto,
    )

    @Test
    fun `P1 un carrito guardado con impuesto aparte se restaura SIN el y lo dice (D13)`() {
        val vm = createViewModel()
        vm.restoreSavedCart(guardadoConImpuesto())
        val estado = vm.cartState.value
        // El dinero primero: lo que se cobra es el precio de lista, sin los $8 de impuesto aparte.
        assertEquals("se cobra el precio de lista, sin impuesto encima", 5000, estado.totalCents)
        assertEquals(0, estado.taxCents)
        assertNull(estado.orderTaxPercent)
        assertEquals(AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
    }

    @Test
    fun `P1 dos restauraciones seguidas en el mismo VM - la segunda sin impuesto no hereda el aviso (r1 #15)`() {
        val vm = createViewModel()
        vm.restoreSavedCart(guardadoConImpuesto("s1", 16))
        assertEquals(AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
        vm.restoreSavedCart(guardadoConImpuesto("s2", null))
        assertNull("una restauración sin impuesto no hereda el aviso de la anterior", vm.avisoDelCarrito.value)
        vm.restoreSavedCart(guardadoConImpuesto("s3", 16))
        assertEquals(AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
        vm.clearCart()
        assertNull("vaciar el carrito suelta su aviso", vm.avisoDelCarrito.value)
    }

    @Test
    fun `P1 si el vendedor guardado ya no existe, la venta y su aviso se quedan`() {
        val vm = createViewModel()
        vm.restoreSavedCart(guardadoConImpuesto())
        assertEquals(AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
        // hz:7f6c365e:D5: antes esto vaciaba el carrito. El vendedor elegido ya no está en la lista (lo dieron de baja).
        val renglones = vm.cartState.value.items
        vm.selectStaff("staff-fantasma", "Ana")
        vm.fetchStaff()
        assertEquals(renglones, vm.cartState.value.items)
        assertEquals("el aviso sigue siendo de este carrito", AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
    }

    @Test
    fun `D13 conserva su aviso y subtotal mientras 7b mantiene la copia al restaurar`() {
        val vm = createViewModel()
        vm.restoreSavedCart(guardadoConImpuesto("s1", 16))
        verify(exactly = 0) { savedCartsRepository.deleteCart("s1") }
        assertEquals(5000, vm.cartState.value.subtotalCents)
        assertEquals(5000, vm.cartState.value.totalCents)
        assertEquals(AVISO_CARRITO_SIN_IMPUESTO, vm.avisoDelCarrito.value)
    }

    // MARK: - Extras de cada pieza (modificadores en combo)

    private val comboDeUnaPieza = Promotion(
        id = "promo-uno",
        name = "Hamburguesa completa",
        pricingMode = "FIXED_TOTAL",
        priceCents = 18000,
        groups = listOf(grupoDeUnaOpcion("g-ham", "o-ham", "p-ham", "Hamburguesa", 18000)),
    )

    private val queso = com.avoqado.pos.pos.data.model.SelectedModifier("ge", "Extras", "queso", "Queso", 1500)

    @Test
    fun `un combo de 180 con queso de 15 cobra 195 y la linea sigue siendo del combo`() {
        val vm = createViewModel()

        assertTrue(
            vm.aplicarPromocion(
                comboDeUnaPieza, emptyMap(), emptyMap(),
                extras = mapOf("g-ham" to listOf(queso)), piezasConExtras = setOf("g-ham"),
            ),
        )

        val linea = vm.cartState.value.items.single()
        assertEquals(listOf(queso), linea.selectedModifiers)
        assertTrue(linea.comboConExtras)
        assertTrue(linea.isPromotionLine)
        assertEquals(19500, vm.cartState.value.subtotalCents)
        // Tocar el mismo producto suelto no se junta con la pieza del combo.
        vm.addProduct(Product(id = "p-ham", name = "Hamburguesa", priceValue = 180.0))
        assertEquals(2, vm.cartState.value.items.size)
    }

    @Test
    fun `sin extras ni marca la pieza se agrega como antes`() {
        val vm = createViewModel()
        vm.aplicarPromocion(comboDeUnaPieza, emptyMap())
        val linea = vm.cartState.value.items.single()
        assertTrue(linea.selectedModifiers.isEmpty())
        assertFalse(linea.comboConExtras)
        assertEquals(18000, vm.cartState.value.subtotalCents)
    }

    @Test
    fun `guardar y restaurar el carrito conserva los extras y la marca`() {
        val vm = createViewModel()
        vm.aplicarPromocion(
            comboDeUnaPieza, emptyMap(), emptyMap(),
            extras = mapOf("g-ham" to listOf(queso)), piezasConExtras = setOf("g-ham"),
        )
        val guardados = mutableListOf<SavedCart>()
        every { savedCartsRepository.saveCart(any()) } answers { guardados += firstArg<SavedCart>(); true }

        assertTrue(vm.saveCurrentCart("Mesa 5"))
        assertTrue(guardados.single().items.single().comboConExtras)
        vm.restoreSavedCart(guardados.single())

        val linea = vm.cartState.value.items.single()
        assertEquals(listOf(queso), linea.selectedModifiers)
        assertTrue(linea.comboConExtras)
        assertEquals(19500, vm.cartState.value.subtotalCents)
    }

    @Test
    fun `extras de una pieza sin marca no viajan al renglon`() {
        val vm = createViewModel()

        vm.aplicarPromocion(comboDeUnaPieza, emptyMap(), emptyMap(), extras = mapOf("g-ham" to listOf(queso)), piezasConExtras = emptySet())

        val linea = vm.cartState.value.items.single()
        assertTrue(linea.selectedModifiers.isEmpty())
        assertFalse(linea.comboConExtras)
        assertEquals(18000, vm.cartState.value.subtotalCents)
    }
}
