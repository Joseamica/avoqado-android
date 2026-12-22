package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.OrderItemRequest
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutorizacionDeCuenta
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.referrals.domain.usecase.CaptureReferralUseCase
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * D6 (hz:1d10e3f9:D6, «como Square»): quien no tiene «Aplicar descuentos» toca un descuento de cuenta (del catálogo o manual) y lo
 * pone un gerente con su PIN, UNA vez, atado a ESE descuento y sin monto (la cuenta puede crecer); sin red, con el PIN apagado o sin
 * «Crear órdenes» no se pone y se dice. El token viaja en el cuerpo de la venta, y la venta de puros importes con descuento crea su
 * orden para que el SERVIDOR la juzgue y la registre. Sin el token (carrito restaurado, otra sesión) la venta no sale.
 */
class CartViewModelDescuentoDeCuentaConPinTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val coordinador = mockk<ManagerOverrideCoordinator>(relaxed = true)
    private val conectado = MutableStateFlow(true)
    private val monitor = mockk<ConnectivityMonitor>(relaxed = true)

    private var permisos: List<String> = listOf("orders:create")
    private var pinPrendido = true

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow(extraBufferCapacity = 1)
        every { classCheckoutSeed.consume() } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.userRole } returns "WAITER"
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.giftCardRequestsJson } returns null
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { secureStorage.selectedStaffNameForCurrentVenue } returns "Mesero Prueba"
        every { secureStorage.venuePermissions } answers { permisos }
        every { secureStorage.managerPinOverrideEnabled } answers { pinPrendido }
        every { monitor.isConnected } returns conectado
        every { monitor.isServerReachable } returns MutableStateFlow(true)
        coEvery { staffRepository.getActiveStaff() } returns Result.success(listOf(StaffMember(id = "staff-99", firstName = "Mesero", lastName = "Prueba")))
    }

    private fun carrito(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = SavedCartsRepository(PrefsDeDosCapas().context),
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = mockk<OrderRepository>(relaxed = true),
        staffRepository = staffRepository,
        classCheckoutSeed = classCheckoutSeed,
        validateReferralUseCase = mockk<ValidateReferralUseCase>(relaxed = true),
        captureReferralUseCase = mockk<CaptureReferralUseCase>(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true),
        walletScanRepository = mockk(relaxed = true),
        connectivityMonitor = monitor,
        payLaterQueue = mockk<PayLaterQueue>(relaxed = true),
        managerOverrideCoordinator = coordinador,
    )

    private val playera = Product(id = "playera", name = "Playera", priceValue = 100.0)
    private val ID_CATALOGO = "cmn3a6xr8000kn227eg8zeh50"
    private val diezPorCiento = Discount(id = ID_CATALOGO, name = "10%", value = 10.0, type = "PERCENTAGE", scope = "ORDER")
    private val manual = Discount(id = "manual_1733300000000", name = "Descuento manual", value = 15.0, type = "FIXED", scope = "ORDER")
    /** D21: la llave del 10 % del catálogo para el carrito [vm]: `descuento-venta:<id>:<carrito>:p100000`. */
    private fun llaveCatalogo(vm: CartViewModel) = "descuento-venta:$ID_CATALOGO:${vm.cartState.value.identidadDeVenta}:p100000"
    private fun llaveManual(vm: CartViewModel) = "descuento-venta:manual:${vm.cartState.value.identidadDeVenta}:m1500"

    /** El gerente pone su PIN para la llave que pida la caja (D21: lleva el carrito, así que se casa por prefijo y se guarda). */
    private val llavesPedidas = mutableListOf<String>()
    private fun pinDelGerente(prefijo: String, token: String? = "tok-gerente", mientrasTeclea: () -> Unit = {}) {
        coEvery { coordinador.preauthorize("discounts:apply", match { it.startsWith(prefijo) }, any()) } answers {
            llavesPedidas += secondArg<String>()
            mientrasTeclea()
            token != null
        }
        every { coordinador.tomarPreautorizado("discounts:apply", match { it.startsWith(prefijo) }) } returns token
    }
    private val prefijoCatalogo = "descuento-venta:$ID_CATALOGO:"

    // MARK: - Sin el permiso: PIN al tocar

    @Test
    fun `sin permiso el 10 por ciento del catalogo pide el PIN y con el del gerente se pone con su token`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        val estado = vm.cartState.value
        assertEquals(listOf(llaveCatalogo(vm)), llavesPedidas)
        assertEquals(ID_CATALOGO, estado.orderDiscount?.id)
        assertEquals(1000, estado.orderDiscountCents)
        assertEquals("tok-gerente", estado.autorizacionDeCuenta?.token)
        assertEquals(ID_CATALOGO, estado.autorizacionDeCuenta?.etiqueta)
        assertEquals("tok-gerente", estado.autorizacionQueViaja)
        assertFalse(estado.descuentoDeCuentaPideGerente(conPermiso = false))
        coVerify { coordinador.preauthorize("discounts:apply", llaveCatalogo(vm), "Descuento: 10% · 10 % (ahora −\$10.00)") }
    }

    @Test
    fun `sin permiso el manual pide el PIN con la etiqueta manual`() {
        pinDelGerente("descuento-venta:manual:", "tok-manual")
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(manual)

        assertEquals("manual", vm.cartState.value.autorizacionDeCuenta?.etiqueta)
        coVerify { coordinador.preauthorize("discounts:apply", llaveManual(vm), "Descuento: Descuento manual · \$15.00") }
        assertEquals("tok-manual", vm.cartState.value.autorizacionQueViaja)
    }

    @Test
    fun `P1 con el carrito vacio (rebaja en cero) tambien pide el PIN al tocarlo, sin monto, y sin el PIN no dice aplicado`() {
        pinDelGerente(prefijoCatalogo, token = null)
        val vm = carrito()

        vm.applyOrderDiscount(diezPorCiento)

        coVerify { coordinador.preauthorize("discounts:apply", llaveCatalogo(vm), "Descuento: 10% · 10 %") }
        assertNull(vm.cartState.value.orderDiscount)
    }

    @Test
    fun `P1 con el carrito vacio y el PIN del gerente se pone y cubre lo que se agregue despues`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito()

        vm.applyOrderDiscount(diezPorCiento)
        vm.addProduct(playera)

        val estado = vm.cartState.value
        assertEquals(1000, estado.orderDiscountCents)
        assertEquals("tok-gerente", estado.autorizacionQueViaja)
        assertFalse(estado.descuentoDeCuentaPideGerente(conPermiso = false))
    }

    @Test
    fun `sin PIN (cancelado) no se pone`() {
        pinDelGerente(prefijoCatalogo, token = null)
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `sin red no se pone ni se pide el PIN y lo dice`() {
        conectado.value = false
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(DESCUENTO_DE_CUENTA_SIN_RED, vm.avisoDeDescuento.value)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `con el PIN apagado en el negocio no se pone y lo dice`() {
        pinPrendido = false
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(DESCUENTO_DE_CUENTA_SIN_PERMISO, vm.avisoDeDescuento.value)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `sin Crear ordenes no se pone ni se pide el PIN y lo dice`() {
        permisos = listOf("orders:read") // (una lista vacía cae a los permisos de fábrica del puesto)
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(DESCUENTO_DE_CUENTA_SIN_PERMISO, vm.avisoDeDescuento.value)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `P1 como Square - si la cuenta crece despues del PIN el mismo token sigue viajando y no se pide otro`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)

        vm.addProduct(playera) // $200: el 10 % ya es $20

        val estado = vm.cartState.value
        assertEquals(2000, estado.orderDiscountCents)
        assertEquals("tok-gerente", estado.autorizacionQueViaja)
        assertFalse(estado.descuentoDeCuentaPideGerente(conPermiso = false))
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `P1 sin PIN vigente (carrito restaurado u otra sesion) el cobro se frena con su texto y no pide PIN (D9 A)`() {
        val vm = carrito().apply { addProduct(playera) }
        permisos = listOf("orders:create", "discounts:apply")
        vm.applyOrderDiscount(diezPorCiento) // lo puso alguien con el permiso
        permisos = listOf("orders:create") // «Cambiar usuario»: entra un mesero sin él

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }

        permisos = listOf("orders:create", "discounts:apply")
        assertFalse(vm.detenerCobroPorDescuentoDelCliente())
    }

    // MARK: - Lo que no cambia

    @Test
    fun `con el permiso se pone como hoy sin PIN`() {
        permisos = listOf("orders:create", "discounts:apply")
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertEquals(ID_CATALOGO, vm.cartState.value.orderDiscount?.id)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `el cupon, el que pide aprobacion y la cortesia de la cuenta no piden este PIN al tocar`() {
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento.copy(id = "d-gerente", requiresApproval = true))
        assertEquals("d-gerente", vm.cartState.value.orderDiscount?.id)
        vm.applyOrderDiscount(Discount(id = "cortesia_1733300000000", name = "Cortesía", value = 100.0, type = "PERCENTAGE", scope = "ORDER"))
        assertEquals("cortesia_1733300000000", vm.cartState.value.orderDiscount?.id)

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `sin permiso ni PIN vigente de ESTE descuento la venta pide gerente`() {
        val estado = CartState(
            items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)),
            orderDiscount = diezPorCiento,
        )
        assertTrue(estado.descuentoDeCuentaPideGerente(conPermiso = false))
        assertFalse(estado.descuentoDeCuentaPideGerente(conPermiso = true))
        val deEste = AutorizacionDeCuenta("t", ID_CATALOGO, venta = estado.identidadDeVenta, valor = "p100000")
        assertFalse(estado.copy(autorizacionDeCuenta = deEste).descuentoDeCuentaPideGerente(false))
        // Un PIN de OTRO descuento no sirve.
        assertTrue(estado.copy(autorizacionDeCuenta = deEste.copy(etiqueta = "manual")).descuentoDeCuentaPideGerente(false))
        // Uno de 6 días tampoco (el SERVIDOR lo vence a los 7).
        val viejo = deEste.copy(emitidoEnMs = System.currentTimeMillis() - com.avoqado.pos.pos.data.model.PIN_DE_CUENTA_VIGENCIA_MS)
        assertTrue(estado.copy(autorizacionDeCuenta = viejo).descuentoDeCuentaPideGerente(false))
        // D21: el de OTRO carrito, o de OTRO valor, tampoco (A2, A3).
        assertTrue(estado.copy(autorizacionDeCuenta = deEste.copy(venta = "otro-carrito-1234")).descuentoDeCuentaPideGerente(false))
        assertTrue(estado.copy(autorizacionDeCuenta = deEste.copy(valor = "p200000")).descuentoDeCuentaPideGerente(false))
    }

    // MARK: - Teclado: la venta con descuento crea su orden y lleva el token

    private val importe = OrderItemRequest(productId = null, name = "Otro importe", quantity = 1, unitPrice = 10000)

    @Test
    fun `Teclado con descuento de cuenta crea su orden y el token viaja en el cuerpo`() {
        val pedido = CreateOrderRequest(
            items = listOf(importe), subtotal = 10000, discount = 1000, total = 9000, paymentMethod = "CASH",
            descuentoDeCatalogoId = ID_CATALOGO, autorizacionDelDescuento = "tok-gerente", descuentoDeCuentaCreaOrden = true,
        )
        assertTrue(OrderRepository.aceptaCrearOrden(pedido))
        val cuerpo = Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(pedido, staffId = "s1")).jsonObject
        assertEquals("tok-gerente", cuerpo["autorizacionDelDescuento"]?.jsonPrimitive?.content)
        assertEquals(ID_CATALOGO, cuerpo["descuentoDeCatalogoId"]?.jsonPrimitive?.content)
        assertEquals(1000, cuerpo["discount"]?.jsonPrimitive?.content?.toInt())
        assertNull(cuerpo["descuentoDeCuentaCreaOrden"])
        // Sin la marca (no puede crear órdenes) o sin importe, sigue por el cobro rápido como hoy.
        assertFalse(OrderRepository.aceptaCrearOrden(pedido.copy(descuentoDeCuentaCreaOrden = false, descuentoDeCatalogoId = null)))
        assertFalse(OrderRepository.aceptaCrearOrden(pedido.copy(discount = 0, descuentoDeCatalogoId = null)))
    }

    @Test
    fun `descuento de cuenta libre - catalogo y manual si, cupon referido cliente aprobacion cortesia o cero no`() {
        val linea = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)
        fun libre(d: Discount) = CartState(items = listOf(linea), orderDiscount = d).descuentoDeCuentaLibre
        assertTrue(libre(diezPorCiento))
        assertTrue(libre(manual))
        assertFalse(libre(diezPorCiento.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE)))
        assertFalse(libre(diezPorCiento.copy(requiresApproval = true)))
        assertFalse(libre(diezPorCiento.copy(value = 0.0)))
        // La cortesía de toda la cuenta la juzga «Cortesía» (Codex r3 #5): en Teclado sigue por la vía rápida como hoy.
        assertFalse(libre(Discount(id = "cortesia_1733300000000", name = "Cortesía", value = 100.0, type = "PERCENTAGE", scope = "ORDER")))
        assertEquals(ID_CATALOGO, CartState(items = listOf(linea), orderDiscount = diezPorCiento).etiquetaDeCuenta)
        assertEquals("manual", CartState(items = listOf(linea), orderDiscount = manual).etiquetaDeCuenta)
    }

    // MARK: - D21 (hz:a3cf9914:D21): el PIN vale para ESE carrito y ESE valor

    @Test
    fun `D21 A1b - el valor de la llave - el porcentaje hacia arriba y el monto con el centavo que cobra la caja`() {
        assertEquals("p100000", valorDelPinDeCuenta(diezPorCiento))
        assertEquals("p123449", valorDelPinDeCuenta(diezPorCiento.copy(value = 12.3449)))
        assertEquals("p123457", valorDelPinDeCuenta(diezPorCiento.copy(value = 12.345649)))
        assertEquals("m1500", valorDelPinDeCuenta(manual))
        val raro = manual.copy(value = 15.005)
        val linea = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)
        assertEquals("m${CartState(items = listOf(linea), orderDiscount = raro).orderDiscountCents}", valorDelPinDeCuenta(raro))
    }

    @Test
    fun `D21 A3 - quitar el ultimo producto borra el PIN y lo que se agregue despues pide gerente`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        val renglon = vm.cartState.value.items.single().id

        vm.removeItem(renglon)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        vm.addProduct(playera)

        assertNull(vm.cartState.value.autorizacionQueViaja)
        assertTrue(vm.cartState.value.descuentoDeCuentaPideGerente(conPermiso = false))
    }

    @Test
    fun `D21 A3 - Quitar combo cuando era lo unico del carrito tambien borra el PIN (Codex plan r2 2)`() {
        pinDelGerente(prefijoCatalogo)
        val dosPorUno = com.avoqado.pos.pos.data.model.Promotion(
            id = "promo-2x1", name = "2x1", pricingMode = "PER_UNIT",
            groups = listOf(
                com.avoqado.pos.pos.data.model.PromotionGroup(
                    id = "g", name = "Cerveza",
                    options = listOf(
                        com.avoqado.pos.pos.data.model.PromotionOption(
                            id = "o", productId = "p-cerveza", quantity = 2, chargedQuantity = 1, productName = "Cerveza", productPriceCents = 5000,
                        ),
                    ),
                ),
            ),
        )
        val vm = carrito()
        assertTrue(vm.aplicarPromocion(dosPorUno, emptyMap()))
        vm.applyOrderDiscount(diezPorCiento)
        assertEquals("tok-gerente", vm.cartState.value.autorizacionQueViaja)

        vm.quitarPromocion(vm.cartState.value.items.single().promotionInstanceId!!)

        assertNull(vm.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `D21 A3 - bajar a cero el ultimo producto tambien borra el PIN, y quitar uno de dos no`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera); addProduct(Product(id = "gorra", name = "Gorra", priceValue = 50.0)) }
        vm.applyOrderDiscount(diezPorCiento)

        vm.decrementQuantity(vm.cartState.value.items.first { it.name == "Gorra" }.id)
        assertEquals("tok-gerente", vm.cartState.value.autorizacionQueViaja)
        vm.decrementQuantity(vm.cartState.value.items.single().id)

        assertTrue(vm.cartState.value.items.isEmpty())
        assertNull(vm.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `D21 A4 - el cuerpo lleva ventaDelDescuento con el PIN, y sin PIN el cuerpo no cambia`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        val estado = vm.cartState.value
        assertEquals(estado.identidadDeVenta, estado.ventaDelDescuentoQueViaja)

        val pedido = CreateOrderRequest(
            items = listOf(importe), subtotal = 10000, discount = 1000, total = 9000, paymentMethod = "CASH",
            autorizacionDelDescuento = "tok-gerente", ventaDelDescuento = estado.identidadDeVenta,
        )
        val cuerpo = Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(pedido, staffId = "s1")).jsonObject
        assertEquals(estado.identidadDeVenta, cuerpo["ventaDelDescuento"]?.jsonPrimitive?.content)
        assertEquals(10000, cuerpo["subtotal"]?.jsonPrimitive?.content?.toInt())
        val sinPin = Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(pedido.copy(autorizacionDelDescuento = null, ventaDelDescuento = null), staffId = "s1")).jsonObject
        assertNull(sinPin["ventaDelDescuento"])
        // Con el permiso (sin PIN) tampoco viaja.
        assertNull(estado.copy(autorizacionDeCuenta = null).ventaDelDescuentoQueViaja)
    }

    @Test
    fun `D21 r1 2 - con el carrito vacio el GERENTE lee el valor que autoriza (monto fijo y porcentaje con decimales)`() {
        pinDelGerente("descuento-venta:manual:", token = null)
        val vm = carrito()
        vm.applyOrderDiscount(manual)
        coVerify { coordinador.preauthorize("discounts:apply", llaveManual(vm), "Descuento: Descuento manual · \$15.00") }

        val vm2 = carrito().apply { addProduct(Product(id = "chico", name = "Chico", priceValue = 10.0)) }
        vm2.applyOrderDiscount(manual)
        // $15 sobre una cuenta de $10: hoy rebaja $10, pero el PIN cubre $15 si la cuenta crece.
        coVerify { coordinador.preauthorize("discounts:apply", llaveManual(vm2), "Descuento: Descuento manual · \$15.00 (ahora −\$10.00)") }

        pinDelGerente(prefijoCatalogo, token = null)
        val doceYMedio = diezPorCiento.copy(name = "Promo", value = 12.5)
        val vm3 = carrito()
        vm3.applyOrderDiscount(doceYMedio)
        coVerify { coordinador.preauthorize("discounts:apply", match { it.endsWith(":p125000") }, "Descuento: Promo · 12.5 %") }
    }

    @Test
    fun `D21 r1 1 - cambiar de cliente (o quitarlo) borra el PIN, ponerle cliente despues del PIN lo conserva`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.setSelectedCustomer("cli-ana", "Ana")
        assertEquals("tok-gerente", vm.cartState.value.autorizacionQueViaja)

        vm.setSelectedCustomer("cli-luis", "Luis")
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        assertNull(vm.cartState.value.ventaDelDescuentoQueViaja)
        assertTrue(vm.cartState.value.descuentoDeCuentaPideGerente(conPermiso = false))

        val vm2 = carrito().apply { addProduct(playera) }
        vm2.setSelectedCustomer("cli-ana", "Ana")
        vm2.applyOrderDiscount(diezPorCiento)
        vm2.setSelectedCustomer(null)
        assertNull(vm2.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `D21 r2 1 - el cliente cambia mientras el GERENTE teclea - su PIN no se pone en la venta del otro y se dice`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = { vm.setSelectedCustomer("cli-luis", "Luis") })
        vm = carrito().apply { addProduct(playera) }
        vm.setSelectedCustomer("cli-ana", "Ana")

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        assertEquals(DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA, vm.avisoDeDescuento.value)

        // Quitar el cliente mientras teclea, igual.
        lateinit var vm2: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = { vm2.setSelectedCustomer(null) })
        vm2 = carrito().apply { addProduct(playera) }
        vm2.setSelectedCustomer("cli-ana", "Ana")
        vm2.applyOrderDiscount(diezPorCiento)
        assertNull(vm2.cartState.value.autorizacionDeCuenta)

        // Ponerle cliente a una venta sin cliente mientras teclea lo conserva (como después del PIN, A5).
        lateinit var vm3: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = { vm3.setSelectedCustomer("cli-ana", "Ana") })
        vm3 = carrito().apply { addProduct(playera) }
        vm3.applyOrderDiscount(diezPorCiento)
        assertEquals("tok-gerente", vm3.cartState.value.autorizacionQueViaja)
    }

    @Test
    fun `D21 r3 1 - sin cliente, ponerle a Ana y cambiarla por Luis mientras el GERENTE teclea - su PIN no se pone y se dice`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = {
            vm.setSelectedCustomer("cli-ana", "Ana")
            vm.setSelectedCustomer("cli-luis", "Luis")
        })
        vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        assertEquals(DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA, vm.avisoDeDescuento.value)
    }

    @Test
    fun `D21 r3 2 - quitar el ultimo producto mientras el GERENTE teclea - su PIN no vuelve al carrito vacio y se dice`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = { vm.removeItem(vm.cartState.value.items.single().id) })
        vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento)

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
        assertEquals(DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA, vm.avisoDeDescuento.value)
        // Lo que se agregue después no hereda nada: el descuento se vuelve a tocar y se pide el PIN otra vez.
        vm.addProduct(playera)
        assertNull(vm.cartState.value.autorizacionQueViaja)

        // Con el carrito ya vacío al pedirlo (P1), agregar productos mientras teclea lo conserva.
        lateinit var vm2: CartViewModel
        pinDelGerente(prefijoCatalogo, mientrasTeclea = { vm2.addProduct(playera) })
        vm2 = carrito()
        vm2.applyOrderDiscount(diezPorCiento)
        assertEquals("tok-gerente", vm2.cartState.value.autorizacionQueViaja)
    }

    @Test
    fun `D21 r2 2 - un monto fijo enorme se lee tal cual en el teclado del GERENTE (sin desbordar)`() {
        assertEquals("\$30,000,000.00", valorLegibleDelPinDeCuenta(manual.copy(value = 30_000_000.0)))
        assertEquals("\$15.50", valorLegibleDelPinDeCuenta(manual.copy(value = 15.5)))
    }

    /**
     * D14 (hz:a3cf9914:D14): el SERVIDOR gasta el PIN sólo si su valor cubre lo que rebaja la venta (`cubreElImporte`). Una cortesía
     * rebaja el 100 % aunque su `value` guardado sea otro (0, o los pesos de un fijo anterior): atado a ese otro, la venta era un 403.
     */
    @Test
    fun `D14 - el PIN de una cortesia del catalogo vale por el 100 por ciento que rebaja, no por su valor guardado`() {
        for (guardado in listOf(0.0, 50.0, 100.0)) {
            llavesPedidas.clear()
            pinDelGerente(prefijoCatalogo)
            val vm = carrito().apply { addProduct(playera) }

            vm.applyOrderDiscount(diezPorCiento.copy(name = "Cortesía de la casa", value = guardado, type = "COMP"))

            val estado = vm.cartState.value
            val llave = "descuento-venta:$ID_CATALOGO:${estado.identidadDeVenta}:p1000000"
            assertEquals("guardada en $guardado", 10000, estado.orderDiscountCents)
            assertEquals("guardada en $guardado", listOf(llave), llavesPedidas)
            assertEquals("tok-gerente", estado.autorizacionQueViaja)
            coVerify { coordinador.preauthorize("discounts:apply", llave, "Descuento: Cortesía de la casa · 100 % (ahora −\$100.00)") }
        }
    }

    @Test
    fun `D14 - una cortesia con maximo rebaja y le ensena al gerente solo ese maximo`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }

        vm.applyOrderDiscount(diezPorCiento.copy(name = "Cortesía", value = 0.0, type = "COMP", maxDiscountAmount = 40.0))

        val estado = vm.cartState.value
        assertEquals(4000, estado.orderDiscountCents)
        coVerify {
            coordinador.preauthorize(
                "discounts:apply", "descuento-venta:$ID_CATALOGO:${estado.identidadDeVenta}:p1000000", "Descuento: Cortesía · 100 % (ahora −\$40.00)",
            )
        }
    }

    // MARK: - D9 (hz:cf6cbc51:D9): el PIN que gastó una venta anulada

    @Test
    fun `D9 - anular el cobro suelta SOLO el PIN que gasto esa venta y el siguiente cobro pide gerente`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento, com.avoqado.pos.pos.domain.MotivoElegido("Cliente frecuente"))
        val generacion = vm.cartState.value.generacionDelPinDeCuenta

        vm.soltarPinDeCuentaGastado("tok-de-otra-venta")
        assertEquals("tok-gerente", vm.cartState.value.autorizacionQueViaja)

        vm.soltarPinDeCuentaGastado("tok-gerente")
        val estado = vm.cartState.value
        assertNull(estado.autorizacionDeCuenta)
        assertEquals(generacion + 1, estado.generacionDelPinDeCuenta)
        assertEquals(ID_CATALOGO, estado.orderDiscount?.id)
        assertEquals("Cliente frecuente", estado.orderDiscountReason)
        assertTrue(estado.descuentoDeCuentaPideGerente(conPermiso = false))
    }

    @Test
    fun `D9 - al cobrar sin PIN vigente sale ahi mismo el teclado del GERENTE y con su PIN el siguiente Cobrar ya sale`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento, com.avoqado.pos.pos.domain.MotivoElegido("Cliente frecuente"))
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = "tok-otra-vez")

        assertTrue(vm.detenerCobroPorDescuentoDelCliente()) // este toque no abre el cobro (Codex D9 r1 #4 a #6)

        val estado = vm.cartState.value
        assertNull(vm.avisoDeDescuento.value)
        assertEquals(llaveCatalogo(vm), llavesPedidas.last())
        assertEquals("tok-otra-vez", estado.autorizacionQueViaja)
        assertEquals(ID_CATALOGO, estado.orderDiscount?.id)
        assertEquals("Cliente frecuente", estado.orderDiscountReason)
        // Ya con el PIN, el siguiente «Cobrar» pasa la puerta sin pedirlo otra vez.
        assertFalse(vm.detenerCobroPorDescuentoDelCliente())
        coVerify(exactly = 2) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `D9 - si el GERENTE cierra su teclado al cobrar no se cobra y el descuento se queda`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = null)

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        assertEquals(ID_CATALOGO, vm.cartState.value.orderDiscount?.id)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `D9 - sin red al cobrar lo dice y no pide el PIN`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        conectado.value = false

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        assertEquals(DESCUENTO_DE_CUENTA_SIN_RED, vm.avisoDeDescuento.value)
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) } // sólo el de tocar el descuento
    }

    @Test
    fun `D9 - el cliente cambia mientras el GERENTE teclea al cobrar - no se pone ni se cobra y se dice`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo)
        vm = carrito().apply { addProduct(playera) }
        vm.setSelectedCustomer("cli-ana", "Ana")
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = "tok-otra-vez", mientrasTeclea = { vm.setSelectedCustomer("cli-luis", "Luis") })

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        assertNull(vm.cartState.value.autorizacionDeCuenta)
        assertEquals(DESCUENTO_DE_CUENTA_CAMBIO_LA_VENTA, vm.avisoDeDescuento.value)
    }

    @Test
    fun `D9 - quitar el descuento mientras el GERENTE teclea al cobrar - su PIN no se pone ni se cobra`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo)
        vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = "tok-otra-vez", mientrasTeclea = { vm.applyOrderDiscount(null) })

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDeCuenta)
    }

    @Test
    fun `D9 - el doble toque en Cobrar mientras el GERENTE teclea no pide un segundo PIN`() {
        lateinit var vm: CartViewModel
        pinDelGerente(prefijoCatalogo)
        vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = "tok-otra-vez", mientrasTeclea = {
            assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        })

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        coVerify(exactly = 2) { coordinador.preauthorize(any(), any(), any()) } // el de tocar y UNO al cobrar
    }

    @Test
    fun `D9 A - vaciar el carrito tras soltar el PIN gastado borra la marca - la venta nueva vuelve al aviso de siempre`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        assertTrue(vm.pidePinAlCobrar)

        vm.removeItem(vm.cartState.value.items.single().id)
        vm.addProduct(playera)

        assertFalse(vm.pidePinAlCobrar)
        assertTrue(vm.cartState.value.descuentoDeCuentaPideGerente(conPermiso = false)) // D21 A3: el descuento se queda sin PIN
        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) } // sólo el de tocar
    }

    @Test
    fun `D9 A - con el PIN puesto otra vez la marca se va`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        pinDelGerente(prefijoCatalogo, token = "tok-otra-vez")

        vm.detenerCobroPorDescuentoDelCliente()

        assertFalse(vm.pidePinAlCobrar)
        assertEquals("tok-otra-vez", vm.cartState.value.autorizacionQueViaja)
    }

    @Test
    fun `D9 r3 2 - cambiar de cliente tras soltar el PIN gastado vuelve al aviso de quitar y volver a poner`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.setSelectedCustomer("cli-ana", "Ana")
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")

        vm.setSelectedCustomer("cli-luis", "Luis")

        assertFalse(vm.pidePinAlCobrar)
        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) } // sólo el de tocar
    }

    @Test
    fun `D9 r4 1 - abrir otro cobro tras soltar el PIN borra la marca - lo que siga vuelve al aviso`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")

        vm.abrirCobro() // p. ej. la venta salió sin el descuento (compra mínima) y su orden pudo quedar viva
        vm.cerrarCobro(null, null)

        assertFalse(vm.pidePinAlCobrar)
        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) } // sólo el de tocar
    }

    @Test
    fun `D9 r5 1 - cualquier cambio del carrito tras soltar el PIN (cantidad o premio) vuelve al aviso`() {
        pinDelGerente(prefijoCatalogo)
        val vm = carrito().apply { addProduct(playera); addProduct(playera) }
        vm.applyOrderDiscount(diezPorCiento)
        vm.soltarPinDeCuentaGastado("tok-gerente")
        assertTrue(vm.pidePinAlCobrar)

        vm.addProduct(playera) // p. ej. baja y sube la cantidad, o quita un premio para volver a alcanzar el mínimo

        assertFalse(vm.pidePinAlCobrar)
        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
        coVerify(exactly = 1) { coordinador.preauthorize(any(), any(), any()) } // sólo el de tocar
    }
}
