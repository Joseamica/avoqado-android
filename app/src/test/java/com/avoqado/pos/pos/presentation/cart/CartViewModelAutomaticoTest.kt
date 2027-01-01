package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketModuleSettings
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketSettingsData
import com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities
import com.avoqado.pos.areatickets.data.ScaleIntegrationSettings
import com.avoqado.pos.areatickets.data.VariableWeightBarcodeSettings
import com.avoqado.pos.areatickets.presentation.areaTicketIssueBlocker
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.cashdrawer.data.InstanteMonotonico
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.LinkedDiscount
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.ResolvedModifier
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.UpsellRule
import com.avoqado.pos.pos.domain.CounterUpsellAcceptor
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.pos.domain.resolveUpsellSuggestions
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Duration

/** El descuento automático en Cobrar (hz:3d4be3d8:D3): entra al agregar, es de todo el renglón y se quita con un toque. */
@OptIn(ExperimentalCoroutinesApi::class)
class CartViewModelAutomaticoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)

    private val automaticos = MutableStateFlow<AutomaticosGuardados?>(null)
    private val navegacion = MutableStateFlow(TerminalNavigationSettings.DEFAULT)

    /** Lo que lleva encendido el aparato: a las 0 h son las 18:30 del negocio, a media hora feliz. */
    private var transcurrido = 0L

    private val limonada = Product(id = "limonada", name = "Limonada", priceValue = 100.0)
    private val jamon = Product(id = "jamon", name = "Jamón", priceValue = 420.0, soldByWeight = true, unit = "KILOGRAM")

    private val conOpciones = Product(
        id = "cafe", name = "Café", priceValue = 50.0,
        modifierGroups = listOf(ProductModifierGroupEntry(group = ModifierGroupData("g", "Leche", modifiers = listOf(Modifier("m", "Avena"))))),
    )

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { productsRepository.automaticos } returns automaticos
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { areaTicketRepository.session.checkout } returns MutableStateFlow(null)
        every { areaTicketRepository.session.ventaDuena } returns null
        every { areaTicketRepository.session.current() } returns null
        every { areaTicketRepository.ajustesGuardados(any()) } returns null
        every { tpvSettingsRepository.terminalNavigation } returns navegacion
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.venueTimezone } returns "America/Mexico_City"
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        bajan(regla())
    }

    private fun regla(nombre: String = "Hora feliz", porcentaje: Double = 15.0) = ReglaAutomatica(
        id = "regla-1", name = nombre, value = porcentaje, scope = "ITEM", timeFrom = "18:00", timeUntil = "19:59", firma = "firma-$nombre-$porcentaje",
    )

    /** Las reglas que trae el catálogo; su hora es la del SERVIDOR (18:30 en el negocio). */
    private fun bajan(vararg reglas: ReglaAutomatica, venueId: String = "venue-1") {
        automaticos.value = AutomaticosGuardados(venueId, reglas.toList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)
    }

    private fun terminaLaHora() { transcurrido = Duration.ofHours(2).toMillis() }

    private fun createViewModel(conAutomaticos: Boolean = true): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = mockk<DiscountsRepository>(relaxed = true).also { every { it.discounts } returns MutableStateFlow<List<Discount>>(emptyList()) },
        savedCartsRepository = savedCartsRepository,
        authRepository = mockk<AuthRepository>(relaxed = true).also { every { it.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1) },
        secureStorage = secureStorage,
        activeCartState = mockk(relaxed = true),
        orderRepository = mockk(relaxed = true),
        staffRepository = mockk<StaffRepository>(relaxed = true).also { coEvery { it.getActiveStaff() } returns Result.success(emptyList()) },
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
        ponAutomaticos = PonAutomaticos(productsRepository, secureStorage, areaTicketRepository, tpvSettingsRepository).apply {
            instante = { InstanteMonotonico("arranque-a", transcurrido) }
            reloj = { transcurrido }
        }.takeIf { conAutomaticos },
    )

    private val CartViewModel.items: List<CartItem> get() = cartState.value.items
    private val CartViewModel.unico: CartItem get() = items.single()

    @Test
    fun `agregar en la hora pone el automatico con su nombre`() {
        val vm = createViewModel()
        vm.addProduct(limonada)

        assertEquals(8_500, vm.cartState.value.totalCents)
        assertEquals("Hora feliz", vm.unico.nombreDelDescuento)
        val puesto = vm.unico.automaticoVigente!!
        assertEquals(listOf("regla-1", "firma-Hora feliz-15.0", "2026-12-29T00:30:00Z"), listOf(puesto.id, puesto.firma, puesto.agregadoEn))
        assertEquals(15.0, puesto.porcentaje, 0.0)
        assertNull("no es un descuento elegido a mano", vm.unico.itemDiscountId)
        assertNull(vm.unico.itemDiscountType)
    }

    @Test
    fun `con extras y cantidad tambien entra, sobre todo el renglon`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = listOf(SelectedModifier("g", "Tamaño", "m", "Grande", 2_000)))

        assertEquals(24_000 - 3_600, vm.cartState.value.totalCents)
    }

    @Test
    fun `dos toques iguales quedan en un renglon de 2`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        transcurrido = Duration.ofMinutes(5).toMillis()
        vm.addProduct(limonada)

        assertEquals(2, vm.unico.quantity)
        assertEquals(17_000, vm.cartState.value.totalCents)
        assertEquals("la hora que queda es la del primero", "2026-12-29T00:30:00Z", vm.unico.automatico?.agregadoEn)
    }

    @Test
    fun `al cruzar el fin de la hora la segunda pieza va aparte a precio completo`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        terminaLaHora()
        vm.addProduct(limonada)

        assertEquals(listOf(8_500, 10_000), vm.items.map { it.totalPrice })
        vm.addProduct(limonada)
        assertEquals("la tercera se junta con la de precio completo", listOf(1, 2), vm.items.map { it.quantity })
    }

    @Test
    fun `la regla cambia de nombre y la segunda pieza va aparte`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        bajan(regla(nombre = "Tardeada"))
        vm.addProduct(limonada)
        assertEquals(listOf("Hora feliz", "Tardeada"), vm.items.map { it.nombreDelDescuento })

        bajan(regla(nombre = "Tardeada", porcentaje = 20.0))
        vm.addProduct(limonada)
        assertEquals(listOf(8_500, 8_500, 8_000), vm.items.map { it.totalPrice })
    }

    // MARK: - Un renglón, una regla: «+», «−» y la cantidad tecleada sólo cambian cuántas piezas son

    @Test
    fun `P1 al terminar la hora el mas sube a 80 en el mismo renglon, y tocar el producto entra a 100`() {
        bajan(regla(porcentaje = 20.0))
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val renglon = vm.unico
        terminaLaHora()
        vm.updateQuantity(renglon.id, 3)
        assertEquals(renglon.copy(quantity = 3), vm.unico)
        assertEquals(24_000, vm.cartState.value.totalCents)

        vm.addProduct(limonada)
        assertEquals(listOf(3 to 24_000, 1 to 10_000), vm.items.map { it.quantity to it.totalPrice })
        vm.updateQuantity(renglon.id, 1)
        assertEquals(listOf(1 to 8_000, 1 to 10_000), vm.items.map { it.quantity to it.totalPrice })
        vm.updateQuantity(renglon.id, 0)
        assertEquals("cada renglon se quita solo", listOf(1 to 10_000), vm.items.map { it.quantity to it.totalPrice })
    }

    /** La casilla avisa «1» y luego «13», y a veces repite el mismo número. */
    @Test
    fun `P1 teclear 13 pasa por 1 y termina en 13 del mismo renglon`() {
        bajan(regla(porcentaje = 20.0))
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val renglon = vm.unico
        terminaLaHora()
        listOf(1, 13, 13, 1, 13).forEach {
            vm.updateQuantity(renglon.id, it)
            assertEquals(renglon.copy(quantity = it), vm.unico)
        }
        assertEquals(104_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `P1 a precio completo, si empieza la hora el mas sigue a 100 y tocar el producto hace otro renglon a 80`() {
        bajan(regla(porcentaje = 20.0))
        val vm = createViewModel()
        terminaLaHora()
        vm.addProduct(limonada)
        val id = vm.unico.id
        transcurrido = 0
        vm.updateQuantity(id, 2)
        assertEquals(listOf(2 to 20_000), vm.items.map { it.quantity to it.totalPrice })

        vm.addProduct(limonada)
        assertEquals(listOf(2 to 20_000, 1 to 8_000), vm.items.map { it.quantity to it.totalPrice })
        vm.updateQuantity(id, 3)
        assertEquals("el rebajado no se mueve", listOf(3 to 30_000, 1 to 8_000), vm.items.map { it.quantity to it.totalPrice })
    }

    @Test
    fun `P1 cortesia, precio a mano o Quitar, luego mas y deshacer - vuelve en todas las piezas del renglon`() {
        bajan(regla(porcentaje = 20.0))
        val vm = createViewModel()
        listOf<Triple<Int, (String) -> Unit, (String) -> Unit>>(
            Triple(0, { vm.updateItemCortesia(it, isCortesia = true, reason = "Demora") }, { vm.updateItemCortesia(it, isCortesia = false, reason = null) }),
            Triple(27_000, { vm.updateItemPriceAdjustment(it, 9_000) }, { vm.updateItemPriceAdjustment(it, null) }),
            Triple(30_000, vm::quitarAutomatico, vm::volverAPonerAutomatico),
        ).forEach { (mientras, poner, deshacer) ->
            transcurrido = 0
            vm.clearCart()
            vm.addProduct(limonada)
            val id = vm.unico.id
            poner(id)
            terminaLaHora()
            vm.updateQuantity(id, 3)
            assertEquals(3 to mientras, vm.unico.quantity to vm.unico.totalPrice)
            deshacer(id)
            assertEquals(3 to 24_000, vm.unico.quantity to vm.unico.totalPrice)
        }
    }

    @Test
    fun `por peso la cantidad no se mueve`() {
        val vm = createViewModel()
        vm.addProductByWeight(jamon, 0.5)
        listOf(2, 13).forEach { vm.updateQuantity(vm.unico.id, it) }
        assertEquals(1, vm.unico.quantity)
    }

    // MARK: - El precio que se lee antes de agregar

    /** CA-1: la tarjeta decía $100 y entraba a $80. Lo que se leyó es lo que entra, aunque la hora termine o empiece antes del toque. */
    @Test
    fun `P1 la sugerencia entra al precio que decia`() = kotlinx.coroutines.runBlocking {
        bajan(regla(porcentaje = 20.0))
        val simple = UpsellRule(id = "r", suggestedProductId = "limonada")
        val grande = simple.copy(suggestedModifiers = listOf(ResolvedModifier("g", "m", "Grande", 15.0)))
        val ligado = simple.copy(linkedDiscount = LinkedDiscount("d1", "PERCENTAGE", 10.0, "-10%"))
        val enLaHora = 0L
        val despues = Duration.ofHours(2).toMillis()
        listOf(
            Triple(simple, enLaHora to enLaHora, "-20%" to 8_000),
            Triple(simple, enLaHora to despues, "-20%" to 8_000),
            Triple(simple, despues to enLaHora, null to 10_000),
            Triple(grande, enLaHora to despues, "-20%" to 9_200), // sobre el producto con su extra
            Triple(ligado, enLaHora to despues, "-10%" to 9_000), // el de la sugerencia manda
        ).forEach { (regla, horas, leido) ->
            val vm = createViewModel()
            transcurrido = horas.first
            val catalogo = mapOf("limonada" to limonada.copy(upsellEnabled = true))
            val tarjeta = resolveUpsellSuggestions(
                listOf(regla), emptySet(), emptySet(), catalogo, java.time.LocalDateTime.of(2026, 12, 28, 18, 30), automaticoDe = vm::automaticoDe,
            ).single()
            assertEquals(leido, tarjeta.badge to tarjeta.displayPriceCents)

            transcurrido = horas.second
            CounterUpsellAcceptor(vm).accept(listOf(tarjeta), catalogo)
            assertEquals("$leido", leido.second, vm.cartState.value.totalCents)
        }
    }

    /** hz:2eb4740a:D14 · Con montos, el precio decide cuál gana: si cambió con la tarjeta a la vista, el de la tarjeta ya no era el mejor. */
    @Test
    fun `P1 si el precio cambio con la sugerencia a la vista, entra el descuento que gana con el precio nuevo`() = kotlinx.coroutines.runBlocking {
        bajan(regla(porcentaje = 20.0), diezMenos().copy(id = "regla-2"))
        val simple = UpsellRule(id = "r", suggestedProductId = "limonada")
        val grande = simple.copy(suggestedModifiers = listOf(ResolvedModifier("g", "m", "Grande", 15.0)))
        val despues = Duration.ofHours(2).toMillis()
        data class Caso(val regla: UpsellRule, val antes: Double, val alTocar: Double, val decia: Int, val entra: Int, val hora: Long = 0)
        listOf(
            Caso(simple, 100.0, 40.0, decia = 8_000, entra = 3_000), // el 20 % la dejaba en $32
            Caso(simple, 40.0, 100.0, decia = 3_000, entra = 8_000), // los $10, en $90
            Caso(grande, 100.0, 40.0, decia = 9_200, entra = 4_500),
            Caso(grande, 40.0, 100.0, decia = 4_500, entra = 9_200),
            Caso(simple, 100.0, 100.0, decia = 8_000, entra = 8_000, hora = despues), // mismo precio: el que se leyó, como siempre
            Caso(grande, 100.0, 100.0, decia = 9_200, entra = 9_200, hora = despues),
        ).forEach { caso ->
            transcurrido = 0
            val vm = createViewModel()
            fun catalogo(precio: Double) = mapOf("limonada" to limonada.copy(upsellEnabled = true, priceValue = precio))
            val tarjeta = resolveUpsellSuggestions(
                listOf(caso.regla), emptySet(), emptySet(), catalogo(caso.antes), java.time.LocalDateTime.of(2026, 12, 28, 18, 30), automaticoDe = vm::automaticoDe,
            ).single()
            assertEquals("$caso", caso.decia, tarjeta.displayPriceCents)

            transcurrido = caso.hora
            CounterUpsellAcceptor(vm).accept(listOf(tarjeta), catalogo(caso.alTocar))
            assertEquals("$caso", caso.entra, vm.cartState.value.totalCents)
        }
    }

    @Test
    fun `P1 la ficha y la ventana de peso agregan con el descuento que ensenaron`() {
        val vm = createViewModel()
        val visto = vm.automaticoDe(limonada)
        val vistoPorKilo = vm.automaticoDe(jamon)
        terminaLaHora()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList(), automatico = visto)
        vm.addProductByWeight(jamon, 0.435, vistoPorKilo)
        assertEquals(listOf(17_000, 18_270 - 2_741), vm.items.map { it.totalPrice })
        assertNull("sin nada que enseñar, el de este momento", vm.apply { addProduct(limonada) }.items.last().automatico)
    }

    @Test
    fun `quitar deja el precio completo y otra pieza se junta con el`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.quitarAutomatico(vm.unico.id)
        assertEquals(10_000, vm.cartState.value.totalCents)
        assertNull(vm.unico.nombreDelDescuento)

        vm.addProduct(limonada)
        assertEquals(2, vm.unico.quantity)
        assertEquals("la otra pieza sigue sin el", 20_000, vm.cartState.value.totalCents)

        vm.volverAPonerAutomatico(vm.unico.id)
        assertEquals(17_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `una venta nueva lo vuelve a poner`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.quitarAutomatico(vm.unico.id)
        vm.clearCart()
        vm.addProduct(limonada)

        assertEquals(8_500, vm.cartState.value.totalCents)
    }

    @Test
    fun `cortesia lo sustituye y al quitarla vuelve`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.updateItemCortesia(vm.unico.id, isCortesia = true, reason = "Demora")
        assertEquals(0, vm.cartState.value.totalCents)
        assertEquals("se regala una vez, no dos", 0, vm.cartState.value.itemDiscountCents)

        terminaLaHora()
        vm.updateItemCortesia(vm.unico.id, isCortesia = false, reason = null)
        assertEquals("vuelve el de cuando se agrego", 8_500, vm.cartState.value.totalCents)
    }

    @Test
    fun `precio a mano lo sustituye y al quitarlo vuelve`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, modifiers = emptyList(), priceAdjustment = 9_000)
        assertEquals(9_000, vm.cartState.value.totalCents)

        vm.updateItemPriceAdjustment(vm.unico.id, null)
        assertEquals(8_500, vm.cartState.value.totalCents)
    }

    @Test
    fun `descuento a mano manda`() {
        val vm = createViewModel()
        val elegido = Discount(id = "d1", name = "Empleado", type = "PERCENTAGE", value = 5.0, scope = "ITEM")
        vm.addProductWithModifiers(limonada, modifiers = emptyList(), discount = elegido)

        assertEquals(9_500, vm.cartState.value.totalCents)
        assertEquals("Empleado", vm.unico.nombreDelDescuento)

        vm.addProduct(limonada)
        assertEquals("no se junta con el elegido a mano", listOf(9_500, 8_500), vm.items.map { it.totalPrice })
    }

    @Test
    fun `quitado y luego cortesia no lo revive`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.quitarAutomatico(vm.unico.id)
        vm.updateItemCortesia(vm.unico.id, isCortesia = true, reason = "Demora")
        vm.updateItemCortesia(vm.unico.id, isCortesia = false, reason = null)

        assertEquals(10_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `por kilo 0-435 a 420 con 15 da los centavos del servidor`() {
        val vm = createViewModel()
        vm.addProductByWeight(jamon, 0.435)
        assertEquals(18_270, vm.unico.grossPrice)
        assertEquals(2_741, vm.unico.itemDiscountCents)

        vm.addProductByWeight(jamon, 0.435)
        assertEquals("cada pesada es su renglon", 2, vm.items.size)
    }

    @Test
    fun `convive con el descuento de toda la cuenta, que va sobre lo que queda`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.applyOrderDiscount(Discount(id = "manual_1", name = "10 %", value = 10.0, type = "PERCENTAGE", scope = "ORDER"))

        assertEquals(850, vm.cartState.value.orderDiscountCents)
        assertEquals(7_650, vm.cartState.value.totalCents)
    }

    @Test
    fun `guardar y restaurar devuelve el mismo aunque la regla ya no exista`() {
        val guardado = slot<SavedCart>()
        every { savedCartsRepository.saveCart(capture(guardado)) } returns true
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.addProductWithModifiers(limonada, modifiers = emptyList(), note = "sin hielo")
        vm.quitarAutomatico(vm.items.last().id)
        val antes = vm.items
        assertTrue(vm.saveCurrentCart("Mesa de afuera"))

        bajan() // el dueño la borró
        vm.clearCart()
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(guardado.captured))

        assertEquals(antes.map { it.automatico }, vm.items.map { it.automatico })
        assertNotNull(vm.items.first().automatico)
        assertEquals(listOf(false, true), vm.items.map { it.automaticoQuitado })
        assertEquals(listOf(8_500, 10_000), vm.items.map { it.totalPrice })
    }

    // MARK: - Un monto por pieza o por kilo (hz:2eb4740a:D14)

    private val corte = Product(id = "corte", name = "Corte", priceValue = 50.0)
    private fun diezMenos() = regla(nombre = "Martes de corte").copy(value = null, montoCents = 1_000)

    @Test
    fun `P1 diez pesos menos en tres cortes de 50 son 120, y mas, menos y Quitar van por pieza`() {
        bajan(diezMenos())
        val vm = createViewModel()
        vm.addProductWithModifiers(corte, quantity = 3, modifiers = emptyList())
        assertEquals(12_000, vm.cartState.value.totalCents)

        terminaLaHora()
        listOf(4 to 16_000, 1 to 4_000).forEach { (piezas, total) ->
            vm.updateQuantity(vm.unico.id, piezas)
            assertEquals(piezas to total, vm.unico.quantity to vm.cartState.value.totalCents)
        }
        vm.quitarAutomatico(vm.unico.id)
        assertEquals(5_000, vm.cartState.value.totalCents)
        vm.volverAPonerAutomatico(vm.unico.id)
        assertEquals(4_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `P1 por kilo rebaja segun los gramos, y una venta que queda en cero no pide nada a nadie`() {
        bajan(diezMenos())
        val vm = createViewModel()
        vm.addProductByWeight(jamon, 0.5)
        assertEquals(21_000 - 500, vm.cartState.value.totalCents)

        vm.clearCart()
        vm.addProduct(corte.copy(priceValue = 8.0))
        with(vm.cartState.value) {
            assertEquals(0, totalCents)
            assertFalse(regalaUnProducto || descuentoDeCuentaRegala || pideAprobacionDeGerente)
        }
    }

    /** La app murió: el carrito se vuelve a leer del disco, y la regla ya no existe. */
    @Test
    fun `P1 un carrito guardado con un monto vuelve con los mismos centavos tras reiniciar`() {
        bajan(diezMenos())
        val guardado = slot<SavedCart>()
        every { savedCartsRepository.saveCart(capture(guardado)) } returns true
        val vm = createViewModel()
        vm.addProductWithModifiers(corte, quantity = 3, modifiers = emptyList())
        vm.addProductByWeight(jamon, 0.5)
        val antes = vm.items // guardar vacía el carrito
        assertTrue(vm.saveCurrentCart("Afuera"))
        val enElDisco = Json.encodeToString(SavedCart.serializer(), guardado.captured)

        bajan()
        val otra = createViewModel()
        assertEquals(Restauracion.Hecha, otra.restoreSavedCart(Json.decodeFromString(SavedCart.serializer(), enElDisco)))
        assertEquals(listOf(1_000, 1_000), otra.items.map { it.automatico?.montoCents })
        assertEquals(antes.map { it.automatico }, otra.items.map { it.automatico })
        assertEquals(listOf(12_000, 20_500), otra.items.map { it.totalPrice })
    }

    @Test
    fun `con una parte ya cobrada no se quita`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val id = vm.unico.id
        vm.markPendingSplitOrder("orden-1")

        vm.quitarAutomatico(id)
        assertEquals(8_500, vm.cartState.value.totalCents)
        assertEquals(PRECIO_CON_PARTE_COBRADA, vm.avisoDeDescuento.value)

        vm.markPendingSplitOrder(null)
        vm.quitarAutomatico(id)
        vm.markPendingSplitOrder("orden-1")
        vm.volverAPonerAutomatico(id)
        assertEquals("tampoco vuelve a ponerse", 10_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `con el cobro abierto no se quita`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        vm.abrirCobro()
        vm.quitarAutomatico(vm.unico.id)

        assertEquals(8_500, vm.cartState.value.totalCents)
    }

    @Test
    fun `el que emite vales no lo pone`() {
        // Lo que dijo el SERVIDOR en este arranque.
        every { areaTicketRepository.ajustesGuardados("venue-1") } returns papel(emite = true)
        val vm = createViewModel()
        vm.addProduct(limonada)
        assertNull(vm.unico.automatico)

        // Sin red al abrir sólo queda lo guardado con los ajustes de la terminal.
        every { areaTicketRepository.ajustesGuardados("venue-1") } returns null
        navegacion.value = TerminalNavigationSettings.DEFAULT.copy(canIssueAreaTickets = true)
        vm.addProductByWeight(jamon, 1.0)
        assertNull(vm.items.last().automatico)

        // Los vales se apagaron en el negocio: la terminal conserva la marca, pero ya no emite.
        every { areaTicketRepository.ajustesGuardados("venue-1") } returns papel(emite = false)
        vm.addProductByWeight(jamon, 1.0)
        assertNotNull(vm.items.last().automatico)
    }

    @Test
    fun `P1 un aparato que emite no saca el vale de un renglon que ya traia el automatico`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val cortesia = areaTicketIssueBlocker(CartState(items = listOf(vm.unico.copy(isCortesia = true))))
        assertTrue("dice que quitar", "descuentos automáticos" in cortesia!!)
        assertEquals("se veria en 85 y saldria en 100", cortesia, areaTicketIssueBlocker(vm.cartState.value))

        vm.quitarAutomatico(vm.unico.id)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))

        // Si no rebaja nada no hay diferencia, ni un «Quitar» en pantalla con qué destrabarlo.
        vm.clearCart()
        vm.addProduct(limonada.copy(priceValue = 0.0))
        assertNotNull(vm.unico.automaticoVigente)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))
    }

    /** hz:2eb4740a:D14 */
    @Test
    fun `P1 el que emite vales tampoco pone un monto`() {
        bajan(diezMenos())
        every { areaTicketRepository.ajustesGuardados("venue-1") } returns papel(emite = true)
        val vm = createViewModel()
        vm.addProductWithModifiers(corte, quantity = 3, modifiers = emptyList())
        assertNull(vm.unico.automatico)
        assertEquals(15_000, vm.cartState.value.totalCents)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))
    }

    /** hz:2eb4740a:D14 · El carrito que ya lo traía cuando el aparato empezó a emitir. */
    @Test
    fun `P1 un monto bloquea el vale solo si de verdad rebaja`() {
        bajan(diezMenos())
        val vm = createViewModel()
        vm.addProduct(corte.copy(priceValue = 0.0))
        assertNotNull("montaje: lo trae, pero no rebaja", vm.unico.automaticoVigente)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))

        vm.clearCart()
        vm.addProductWithModifiers(corte, quantity = 3, modifiers = emptyList())
        assertEquals(12_000, vm.cartState.value.totalCents)
        assertTrue("se veria en 120 y saldria en 150", areaTicketIssueBlocker(vm.cartState.value).orEmpty().contains("descuentos automáticos"))
        vm.quitarAutomatico(vm.unico.id)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))
    }

    private fun papel(emite: Boolean) = AreaTicketSettingsData(
        venueId = "venue-1",
        areaTickets = AreaTicketModuleSettings(entitled = true, enabled = emite),
        terminal = AreaTicketTerminalCapabilities(id = "t1", name = "Cremería", canIssueAreaTickets = emite),
        scaleIntegration = ScaleIntegrationSettings(entitled = false, enabled = false),
        variableWeightBarcode = VariableWeightBarcodeSettings(entitled = false, enabled = false, prefix = "20"),
    )

    @Test
    fun `las reglas de otra sucursal no entran y el importe libre nunca lo lleva`() {
        bajan(regla(), venueId = "venue-2")
        val vm = createViewModel()
        vm.addProduct(limonada)
        assertNull(vm.unico.automatico)

        bajan(regla())
        vm.addCustomAmount("Varios", 5_000)
        assertNull(vm.items.last().automatico)
        assertEquals(15_000, vm.cartState.value.totalCents)
    }

    @Test
    fun `la categoria sale de la ficha aunque el producto solo traiga la anidada`() {
        bajan(regla().copy(scope = "CATEGORY", categoryIds = listOf("bebidas")))
        val vm = createViewModel()
        vm.addProduct(limonada.copy(category = ProductCategory(id = "bebidas", name = "Bebidas")))
        vm.addProduct(Product(id = "torta", name = "Torta", priceValue = 100.0, categoryId = "cocina"))

        assertEquals(listOf(8_500, 10_000), vm.items.map { it.totalPrice })
    }

    @Test
    fun `con la categoria anidada, por los tres caminos, la cantidad sube en el mismo renglon`() {
        bajan(regla().copy(scope = "CATEGORY", categoryIds = listOf("bebidas")))
        val anidada = ProductCategory(id = "bebidas", name = "Bebidas")
        val vm = createViewModel()
        vm.addProduct(limonada.copy(category = anidada))
        vm.addProductWithModifiers(limonada.copy(category = anidada), modifiers = emptyList(), note = "sin hielo")
        vm.addProductByWeight(jamon.copy(category = anidada), 0.5)
        vm.items.forEach { vm.updateQuantity(it.id, 2) }

        assertEquals(listOf(2, 2, 1), vm.items.map { it.quantity })
        assertEquals(listOf("bebidas", "bebidas", "bebidas"), vm.items.map { it.categoryId })
        assertTrue(vm.items.all { it.automaticoVigente != null })
    }

    @Test
    fun `con una parte ya cobrada, subir la cantidad frena el cobro como sin reglas`() {
        listOf(true, false).forEach { conAutomaticos ->
            transcurrido = 0
            val vm = createViewModel(conAutomaticos)
            vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
            val id = vm.unico.id
            vm.markPendingSplitOrder("orden-1")
            assertFalse(vm.detenerCobroDeVentaCambiada())
            terminaLaHora()

            vm.updateQuantity(id, 13)
            assertEquals(13, vm.unico.quantity)
            assertTrue(vm.detenerCobroDeVentaCambiada())
            assertEquals(VENTA_A_MEDIAS_CAMBIADA, vm.avisoDeVales.value)

            // No baja de lo que traía al cobrarse la parte.
            vm.updateQuantity(id, 1)
            assertEquals(13, vm.unico.quantity)
            assertEquals(LO_QUE_FALTA_NO_SE_QUITA, vm.avisoDeVales.value)

            vm.updateQuantity(id, 2)
            assertFalse("quitando lo agregado, sigue por su saldo", vm.detenerCobroDeVentaCambiada())
        }
    }

    /** Lo que escribió en la tableta el APK de prueba que mandaba las piezas de más a otro renglón: abre igual, y desde ahí cada renglón va solo. */
    @Test
    fun `P1 un carrito guardado con las piezas aparte abre igual`() {
        bajan()
        val hora = """"automatico":{"id":"regla-1","nombre":"Hora feliz","porcentaje":20.0,"firma":"firma-1","agregadoEn":"2026-12-29T00:30:00Z"}"""
        val limonadas = """"productId":"limonada","name":"Limonada","unitPrice":10000,"catalogAt":"2026-12-29T00:00:00.000Z""""
        val guardado = """[{"id":"c1","name":"Afuera","createdAt":1798504200000,"venueId":"venue-1","items":[
            {$limonadas,"quantity":2,$hora},
            {$limonadas,"quantity":11},
            {$limonadas,"quantity":1,"note":"sin hielo",$hora,"automaticoQuitado":true}]}]"""
        val carrito = Json { ignoreUnknownKeys = true }.decodeFromString<List<SavedCart>>(guardado).single()
        val vm = createViewModel()
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(carrito))

        assertEquals(listOf(2 to 16_000, 11 to 110_000, 1 to 10_000), vm.items.map { it.quantity to it.totalPrice })
        vm.items.forEach { vm.updateQuantity(it.id, it.quantity + 1) }
        vm.volverAPonerAutomatico(vm.items.last().id)
        assertEquals(listOf(3 to 24_000, 12 to 120_000, 2 to 16_000), vm.items.map { it.quantity to it.totalPrice })
    }

    @Test
    fun `sin reglas el carrito queda igual que antes`() {
        fun recorrido(vm: CartViewModel): List<CartItem> {
            vm.addProduct(limonada)
            vm.addProduct(limonada)
            vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList(), note = "sin hielo")
            vm.addProductByWeight(jamon, 0.435)
            vm.updateQuantity(vm.items[0].id, 3)
            vm.updateQuantity(vm.items[1].id, 5)
            vm.updateQuantity(vm.items[1].id, 4)

            // Con extras, dos altas iguales son dos renglones; un producto que pide opciones, también.
            val grande = listOf(SelectedModifier("g", "Tamaño", "m", "Grande", 2_000))
            repeat(2) { vm.addProductWithModifiers(limonada, modifiers = grande) }
            vm.updateQuantity(vm.items.last().id, 2)
            repeat(2) { vm.addProduct(conOpciones) }
            vm.updateQuantity(vm.items.last().id, 2)

            // Una cortesía y un precio a mano suben en su renglón, y la siguiente pieza va aparte.
            vm.updateItemCortesia(vm.items[0].id, isCortesia = true, reason = "Demora")
            vm.updateQuantity(vm.items[0].id, 4)
            vm.addProduct(limonada)
            vm.updateItemPriceAdjustment(vm.items.last().id, 9_000)
            vm.updateQuantity(vm.items.last().id, 2)
            repeat(2) { vm.addProduct(limonada) }
            return vm.items.map { it.copy(id = "", agregadoEn = null) } // su hora la guardan todos (hz:2eb4740a:D14)
        }
        val antes = recorrido(createViewModel(conAutomaticos = false))
        assertEquals(listOf(4, 4, 1, 1, 2, 1, 2, 2, 2), antes.map { it.quantity })
        assertEquals(listOf(0, 40_000, 18_270, 12_000, 24_000, 5_000, 10_000, 18_000, 20_000), antes.map { it.totalPrice })

        listOf(null, AutomaticosGuardados("venue-1", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)).forEach {
            automaticos.value = it
            assertEquals(antes, recorrido(createViewModel()))
        }
    }
}
