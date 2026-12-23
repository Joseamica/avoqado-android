package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.loyalty.data.COMBO_CARRITO_VIEJO
import com.avoqado.pos.loyalty.data.COMBO_SIN_CALCULAR
import com.avoqado.pos.loyalty.data.CotizacionDelCombo
import com.avoqado.pos.loyalty.data.DesgloseDelCombo
import com.avoqado.pos.loyalty.data.FaltanteDelCombo
import com.avoqado.pos.loyalty.data.ParteQueSeSalta
import com.avoqado.pos.loyalty.data.RegaloDelCombo
import com.avoqado.pos.loyalty.data.RespuestaDeCotizacion
import com.avoqado.pos.loyalty.data.ResultadoDeCotizacion
import com.avoqado.pos.loyalty.data.UsarSinDelCombo
import com.avoqado.pos.loyalty.data.avisoDelCombo
import com.avoqado.pos.loyalty.data.huellaDelCombo
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tarjeta de sellos fase 2, rumbo A (hz:ca384958:D3): la caja ya no calcula el premio combo. Lo cotiza el SERVIDOR y el carrito
 * pinta lo que contesta: total, premio, «Usar sin …» y «Agregar …».
 */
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
    private val disco = PrefsEnMemoria()
    private val copias = PrefsEnMemoria()
    private val guardados by lazy { SavedCartsRepository(copias.context) }
    private val fila by lazy {
        PayLaterQueue(disco.context, ordenes, secureStorage, guardados, mockk(relaxed = true)).apply { io = Dispatchers.Unconfined }
    }

    private val hora = "2026-12-14T10:00:00.000Z"
    private val gel = Product(id = "p-gel", name = "Gel", priceValue = 80.0, categoryId = "c-pelo", catalogAt = hora)
    private val limonada = Product(id = "p-limonada", name = "Limonada", priceValue = 35.0, categoryId = "c-bebidas", catalogAt = hora)
    private val pan = Product(id = "p-pan", name = "Pan", priceValue = 100.0, categoryId = "c-pan", catalogAt = hora)
    private val limonadaPorPeso = Product(id = "p-granel", name = "Granel", priceValue = 35.0, categoryId = "c-bebidas", soldByWeight = true)
    private val inactiva = Product(id = "p-inactiva", name = "Agotada", priceValue = 35.0, categoryId = "c-bebidas", active = false)

    /** Gel $80 + Limonada $35 + Pan $100: el SERVIDOR regala $115 y cobra $100. */
    private val completo = RespuestaDeCotizacion(
        rewardId = "rw1", aplica = true,
        desglose = DesgloseDelCombo(subtotalCents = 21500, rewardCents = 11500, totalCents = 10000),
        regala = listOf(RegaloDelCombo(0, "Gel", "Gel", 8000), RegaloDelCombo(1, "Limonada", "Limonada", 3500)),
    )

    /** Gel $80 + Pan $100, falta la Limonada: el SERVIDOR dice que no aplica y ofrece «Usar sin Limonada» ($80 de regalo). */
    private val sinLimonada = RespuestaDeCotizacion(
        rewardId = "rw1", aplica = false, motivo = "Le falta Limonada",
        desglose = DesgloseDelCombo(subtotalCents = 18000, totalCents = 18000),
        faltantes = listOf(FaltanteDelCombo(parte = 1, nombre = "Limonada", productId = "p-limonada")),
        usarSin = UsarSinDelCombo(
            partes = listOf(ParteQueSeSalta(productId = "p-limonada")),
            desglose = DesgloseDelCombo(subtotalCents = 18000, rewardCents = 8000, totalCents = 10000),
            regala = listOf(RegaloDelCombo(0, "Gel", "Gel", 8000)),
        ),
    )

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow(listOf(gel, limonada, pan, limonadaPorPeso, inactiva))
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.selloYAccess() } returns (1L to "token")
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-1"
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        contesta(completo)
    }

    private fun contesta(r: RespuestaDeCotizacion) = coEvery { ordenes.cotizarCombo(any(), any()) } returns ResultadoDeCotizacion.Lista(r)

    private fun createViewModel(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = guardados,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = ordenes,
        staffRepository = staffRepository,
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        captureReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = mockk(relaxed = true),
        walletScanRepository = mockk(relaxed = true),
        payLaterQueue = fila,
    )

    private fun parte(id: String, nombre: String) = com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = id, nombre = nombre)
    private val gelYLimonada = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "2026-12-01T10:00:00.000Z",
        partes = listOf(parte("p-gel", "Gel"), parte("p-limonada", "Limonada")),
    )

    private fun completoEnElCarrito(): CartViewModel = createViewModel().also { vm ->
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.addProduct(pan)
        vm.setPendingStampReward(gelYLimonada)
    }

    /** Gel + Pan con el combo Gel y Limonada: el SERVIDOR dice que falta la Limonada. */
    private fun conSoloElGel(): CartViewModel = createViewModel().also { vm ->
        contesta(sinLimonada)
        vm.addProduct(gel)
        vm.addProduct(pan)
        vm.setPendingStampReward(gelYLimonada)
    }

    private fun cotizaciones(n: Int) = coVerify(exactly = n) { ordenes.cotizarCombo(any(), any()) }

    // MARK: - A3a / A1: «Aplicar» lo cotiza y el carrito pinta lo del SERVIDOR

    @Test
    fun `Aplicar un combo lo cotiza y el carrito pinta el total y el premio del SERVIDOR`() {
        val cuerpos = mutableListOf<String>()
        coEvery { ordenes.cotizarCombo("venue-1", capture(cuerpos)) } returns ResultadoDeCotizacion.Lista(completo)

        val vm = completoEnElCarrito()

        val s = vm.cartState.value
        assertEquals(10000, s.totalCents)
        assertEquals(11500, s.stampRewardCents)
        assertFalse(s.comboSinCotizar)
        assertNull(avisoDelCombo(s, calculando = false))
        assertFalse("con su cotización, «Cobrar» abre el cobro", vm.comboDetieneElCobro())
        val cuerpo = cuerpos.single()
        assertTrue(cuerpo, cuerpo.contains("\"stampRewardId\":\"rw1\"") && cuerpo.contains("\"stampRewardVersion\""))
        assertFalse("la cotización no lleva lo del pago", cuerpo.contains("stampRewardSkipParts"))
    }

    @Test
    fun `mientras se cotiza el total no resta el premio y el renglon dice Calculando`() = runTest {
        val espera = CompletableDeferred<ResultadoDeCotizacion>()
        coEvery { ordenes.cotizarCombo(any(), any()) } coAnswers { espera.await() }
        val vm = completoEnElCarrito()

        val antes = vm.cartState.value
        assertEquals(21500, antes.totalCents)
        assertEquals(0, antes.stampRewardCents)
        assertTrue(antes.comboSinCotizar)
        assertEquals(antes.huellaDeLaCotizacion, vm.cotizandoHuella.value)

        espera.complete(ResultadoDeCotizacion.Lista(completo))
        runCurrent()

        assertNull(vm.cotizandoHuella.value)
        assertEquals(10000, vm.cartState.value.totalCents)
        assertEquals("adoptar la cotización no la vence", antes.huellaDeLaCotizacion, vm.cartState.value.huellaDeLaCotizacion)
        assertNotNull(vm.cartState.value.cotizacionVigente)
    }

    // MARK: - A4: una respuesta tardía sólo se escribe sobre la misma venta, sesión y sucursal, con el cobro cerrado

    private fun respuestaTardia(cambio: (CartViewModel) -> Unit): CartState {
        val espera = CompletableDeferred<ResultadoDeCotizacion>()
        coEvery { ordenes.cotizarCombo(any(), any()) } coAnswers { espera.await() }
        val vm = completoEnElCarrito()
        cambio(vm)
        espera.complete(ResultadoDeCotizacion.Lista(completo))
        return vm.cartState.value
    }

    @Test
    fun `P1 la respuesta tardia no se escribe si cambio la venta, la sesion, la sucursal o se abrio el cobro`() {
        val otraVenta = respuestaTardia { it.addProduct(pan) }
        assertNull("la venta cambió: otras entradas", otraVenta.cotizacionVigente)
        assertEquals(31500, otraVenta.totalCents)

        assertNull("entró otra persona por PIN", respuestaTardia { every { secureStorage.selloYAccess() } returns (2L to "otro") }.cotizacionDelCombo)
        assertNull("otra sucursal", respuestaTardia { every { secureStorage.venueId } returns "venue-2" }.cotizacionDelCombo)
        every { secureStorage.venueId } returns "venue-1"
        assertNull("con el cobro abierto la venta no se toca", respuestaTardia { it.abrirCobro() }.cotizacionDelCombo)
    }

    // MARK: - A3b: «Cobrar» cotiza sólo sin cotización vigente, y una sola vez

    @Test
    fun `P1 Cobrar sin cotizacion vigente la pide una sola vez aunque toquen dos veces`() = runTest {
        val vm = completoEnElCarrito()
        cotizaciones(1)
        val espera = CompletableDeferred<ResultadoDeCotizacion>()
        coEvery { ordenes.cotizarCombo(any(), any()) } coAnswers { espera.await() }
        vm.addProduct(pan) // la venta cambió: la cotización ya no vale

        assertTrue(vm.comboDetieneElCobro())
        assertTrue(vm.comboDetieneElCobro())
        cotizaciones(2)

        espera.complete(ResultadoDeCotizacion.Lista(completo.copy(desglose = DesgloseDelCombo(31500, 0, 11500, 20000))))
        runCurrent()
        assertFalse(vm.comboDetieneElCobro())
        assertEquals(20000, vm.cartState.value.totalCents)
        cotizaciones(2)
    }

    // MARK: - A4: sin red, sin respuesta del SERVIDOR o vencido el plazo

    @Test
    fun `P1 sin red dice el aviso del premio sin red, Cobrar no abre y Reintentar la pide otra vez`() {
        coEvery { ordenes.cotizarCombo(any(), any()) } returns ResultadoDeCotizacion.SinRespuesta(sinRed = true)
        val vm = completoEnElCarrito()

        val s = vm.cartState.value
        assertEquals(com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED, avisoDelCombo(s, calculando = false))
        assertEquals("sin el importe del SERVIDOR el total no resta el premio", 21500, s.totalCents)
        assertTrue(vm.comboDetieneElCobro())
        cotizaciones(1)

        contesta(completo)
        vm.reintentarCotizacion()
        cotizaciones(2)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `503 o un 5xx dice No se pudo calcular el premio y Cobrar sin el premio lo quita`() {
        coEvery { ordenes.cotizarCombo(any(), any()) } returns ResultadoDeCotizacion.SinRespuesta(sinRed = false)
        val vm = completoEnElCarrito()
        assertEquals(COMBO_SIN_CALCULAR, avisoDelCombo(vm.cartState.value, calculando = false))

        vm.setPendingStampReward(null) // «Cobrar sin el premio»

        val s = vm.cartState.value
        assertNull(s.pendingStampReward)
        assertFalse(s.comboSinCotizar)
        assertFalse(vm.comboDetieneElCobro())
        assertEquals(21500, s.totalCents)
    }

    @Test
    fun `sin respuesta en 8 s dice No se pudo calcular el premio`() = runTest {
        coEvery { ordenes.cotizarCombo(any(), any()) } coAnswers { CompletableDeferred<ResultadoDeCotizacion>().await() }
        val vm = completoEnElCarrito()
        advanceTimeBy(7_999)
        runCurrent()
        assertNull(vm.cartState.value.cotizacionDelCombo)

        advanceTimeBy(2)
        runCurrent()

        assertEquals(COMBO_SIN_CALCULAR, avisoDelCombo(vm.cartState.value, calculando = false))
        assertNull(vm.cotizandoHuella.value)
    }

    @Test
    fun `un no del SERVIDOR con precios nuevos corrige el carrito y avisa, sin cotizacion`() {
        val vm = createViewModel()
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.addProduct(pan)
        val lineaDelGel = vm.cartState.value.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-gel" }.id
        val cambio = com.avoqado.pos.pos.data.model.CambioDePrecio(
            externalId = lineaDelGel, productId = "p-gel", productName = "Gel", displayedUnitPriceCents = 8000, unitPriceCents = 9000)
        coEvery { ordenes.cotizarCombo(any(), any()) } returns ResultadoDeCotizacion.Rechazo("El precio cambió", listOf(cambio))
        vm.setPendingStampReward(gelYLimonada)

        val s = vm.cartState.value
        assertEquals(9000, s.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-gel" }.unitPrice)
        assertNull(s.cotizacionDelCombo)
        assertTrue("«Cobrar» la vuelve a pedir", s.comboSinCotizar)
        assertEquals(com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(listOf(cambio)), vm.avisoDelPremio.value)
    }

    /**
     * Codex rumbo A r1 #8: el DUEÑO bajó el Pan de $100 a $80 y la caja todavía tiene $100. La cotización con `priceChanges` no se guarda
     * (la pantalla del cliente inventaría un «Descuento $20»): el carrito toma el precio, avisa y «Cobrar» cotiza con el precio nuevo.
     */
    @Test
    fun `P1 una cotizacion con priceChanges corrige el carrito, avisa y no se guarda`() {
        val vm = createViewModel()
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.addProduct(pan)
        val lineaDelPan = vm.cartState.value.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-pan" }.id
        val cambio = com.avoqado.pos.pos.data.model.CambioDePrecio(
            externalId = lineaDelPan, productId = "p-pan", productName = "Pan", displayedUnitPriceCents = 10000, unitPriceCents = 8000)
        contesta(completo.copy(desglose = DesgloseDelCombo(19500, 0, 11500, 8000), priceChanges = listOf(cambio)))
        val recargas = vm.recargasDelCatalogo.value
        vm.setPendingStampReward(gelYLimonada)

        val s = vm.cartState.value
        assertEquals(8000, s.items.first { it.id == lineaDelPan }.unitPrice)
        assertNull("no se guarda: su total no es el de este carrito", s.cotizacionDelCombo)
        assertEquals(0, s.descuentoDeCuentaMostradoCents)
        assertEquals(com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(listOf(cambio)), vm.avisoDelPremio.value)
        assertEquals("y baja el catálogo nuevo", recargas + 1, vm.recargasDelCatalogo.value)

        contesta(completo.copy(desglose = DesgloseDelCombo(19500, 0, 11500, 8000)))
        assertTrue("«Cobrar» cotiza con el precio nuevo", vm.comboDetieneElCobro())
        assertEquals(8000, vm.cartState.value.totalCents)
        assertEquals(0, vm.cartState.value.descuentoDeCuentaMostradoCents)
    }

    // MARK: - aplica:false, «Agregar …» y «Usar sin …» (A3c)

    @Test
    fun `aplica false dice el motivo del SERVIDOR y ofrece Agregar Limonada y Usar sin Limonada`() {
        val vm = conSoloElGel()
        val s = vm.cartState.value

        assertEquals("Le falta Limonada", avisoDelCombo(s, calculando = false))
        assertEquals(listOf("p-limonada"), s.partesQueFaltan.map { it.productId })
        assertEquals(limonada, vm.productoParaAgregar(s.partesQueFaltan.single(), null))
        assertEquals("Usar sin Limonada", s.usarSinEtiqueta)
        assertEquals(18000, s.totalCents)
        assertTrue("faltan partes sin decidir: no abre el cobro ni vuelve a cotizar", vm.comboDetieneElCobro())
        cotizaciones(1)
        val c = requireNotNull(vm.prepararUsarSin())
        assertEquals("¿El cliente quiere usar su premio sin Limonada?", c.pregunta)
        assertTrue(c.detalle, c.detalle.startsWith("Se regala Gel (") && c.detalle.contains("80"))
        assertEquals("Usar sin Limonada", c.boton)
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
    fun `D1 lo de una categoria desactivada en el panel no ofrece Agregar`() {
        val apagada = limonada.copy(category = ProductCategory(id = "c-bebidas", name = "Bebidas", active = false))
        every { productsRepository.products } returns MutableStateFlow(listOf(gel, apagada, pan))
        assertNull(conSoloElGel().productoParaAgregar(parte("p-limonada", "Limonada"), null))
    }

    @Test
    fun `Agregar mira la categoria anidada como la cuadricula`() {
        val anidada = limonada.copy(categoryId = null, category = ProductCategory(id = "c-bebidas", name = "Bebidas"))
        every { productsRepository.products } returns MutableStateFlow(listOf(gel, anidada, pan))
        val vm = conSoloElGel()
        assertEquals(anidada, vm.productoParaAgregar(parte("p-limonada", "Limonada"), setOf("c-bebidas")))
    }

    @Test
    fun `Usar sin Limonada confirmado cobra con los numeros del SERVIDOR sin otra peticion y no vence la cotizacion`() {
        val vm = conSoloElGel()
        val huella = vm.cartState.value.huellaDeLaCotizacion
        val c = requireNotNull(vm.prepararUsarSin())

        assertTrue(vm.usarSinLoQueFalta(c))

        val s = vm.cartState.value
        cotizaciones(1)
        assertEquals("aceptarla no la vence", huella, s.huellaDeLaCotizacion)
        assertEquals(10000, s.totalCents)
        assertEquals(8000, s.stampRewardCents)
        assertEquals("sin Limonada", s.textoSinPartes)
        assertEquals(listOf(ParteQueSeSalta(productId = "p-limonada")), s.partesQueSeSaltan())
        assertFalse(vm.comboDetieneElCobro())
        assertFalse("ya aceptada", vm.usarSinLoQueFalta(c))
    }

    @Test
    fun `P1 Usar sin aceptado se borra con cualquier cambio de la venta y deshacerlo no lo revive`() {
        val vm = conSoloElGel()
        val c = requireNotNull(vm.prepararUsarSin())
        assertTrue(vm.usarSinLoQueFalta(c))

        vm.addProduct(limonada)
        val cambiada = vm.cartState.value
        assertFalse(cambiada.cotizacionDelCombo!!.usarSinAceptado)
        assertNull(cambiada.partesQueSeSaltan())
        assertTrue(cambiada.comboSinCotizar)

        vm.removeItem(cambiada.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-limonada" }.id)
        val deshecha = vm.cartState.value
        assertNotNull("las mismas entradas: la respuesta vuelve a valer", deshecha.cotizacionVigente)
        assertFalse("pero la aceptación no revive", deshecha.cotizacionVigente!!.usarSinAceptado)
        assertNull(deshecha.partesQueSeSaltan())
        assertEquals(18000, deshecha.totalCents)
        assertEquals(c.boton, deshecha.usarSinEtiqueta)
    }

    @Test
    fun `confirmar Usar sin cuando la venta ya cambio no aplica`() {
        val vm = conSoloElGel()
        val c = requireNotNull(vm.prepararUsarSin())
        vm.addProduct(pan)
        assertFalse(vm.usarSinLoQueFalta(c))
        assertFalse(vm.cartState.value.cotizacionDelCombo!!.usarSinAceptado)
    }

    /** Codex r3 #4 (promesa: «Dividir» en gris con su motivo): el menú «Opciones de sección» enseña «Dividir cuenta» apagado con el texto fijo. */
    @Test
    fun `con un combo que se usa Dividir cuenta sale en gris con su motivo`() {
        val vm = conSoloElGel()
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

    // MARK: - A1: los tres lectores dicen el mismo total

    @Test
    fun `P1 con un descuento de cuenta en porcentaje el carrito, la pantalla del cliente y el cobro dicen el mismo total`() {
        // El SERVIDOR calcula el 10 % sobre lo que queda tras el premio: (215 - 115) × 10 % = $10.
        contesta(completo.copy(desglose = DesgloseDelCombo(subtotalCents = 21500, otrosDescuentosCents = 1000, rewardCents = 11500, totalCents = 9000)))
        val vm = createViewModel()
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.addProduct(pan)
        vm.applyOrderDiscount(Discount(id = "d10", name = "10 %", value = 10.0, type = "PERCENTAGE", scope = "ORDER"))
        vm.setPendingStampReward(gelYLimonada)

        val s = vm.cartState.value
        assertEquals("el carrito", 9000, s.totalCents)
        assertEquals(1000, s.descuentoDeCuentaMostradoCents)
        val cliente = com.avoqado.pos.customerdisplay.desgloseDelCobro(s, 0, s.stampRewardCents, true, s.totalCents)
        assertEquals("la pantalla del cliente", 9000, cliente.totalCents)
        assertEquals("y sus renglones cuadran", 9000, cliente.subtotalCents - cliente.descuentos.sumOf { it.cents })
        assertEquals("el cobro (`buildPaymentContext`)", 9000, s.subtotalCents - (s.descuentosMostradosCents + s.stampRewardCents))
    }

    /**
     * Codex rumbo A r2 #7: con el combo cotizado el carrito y la pantalla del cliente pintan los cuatro números del SERVIDOR tal cual. El
     * SERVIDOR valoró una pieza $10 más barata que la caja (una promoción que bajó en el panel): antes salía «Descuento $10» por resta.
     */
    @Test
    fun `P2 con el combo cotizado se pintan el subtotal y los descuentos del SERVIDOR, nunca un Descuento por resta`() {
        contesta(completo.copy(desglose = DesgloseDelCombo(subtotalCents = 20500, otrosDescuentosCents = 0, rewardCents = 11500, totalCents = 9000)))
        val vm = completoEnElCarrito()

        val s = vm.cartState.value
        assertEquals("la caja suma lo suyo", 21500, s.subtotalCents)
        assertEquals(20500, s.subtotalMostradoCents)
        assertEquals("ningún descuento que nadie aplicó", 0, s.descuentosMostradosCents)
        assertEquals(0, s.descuentoDeCuentaMostradoCents)
        val cobro = com.avoqado.pos.customerdisplay.desgloseDelCobro(s, 0, s.stampRewardCents, true, s.totalCents)
        val enVivo = com.avoqado.pos.customerdisplay.CustomerDisplayState().apply { showCart(s) }.content.value
            as com.avoqado.pos.customerdisplay.CustomerContent.Cart
        for ((sub, descuentos, total) in listOf(
            Triple(cobro.subtotalCents, cobro.descuentos, cobro.totalCents), Triple(enVivo.subtotalCents, enVivo.descuentos, enVivo.totalCents),
        )) {
            assertEquals(20500, sub)
            assertEquals(listOf(com.avoqado.pos.customerdisplay.DescuentoCliente("Premio: Gel y limonada", 11500)), descuentos)
            assertEquals(9000, total)
        }
    }

    /** Codex rumbo A r2 #7: el combo COMPLETO dice bajo su etiqueta los productos que el SERVIDOR confirmó (`regala`); «Usar sin» sigue igual. */
    @Test
    fun `el combo completo nombra lo que regala el SERVIDOR y Usar sin sigue con lo que deja`() {
        val completoVm = completoEnElCarrito()
        assertEquals("Gratis: Gel y Limonada", completoVm.cartState.value.textoDelRegalo)
        assertNull(completoVm.cartState.value.textoSinPartes)

        val vm = conSoloElGel()
        assertNull("sin decidir, no regala nada todavía", vm.cartState.value.textoDelRegalo)
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))
        assertNull(vm.cartState.value.textoDelRegalo)
        assertEquals("sin Limonada", vm.cartState.value.textoSinPartes)
    }

    // MARK: - A3: carrito viejo, carrito guardado

    private fun copia(catalogAt: String?) = com.avoqado.pos.pos.data.model.SavedCart(id = "g1", name = "Entrada", items = listOf(
        com.avoqado.pos.pos.data.model.SavedCartItem(productId = "p-gel", name = "Gel", unitPrice = 8000, quantity = 1, catalogAt = catalogAt),
        com.avoqado.pos.pos.data.model.SavedCartItem(productId = "p-limonada", name = "Limonada", unitPrice = 3500, quantity = 1, catalogAt = catalogAt),
    ))

    @Test
    fun `un carrito de una version anterior sin la hora del catalogo no se cotiza y lo dice`() {
        val vm = createViewModel()
        vm.restoreSavedCart(copia(catalogAt = null))
        vm.setPendingStampReward(gelYLimonada)

        cotizaciones(0)
        assertEquals(COMBO_CARRITO_VIEJO, avisoDelCombo(vm.cartState.value, calculando = false))
        assertTrue(vm.comboDetieneElCobro())
        assertEquals(COMBO_CARRITO_VIEJO, vm.avisoDelPremio.value)
        cotizaciones(0)
    }

    @Test
    fun `un carrito guardado con la hora del catalogo se cotiza como uno nuevo`() {
        contesta(completo.copy(desglose = DesgloseDelCombo(subtotalCents = 11500, rewardCents = 11500, totalCents = 0)))
        val vm = createViewModel()
        vm.restoreSavedCart(copia(catalogAt = hora))
        vm.setPendingStampReward(gelYLimonada)

        cotizaciones(1)
        assertEquals(0, vm.cartState.value.totalCents)
        assertFalse(vm.comboDetieneElCobro())
    }

    // MARK: - A5: un alta que salió o un «no» del cobro vencen la cotización

    @Test
    fun `el alta en duda y la salida del cobro con el premio de vuelta vencen la cotizacion`() {
        val vm = completoEnElCarrito()
        vm.marcarCreacionIncierta(vm.cartState.value.identidadDeVenta, "llave-1")
        assertNull(vm.cartState.value.cotizacionDelCombo)
        assertTrue(vm.cartState.value.comboSinCotizar)

        vm.reintentarCotizacion()
        assertNotNull(vm.cartState.value.cotizacionVigente)
        vm.abrirCobro()
        vm.cerrarCobro(correccion = null, premioTrasSalir = com.avoqado.pos.pos.data.model.PremioTrasSalir(
            vm.cartState.value.identidadDeVenta, "rw1", com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ, quitar = false))

        val s = vm.cartState.value
        assertEquals("el premio sigue", "rw1", s.pendingStampReward?.id)
        assertNull(s.cotizacionDelCombo)
        assertEquals(com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ, vm.avisoDelPremio.value)
    }

    private fun totalCambiado(venta: String, precios: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList()) =
        com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro(venta, com.avoqado.pos.pos.data.model.TotalCambiado(
            premioAplicado = true, premioCents = 11500, motivoDelPremio = null, descuentos = emptyList(), cambiosDePrecio = precios))

    /** Codex rumbo A r1 #1: el 409 `ORDER_TOTAL_CHANGED` de una venta con combo (también con promociones). */
    @Test
    fun `P1 el 409 del total con un combo deja el premio, vence la cotizacion y el siguiente Cobrar cotiza, nunca Quita el premio`() {
        val vm = completoEnElCarrito()
        cotizaciones(1)
        vm.abrirCobro()
        vm.cerrarCobro(totalCambiado(vm.cartState.value.identidadDeVenta), premioTrasSalir = null)

        val s = vm.cartState.value
        assertEquals("el premio sigue", "rw1", s.pendingStampReward?.id)
        assertNull(s.cotizacionDelCombo)
        assertEquals(com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO, vm.avisoDelTotal.value)
        assertTrue("«Cobrar» no abre y cotiza otra vez", vm.comboDetieneElCobro())
        cotizaciones(2)
        assertFalse(vm.comboDetieneElCobro())
    }

    private fun noCanjeo(venta: String) = com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro(venta, com.avoqado.pos.pos.data.model.TotalCambiado(
        premioAplicado = false, premioCents = null, motivoDelPremio = "El premio ahora descuenta \$115.00: revisa el cobro",
        descuentos = emptyList(), cambiosDePrecio = emptyList(), codigoDelPremio = "STAMP_REWARD_AMOUNT_CHANGED"))

    /**
     * S4 rechaza dentro del 409 (`applied:false`): «Usar sin Limonada» aceptado y, entre la cotización y el alta, la Limonada ya cabe
     * (p. ej. cambió su categoría en el panel). Como cualquier otro «no» del combo: no se gastó, el premio se queda en el carrito y
     * «Cobrar» cotiza otra vez, completo y sin el «Usar sin …» que ya no vale (Codex r5 #1: al salir el alta la cotización ya se borró).
     */
    @Test
    fun `P1 el 409 de S4 dentro del alta deja el premio en el carrito y cotiza otra vez sin el Usar sin`() {
        val vm = conSoloElGel()
        assertTrue(vm.usarSinLoQueFalta(requireNotNull(vm.prepararUsarSin())))
        vm.abrirCobro()
        vm.marcarCreacionIncierta(vm.cartState.value.identidadDeVenta, "alta-1")
        vm.cerrarCobro(noCanjeo(vm.cartState.value.identidadDeVenta), premioTrasSalir = null)

        val s = vm.cartState.value
        assertEquals("rw1", s.pendingStampReward?.id)
        assertNull("el «Usar sin …» aceptado ya no vale", s.cotizacionDelCombo)
        assertEquals(com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO, vm.avisoDelTotal.value)
        assertTrue(vm.comboDetieneElCobro())
    }

    @Test
    fun `el 409 del total con un combo y precios nuevos corrige el carrito y dice el aviso de precios`() {
        val vm = completoEnElCarrito()
        val lineaDelGel = vm.cartState.value.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-gel" }.id
        val cambio = com.avoqado.pos.pos.data.model.CambioDePrecio(
            externalId = lineaDelGel, productId = "p-gel", productName = "Gel", displayedUnitPriceCents = 8000, unitPriceCents = 9000)
        vm.abrirCobro()
        vm.cerrarCobro(totalCambiado(vm.cartState.value.identidadDeVenta, listOf(cambio)), premioTrasSalir = null)

        val s = vm.cartState.value
        assertEquals(9000, s.items.first { it.id == lineaDelGel }.unitPrice)
        assertEquals("rw1", s.pendingStampReward?.id)
        assertTrue(s.comboSinCotizar)
        assertEquals(com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(listOf(cambio)), vm.avisoDelTotal.value)
    }

    /**
     * Dirección B (hz:ca384958:D3, 15-dic, Codex r4): la clienta ya pagó por fuera y el SERVIDOR calculó otro total. El aviso dice que ESE
     * pago no quedó registrado y qué hacer con la diferencia; el de efectivo y terminal («El total cambió…») no cambia.
     */
    @Test
    fun `P1 Direccion B - el 409 de un pago hecho por fuera dice que no se registro y que arregle la diferencia`() {
        val vm = completoEnElCarrito()
        val antes = com.avoqado.pos.core.util.formatMoney(vm.cartState.value.totalCents / 100.0)
        val sinPremio = com.avoqado.pos.core.util.formatMoney(vm.cartState.value.copy(cotizacionDelCombo = null).totalCents / 100.0)
        assertTrue("el caso distingue el total que vio la clienta del total sin el premio", antes != sinPremio)
        val visto = vm.cartState.value.totalCents
        vm.abrirCobro()
        vm.marcarCreacionIncierta(vm.cartState.value.identidadDeVenta, "alta-1") // Codex r5 #1: al salir el alta se borra la cotización
        vm.cerrarCobro(totalCambiado(vm.cartState.value.identidadDeVenta).copy(pagadoPorFueraCents = visto), premioTrasSalir = null)

        assertEquals("rw1", vm.cartState.value.pendingStampReward?.id)
        assertTrue("«Cobrar» cotiza otra vez", vm.cartState.value.comboSinCotizar)
        assertEquals("El total ya no es $antes y el pago que ya hizo el cliente todavía no se registra. " +
            "Toca «Cobrar» otra vez y arregla con el cliente sólo la diferencia.", vm.avisoDelTotal.value)
    }

    /** Codex r6 #1: la clienta transfirió los $110 con su propina; el aviso cita eso, no los $100 de mercancía. */
    @Test
    fun `P1 Direccion B - con propina el aviso cita todo lo que pago el cliente y cuanto fue de propina`() {
        val vm = completoEnElCarrito()
        vm.abrirCobro()
        vm.cerrarCobro(totalCambiado(vm.cartState.value.identidadDeVenta).copy(pagadoPorFueraCents = 11000, propinaPorFueraCents = 1000),
            premioTrasSalir = null)

        assertEquals("El total ya no es \$110.00 (con \$10.00 de propina) y el pago que ya hizo el cliente todavía no se registra. " +
            "Toca «Cobrar» otra vez y arregla con el cliente sólo la diferencia.", vm.avisoDelTotal.value)
    }

    @Test
    fun `P1 Direccion B - con precios nuevos el aviso los dice y agrega que el pago por fuera no se registro`() {
        val vm = completoEnElCarrito()
        val antes = com.avoqado.pos.core.util.formatMoney(vm.cartState.value.totalCents / 100.0)
        val lineaDelGel = vm.cartState.value.items.first { (it.type as? CartItemType.ProductItem)?.productId == "p-gel" }.id
        val cambio = com.avoqado.pos.pos.data.model.CambioDePrecio(
            externalId = lineaDelGel, productId = "p-gel", productName = "Gel", displayedUnitPriceCents = 8000, unitPriceCents = 7000)
        val visto = vm.cartState.value.totalCents
        vm.abrirCobro()
        vm.marcarCreacionIncierta(vm.cartState.value.identidadDeVenta, "alta-1")
        vm.cerrarCobro(totalCambiado(vm.cartState.value.identidadDeVenta, listOf(cambio)).copy(pagadoPorFueraCents = visto), premioTrasSalir = null)

        assertEquals(com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio(listOf(cambio)) + "\n" +
            "El total ya no es $antes y el pago que ya hizo el cliente todavía no se registra. " +
            "Toca «Cobrar» otra vez y arregla con el cliente sólo la diferencia.", vm.avisoDelTotal.value)
    }

    /**
     * Codex rumbo A r1 #4: «Cobrar con esta tarjeta» en la venta A con el combo sin cotizar: el cobro no se abre y la tarjeta no se queda,
     * así el «Cobrar» de la venta B no abre «Pagar con saldo» con la tarjeta de A. La regla es la de `CheckoutScreen` (sin el combo de excepción).
     */
    @Test
    fun `P1 Cobrar con esta tarjeta con el combo sin cotizar no deja la tarjeta elegida para otra venta`() {
        coEvery { ordenes.cotizarCombo(any(), any()) } returns ResultadoDeCotizacion.SinRespuesta(sinRed = false)
        val vm = completoEnElCarrito()
        assertTrue(vm.cartState.value.comboSinCotizar)

        val abrio = !vm.comboDetieneElCobro()
        assertFalse("el cobro de A no se abre", abrio)
        assertFalse(com.avoqado.pos.pos.presentation.checkout.seQuedaLaTarjetaElegida(cobroAbierto = abrio, esperaElMotivo = false))
        assertTrue("con el cobro abierto sí", com.avoqado.pos.pos.presentation.checkout.seQuedaLaTarjetaElegida(true, false))
        assertTrue("y esperando el motivo de ESTE cobro", com.avoqado.pos.pos.presentation.checkout.seQuedaLaTarjetaElegida(false, true))
    }

    @Test
    fun `cerrar el cobro sin un no conserva la cotizacion`() {
        val vm = completoEnElCarrito()
        vm.abrirCobro()
        vm.cerrarCobro(correccion = null, premioTrasSalir = null)
        assertNotNull(vm.cartState.value.cotizacionVigente)
    }

    // MARK: - Lo que no cambia: «Pagar después», «sinCombo», vales

    @Test
    fun `Pagar despues con un combo no lo cotiza otra vez ni manda el premio`() = runTest {
        val enviados = mutableListOf<String>()
        val vm = createViewModel()
        vm.addProduct(gel)
        vm.addProduct(limonada)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.setPendingStampReward(gelYLimonada)
        assertTrue(vm.cartState.value.comboQueAplica)
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            enviados += secondArg<String>()
            OrderRepository.RespuestaCruda(201, "application/json", null, correlationId = "cid",
                body = """{"success":true,"order":{"id":"ord-1","total":115.0}}""")
        }

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals("$resultado", 1, enviados.size)
        assertFalse("el combo se usa al cobrar", enviados.single().contains("stampRewardId"))
        cotizaciones(1)
    }

    @Test
    fun `sinCombo deja la venta sin el combo ni su cotizacion y un premio de una parte igual`() {
        val s = completoEnElCarrito().cartState.value
        assertNull(s.sinCombo().pendingStampReward)
        assertNull(s.sinCombo().cotizacionDelCombo)
        assertEquals(s.totalCents + s.stampRewardCents, s.sinCombo().totalCents)
        val unaParte = s.copy(pendingStampReward = gelYLimonada.copy(partes = listOf(parte("p-gel", "Gel"))), cotizacionDelCombo = null)
        assertEquals(unaParte, unaParte.sinCombo())
    }

    private fun renglon(id: String, producto: String, cents: Int) = CartItem(
        id = id, type = CartItemType.ProductItem(producto), name = producto, unitPrice = cents)
    private val vale = CartItem(
        id = "area-ticket:t1:l1", type = CartItemType.CustomAmount, name = "Vale", unitPrice = 5000,
        areaTicketId = "t1", areaTicketLineId = "l1", locked = true)
    private val gelLimonadaYPan = listOf(renglon("l-gel", "p-gel", 8000), renglon("l-lim", "p-limonada", 3500), renglon("l-pan", "p-pan", 10000))
    private fun CartState.cotizado(r: RespuestaDeCotizacion, usarSin: Boolean = false) =
        copy(cotizacionDelCombo = CotizacionDelCombo(huellaDelCombo(this), identidadDeVenta, "rw1", 0L, r, usarSinAceptado = usarSin))

    @Test
    fun `con un vale en el carrito el combo no se ofrece ni resta`() {
        val s = CartState(items = gelLimonadaYPan + vale, pendingStampReward = gelYLimonada)
        assertFalse(s.premioAplica)
        assertFalse(s.comboQueAplica)
        assertEquals(0, s.stampRewardCents)
        assertEquals(CartState(items = gelLimonadaYPan + vale).totalCents, s.totalCents)
    }

    @Test
    fun `combo cotizado y luego un vale - ya no resta`() {
        val antes = CartState(items = gelLimonadaYPan, pendingStampReward = gelYLimonada).let { it.cotizado(completo) }
        assertEquals(11500, antes.stampRewardCents)
        val despues = antes.copy(items = antes.items + vale)
        assertFalse(despues.premioAplica)
        assertEquals(0, despues.stampRewardCents)
        assertEquals(CartState(items = gelLimonadaYPan + vale).totalCents, despues.totalCents)
    }

    @Test
    fun `Usar sin Limonada aceptado y luego un vale - tampoco resta`() {
        val conEleccion = CartState(items = listOf(renglon("l-gel", "p-gel", 8000), renglon("l-pan", "p-pan", 10000)), pendingStampReward = gelYLimonada)
            .let { it.cotizado(sinLimonada, usarSin = true) }
        assertEquals(8000, conEleccion.stampRewardCents)
        val conVale = conEleccion.copy(items = conEleccion.items + vale)
        assertFalse(conVale.premioAplica)
        assertEquals(0, conVale.stampRewardCents)
        assertNull(conVale.partesQueSeSaltan())
    }
}
