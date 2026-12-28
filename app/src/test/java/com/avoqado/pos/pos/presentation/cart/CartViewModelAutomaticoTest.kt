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
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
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
import java.time.Duration

/** El descuento automático en Cobrar (hz:3d4be3d8:D3): entra al agregar, se separa al cambiar la hora y se quita con un toque. */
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

    /** Lo que pasa en otro hilo justo cuando la caja mira la hora. */
    private var alVerLaHora: () -> Unit = {}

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
        captureReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
        ponAutomaticos = PonAutomaticos(productsRepository, secureStorage, areaTicketRepository, tpvSettingsRepository).apply {
            instante = { alVerLaHora(); InstanteMonotonico("arranque-a", transcurrido) }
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

    @Test
    fun `el mas del renglon despues de la hora separa las piezas de mas`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = listOf(SelectedModifier("g", "Tamaño", "m", "Chica", 0)), note = "sin hielo")
        val id = vm.unico.id

        vm.incrementQuantity(id)
        assertEquals("en la hora sube como siempre", 3, vm.unico.quantity)

        terminaLaHora()
        vm.incrementQuantity(id)
        vm.updateQuantity(id, 5)
        assertEquals("los 3 de la hora y los de mas juntos aparte", listOf(3, 3), vm.items.map { it.quantity })
        assertEquals(listOf(25_500, 30_000), vm.items.map { it.totalPrice })
        val aparte = vm.items.last()
        assertEquals("sin hielo", aparte.itemNote)
        assertEquals("Chica", aparte.selectedModifiers.single().modifierName)
        assertNull(aparte.automatico)

        vm.incrementQuantity(aparte.id)
        assertEquals(listOf(3, 4), vm.items.map { it.quantity })
        vm.decrementQuantity(id)
        vm.updateQuantity(id, 1)
        assertEquals("bajar nunca separa ni cambia el descuento", listOf(8_500, 40_000), vm.items.map { it.totalPrice })
    }

    @Test
    fun `teclear la cantidad digito por digito deja la que se tecleo`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()

        // La casilla avisa «1», «13», «135» y a veces repite el mismo número.
        vm.abrirDetalle()
        listOf(1, 13, 135, 135).forEach { vm.teclearCantidad(id, it) }
        assertEquals("los 2 de la hora y 133 aparte", listOf(2, 133), vm.items.map { it.quantity })

        // La pistola escribió en la casilla: regresa a la cantidad que tenía al tocarla, sin dejar piezas suyas.
        vm.teclearCantidad(id, 2)
        assertEquals(2, vm.unico.quantity)
    }

    @Test
    fun `P1 teclear 13, soltar la casilla y teclear 13 otra vez deja 13 piezas`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()

        vm.abrirDetalle()
        repeat(2) {
            vm.teclearCantidad(id, 1)
            assertNull("«1» no manda nada aparte", vm.piezasAparte(id))
            vm.teclearCantidad(id, 13)
            assertEquals("11 más van aparte, a precio completo: «Hora feliz» ya no aplica.", vm.piezasAparte(id))
        }

        assertEquals(listOf(2, 11), vm.items.map { it.quantity })
    }

    @Test
    fun `al abrir otra vez el detalle, o tras otro cambio, se cuenta desde lo que ya hay`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()
        vm.abrirDetalle()
        vm.teclearCantidad(id, 5)

        vm.abrirDetalle()
        vm.teclearCantidad(id, 1)
        assertEquals("bajar ese renglon no toca las que ya iban aparte", listOf(1, 3), vm.items.map { it.quantity })

        // Entró otro producto a media captura (la pistola): lo que sigue cuenta desde la venta con él.
        vm.addProductByWeight(jamon, 0.5)
        vm.teclearCantidad(id, 2)
        assertEquals(listOf("Limonada", "Limonada", "Jamón"), vm.items.map { it.name })
        assertEquals(listOf(1, 4, 1), vm.items.map { it.quantity })
    }

    @Test
    fun `P1 un producto que entra justo al teclear no se pierde`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()
        vm.abrirDetalle()
        vm.teclearCantidad(id, 1)

        // Otro hilo lo agrega entre que se revisa la hora y se cambia la venta.
        alVerLaHora = { alVerLaHora = {}; vm.addProductByWeight(jamon, 0.5) }
        vm.teclearCantidad(id, 13)

        assertEquals(listOf("Limonada" to 1, "Jamón" to 1, "Limonada" to 12), vm.items.map { it.name to it.quantity })
    }

    @Test
    fun `el mas dice lo que fue aparte, y nada si se queda o no se puede`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val id = vm.unico.id
        vm.updateQuantity(id, 2)
        assertNull("sigue la hora", vm.piezasAparte(id))

        bajan(regla("Tarde", 20.0))
        vm.updateQuantity(id, 3)
        assertEquals("1 más va aparte, con «Tarde (20 %)».", vm.piezasAparte(id))

        vm.abrirCobro()
        vm.updateQuantity(id, 1)
        assertEquals("con el cobro abierto no se mueve", listOf(2, 1), vm.items.map { it.quantity })
        vm.cerrarCobro(null, null)
        vm.updateQuantity(id, 1)
        assertNull("se quitó la de aparte", vm.piezasAparte(id))
        assertEquals(listOf(2), vm.items.map { it.quantity })
    }

    /** Pasos del contador en el detalle: «+», «−» o el número que se teclea, dígito por dígito. */
    private fun CartViewModel.contar(id: String, pasos: String) = pasos.split(" ").forEach { paso ->
        val hay = items.first { it.id == id }.quantity
        when (paso) {
            "+" -> updateQuantity(id, hay + 1)
            "−" -> updateQuantity(id, hay - 1)
            else -> paso.indices.forEach { teclearCantidad(id, paso.take(it + 1).toInt()) }
        }
    }

    @Test
    fun `P1 el contador del detalle da siempre el total que se pidio, con hora feliz o sin reglas`() {
        listOf("+ + + 5" to 5, "13 + 13" to 13, "13 − 12" to 12, "+ + −" to 3, "13 13" to 13, "+ 1 + 4 −" to 3, "− − + 2" to 2).forEach { (pasos, total) ->
            listOf(true, false).forEach { conAutomaticos ->
                transcurrido = 0
                val vm = createViewModel(conAutomaticos)
                vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
                val id = vm.unico.id
                terminaLaHora()
                vm.abrirDetalle()
                vm.contar(id, pasos)

                val aparte = vm.items.drop(1).sumOf { it.quantity }
                assertEquals("$pasos (reglas=$conAutomaticos)", total, vm.items.sumOf { it.quantity })
                if (!conAutomaticos) assertEquals("sin reglas todo sigue en su renglón", 1, vm.items.size)
                assertEquals(pasos, aparte.takeIf { it > 0 }, vm.piezasAparte(id)?.substringBefore(" ")?.toInt())
            }
        }
    }

    @Test
    fun `P1 un toque de mas al menos no borra el producto`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val id = vm.unico.id
        terminaLaHora()
        vm.abrirDetalle()
        vm.updateQuantity(id, 2)
        // Dos toques antes de que la pantalla se vuelva a pintar: los dos mandan «uno menos que 1».
        repeat(2) { vm.updateQuantity(id, 0) }
        assertEquals(listOf(1), vm.items.map { it.quantity })
    }

    @Test
    fun `si la venta cambia por otro lado, el contador empieza de ahi y el aviso se va`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()
        vm.abrirDetalle()
        vm.updateQuantity(id, 3)
        assertNotNull(vm.piezasAparte(id))

        vm.addProductByWeight(jamon, 0.5)
        assertNull(vm.piezasAparte(id))
        vm.updateQuantity(id, 1)
        assertEquals("ya no son de este contador: baja su renglón", listOf(1, 1, 1), vm.items.map { it.quantity })

        vm.updateQuantity(id, 2)
        assertNotNull(vm.piezasAparte(id))
        vm.abrirDetalle()
        assertNull(vm.piezasAparte(id))
    }

    /** El «−» quita lo agregado después aunque el renglón ya no pueda bajar de lo que traía al cobrarse una parte. */
    @Test
    fun `con una parte ya cobrada el menos quita lo de aparte y ahi se detiene`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        vm.markPendingSplitOrder("orden-1")
        terminaLaHora()
        vm.abrirDetalle()

        vm.contar(id, "+ −")
        assertEquals(listOf(2), vm.items.map { it.quantity })
        assertFalse(vm.detenerCobroDeVentaCambiada())
        vm.contar(id, "−")
        assertEquals(listOf(2), vm.items.map { it.quantity })
        assertEquals(LO_QUE_FALTA_NO_SE_QUITA, vm.avisoDeVales.value)
    }

    @Test
    fun `con el cobro abierto teclear no cambia la venta`() {
        val vm = createViewModel()
        vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
        val id = vm.unico.id
        terminaLaHora()
        vm.teclearCantidad(id, 5)
        vm.abrirCobro()
        vm.teclearCantidad(id, 1)

        assertEquals(listOf(2, 3), vm.items.map { it.quantity })
    }

    @Test
    fun `lo separado no hereda lo que ya se mando a cocina`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val enCocina = vm.fotoDeLaVenta().let { f -> f.copy(items = f.items.map { it.copy(piezasEnCocina = 1, notaEnCocina = "fría") }) }
        vm.clearCart()
        assertTrue(vm.restaurarFoto(enCocina))

        terminaLaHora()
        vm.incrementQuantity(vm.unico.id)

        assertEquals(listOf(1, 0), vm.items.map { it.piezasEnCocina })
        assertNull(vm.items.last().notaEnCocina)
        assertEquals(1, vm.items.last().piezasPorMandar)
    }

    @Test
    fun `si la hora empieza despues, las piezas de mas llevan el descuento`() {
        val vm = createViewModel()
        terminaLaHora()
        vm.addProduct(limonada)
        transcurrido = 0
        vm.incrementQuantity(vm.unico.id)

        assertEquals(listOf(10_000, 8_500), vm.items.map { it.totalPrice })
    }

    @Test
    fun `con algo puesto a mano o por peso la cantidad sube como hoy`() {
        val vm = createViewModel()
        vm.addProduct(limonada)
        val id = vm.unico.id
        terminaLaHora()

        vm.updateItemPriceAdjustment(id, 9_000)
        vm.incrementQuantity(id)
        assertEquals(2, vm.unico.quantity)
        vm.updateItemPriceAdjustment(id, null)

        vm.updateItemCortesia(id, isCortesia = true, reason = "Demora")
        vm.updateQuantity(id, 3)
        assertEquals(3, vm.unico.quantity)
        vm.updateItemCortesia(id, isCortesia = false, reason = null)

        vm.quitarAutomatico(id)
        vm.incrementQuantity(id)
        assertEquals(4, vm.unico.quantity)

        vm.clearCart()
        vm.addProductByWeight(jamon, 0.5)
        vm.incrementQuantity(vm.unico.id)
        assertEquals(1, vm.unico.quantity)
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
        assertNotNull(cortesia)
        assertEquals("se veria en 85 y saldria en 100", cortesia, areaTicketIssueBlocker(vm.cartState.value))

        vm.quitarAutomatico(vm.unico.id)
        assertNull(areaTicketIssueBlocker(vm.cartState.value))

        // Si no rebaja nada no hay diferencia, ni un «Quitar» en pantalla con qué destrabarlo.
        vm.clearCart()
        vm.addProduct(limonada.copy(priceValue = 0.0))
        assertNotNull(vm.unico.automaticoVigente)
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
        vm.items.forEach { vm.incrementQuantity(it.id) }

        assertEquals(listOf(2, 2, 1), vm.items.map { it.quantity })
        assertEquals(listOf("bebidas", "bebidas", "bebidas"), vm.items.map { it.categoryId })
        assertTrue(vm.items.all { it.automaticoVigente != null })
    }

    @Test
    fun `con una parte ya cobrada, las piezas de mas van aparte y frenan el cobro como hoy`() {
        listOf(true, false).forEach { conAutomaticos ->
            transcurrido = 0
            val vm = createViewModel(conAutomaticos)
            vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList())
            val id = vm.unico.id
            vm.markPendingSplitOrder("orden-1")
            assertFalse(vm.detenerCobroDeVentaCambiada())
            terminaLaHora()

            vm.incrementQuantity(id)
            assertEquals(if (conAutomaticos) listOf(2, 1) else listOf(3), vm.items.map { it.quantity })
            assertTrue(vm.detenerCobroDeVentaCambiada())
            assertEquals(VENTA_A_MEDIAS_CAMBIADA, vm.avisoDeVales.value)

            // El de la venta no baja de lo que traía al cobrarse la parte, ni con «−» ni tecleando.
            val antes = vm.items
            vm.updateQuantity(id, 1)
            assertEquals(LO_QUE_FALTA_NO_SE_QUITA, vm.avisoDeVales.value)
            vm.abrirDetalle()
            vm.teclearCantidad(id, 1)
            assertEquals(antes, vm.items)

            vm.teclearCantidad(id, 13)
            assertEquals(if (conAutomaticos) listOf(2, 12) else listOf(13), vm.items.map { it.quantity })
            assertTrue(vm.detenerCobroDeVentaCambiada())

            // Quitando lo agregado, la venta sigue por su saldo.
            if (conAutomaticos) assertTrue(vm.quitarPorElCajero(vm.items.last().id)) else vm.updateQuantity(id, 2)
            assertFalse(vm.detenerCobroDeVentaCambiada())
        }
    }

    @Test
    fun `sin reglas el carrito queda igual que antes`() {
        fun recorrido(vm: CartViewModel): List<CartItem> {
            vm.addProduct(limonada)
            vm.addProduct(limonada)
            vm.addProductWithModifiers(limonada, quantity = 2, modifiers = emptyList(), note = "sin hielo")
            vm.addProductByWeight(jamon, 0.435)
            vm.incrementQuantity(vm.items[0].id)
            vm.updateQuantity(vm.items[1].id, 5)
            vm.decrementQuantity(vm.items[1].id)

            // Con extras, dos altas iguales son dos renglones; un producto que pide opciones, también.
            val grande = listOf(SelectedModifier("g", "Tamaño", "m", "Grande", 2_000))
            repeat(2) { vm.addProductWithModifiers(limonada, modifiers = grande) }
            vm.incrementQuantity(vm.items.last().id)
            repeat(2) { vm.addProduct(conOpciones) }
            vm.incrementQuantity(vm.items.last().id)

            // Una cortesía y un precio a mano suben en su renglón, y la siguiente pieza va aparte.
            vm.updateItemCortesia(vm.items[0].id, isCortesia = true, reason = "Demora")
            vm.incrementQuantity(vm.items[0].id)
            vm.addProduct(limonada)
            vm.updateItemPriceAdjustment(vm.items.last().id, 9_000)
            vm.updateQuantity(vm.items.last().id, 2)
            repeat(2) { vm.addProduct(limonada) }
            return vm.items.map { it.copy(id = "") }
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
