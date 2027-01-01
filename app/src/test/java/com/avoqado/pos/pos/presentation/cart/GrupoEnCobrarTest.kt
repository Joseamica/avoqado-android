package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.DescuentoDelCliente
import com.avoqado.pos.customers.data.model.GrupoDelCliente
import com.avoqado.pos.giftcards.domain.FotoDeLaVenta
import com.avoqado.pos.loyalty.data.WalletScanResponse
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.PromotionGroup
import com.avoqado.pos.pos.data.model.PromotionOption
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.UpsellRule
import com.avoqado.pos.pos.domain.CounterUpsellAcceptor
import com.avoqado.pos.pos.domain.resolveUpsellSuggestions
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba.Companion.AGREGADO
import com.avoqado.pos.tables.presentation.VentaQueVuelve
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.LocalDateTime

/**
 * 🔴 DINERO. El descuento de un grupo de clientes en Cobrar (hz:2eb4740a:D14): al elegir, cambiar o quitar al cliente, cada producto vuelve a
 * decidir el suyo; con una parte cobrada, con el cobro abierto o en una venta que regresa, nada se mueve. Qué le toca a cada renglón lo
 * prueba `AlCambiarDeClienteTest`; aquí, cuándo se decide y con qué grupo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GrupoEnCobrarTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val disco = PrefsDeDosCapas()
    private val mesa = TableSession()

    private fun deGrupo(id: String, grupo: String, porcentaje: Double? = null, montoCents: Int? = null) = ReglaAutomatica(
        id = id, name = id, porcentaje = porcentaje, montoCents = montoCents, customerGroupId = grupo, requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-$id",
    )

    /** De 18:00 a 19:59, 20 % a todos. A toda hora, 30 % (y otra de $2) al grupo A, y 10 % al B. Al empezar son las 18:30. */
    private val caja = HoraFelizDePrueba(
        reglas = listOf(
            ReglaAutomatica(id = "hora", name = "Hora feliz", value = 20.0, scope = "ITEM", timeFrom = "18:00", timeUntil = "19:59", firma = "firma-hora"),
            deGrupo("socias", "grupo-a", porcentaje = 30.0),
            deGrupo("socias-2", "grupo-a", montoCents = 200),
            deGrupo("vecinos", "grupo-b", porcentaje = 10.0),
        ),
    )

    /** El dueño las borró todas. */
    private val sinReglas = HoraFelizDePrueba(reglas = emptyList())

    private val cafe = Product(id = "cafe", name = "Café", priceValue = 50.0)
    private val jamon = Product(id = "jamon", name = "Jamón", priceValue = 100.0, soldByWeight = true, unit = "KILOGRAM")

    private val lupita = Customer(id = "c-lupita", firstName = "Lupita", customerGroup = GrupoDelCliente("grupo-a", "Socias"))
    private val ana = lupita.copy(id = "c-ana", firstName = "Ana")
    private val beto = Customer(id = "c-beto", firstName = "Beto", customerGroup = GrupoDelCliente("grupo-b", "Vecinos"))

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { areaTicketRepository.session.checkout } returns MutableStateFlow(null)
        every { areaTicketRepository.session.ventaDuena } returns null
        every { areaTicketRepository.session.current() } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.venueTimezone } returns "America/Mexico_City"
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
    }

    private fun carrito(caja: HoraFelizDePrueba = this.caja, copias: SavedCartsRepository = SavedCartsRepository(disco.context)) = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = mockk<DiscountsRepository>(relaxed = true).also { every { it.discounts } returns MutableStateFlow<List<Discount>>(emptyList()) },
        savedCartsRepository = copias,
        authRepository = mockk<AuthRepository>(relaxed = true).also { every { it.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1) },
        secureStorage = secureStorage,
        activeCartState = mockk(relaxed = true),
        orderRepository = mockk(relaxed = true),
        staffRepository = mockk<StaffRepository>(relaxed = true).also { coEvery { it.getActiveStaff() } returns Result.success(emptyList()) },
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = mesa,
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
        ponAutomaticos = caja.pon,
    )

    private val CartViewModel.items: List<CartItem> get() = cartState.value.items
    private val CartViewModel.precios: List<Int> get() = items.map { it.totalPrice }

    /** Un café de $50 en la hora feliz ($40) y otro ya pasada ($50). */
    private fun CartViewModel.conDosCafes() = apply {
        addProduct(cafe)
        caja.termina()
        addProduct(cafe)
        assertEquals(listOf(4_000, 5_000), precios)
    }

    // MARK: - Elegir, cambiar y quitar

    @Test
    fun `P1 elegir a Lupita deja los dos cafes en 70, y al quitarla cada uno vuelve al suyo`() {
        val vm = carrito().conDosCafes()

        vm.setSelectedCustomer(lupita)
        assertEquals(listOf(3_500, 3_500), vm.precios)
        assertEquals(7_000, vm.cartState.value.totalCents)

        vm.setSelectedCustomer(null)
        assertEquals(listOf(4_000, 5_000), vm.precios)
    }

    @Test
    fun `P1 otra persona del mismo grupo no toca nada, ni el que se quito a mano`() {
        val vm = carrito().conDosCafes()
        vm.setSelectedCustomer(lupita)
        vm.quitarAutomatico(vm.items.last().id)
        val antes = vm.items
        assertEquals(listOf(3_500, 5_000), vm.precios)

        vm.setSelectedCustomer(ana)
        assertEquals("c-ana", vm.selectedCustomer.value?.id)
        assertEquals(antes, vm.items)
    }

    @Test
    fun `P1 lo que se agrega con ella ya elegida entra con el suyo, al tocarlo, con su ficha y por peso`() {
        val vm = carrito()
        vm.setSelectedCustomer(lupita)
        assertEquals("lo que enseñan la ficha y la ventana de peso", "socias", vm.automaticoDe(cafe)?.id)

        vm.addProduct(cafe)
        vm.addProductWithModifiers(cafe, quantity = 2, modifiers = emptyList())
        vm.addProductByWeight(jamon, 0.5)
        assertEquals(listOf(3_500, 7_000, 3_500), vm.precios)
        assertEquals(listOf("socias", "socias", "socias"), vm.items.map { it.nombreDelDescuento })
    }

    @Test
    fun `P1 la misma persona vuelve con otro grupo o ya sin el, y se decide otra vez`() {
        val vm = carrito().conDosCafes()
        vm.setSelectedCustomer(lupita)

        vm.setSelectedCustomer(lupita.copy(customerGroup = beto.customerGroup))
        assertEquals("el primero, su hora feliz; el otro, el del grupo nuevo", listOf(4_000, 4_500), vm.precios)

        vm.setSelectedCustomer(lupita.copy(customerGroup = null))
        assertEquals(listOf(4_000, 5_000), vm.precios)
    }

    /** La hora de cada uno es la de cuando se agregó, no la de cuando se elige al cliente. */
    @Test
    fun `P1 con cortesia o precio a mano se decide por debajo, y al deshacerlo sale el que le toca a ella`() {
        val vm = carrito().conDosCafes()
        val (primero, segundo) = vm.items.map { it.id }
        vm.updateItemCortesia(primero, isCortesia = true, reason = "Demora")
        vm.updateItemPriceAdjustment(segundo, 4_800)

        vm.setSelectedCustomer(lupita)
        assertEquals("lo puesto a mano manda", listOf(0, 4_800), vm.precios)

        vm.updateItemCortesia(primero, isCortesia = false, reason = null)
        vm.updateItemPriceAdjustment(segundo, null)
        assertEquals(listOf(3_500, 3_500), vm.precios)
    }

    @Test
    fun `P1 se suma con el descuento propio de la clienta, que va sobre lo que queda`() {
        val vm = carrito()
        vm.addProduct(cafe)
        vm.setSelectedCustomer(lupita.copy(descuentoDelCliente = DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 10.0)))

        assertEquals(listOf(3_500), vm.precios)
        assertEquals(350, vm.cartState.value.orderDiscountCents)
        assertEquals(3_150, vm.cartState.value.totalCents)
    }

    // MARK: - La tarjeta escaneada

    private val lector = Json { ignoreUnknownKeys = true }
    private fun ficha(json: String) = lector
        .decodeFromString<WalletScanResponse>("""{"found":true,"customer":{"id":"c-lupita","firstName":"Lupita","lastName":null},"ficha":$json}""").ficha!!

    @Test
    fun `P1 la tarjeta que no trae el grupo no se lo quita a la misma clienta, y a otra no se lo hereda`() {
        val sinLeer = ficha("""{"descuentoDelCliente":null}""")
        val vm = carrito().conDosCafes()
        vm.setSelectedCustomer(lupita)

        vm.setSelectedCustomerConSuFicha("c-lupita", "Lupita", sinLeer)
        assertEquals(listOf(3_500, 3_500), vm.precios)
        vm.setSelectedCustomer("c-lupita", "Lupita") // sin ficha
        assertEquals(listOf(3_500, 3_500), vm.precios)

        vm.setSelectedCustomerConSuFicha("c-otra", "Otra", sinLeer)
        assertNull(vm.selectedCustomer.value?.grupoId)
        assertEquals(listOf(4_000, 5_000), vm.precios)

        vm.setSelectedCustomer(lupita)
        vm.setSelectedCustomer("c-otra", "Otra") // sin ficha
        assertEquals(listOf(4_000, 5_000), vm.precios)
    }

    @Test
    fun `P1 la tarjeta que dice el grupo manda, tambien si ya no tiene`() {
        val vm = carrito().conDosCafes()

        vm.setSelectedCustomerConSuFicha("c-lupita", "Lupita", ficha("""{"descuentoDelCliente":null,"customerGroup":{"id":"grupo-a","name":"Socias"}}"""))
        assertEquals(listOf(3_500, 3_500), vm.precios)

        vm.setSelectedCustomerConSuFicha("c-lupita", "Lupita", ficha("""{"descuentoDelCliente":null,"customerGroup":null}"""))
        assertEquals(listOf(4_000, 5_000), vm.precios)
    }

    // MARK: - Lo que no se mueve

    @Test
    fun `P1 con una parte cobrada, cambiar o quitar al cliente no mueve ningun precio`() {
        val vm = carrito().conDosCafes()
        vm.markPendingSplitOrder("orden-1")
        vm.setSelectedCustomer(lupita)
        assertEquals("elegirla no baja lo que ya se empezó a cobrar", listOf(4_000, 5_000), vm.precios)

        vm.markPendingSplitOrder(null)
        vm.setSelectedCustomer(null)
        vm.setSelectedCustomer(lupita)
        vm.markPendingSplitOrder("orden-1")
        vm.setSelectedCustomer(null)
        assertEquals("ni quitarla lo sube", listOf(3_500, 3_500), vm.precios)
    }

    @Test
    fun `P1 con el cobro abierto ni el cliente ni los precios cambian`() {
        val vm = carrito().conDosCafes()
        vm.setSelectedCustomer(lupita)
        vm.abrirCobro()

        vm.setSelectedCustomer(null)
        assertEquals("c-lupita", vm.selectedCustomer.value?.id)
        assertEquals(listOf(3_500, 3_500), vm.precios)
    }

    @Test
    fun `cobrando la cuenta de una mesa no se decide aqui`() {
        val vm = carrito().conDosCafes()
        mesa.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 9_000, TableSession.Mode.PAYING))

        vm.setSelectedCustomer(lupita)
        assertEquals(listOf(4_000, 5_000), vm.precios)
    }

    // MARK: - Restaurar no decide nada

    /** Lupita elegida; al café se le quitó la hora feliz antes de elegirla. */
    private fun CartViewModel.ventaDeLupita() = apply {
        addProduct(cafe)
        quitarAutomatico(items.single().id)
        setSelectedCustomer(lupita)
        addProductByWeight(jamon, 0.5)
        assertEquals(listOf(3_500, 3_500), precios)
        assertEquals(setOf("hora"), items.first().automaticosQuitados)
    }

    /** Lo que decide el descuento de cada renglón; los ids se estrenan al restaurar. */
    private fun decidido(items: List<CartItem>) = items.map { listOf(it.automatico, it.automaticoQuitado, it.agregadoEn, it.automaticosQuitados) }

    @Test
    fun `P1 un carrito guardado vuelve tras cerrar la app como lo vio la clienta, aunque el dueno ya borro la regla`() {
        val vm = carrito().ventaDeLupita()
        val antes = vm.items
        assertTrue(vm.saveCurrentCart("Afuera"))

        fun restaurado(reglas: HoraFelizDePrueba) = SavedCartsRepository(disco.reiniciarProceso().context).let { copias ->
            carrito(reglas, copias).also { assertEquals(Restauracion.Hecha, it.restoreSavedCart(copias.savedCarts.value.single())) }
        }
        val otroDia = restaurado(sinReglas)
        assertEquals(decidido(antes), decidido(otroDia.items))
        assertEquals(7_000, otroDia.cartState.value.totalCents)

        val conReglas = restaurado(caja)
        conReglas.addProduct(cafe)
        assertEquals("lo que se agrega después también es de ella", 10_500, conReglas.cartState.value.totalCents)
        val juntos = conReglas.items
        conReglas.setSelectedCustomer(ana)
        assertEquals("y otra de su grupo no mueve nada", juntos, conReglas.items)
    }

    @Test
    fun `P1 un carrito guardado por la version anterior ni gana ni pierde descuentos al abrirlo`() {
        val viejo = Json.decodeFromString<SavedCart>(
            """{"id":"viejo","name":"Afuera","attachedCustomerId":"c-lupita","attachedCustomerName":"Lupita","items":[
                {"productId":"cafe","name":"Café","unitPrice":5000,"quantity":1,
                 "automatico":{"id":"hora","nombre":"Hora feliz","porcentaje":20.0,"firma":"firma-hora","agregadoEn":"$AGREGADO"}},
                {"productId":"cafe","name":"Café","unitPrice":5000,"quantity":1}]}""",
        )
        caja.termina()
        val vm = carrito()
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(viejo))
        assertEquals(listOf(4_000, 5_000), vm.precios)
        assertEquals("c-lupita" to null, vm.selectedCustomer.value?.let { it.id to it.grupoId })

        vm.setSelectedCustomer(lupita)
        assertEquals("al elegirla otra vez ya se sabe su grupo", listOf(3_500, 3_500), vm.precios)
        vm.setSelectedCustomer(null)
        assertEquals("sin hora guardada, la de su descuento", listOf(4_000, 5_000), vm.precios)
    }

    @Test
    fun `P1 la venta que regresa del cobro vuelve igual, y lo que se agrega despues tambien es de ella`() {
        val vm = carrito().ventaDeLupita()
        val foto = Json.decodeFromString(FotoDeLaVenta.serializer(), Json.encodeToString(FotoDeLaVenta.serializer(), vm.fotoDeLaVenta()))

        val otroDia = carrito(sinReglas)
        assertTrue(otroDia.restaurarFoto(foto))
        assertEquals(vm.items, otroDia.items)

        val conReglas = carrito()
        assertTrue(conReglas.restaurarFoto(foto))
        conReglas.addProduct(cafe)
        assertEquals(10_500, conReglas.cartState.value.totalCents)
    }

    /** hz:2eb4740a:D14: no basta con borrarlas, ahí volver a decidir da lo mismo: aquí el dueño también subió el suyo y prendió otro. */
    @Test
    fun `P1 el dueno cambio las reglas y el carrito guardado vuelve como lo vio la clienta`() {
        val vm = carrito(HoraFelizDePrueba(reglas = VentaQueVuelve.ANTES)).also(VentaQueVuelve::armar)
        assertEquals(VentaQueVuelve.COMO_LA_VIO, VentaQueVuelve.vista(vm))
        val antes = decidido(vm.items)
        assertTrue(vm.saveCurrentCart("Afuera"))

        listOf(VentaQueVuelve.SUBIERON, VentaQueVuelve.APAGADAS).forEach { reglas ->
            val copias = SavedCartsRepository(disco.reiniciarProceso().context)
            val otroDia = carrito(HoraFelizDePrueba(reglas = reglas), copias)
            assertEquals(Restauracion.Hecha, otroDia.restoreSavedCart(copias.savedCarts.value.single()))
            assertEquals(VentaQueVuelve.COMO_LA_VIO, VentaQueVuelve.vista(otroDia))
            assertEquals(antes, decidido(otroDia.items))
        }
    }

    @Test
    fun `P1 el dueno cambio las reglas y la foto del cobro vuelve como la vio la clienta`() {
        val vm = carrito(HoraFelizDePrueba(reglas = VentaQueVuelve.ANTES)).also(VentaQueVuelve::armar)
        val foto = Json.encodeToString(FotoDeLaVenta.serializer(), vm.fotoDeLaVenta())

        listOf(VentaQueVuelve.SUBIERON, VentaQueVuelve.APAGADAS).forEach { reglas ->
            val otroDia = carrito(HoraFelizDePrueba(reglas = reglas))
            assertTrue(otroDia.restaurarFoto(Json.decodeFromString(FotoDeLaVenta.serializer(), foto)))
            assertEquals(VentaQueVuelve.COMO_LA_VIO, VentaQueVuelve.vista(otroDia))
            assertEquals(vm.items, otroDia.items)
        }
    }

    // MARK: - Cuándo se agregó

    private val dosPorUno = Promotion(
        id = "2x1", name = "2x1", pricingMode = "PER_UNIT",
        groups = listOf(
            PromotionGroup(
                id = "g", name = "Cerveza",
                options = listOf(PromotionOption(id = "o", productId = "cerveza", quantity = 2, chargedQuantity = 1, productName = "Cerveza", productPriceCents = 5_000)),
            ),
        ),
    )

    @Test
    fun `P1 todo producto guarda cuando se agrego, lleve o no descuento, y lo que no es producto no`() {
        val vm = carrito().conDosCafes()
        vm.addProductWithModifiers(cafe, modifiers = emptyList(), note = "Sin azúcar")
        vm.addProductByWeight(jamon, 0.5)
        val alas830 = "2026-12-29T02:30:00Z"
        assertEquals(listOf(AGREGADO, alas830, alas830, alas830), vm.items.map { it.agregadoEn })

        vm.addCustomAmount("Envío", 1_000)
        vm.addCreditPack(CreditPack(id = "pack", name = "Clases", price = 100.0))
        assertTrue(vm.aplicarPromocion(dosPorUno))
        assertEquals(listOf(null, null, null), vm.items.drop(4).map { it.agregadoEn })

        assertEquals("sin ninguna regla en el catálogo también", AGREGADO, carrito(sinReglas).apply { addProduct(cafe) }.items.single().agregadoEn)
    }

    /** Abrió la ficha a las 18:30 y agregó a las 20:30: el precio que leyó es el de las 18:30, y a ésa se vuelve a decidir. */
    @Test
    fun `P1 con la ficha abierta desde antes, la hora es la del precio que se leyo`() {
        val vm = carrito()
        val visto = vm.automaticoDe(cafe)
        caja.termina()
        vm.addProductWithModifiers(cafe, modifiers = emptyList(), automatico = visto)
        assertEquals(AGREGADO, vm.items.single().agregadoEn)

        vm.setSelectedCustomer(lupita)
        vm.setSelectedCustomer(null)
        assertEquals(listOf(4_000), vm.precios)
    }

    // MARK: - La sugerencia

    @Test
    fun `P1 una sugerencia ofrecida antes de cambiar de cliente entra con el descuento de quien esta`() = runBlocking {
        val catalogo = mapOf("cafe" to cafe.copy(upsellEnabled = true))
        listOf(
            Triple(null, lupita, 3_500),
            Triple(lupita, null, 5_000),
            Triple(lupita, ana, 3_500),
            Triple(beto, beto, 4_000), // su hora feliz ya pasó, pero es el precio que se leyó
        ).forEach { (alOfrecer, alAceptar, entra) ->
            caja.empieza()
            val vm = carrito()
            fun elegir(quien: Customer?) = if (quien != null) vm.setSelectedCustomer(quien) else vm.setSelectedCustomer(null)
            elegir(alOfrecer)
            val tarjeta = resolveUpsellSuggestions(
                listOf(UpsellRule(id = "r", suggestedProductId = "cafe")), emptySet(), emptySet(), catalogo, LocalDateTime.of(2026, 12, 28, 18, 30),
                automaticoDe = vm::automaticoDe,
            ).single().copy(grupoConQueSeArmo = vm.selectedCustomer.value?.grupoId)

            caja.termina()
            elegir(alAceptar)
            CounterUpsellAcceptor(vm).accept(listOf(tarjeta), catalogo)
            assertEquals("${alOfrecer?.id} -> ${alAceptar?.id}", listOf(entra), vm.precios)
        }
    }
}
