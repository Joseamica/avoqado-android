package com.avoqado.pos.pos.presentation.cart

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.CortesiaPersistida
import com.avoqado.pos.payment.data.detalleDePagarDespues
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PayLaterRow
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Tarjeta de sellos fase 2 (hz:ca384958:D3): «Agregar …», «Usar sin …» y el combo sólo al cobrar, en el carrito. */
@OptIn(ExperimentalCoroutinesApi::class)
class CombosEnElCarritoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val vales = mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed = true)
    private val disco = PrefsEnMemoria()
    private val copias = PrefsEnMemoria()
    private val guardados by lazy { SavedCartsRepository(copias.context) }
    private val fila by lazy {
        PayLaterQueue(disco.context, ordenes, secureStorage, guardados, mockk(relaxed = true)).apply { io = Dispatchers.Unconfined }
    }

    private val gel = Product(id = "p-gel", name = "Gel", priceValue = 80.0, categoryId = "c-pelo")
    private val limonada = Product(id = "p-limonada", name = "Limonada", priceValue = 35.0, categoryId = "c-bebidas")
    private val pan = Product(id = "p-pan", name = "Pan", priceValue = 100.0, categoryId = "c-pan")
    private val limonadaPorPeso = Product(id = "p-granel", name = "Granel", priceValue = 35.0, categoryId = "c-bebidas", soldByWeight = true)
    private val inactiva = Product(id = "p-inactiva", name = "Agotada", priceValue = 35.0, categoryId = "c-bebidas", active = false)

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow(listOf(gel, limonada, pan, limonadaPorPeso, inactiva))
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-1"
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
    }

    private fun createViewModel(copiasGuardadas: SavedCartsRepository = guardados, cola: PayLaterQueue = fila,
        repository: OrderRepository = ordenes): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = copiasGuardadas,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = repository,
        staffRepository = staffRepository,
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        captureReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = vales,
        walletScanRepository = mockk(relaxed = true),
        payLaterQueue = cola,
    )

    private val enviados = mutableListOf<String>()

    private fun parte(id: String, nombre: String) = com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = id, nombre = nombre)
    private val gelYLimonada = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "2026-12-01T10:00:00.000Z",
        partes = listOf(parte("p-gel", "Gel"), parte("p-limonada", "Limonada")),
    )

    /** Gel + Pan con el combo Gel y Limonada: falta la Limonada. */
    private fun conSoloElGel(): CartViewModel = createViewModel().also { vm ->
        vm.addProduct(gel)
        vm.addProduct(pan)
        vm.setPendingStampReward(gelYLimonada)
    }

    @Test
    fun `con solo el Gel la fila ofrece Agregar Limonada y Usar sin Limonada`() {
        val vm = conSoloElGel()
        val s = vm.cartState.value
        assertFalse(s.premioAplica)
        assertEquals(listOf("p-limonada"), s.partesQueFaltan.map { it.productId })
        assertEquals(limonada, vm.productoParaAgregar(s.partesQueFaltan.single(), null))
        assertEquals(listOf(1), s.partesQueSePuedenDejar)
        assertNotNull(vm.prepararUsarSin())
    }

    @Test
    fun `un producto fuera del menu del aparato, por peso o inactivo no ofrece Agregar`() {
        val vm = conSoloElGel()
        assertNull(vm.productoParaAgregar(parte("p-limonada", "Limonada"), setOf("c-pelo")))
        assertNull(vm.productoParaAgregar(parte("p-granel", "Granel"), null))
        assertNull(vm.productoParaAgregar(parte("p-inactiva", "Agotada"), null))
        assertNull(vm.productoParaAgregar(parte("p-no-existe", "Otra"), null))
        assertNull(vm.productoParaAgregar(com.avoqado.pos.loyalty.data.ParteDelPremio("CATEGORIA", categoryId = "c-bebidas", nombre = "Bebida"), null))
    }

    @Test
    fun `Usar sin Limonada confirmado deja premioAplica, estima solo el Gel y manda la parte que se salta`() {
        val vm = conSoloElGel()
        val huella = com.avoqado.pos.loyalty.data.huellaDeLaCuenta(vm.cartState.value.items, vm.cartState.value.baseDelPremioCents)
        val c = requireNotNull(vm.prepararUsarSin())
        assertEquals(8000, c.montoCents)
        assertTrue(c.pregunta.contains("Limonada"))
        assertEquals("Codex r1 #7: el botón nombra la parte", "Usar sin Limonada", c.boton)

        assertTrue(vm.usarSinLoQueFalta(c))

        val s = vm.cartState.value
        assertTrue(s.premioAplica)
        assertTrue(s.comboQueAplica)
        assertEquals(8000, s.stampRewardCents)
        assertNotNull(s.textoSinPartes)
        assertEquals(huella, com.avoqado.pos.loyalty.data.huellaDeLaCuenta(s.items, s.baseDelPremioCents))
        assertEquals(
            listOf(com.avoqado.pos.loyalty.data.ParteQueSeSalta(productId = "p-limonada")),
            com.avoqado.pos.loyalty.data.partesQueSeSaltan(s.pendingStampReward, s.items),
        )
    }

    /**
     * Codex r2 #4 (hz:ca384958:D3): confirmado a $80, otro artículo de la parte «Pelo» sube lo que se regala a $100. La caja no cobra con
     * un importe que la ventana no enseñó: la elección se borra y la fila vuelve a ofrecer «Agrega …/Usar sin …».
     */
    @Test
    fun `Codex r2 4 - si cambia el importe confirmado la eleccion Usar sin se borra`() {
        val cera = Product(id = "p-cera", name = "Cera", priceValue = 100.0, categoryId = "c-pelo")
        val pelo = com.avoqado.pos.loyalty.data.ParteDelPremio("CATEGORIA", categoryId = "c-pelo", nombre = "Pelo", productIds = listOf("p-gel", "p-cera"))
        val vm = createViewModel().also { vm ->
            vm.addProduct(gel)
            vm.addProduct(pan)
            vm.setPendingStampReward(gelYLimonada.copy(partes = listOf(pelo, parte("p-limonada", "Limonada"))))
        }
        val c = requireNotNull(vm.prepararUsarSin())
        assertEquals(8000, c.montoCents)
        assertTrue(vm.usarSinLoQueFalta(c))
        assertEquals(8000, vm.cartState.value.stampRewardCents)

        vm.addProduct(cera)

        val s = vm.cartState.value
        assertTrue("la elección se borró", s.pendingStampReward!!.sinPartes.isEmpty())
        assertFalse(s.premioAplica)
        assertEquals(listOf(1), s.partesQueSePuedenDejar)
        assertEquals(10000, requireNotNull(vm.prepararUsarSin()).montoCents)
    }

    /**
     * Codex r3 #2: confirmado con un Gel de $80, se cambia por OTRO Gel de $80 (mismo precio): la mercancía que cubría la elección ya
     * no es la misma. La elección se borra y hay que volver a preguntar.
     */
    @Test
    fun `Codex r3 2 - cambiar el producto por otro del mismo precio borra la eleccion Usar sin`() {
        val gelB = Product(id = "p-gel-b", name = "Gel B", priceValue = 80.0, categoryId = "c-pelo")
        val pelo = com.avoqado.pos.loyalty.data.ParteDelPremio("CATEGORIA", categoryId = "c-pelo", nombre = "Pelo", productIds = listOf("p-gel", "p-gel-b"))
        val vm = createViewModel().also { vm ->
            vm.addProduct(gel)
            vm.addProduct(pan)
            vm.setPendingStampReward(gelYLimonada.copy(partes = listOf(pelo, parte("p-limonada", "Limonada"))))
        }
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))
        val lineaA = vm.cartState.value.items.first { (it.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId == "p-gel" }.id

        vm.addProduct(gelB)
        vm.removeItem(lineaA)

        val s = vm.cartState.value
        assertEquals(8000, com.avoqado.pos.loyalty.data.premioEstimadoCents(s.pendingStampReward!!.copy(sinPartes = listOf(1)), s.items, s.baseDelPremioCents))
        assertTrue("la elección se borró", s.pendingStampReward!!.sinPartes.isEmpty())
        assertFalse(s.premioAplica)
    }

    /** Codex r3 #4 (promesa: «Dividir» en gris con su motivo): el menú «Opciones de sección» enseña «Dividir cuenta» apagado con el texto fijo. */
    @Test
    fun `Codex r3 4 - con un combo Dividir cuenta sale en gris con su motivo`() {
        val vm = conSoloElGel()
        assertNull(motivoSinDividir(vm.cartState.value))
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))
        assertEquals(com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO, motivoSinDividir(vm.cartState.value))
        var d: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var panel: java.io.File? = null
        while (d != null && panel == null) {
            panel = java.io.File(d, "app/src/main/java/com/avoqado/pos/pos/presentation/cart/CartPanelView.kt").takeIf { it.exists() }
            d = d.parentFile
        }
        val fuente = requireNotNull(panel).readText()
        assertTrue(fuente.contains("enabled = motivoSinDividir(cartState) == null"))
    }

    @Test
    fun `confirmar cuando la cuenta ya cambio no aplica`() {
        val vm = conSoloElGel()
        val c = requireNotNull(vm.prepararUsarSin())
        vm.addProduct(pan) // otro pan: cambia el importe de la cuenta, no el de la elección
        vm.addProduct(limonada) // ya no falta nada
        assertFalse(vm.usarSinLoQueFalta(c))
        assertTrue(vm.cartState.value.pendingStampReward!!.sinPartes.isEmpty())
        assertFalse(vm.usarSinLoQueFalta(c.copy(identidadDeVenta = "otra")))
    }

    @Test
    fun `agregar la Limonada despues regala las dos y borra la eleccion`() {
        val vm = conSoloElGel()
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))

        vm.addProduct(limonada)

        val s = vm.cartState.value
        assertTrue("la elección ya no es vigente: se BORRA", s.pendingStampReward!!.sinPartes.isEmpty())
        assertEquals(11500, s.stampRewardCents)
        assertNull(s.textoSinPartes)

        // Codex r4 #2: quitar la Limonada no devuelve la elección borrada: se vuelve a preguntar.
        vm.removeItem(s.items.first { (it.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId == "p-limonada" }.id)
        val sinElla = vm.cartState.value
        assertTrue(sinElla.pendingStampReward!!.sinPartes.isEmpty())
        assertFalse(sinElla.premioAplica)
        assertEquals(listOf(1), sinElla.partesQueSePuedenDejar)
    }

    /**
     * Codex r4 #2: «Usar sin Limonada» confirmado, luego un vale (el premio deja de aplicar) y luego se quita el vale. La venta dejó de
     * cumplir lo que se confirmó: la elección se borra en ese momento y, al quitar el vale, la fila vuelve a preguntar. [normalizarEleccion]
     * es el punto único por el que pasa cada escritura del carrito (agregar y quitar el vale incluidos).
     */
    @Test
    fun `Codex r4 2 - Usar sin confirmado, un vale y quitar el vale - vuelve a preguntar`() {
        val vm = conSoloElGel()
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))
        val confirmado = vm.cartState.value
        assertTrue(confirmado.premioAplica)
        assertTrue("la huella cubre también los renglones que no son producto",
            com.avoqado.pos.loyalty.data.mercanciaDeLaCuenta(confirmado.items) != com.avoqado.pos.loyalty.data.mercanciaDeLaCuenta(confirmado.items + vale))

        val conVale = normalizarEleccion(confirmado.copy(items = confirmado.items + vale))
        assertTrue("el premio dejó de aplicar: la elección se borra", conVale.pendingStampReward!!.sinPartes.isEmpty())

        val sinVale = normalizarEleccion(conVale.copy(items = confirmado.items))
        assertTrue("no revive al quitar el vale", sinVale.pendingStampReward!!.sinPartes.isEmpty())
        assertFalse(sinVale.premioAplica)
        assertEquals(listOf(1), sinVale.partesQueSePuedenDejar)
    }

    // MARK: - Codex r5 #2 (hz:ca384958:D3): «Usar sin …» vale sólo para la venta EXACTA que vio el cliente

    private fun usarSinConfirmado(vm: CartViewModel = conSoloElGel()): CartViewModel = vm.also {
        assertTrue(it.usarSinLoQueFalta(requireNotNull(it.prepararUsarSin())))
        assertEquals(listOf(1), it.cartState.value.pendingStampReward!!.sinPartes)
    }

    private fun lineaDe(vm: CartViewModel, productId: String) =
        vm.cartState.value.items.first { (it.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId == productId }

    private fun borrada(s: CartState) = assertTrue("la elección se borró", s.pendingStampReward!!.sinPartes.isEmpty())

    @Test
    fun `Codex r5 2 - precio a mano en otro renglon borra la eleccion`() {
        val vm = usarSinConfirmado()
        vm.updateItemPriceAdjustment(lineaDe(vm, "p-pan").id, 9000)
        borrada(vm.cartState.value)
        assertFalse(vm.cartState.value.premioAplica)
    }

    @Test
    fun `Codex r5 2 - descuento de cuenta en porcentaje o en pesos borra la eleccion`() {
        val confirmado = usarSinConfirmado().cartState.value
        borrada(normalizarEleccion(confirmado.copy(orderDiscount = Discount(id = "d-10", name = "10 %", value = 10.0, type = "PERCENTAGE"))))
        borrada(normalizarEleccion(confirmado.copy(orderDiscount = Discount(id = "d-20", name = "$20", value = 20.0, type = "FIXED"))))
        // Uno que todavía no rebaja nada (bajo su compra mínima) también es otra venta.
        borrada(normalizarEleccion(confirmado.copy(orderDiscount = Discount(id = "d-min", name = "10 %", value = 10.0, minPurchaseAmount = 9999.0))))
    }

    @Test
    fun `Codex r5 2 - poner y quitar un cupon borra la eleccion`() {
        val cupon = Discount(id = "cup-1", name = "Cupón", value = 10.0, type = "PERCENTAGE", couponCode = "HOLA")
        val vm = usarSinConfirmado()
        vm.applyOrderDiscount(cupon)
        assertEquals("HOLA", vm.cartState.value.couponCode)
        borrada(vm.cartState.value)

        val conCupon = usarSinConfirmado(createViewModel().also {
            it.addProduct(gel)
            it.addProduct(pan)
            it.applyOrderDiscount(cupon)
            it.setPendingStampReward(gelYLimonada)
        })
        conCupon.applyOrderDiscount(null)
        borrada(conCupon.cartState.value)
    }

    @Test
    fun `Codex r5 2 - un modificador, aunque no cueste, borra la eleccion`() {
        val confirmado = usarSinConfirmado().cartState.value
        val extra = com.avoqado.pos.pos.data.model.SelectedModifier("g-1", "Aroma", "m-menta", "Menta", priceInCents = 0)
        val conModificador = confirmado.copy(items = confirmado.items.map {
            if ((it.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId == "p-gel") it.copy(selectedModifiers = listOf(extra)) else it
        })
        assertEquals("no cambia ningún total", confirmado.baseDelPremioCents, conModificador.baseDelPremioCents)
        borrada(normalizarEleccion(conModificador))
    }

    @Test
    fun `Codex r5 2 - lo que no cambia la venta no la borra`() {
        val vm = usarSinConfirmado()
        vm.selectCategory("c-pan")
        vm.selectCategory(null)
        vm.setOrderNote("para llevar")
        assertEquals(listOf(1), vm.cartState.value.pendingStampReward!!.sinPartes)
        assertTrue(vm.cartState.value.premioAplica)
        assertEquals(8000, vm.cartState.value.stampRewardCents)
    }

    @Test
    fun `un premio de una parte nunca ofrece Usar sin`() {
        val vm = createViewModel()
        vm.addProduct(pan)
        vm.setPendingStampReward(gelYLimonada.copy(id = "rw2", partes = listOf(parte("p-gel", "Gel"))))
        assertNull(vm.cartState.value.partesQueSePuedenDejar)
        assertNull(vm.prepararUsarSin())
    }

    /**
     * Visto en la tablet (hz:ca384958:D3): «Usar sin Limonada» confirmado y luego la Cortesía de todo el pedido (100 %). La elección se
     * borra y lo que regalaría ya vale $0: «Usar sin …» no se ofrece (su toque no abriría la ventana) y la fila se queda con «Agregar».
     */
    @Test
    fun `con la cortesia de todo el pedido lo que regalaria vale 0 y Usar sin no se ofrece`() {
        val vm = usarSinConfirmado()
        vm.applyOrderDiscount(Discount(id = "${CORTESIA_DE_CUENTA_PREFIJO}1", name = "Cortesía", value = 100.0, type = "PERCENTAGE", scope = "ORDER"))

        val s = vm.cartState.value
        borrada(s)
        assertEquals(0, s.baseDelPremioCents)
        assertNull("sin importe que regalar, el botón no se ofrece", s.partesQueSePuedenDejar)
        assertNull(vm.prepararUsarSin())
        assertEquals("la fila sigue con «Agregar Limonada»", listOf("p-limonada"), s.partesQueFaltan.map { it.productId })
    }

    @Test
    fun `Pagar despues con un combo no manda el premio y guarda el total sin el`() = runTest {
        val vm = createViewModel()
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.setPendingStampReward(gelYLimonada)
        assertTrue("${vm.cartState.value.pendingStampReward}", vm.cartState.value.comboQueAplica)
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            enviados += secondArg<String>()
            OrderRepository.RespuestaCruda(201, "application/json", null, correlationId = "cid",
                body = """{"success":true,"order":{"id":"ord-1","total":115.0}}""")
        }

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals("$resultado", 1, enviados.size)
        assertFalse("el combo se usa al cobrar", enviados.single().contains("stampRewardId"))
    }

    @Test
    fun `sinCombo deja la venta sin el combo y un premio de una parte igual`() {
        val vm = conSoloElGel()
        vm.addProduct(limonada)
        val s = vm.cartState.value
        assertNull(s.sinCombo().pendingStampReward)
        assertEquals(s.totalCents + s.stampRewardCents, s.sinCombo().totalCents)
        val unaParte = s.copy(pendingStampReward = gelYLimonada.copy(partes = listOf(parte("p-gel", "Gel"))))
        assertEquals(unaParte, unaParte.sinCombo())
    }

    // MARK: - Codex r6 #4: la categoría de cada renglón la da el catálogo de la caja

    private val cafesYLatte = gelYLimonada.copy(id = "rw-cafe", partes = listOf(
        com.avoqado.pos.loyalty.data.ParteDelPremio("CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-latte")),
        parte("p-latte", "Latte"),
    ))
    private val latteYAmericano = com.avoqado.pos.pos.data.model.SavedCart(id = "g1", name = "Entrada", items = listOf(
        com.avoqado.pos.pos.data.model.SavedCartItem(productId = "p-latte", name = "Latte", unitPrice = 6000, quantity = 1),
        com.avoqado.pos.pos.data.model.SavedCartItem(productId = "p-americano", name = "Americano", unitPrice = 4000, quantity = 1),
    ))
    private fun estado(s: CartState) = com.avoqado.pos.loyalty.data.estadoDelPremio(s.pendingStampReward!!, s.items, s.baseDelPremioCents)

    /**
     * El DUEÑO pasó el Americano a «Cafés» después de que nació el premio «1 de Cafés + Latte» (su foto sólo trae el Latte). La CAJERA
     * recupera de «Carritos guardados» un Latte y un Americano: los renglones vuelven con la categoría del catálogo (también la que el
     * catálogo trae anidada, como la cuadrícula) y el combo cabe completo, como en el SERVIDOR. Nunca «Agrega Latte».
     */
    @Test
    fun `Codex r6 4 - el carrito guardado toma la categoria del catalogo y el combo completo cabe`() {
        every { productsRepository.products } returns MutableStateFlow(listOf(
            Product(id = "p-latte", name = "Latte", priceValue = 60.0, categoryId = "c-cafes"),
            Product(id = "p-americano", name = "Americano", priceValue = 40.0, category = ProductCategory(id = "c-cafes", name = "Cafés")),
        ))
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano)
        vm.setPendingStampReward(cafesYLatte)

        val s = vm.cartState.value
        assertEquals(listOf("c-cafes", "c-cafes"), s.items.map { it.categoryId })
        assertEquals(emptyList<com.avoqado.pos.loyalty.data.ParteDelPremio>(), s.partesQueFaltan)
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.APLICA, estado(s))
        assertEquals(10000, s.stampRewardCents)
    }

    /**
     * Codex r7 §1: el DUEÑO saca el Americano de «Cafés» con la venta abierta. Al llegar el catálogo, el renglón toma la categoría de
     * HOY (la que mira el SERVIDOR), no se queda con la que copió al agregarse. Y como eso borra un «Usar sin Latte» que la clienta ya
     * había aceptado (ya no hay nada que regalar), se le dice a la CAJERA: ese cambio no lo hizo ella.
     */
    @Test
    fun `Codex r7 1 - el renglon sigue la categoria del catalogo vivo y avisa si eso borra Usar sin`() {
        val catalogo = MutableStateFlow(listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-cafes")))
        every { productsRepository.products } returns catalogo
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano.copy(items = latteYAmericano.items.drop(1)))
        vm.setPendingStampReward(cafesYLatte)
        usarSinConfirmado(vm)
        assertNull(vm.avisoDelPremio.value)

        catalogo.value = listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-otros"))

        val s = vm.cartState.value
        assertEquals(listOf<String?>("c-otros"), s.items.map { it.categoryId })
        borrada(s)
        assertEquals(com.avoqado.pos.pos.data.model.PREMIO_CAMBIO_CON_EL_CATALOGO, vm.avisoDelPremio.value)
    }

    /**
     * Codex r8 §2: el catálogo llega con el cobro abierto y no toca la venta que se está cobrando. Al cerrar ese cobro (la X), el
     * carrito se pone al día ANTES de que otro «Cobrar» copie la venta: toma la categoría de hoy y, si eso borra «Usar sin …», avisa.
     */
    @Test
    fun `Codex r8 2 - el catalogo llega con el cobro abierto - al cerrarlo el carrito se pone al dia y avisa`() {
        val catalogo = MutableStateFlow(listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-cafes")))
        every { productsRepository.products } returns catalogo
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano.copy(items = latteYAmericano.items.drop(1)))
        vm.setPendingStampReward(cafesYLatte)
        usarSinConfirmado(vm)
        vm.abrirCobro()

        catalogo.value = listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-otros"))
        assertEquals("con el cobro abierto la venta no se toca", listOf<String?>("c-cafes"), vm.cartState.value.items.map { it.categoryId })
        assertNull(vm.avisoDelPremio.value)

        vm.cerrarCobro(correccion = null, premioTrasSalir = null)

        val s = vm.cartState.value
        assertEquals(listOf<String?>("c-otros"), s.items.map { it.categoryId })
        borrada(s)
        assertEquals(com.avoqado.pos.pos.data.model.PREMIO_CAMBIO_CON_EL_CATALOGO, vm.avisoDelPremio.value)
    }

    /** Codex r9: si ese cobro salió con su propio aviso («Faltó efectivo. No se cobró…»), ése manda sobre el del catálogo. */
    @Test
    fun `Codex r9 - el aviso de la salida del cobro manda sobre el del catalogo`() {
        val catalogo = MutableStateFlow(listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-cafes")))
        every { productsRepository.products } returns catalogo
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano.copy(items = latteYAmericano.items.drop(1)))
        vm.setPendingStampReward(cafesYLatte)
        usarSinConfirmado(vm)
        vm.abrirCobro()
        catalogo.value = listOf(Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-otros"))

        vm.cerrarCobro(correccion = null, premioTrasSalir = com.avoqado.pos.pos.data.model.PremioTrasSalir(
            vm.cartState.value.identidadDeVenta, cafesYLatte.id, com.avoqado.pos.pos.data.model.AVISO_FALTO_EFECTIVO_COMBO, quitar = false))

        borrada(vm.cartState.value)
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_FALTO_EFECTIVO_COMBO, vm.avisoDelPremio.value)
    }

    /**
     * Codex r9 §4: el DUEÑO archiva el Americano con la venta abierta. El catálogo de la caja ya no lo trae: el renglón conserva su
     * categoría (la impresión enruta por ella) pero el premio deja de decidir con ella, porque el SERVIDOR mira la de hoy: «Se calcula
     * al cobrar», sin «Agrega …» ni «Usar sin …». Si el producto regresa al catálogo, vuelve a decidir.
     */
    @Test
    fun `Codex r9 4 - un producto que el catalogo ya no trae no decide el premio con su categoria vieja`() {
        val latte = Product(id = "p-latte", name = "Latte", priceValue = 60.0, categoryId = "c-cafes")
        val americano = Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-cafes")
        val catalogo = MutableStateFlow(listOf(latte, americano))
        every { productsRepository.products } returns catalogo
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano)
        vm.setPendingStampReward(cafesYLatte)
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.APLICA, estado(vm.cartState.value))

        catalogo.value = listOf(latte)

        val archivado = vm.cartState.value
        assertEquals("la categoría se conserva para la impresión", listOf<String?>("c-cafes", "c-cafes"), archivado.items.map { it.categoryId })
        assertEquals(listOf(false, true), archivado.items.map { it.fueraDelCatalogo })
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.POR_CONFIRMAR, estado(archivado))
        assertEquals(emptyList<com.avoqado.pos.loyalty.data.ParteDelPremio>(), archivado.partesQueFaltan)

        catalogo.value = listOf(latte, americano)

        assertEquals(listOf(false, false), vm.cartState.value.items.map { it.fueraDelCatalogo })
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.APLICA, estado(vm.cartState.value))
    }

    /** Codex r7 §1, la contraria: si quien cambia la venta es la CAJERA (agrega otro producto), la elección se borra sin ese aviso. */
    @Test
    fun `Codex r7 1 - la cajera cambia la venta y Usar sin se borra sin el aviso del catalogo`() {
        val vm = usarSinConfirmado()
        vm.addProduct(pan)
        borrada(vm.cartState.value)
        assertNull(vm.avisoDelPremio.value)
    }

    /** Si el catálogo todavía no trae esos productos, el premio se calcula al cobrar; cuando el catálogo carga, toman su categoría. */
    @Test
    fun `Codex r6 4 - sin el producto en el catalogo queda en duda y al cargar el catalogo toma su categoria`() {
        val catalogo = MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.products } returns catalogo
        val vm = createViewModel()
        vm.restoreSavedCart(latteYAmericano)
        vm.setPendingStampReward(cafesYLatte)

        val antes = vm.cartState.value
        assertEquals(listOf<String?>(null, null), antes.items.map { it.categoryId })
        assertEquals("nunca «Agrega Latte» con las dos piezas en la venta", emptyList<com.avoqado.pos.loyalty.data.ParteDelPremio>(), antes.partesQueFaltan)
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.POR_CONFIRMAR, estado(antes))

        catalogo.value = listOf(
            Product(id = "p-latte", name = "Latte", priceValue = 60.0, categoryId = "c-cafes"),
            Product(id = "p-americano", name = "Americano", priceValue = 40.0, categoryId = "c-cafes"),
        )

        val despues = vm.cartState.value
        assertEquals(listOf("c-cafes", "c-cafes"), despues.items.map { it.categoryId })
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.APLICA, estado(despues))
    }

    // MARK: - Fix round 1 (revisión de A2)

    private fun renglon(id: String, producto: String, cents: Int) = com.avoqado.pos.pos.data.model.CartItem(
        id = id, type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem(producto), name = producto, unitPrice = cents)
    private val vale = com.avoqado.pos.pos.data.model.CartItem(
        id = "area-ticket:t1:l1", type = com.avoqado.pos.pos.data.model.CartItemType.CustomAmount, name = "Vale", unitPrice = 5000,
        areaTicketId = "t1", areaTicketLineId = "l1", locked = true)
    private val gelLimonadaYPan = listOf(renglon("l-gel", "p-gel", 8000), renglon("l-lim", "p-limonada", 3500), renglon("l-pan", "p-pan", 10000))

    @Test
    fun `Agregar mira la categoria anidada como la cuadricula`() {
        val anidada = limonada.copy(categoryId = null, category = ProductCategory(id = "c-bebidas", name = "Bebidas"))
        every { productsRepository.products } returns MutableStateFlow(listOf(gel, anidada, pan))
        val vm = conSoloElGel()
        assertEquals(anidada, vm.productoParaAgregar(parte("p-limonada", "Limonada"), setOf("c-bebidas")))
    }

    @Test
    fun `con un vale en el carrito el combo completo no se ofrece ni resta`() {
        val s = CartState(items = gelLimonadaYPan + vale, pendingStampReward = gelYLimonada)
        assertFalse(s.premioAplica)
        assertFalse(s.comboQueAplica)
        assertEquals(0, s.stampRewardCents)
        assertEquals(CartState(items = gelLimonadaYPan + vale).totalCents, s.totalCents)
    }

    @Test
    fun `combo aplicado y luego un vale - ya no resta`() {
        val antes = CartState(items = gelLimonadaYPan, pendingStampReward = gelYLimonada)
        assertTrue(antes.comboQueAplica)
        val despues = antes.copy(items = antes.items + vale)
        assertFalse(despues.premioAplica)
        assertEquals(0, despues.stampRewardCents)
    }

    @Test
    fun `Usar sin Limonada elegido y luego un vale - tampoco resta`() {
        val sinLimonada = gelYLimonada.copy(sinPartes = listOf(1))
        val conEleccion = CartState(items = listOf(renglon("l-gel", "p-gel", 8000), renglon("l-pan", "p-pan", 10000)), pendingStampReward = sinLimonada)
        assertTrue(conEleccion.premioAplica)
        val conVale = conEleccion.copy(items = conEleccion.items + vale)
        assertFalse(conVale.premioAplica)
        assertEquals(0, conVale.stampRewardCents)
    }

    @Test
    fun `con una promocion en la cuenta no ofrece Usar sin`() {
        val s = CartState(
            items = listOf(renglon("l-gel", "p-gel", 8000), renglon("l-pan", "p-pan", 10000).copy(promotionInstanceId = "promo-1")),
            pendingStampReward = gelYLimonada,
        )
        assertNull(s.partesQueSePuedenDejar)
    }

    @Test
    fun `confirmar Usar sin con otra sesion, otro cliente o un importe distinto no aplica`() {
        val vm = conSoloElGel()
        val c = requireNotNull(vm.prepararUsarSin())
        assertFalse(vm.usarSinLoQueFalta(c.copy(staffId = "otra-sesion")))
        assertFalse(vm.usarSinLoQueFalta(c.copy(customerId = "otro-cliente")))
        assertFalse(vm.usarSinLoQueFalta(c.copy(montoCents = c.montoCents + 1)))
        assertTrue(vm.cartState.value.pendingStampReward!!.sinPartes.isEmpty())
        assertTrue(vm.usarSinLoQueFalta(c))
    }
}
