package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketSession
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.DescuentoDelCliente
import com.avoqado.pos.giftcards.domain.FotoDeLaVenta
import com.avoqado.pos.loyalty.data.FichaDelEscaneo
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.CUPON_NO_SE_COMBINA_CON_PREMIO
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutorizacionDelDescuento
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.PromotionGroup
import com.avoqado.pos.pos.data.model.PromotionOption
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.referrals.domain.model.ValidationResult as ReferralValidationResult
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * D2 · el carrito de Mostrador pone solo el descuento que el negocio le asignó al cliente (spec 2026-11-11, «Bloque C v3»):
 * con `discounts:apply` se pone; sin él, aviso y PIN del gerente atado al monto; «Quitar» vale para esta venta; nunca conviven
 * dos descuentos de cuenta (ni con el premio ni con un combo); el carrito guardado y la foto conservan marca, token, tope y
 * «quitados»; y un carrito restaurado por otra sesión sin permiso ni token frena antes de crear nada.
 */
class CartViewModelDescuentoDelClienteTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val coordinador = mockk<ManagerOverrideCoordinator>(relaxed = true)
    private val conectado = MutableStateFlow(true)
    private val monitor = mockk<ConnectivityMonitor>(relaxed = true)
    private val cola = mockk<PayLaterQueue>(relaxed = true)
    private val validarReferido = mockk<ValidateReferralUseCase>(relaxed = true)
    private val mesa = TableSession()

    /** Los permisos efectivos de la sesión: cada prueba decide si trae `discounts:apply`. */
    private var permisos: List<String> = listOf("discounts:apply")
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
        every { secureStorage.selectedStaffNameForCurrentVenue } returns "Jose Tester"
        every { secureStorage.venuePermissions } answers { permisos }
        every { secureStorage.managerPinOverrideEnabled } answers { pinPrendido }
        every { monitor.isConnected } returns conectado
        every { monitor.isServerReachable } returns MutableStateFlow(true)
        coEvery { staffRepository.getActiveStaff() } returns Result.success(listOf(StaffMember(id = "staff-99", firstName = "Jose", lastName = "Tester")))
    }

    private fun carrito(
        repo: SavedCartsRepository = SavedCartsRepository(PrefsDeDosCapas().context),
        vales: AreaTicketRepository = areaTicketRepository,
        ajustes: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository? = null,
        semilla: ClassCheckoutSeed = classCheckoutSeed,
    ): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = repo,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = orderRepository,
        staffRepository = staffRepository,
        classCheckoutSeed = semilla,
        validateReferralUseCase = validarReferido,
        planManager = PlanManager(secureStorage),
        tableSession = mesa,
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = vales,
        walletScanRepository = mockk(relaxed = true),
        connectivityMonitor = monitor,
        payLaterQueue = cola,
        managerOverrideCoordinator = coordinador,
        tpvSettingsRepository = ajustes,
    )

    private val playera = Product(id = "playera", name = "Playera", priceValue = 100.0)
    private val gorra = Product(id = "gorra", name = "Gorra", priceValue = 20.0)
    private val cecilia = Customer(
        id = "c-cecilia",
        firstName = "FULLTEST-Cecilia",
        descuentoDelCliente = DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 10.0),
    )
    private val ernesto = Customer(
        id = "c-ernesto",
        firstName = "FULLTEST-Ernesto",
        descuentoDelCliente = DescuentoDelCliente("d-50", "Vecino", "FIXED_AMOUNT", 50.0),
    )
    private val manual = Discount(id = "m-5", name = "Manual 5 %", value = 5.0, type = "PERCENTAGE", scope = "ORDER")
    private val premio = PremioPorAplicar(id = "r1", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 20.0)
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
                        id = "o-cerveza", productId = "p-cerveza", quantity = 2, chargedQuantity = 1,
                        productName = "Cerveza", productPriceCents = 5000,
                    ),
                ),
            ),
        ),
    )
    private val llaveCecilia = "descuento-cliente:c-cecilia:d-10:1000"

    private fun CartViewModel.conPlayeraYCecilia() = apply {
        addProduct(playera)
        setSelectedCustomer(cecilia)
    }

    private fun autorizarConPin(vm: CartViewModel, llave: String = llaveCecilia, token: String = "tok-1") {
        coEvery { coordinador.preauthorize("discounts:apply", llave, any()) } returns true
        every { coordinador.tomarPreautorizado("discounts:apply", llave) } returns token
        vm.pedirAutorizacionDelDescuento()
    }

    // MARK: - 6a · con permiso se pone solo

    @Test
    fun `6a con discounts apply elegir a Cecilia pone su 10 por ciento en 100 y cobra 90`() {
        val vm = carrito().conPlayeraYCecilia()

        val estado = vm.cartState.value
        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, estado.orderDiscount?.source)
        assertEquals("d-10", estado.orderDiscount?.id)
        assertEquals(1000, estado.orderDiscountCents)
        assertEquals(9000, estado.totalCents)
        assertNull(vm.avisoDescuentoDelCliente.value)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
    }

    @Test
    fun `6a2 un cliente que llega de una busqueda nueva trae su descuento aunque la memoria de clientes este llena`() {
        // La lista de clientes pasa el objeto que recibió (con su descuento): el carrito nunca lo vuelve a buscar en la memoria,
        // que deja de guardar a los 500. Este cliente no está en ninguna memoria: sólo llega en el objeto.
        val deUnaBusquedaNueva = cecilia.copy(id = "c-cliente-501")
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(deUnaBusquedaNueva)

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
        // La tarjeta escaneada del MISMO cliente no trae su descuento: no se lo quita.
        vm.setSelectedCustomer("c-cliente-501", "FULLTEST-Cecilia")
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
    }

    // MARK: - 6b · sin permiso: aviso y PIN atado al monto

    @Test
    fun `6b sin permiso no se pone, avisa y el PIN se ata al monto que vio el gerente`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()

        assertNull(vm.cartState.value.orderDiscount)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("FULLTEST-Cecilia tiene 10 % de descuento. Tu puesto no puede aplicarlo.", aviso.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)
        assertEquals("Pedir autorización", aviso.boton)

        autorizarConPin(vm)

        coVerify(exactly = 1) {
            coordinador.preauthorize("discounts:apply", llaveCecilia, "Descuento de FULLTEST-Cecilia −$10.00")
        }
        val estado = vm.cartState.value
        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, estado.orderDiscount?.source)
        assertEquals(1000, estado.orderDiscountCents)
        assertEquals(AutorizacionDelDescuento("tok-1", 1000, "c-cecilia", "d-10"), estado.autorizacionDelDescuento)
        assertNull(vm.avisoDescuentoDelCliente.value)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
    }

    @Test
    fun `6b con el PIN apagado el aviso no ofrece pedir autorizacion`() {
        permisos = listOf("orders:read")
        pinPrendido = false
        val vm = carrito().conPlayeraYCecilia()

        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertNull(aviso.accion)
        assertNull(aviso.boton)
    }

    @Test
    fun `na5c51e4 el carrito sigue el PIN vigente de los ajustes, no el guardado`() {
        permisos = listOf("orders:read")
        pinPrendido = false // lo guardado dice apagado; el refresco suave ya lo prendió
        val ajustes = mockk<com.avoqado.pos.tpvsettings.data.TpvSettingsRepository>(relaxed = true)
        every { ajustes.managerPinOverrideEnabled } returns MutableStateFlow(true)
        val vm = carrito(ajustes = ajustes).conPlayeraYCecilia()

        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, vm.avisoDescuentoDelCliente.value!!.accion)
    }

    @Test
    fun `6b el gerente cancela el PIN y no se pone nada`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        coEvery { coordinador.preauthorize("discounts:apply", llaveCecilia, any()) } returns false

        vm.pedirAutorizacionDelDescuento()

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDelDescuento)
    }

    // MARK: - 6c · Quitar, cambiar y quitar al cliente

    @Test
    fun `6c Quitar y volver a elegir a Cecilia no lo regresa`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.quitarDescuentoDelCliente()
        assertNull(vm.cartState.value.orderDiscount)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)

        vm.setSelectedCustomer(null)
        vm.setSelectedCustomer(cecilia)
        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.avisoDescuentoDelCliente.value)
    }

    @Test
    fun `6c cambiar a Ernesto quita el de Cecilia y pone el de Ernesto, y quitar al cliente quita el suyo`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.setSelectedCustomer(ernesto)
        assertEquals("d-50", vm.cartState.value.orderDiscount?.id)
        assertEquals(5000, vm.cartState.value.orderDiscountCents)

        vm.setSelectedCustomer(null)
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `6c quitar el descuento desde la hoja de descuentos tambien cuenta como Quitar`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.applyOrderDiscount(null)

        assertNull(vm.cartState.value.orderDiscount)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
    }

    // MARK: - 6d · nunca conviven dos (en los dos sentidos)

    @Test
    fun `6d un descuento manual encima quita el del cliente, queda quitado y avisa`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.applyOrderDiscount(manual)

        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
        assertTrue(vm.avisoDeDescuento.value!!.startsWith("Se quitó el descuento de FULLTEST-Cecilia"))
        // Y quitar el manual no lo regresa: se quitó en esta venta.
        vm.applyOrderDiscount(null)
        assertNull(vm.cartState.value.orderDiscount)
    }

    @Test
    fun `6d un cupon encima quita el del cliente`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.applyOrderDiscount(manual.copy(id = "cupon", couponCode = "HOLA10"))

        assertEquals("HOLA10", vm.cartState.value.couponCode)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
    }

    @Test
    fun `P1 D1 - con un cupon puesto el premio no se aplica y se dice - al reves tampoco`() = runTest {
        val cupon = manual.copy(id = "cupon", couponCode = "HOLA10")

        val conCupon = carrito().apply { addProduct(playera); applyOrderDiscount(cupon) }
        val antes = conCupon.cartState.value.totalCents
        assertFalse(conCupon.setPendingStampReward(premio))
        assertNull(conCupon.cartState.value.pendingStampReward)
        assertEquals("HOLA10", conCupon.cartState.value.couponCode)
        assertEquals(antes, conCupon.cartState.value.totalCents)
        assertEquals(CUPON_NO_SE_COMBINA_CON_PREMIO, conCupon.avisoDeDescuento.value)
        // Quita el cupón: el premio ya entra.
        conCupon.applyOrderDiscount(null)
        assertTrue(conCupon.setPendingStampReward(premio))

        // El cupón se validó antes de escanear la tarjeta y se aplica después.
        val conPremio = carrito().apply { addProduct(playera); setPendingStampReward(premio) }
        conPremio.applyOrderDiscount(cupon)
        assertNull(conPremio.cartState.value.orderDiscount)
        assertEquals(premio, conPremio.cartState.value.pendingStampReward)
        assertEquals(CUPON_NO_SE_COMBINA_CON_PREMIO, conPremio.avisoDeDescuento.value)

        // Un descuento que no es cupón sigue conviviendo con el premio, y quitar el premio no pasa por este freno.
        conPremio.consumeAvisoDeDescuento()
        conPremio.applyOrderDiscount(manual)
        assertEquals(manual, conPremio.cartState.value.orderDiscount)
        assertTrue(conPremio.setPendingStampReward(null))
        assertNull(conPremio.avisoDeDescuento.value)
    }

    @Test
    fun `6d el premio de sellos despues del descuento del cliente lo quita, nunca suman dos`() {
        val vm = carrito().conPlayeraYCecilia()

        assertTrue(vm.setPendingStampReward(premio))

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals("r1", vm.cartState.value.pendingStampReward?.id)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
        assertEquals(10000 - 2000, vm.cartState.value.totalCents)
    }

    @Test
    fun `6d agregar un combo quita el del cliente`() {
        val vm = carrito().conPlayeraYCecilia()

        assertTrue(vm.aplicarPromocion(dosPorUno, emptyMap()))

        assertNull(vm.cartState.value.orderDiscount)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
    }

    @Test
    fun `6d con un manual ya puesto no se pone y Usar el de Cecilia lo reemplaza`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        vm.setSelectedCustomer(cecilia)

        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("FULLTEST-Cecilia tiene 10 % de descuento.", aviso.texto)
        assertEquals("Usar el de FULLTEST-Cecilia", aviso.boton)
        assertEquals(AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE, aviso.accion)

        vm.usarDescuentoDelCliente()

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(9000, vm.cartState.value.totalCents)
        assertNull(vm.avisoDescuentoDelCliente.value)
    }

    @Test
    fun `6d con el premio ya puesto no se pone y Usar el de Cecilia quita el premio`() {
        val vm = carrito()
        vm.addProduct(playera)
        // La tarjeta escaneada liga al cliente (sin su descuento) y su premio; luego llega de la lista con su descuento.
        vm.setSelectedCustomer("c-cecilia", "FULLTEST-Cecilia")
        vm.setPendingStampReward(premio)
        vm.setSelectedCustomer(cecilia)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE, vm.avisoDescuentoDelCliente.value?.accion)

        vm.usarDescuentoDelCliente()

        assertNull(vm.cartState.value.pendingStampReward)
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(9000, vm.cartState.value.totalCents)
    }

    @Test
    fun `6d con un combo ya puesto no se pone y lo dice`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.setSelectedCustomer(cecilia)

        assertNull(vm.cartState.value.orderDiscount)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("Con combos en la cuenta el descuento de FULLTEST-Cecilia no se pone solo.", aviso.texto)
        assertNull(aviso.accion)
    }

    // MARK: - 6e · el tope del PIN

    @Test
    fun `6e si la cuenta crece despues del PIN y pasa el tope se pide otra vez, y al bajar vuelve a servir`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        autorizarConPin(vm)

        vm.addProduct(gorra)
        assertEquals(1200, vm.cartState.value.orderDiscountCents)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("El descuento de FULLTEST-Cecilia subió a $12.00: pide autorización otra vez.", aviso.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)
        assertFalse(vm.puedeCrearOrdenConDescuentoDelCliente())

        val renglonGorra = vm.cartState.value.items.first { it.name == "Gorra" }.id
        vm.removeItem(renglonGorra)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
        assertNull(vm.avisoDescuentoDelCliente.value)
    }

    // MARK: - 6f · persistencia

    @Test
    fun `6f guardar y restaurar el carrito conserva marca, token, tope y quitados`() {
        val prefs = PrefsDeDosCapas()
        val vm = conTokenYUnQuitado(carrito(SavedCartsRepository(prefs.context)))
        assertTrue(vm.saveCurrentCart("Cecilia"))

        val guardado = SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single()
        val otro = carrito()
        otro.restoreSavedCart(guardado)

        comprobarRestaurado(otro)
    }

    @Test
    fun `6f la foto de la venta conserva marca, token, tope y quitados`() {
        val vm = conTokenYUnQuitado(carrito())
        val foto = Json.decodeFromString(FotoDeLaVenta.serializer(), Json.encodeToString(FotoDeLaVenta.serializer(), vm.fotoDeLaVenta()))

        val otro = carrito()
        assertTrue(otro.restaurarFoto(foto))

        comprobarRestaurado(otro)
    }

    /** Ernesto quitado con permiso; luego, sin permiso, Cecilia con el PIN del gerente (tope $10.00). */
    private fun conTokenYUnQuitado(vm: CartViewModel): CartViewModel {
        vm.addProduct(playera)
        vm.setSelectedCustomer(ernesto)
        vm.quitarDescuentoDelCliente()
        permisos = listOf("orders:read")
        vm.setSelectedCustomer(cecilia)
        autorizarConPin(vm)
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
        return vm
    }

    private fun comprobarRestaurado(vm: CartViewModel) {
        val estado = vm.cartState.value
        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, estado.orderDiscount?.source)
        assertEquals(1000, estado.orderDiscountCents)
        assertEquals(AutorizacionDelDescuento("tok-1", 1000, "c-cecilia", "d-10"), estado.autorizacionDelDescuento)
        assertEquals(setOf("c-ernesto"), estado.descuentosDeClienteQuitados)
        val cliente = vm.selectedCustomer.value!!
        assertEquals("c-cecilia", cliente.id)
        assertEquals("FULLTEST-Cecilia", cliente.name)
        assertEquals("d-10", cliente.descuentoDelCliente?.discountId)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
        assertNull(vm.avisoDescuentoDelCliente.value)
    }

    // MARK: - hz:a3cf9914:D14 · el DUEÑO volvió cortesía el descuento de un carrito guardado (Codex r2 #2)

    @Test
    fun `D14 el que pedia aprobacion y hoy es cortesia no pide un codigo que el SERVIDOR ya no espera`() {
        val conAprobacion = manual.copy(requiresApproval = true)
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        val antes = carrito(repo).apply { addProduct(playera); applyOrderDiscount(conAprobacion) }
        assertTrue(antes.cartState.value.pideAprobacionDeGerente)
        assertTrue(antes.saveCurrentCart("Barra"))
        every { discountsRepository.discounts } returns MutableStateFlow(listOf(conAprobacion.copy(type = "COMP")))

        val vm = carrito()
        vm.restoreSavedCart(repo.savedCarts.value.single())
        assertEquals("lo que se le dijo a la clienta", 9500, vm.cartState.value.totalCents)
        assertFalse(vm.cartState.value.pideAprobacionDeGerente)
        assertFalse("quien puede aplicar descuentos la cobra", vm.detenerCobroPorDescuentoDelCliente())

        permisos = listOf("orders:read")
        assertTrue("quien no puede, como cualquier carrito guardado", vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(DESCUENTO_DE_CUENTA_PIDE_GERENTE, vm.avisoDeDescuento.value)
    }

    // MARK: - 6g · re-revisión antes de crear la orden

    @Test
    fun `6g carrito restaurado por otra sesion sin permiso ni token frena Cobrar y Pagar despues con el texto del 403`() = runTest {
        val prefs = PrefsDeDosCapas()
        val conPermiso = carrito(SavedCartsRepository(prefs.context)).conPlayeraYCecilia()
        assertTrue(conPermiso.saveCurrentCart("Cecilia"))
        val guardado = SavedCartsRepository(prefs.reiniciarProceso().context).savedCarts.value.single()

        permisos = listOf("orders:read")
        val vm = carrito()
        vm.restoreSavedCart(guardado)
        val texto403 = "Tu puesto no puede aplicar el descuento de FULLTEST-Cecilia. Pide autorización o quítalo."

        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, vm.cartState.value.orderDiscount?.source)
        assertFalse(vm.puedeCrearOrdenConDescuentoDelCliente())
        assertEquals(texto403, vm.avisoDescuentoDelCliente.value?.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, vm.avisoDescuentoDelCliente.value?.accion)

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())
        assertEquals(texto403, vm.avisoDeDescuento.value)

        val diferida = vm.createPayLaterOrder("c-cecilia")
        assertEquals(ResultadoPagarDespues.Error(texto403), diferida)
        coVerify(exactly = 0) { cola.guardar(any()) }
        coVerify(exactly = 0) { cola.mandar(any(), any()) }
        assertEquals(1, vm.cartState.value.items.size)

        // Control: con el mismo carrito de prueba y una sesión CON permiso, «Pagar después» sí llega a escribir la cuenta en la fila
        // (que aquí no se guarda): el freno de arriba es el del descuento, no el de la prueba.
        permisos = listOf("discounts:apply")
        val conPermisoAhora = carrito().conPlayeraYCecilia()
        assertEquals(ResultadoPagarDespues.Error(PAGAR_DESPUES_NO_SE_GUARDO), conPermisoAhora.createPayLaterOrder("c-cecilia"))
        coVerify(exactly = 1) { cola.guardar(any()) }
    }

    @Test
    fun `6g con permiso propio el cobro no se frena`() {
        val vm = carrito().conPlayeraYCecilia()

        assertFalse(vm.detenerCobroPorDescuentoDelCliente())
        assertNull(vm.avisoDeDescuento.value)
    }

    // MARK: - 7b · «Pagar después» manda el mismo cuerpo que el cobro

    @Test
    fun `7b Pagar despues manda la etiqueta y el token en linea y en la fila de reenvio, con la misma llave`() = runTest {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        autorizarConPin(vm)
        val fila = io.mockk.slot<com.avoqado.pos.payment.data.PayLaterRow>()
        val enLinea = io.mockk.slot<String>()
        coEvery { cola.guardar(capture(fila)) } returns true
        coEvery { cola.mandar(any(), capture(enLinea)) } returns com.avoqado.pos.payment.data.DesenlacePagarDespues.SinRespuesta

        vm.createPayLaterOrder("c-cecilia")

        val cuerpos = listOf(enLinea.captured to false, fila.captured.cuerpo to true).map { (texto, reenvio) ->
            org.json.JSONObject(texto).also { c ->
                assertEquals("PAY_LATER", c.getString("paymentMethod"))
                assertEquals("c-cecilia", c.getString("customerId"))
                assertEquals(1000, c.getInt("discount"))
                assertEquals("d-10", c.getJSONObject("descuentoDelCliente").getString("discountId"))
                assertEquals(1000, c.getJSONObject("descuentoDelCliente").getInt("montoCents"))
                assertEquals("tok-1", c.getString("autorizacionDelDescuento"))
                assertEquals(reenvio, c.optBoolean("isOfflineReplay", false))
            }
        }
        assertEquals("el token no cambia la llave", cuerpos[0].getString("externalId"), cuerpos[1].getString("externalId"))
    }

    // MARK: - 6h · sin red

    @Test
    fun `6h sin permiso y sin red pedir autorizacion dice que necesita internet y no abre el teclado`() {
        permisos = listOf("orders:read")
        conectado.value = false
        val vm = carrito().conPlayeraYCecilia()

        vm.pedirAutorizacionDelDescuento()

        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
        assertEquals(
            "Sin conexión: pedir la autorización del descuento de FULLTEST-Cecilia necesita internet.",
            vm.avisoDescuentoDelCliente.value?.texto,
        )
        assertNull(vm.cartState.value.orderDiscount)
    }

    @Test
    fun `6h con permiso propio y sin red se pone igual`() {
        conectado.value = false
        val vm = carrito().conPlayeraYCecilia()

        assertEquals(1000, vm.cartState.value.orderDiscountCents)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
    }

    // MARK: - Ronda 1 de revisión

    @Test
    fun `R1 con una mesa cobrandose el descuento del cliente no se pone ni se avisa`() {
        mesa.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.PAYING))
        val vm = carrito()
        vm.addCustomAmount("Otro importe", 10000)
        vm.setSelectedCustomer(cecilia)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
        assertNull(vm.avisoDescuentoDelCliente.value)
        vm.pedirAutorizacionDelDescuento()
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `R2 con una mesa pidiendo, la venta de mostrador si lleva el descuento y el PIN`() {
        // La mesa queda abierta en ronda mientras el mostrador vende (la pestaña Cobrar sigue a la mano): no es cobrar la mesa.
        mesa.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.ORDERING))
        val vm = carrito().conPlayeraYCecilia()

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(9000, vm.cartState.value.totalCents)
        assertNull(vm.avisoDescuentoDelCliente.value)

        // Sin permiso, en la misma situación: aviso con «Pedir autorización» y el PIN sí se pide (no hay callejón sin salida).
        permisos = listOf("orders:read")
        val sinPermiso = carrito().conPlayeraYCecilia()
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, sinPermiso.avisoDescuentoDelCliente.value?.accion)
        autorizarConPin(sinPermiso)
        assertEquals("d-10", sinPermiso.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `R1 al quitar el combo que lo bloqueaba el descuento del cliente se pone solo`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.setSelectedCustomer(cecilia)
        assertNull(vm.cartState.value.orderDiscount)

        val renglonDelCombo = vm.cartState.value.items.first { it.isPromotionLine }.id
        assertTrue(vm.quitarPorElCajero(renglonDelCombo))

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
        assertNull(vm.avisoDescuentoDelCliente.value)
    }

    @Test
    fun `R1 quitar el combo con la confirmacion de la pantalla tambien lo pone`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.setSelectedCustomer(cecilia)

        vm.quitarPromocion(vm.cartState.value.items.first { it.isPromotionLine }.promotionInstanceId!!)

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `R1 al soltarse los vales que lo bloqueaban el descuento del cliente se pone solo`() {
        val sesion = AreaTicketSession(secureStorage)
        val vales = AreaTicketRepository(api = mockk<ApiService>(), secureStorage = secureStorage, session = sesion, payloadCache = mockk(relaxed = true))
        val vm = carrito(vales = vales)
        vm.addProduct(playera)
        sesion.update("venue-1", sesionDeVales())
        vm.traerValesDeLaSesion()
        vm.setSelectedCustomer(cecilia)
        assertTrue(vm.cartState.value.items.any { it.locked })
        assertNull(vm.cartState.value.orderDiscount)

        sesion.clear()

        assertTrue(vm.cartState.value.items.none { it.locked })
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
    }

    private fun sesionDeVales() = AreaTicketCheckout(
        id = "sesion-1", status = "OPEN", version = 1, expiresAt = "2999-01-01T00:00:00Z", createdAt = "2026-11-12T10:00:00Z",
        tickets = listOf(
            AreaTicket(
                id = "v1", code = "V-1", status = "OPEN", fulfillmentArea = AreaTicketArea("area-1", "Barra", "PICKUP"),
                subtotal = "50.00", total = "50.00", issuedAt = "2026-11-12T10:00:00Z",
                lines = listOf(AreaTicketLine(id = "l-1", clientLineId = "c-1", productNameSnapshot = "Café", quantity = "1", unitPrice = "50.00", total = "50.00")),
            ),
        ),
        totals = AreaTicketCheckoutTotals("50.00", "0.00", "50.00"),
    )

    @Test
    fun `R1 al quitarse el referido que lo bloqueaba el descuento del cliente se pone solo`() {
        coEvery { validarReferido("venue-1", "PEPE15", "c-cecilia") } returns
            Result.success(ReferralValidationResult.Valid("Pepe", 15, "c-pepe"))
        val vm = carrito()
        vm.addProduct(playera)
        // La tarjeta escaneada liga a Cecilia (sin su descuento); el referido entra; luego llega de la lista con su descuento.
        vm.setSelectedCustomer("c-cecilia", "FULLTEST-Cecilia")
        vm.onReferralCodeChange("PEPE15")
        vm.validateReferralCode()
        vm.setSelectedCustomer(cecilia)
        assertTrue(vm.cartState.value.orderDiscount?.id?.startsWith("referral_") == true)
        assertEquals(AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE, vm.avisoDescuentoDelCliente.value?.accion)

        vm.clearReferral()

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `R1 el referido que llega encima del descuento del cliente lo quita y queda quitado`() {
        coEvery { validarReferido("venue-1", "PEPE15", "c-cecilia") } returns
            Result.success(ReferralValidationResult.Valid("Pepe", 15, "c-pepe"))
        val vm = carrito().conPlayeraYCecilia()

        vm.onReferralCodeChange("PEPE15")
        vm.validateReferralCode()

        assertEquals(1500, vm.cartState.value.orderDiscountCents)
        assertFalse(vm.cartState.value.descuentoEsDelCliente)
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)
        assertTrue(vm.avisoDeDescuento.value!!.startsWith("Se quitó el descuento de FULLTEST-Cecilia"))
    }

    @Test
    fun `R1 respaldo con permiso el aviso ofrece Usar el de cuando el descuento no esta y nada lo bloquea`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        // Entra alguien con permiso (cambio de usuario) y la cuenta se mueve: el descuento todavía no se pone solo, pero se ofrece.
        permisos = listOf("discounts:apply")
        vm.addProduct(gorra)

        assertEquals(AvisoDescuentoDelCliente.Accion.USAR_EL_DEL_CLIENTE, vm.avisoDescuentoDelCliente.value?.accion)
        vm.usarDescuentoDelCliente()
        assertEquals(1200, vm.cartState.value.orderDiscountCents)
    }

    @Test
    fun `R1 sin permiso con un manual puesto no se ofrece Usar, se pide el PIN y el cambio se hace hasta que autoriza`() {
        // D6: el manual lo puso alguien con «Aplicar descuentos»; después entra quien no lo tiene.
        permisos = listOf("discounts:apply")
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        permisos = listOf("orders:read")
        vm.setSelectedCustomer(cecilia)

        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals(
            "FULLTEST-Cecilia tiene 10 % de descuento. Tu puesto no puede aplicarlo; con la autorización se quita «Manual 5 %».",
            aviso.texto,
        )
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)

        // El gerente cancela: la cuenta sigue con el manual (nunca se queda sin ninguno).
        coEvery { coordinador.preauthorize("discounts:apply", llaveCecilia, any()) } returns false
        vm.usarDescuentoDelCliente()
        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)

        autorizarConPin(vm)
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(AutorizacionDelDescuento("tok-1", 1000, "c-cecilia", "d-10"), vm.cartState.value.autorizacionDelDescuento)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
        assertEquals("Se cambió «Manual 5 %» por el descuento de FULLTEST-Cecilia.", vm.avisoDeDescuento.value)
    }

    @Test
    fun `R1 sin permiso con el premio puesto el cambio quita el premio hasta que el gerente autoriza`() {
        permisos = listOf("orders:read")
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer("c-cecilia", "FULLTEST-Cecilia")
        vm.setPendingStampReward(premio)
        vm.setSelectedCustomer(cecilia)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, vm.avisoDescuentoDelCliente.value?.accion)
        assertEquals(
            "FULLTEST-Cecilia tiene 10 % de descuento. Tu puesto no puede aplicarlo; con la autorización se quita el premio «Café gratis».",
            vm.avisoDescuentoDelCliente.value?.texto,
        )

        autorizarConPin(vm)

        assertNull(vm.cartState.value.pendingStampReward)
        assertEquals(9000, vm.cartState.value.totalCents)
        assertEquals("Se cambió el premio «Café gratis» por el descuento de FULLTEST-Cecilia.", vm.avisoDeDescuento.value)
    }

    @Test
    fun `R1 sin permiso y con el PIN apagado Usar no quita nada`() {
        // D6: el manual lo puso alguien con «Aplicar descuentos»; después entra quien no lo tiene.
        permisos = listOf("discounts:apply")
        pinPrendido = false
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        permisos = listOf("orders:read")
        vm.setSelectedCustomer(cecilia)
        assertNull(vm.avisoDescuentoDelCliente.value?.accion)

        vm.usarDescuentoDelCliente()

        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)
        coVerify(exactly = 0) { coordinador.preauthorize(any(), any(), any()) }
    }

    @Test
    fun `R1 el aviso sin red se va cuando vuelve la red`() {
        permisos = listOf("orders:read")
        conectado.value = false
        val vm = carrito().conPlayeraYCecilia()
        vm.pedirAutorizacionDelDescuento()
        assertTrue(vm.avisoDescuentoDelCliente.value!!.texto.startsWith("Sin conexión"))

        conectado.value = true

        assertEquals("FULLTEST-Cecilia tiene 10 % de descuento. Tu puesto no puede aplicarlo.", vm.avisoDescuentoDelCliente.value?.texto)
    }

    @Test
    fun `R1 tras un cambio de usuario sin permiso el cobro frenado pone de inmediato el aviso con Pedir autorizacion`() {
        val vm = carrito().conPlayeraYCecilia()
        assertNull(vm.avisoDescuentoDelCliente.value)
        permisos = listOf("orders:read") // entra otra persona con su PIN; el carrito no cambia

        assertTrue(vm.detenerCobroPorDescuentoDelCliente())

        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("Tu puesto no puede aplicar el descuento de FULLTEST-Cecilia. Pide autorización o quítalo.", aviso.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)
    }

    @Test
    fun `R1 una venta nueva vuelve a poner el descuento que se quito en la anterior`() {
        val vm = carrito().conPlayeraYCecilia()
        vm.quitarDescuentoDelCliente()
        assertTrue("c-cecilia" in vm.cartState.value.descuentosDeClienteQuitados)

        vm.finalizarVenta()
        assertTrue(vm.cartState.value.descuentosDeClienteQuitados.isEmpty())
        vm.conPlayeraYCecilia()

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `R1 el aviso de un descuento de monto fijo dice el monto en pesos`() {
        permisos = listOf("orders:read")
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(ernesto)

        assertEquals("FULLTEST-Ernesto tiene $50.00 de descuento. Tu puesto no puede aplicarlo.", vm.avisoDescuentoDelCliente.value?.texto)
    }

    // MARK: - Ronda 2 de revisión

    @Test
    fun `R2 con un combo en la cuenta Usar el de no quita el manual ni deja la cuenta sin descuento`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.setSelectedCustomer(cecilia)
        assertEquals("Con combos en la cuenta el descuento de FULLTEST-Cecilia no se pone solo.", vm.avisoDescuentoDelCliente.value?.texto)

        vm.usarDescuentoDelCliente()

        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)
        assertNull(vm.avisoDeDescuento.value)
    }

    @Test
    fun `R2 Pagar despues frenado relee el permiso y el aviso ofrece Pedir autorizacion`() = runTest {
        val vm = carrito().conPlayeraYCecilia()
        assertNull(vm.avisoDescuentoDelCliente.value)
        permisos = listOf("orders:read") // entra otra persona con su PIN; el carrito no cambia

        val texto403 = "Tu puesto no puede aplicar el descuento de FULLTEST-Cecilia. Pide autorización o quítalo."
        assertEquals(ResultadoPagarDespues.Error(texto403), vm.createPayLaterOrder("c-cecilia"))

        assertEquals(texto403, vm.avisoDescuentoDelCliente.value?.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, vm.avisoDescuentoDelCliente.value?.accion)
    }

    @Test
    fun `R2 el cobro por producto que paga el combo no vuelve a poner el descuento del cliente`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.setSelectedCustomer(cecilia)
        assertNull(vm.cartState.value.orderDiscount)
        val renglonesDelCombo = vm.cartState.value.items.filter { it.isPromotionLine }.map { it.id }.toSet()

        // La parte 1 pagó el combo; su orden ya se creó SIN el descuento del cliente. Queda la playera.
        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = renglonesDelCombo, remainingBalanceCents = 10000)

        assertEquals(listOf("Playera"), vm.cartState.value.items.map { it.name })
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    // MARK: - R5 · volver a elegir al MISMO cliente toma su descuento nuevo (spec C10, Codex r5 #2)

    private fun ceciliaCon(d: DescuentoDelCliente?) = cecilia.copy(descuentoDelCliente = d)

    @Test
    fun `R5 el panel bajo a Cecilia de 20 a 10 por ciento y volver a elegirla cobra 90, no 80`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 20.0)))
        assertEquals(2000, vm.cartState.value.orderDiscountCents)

        vm.setSelectedCustomer(cecilia) // la búsqueda nueva ya trae el 10 %

        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, vm.cartState.value.orderDiscount?.source)
        assertEquals(10.0, vm.cartState.value.orderDiscount!!.value, 0.0)
        assertEquals(1000, vm.cartState.value.orderDiscountCents)
        assertEquals(9000, vm.cartState.value.totalCents)
    }

    @Test
    fun `R5 el panel le quito el descuento a Cecilia y volver a elegirla lo quita sin aviso`() {
        val vm = carrito().conPlayeraYCecilia()

        vm.setSelectedCustomer(ceciliaCon(null))

        assertNull(vm.selectedCustomer.value?.descuentoDelCliente)
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
        assertNull(vm.avisoDescuentoDelCliente.value)
        // Y su tarjeta escaneada (sólo id y nombre) no lo regresa: lo último que se leyó es que no tiene.
        vm.setSelectedCustomer("c-cecilia", "FULLTEST-Cecilia")
        assertNull(vm.cartState.value.orderDiscount)
    }

    @Test
    fun `R5 otro discountId tira el PIN del descuento viejo y sin permiso se vuelve a pedir`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        autorizarConPin(vm)
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)

        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-15", "Socio", "PERCENTAGE", 15.0)))

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.cartState.value.autorizacionDelDescuento)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals("FULLTEST-Cecilia tiene 15 % de descuento. Tu puesto no puede aplicarlo.", aviso.texto)
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
    }

    @Test
    fun `R5 mismo discountId con mas monto conserva el PIN y el tope decide`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        autorizarConPin(vm) // tope $10.00

        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 20.0)))

        assertEquals(2000, vm.cartState.value.orderDiscountCents)
        assertEquals(AutorizacionDelDescuento("tok-1", 1000, "c-cecilia", "d-10"), vm.cartState.value.autorizacionDelDescuento)
        assertEquals("El descuento de FULLTEST-Cecilia subió a $20.00: pide autorización otra vez.", vm.avisoDescuentoDelCliente.value?.texto)
        assertFalse(vm.puedeCrearOrdenConDescuentoDelCliente())
    }

    @Test
    fun `R5 la tarjeta escaneada del mismo cliente conserva el descuento que ya se sabia`() {
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 20.0)))

        vm.setSelectedCustomer("c-cecilia", "Cecilia Escaneada")

        assertEquals(20.0, vm.selectedCustomer.value?.descuentoDelCliente?.value)
        assertEquals(2000, vm.cartState.value.orderDiscountCents)
    }

    @Test
    fun `R5 un Quitar de esta venta se respeta aunque el descuento nuevo sea otro`() {
        val vm = carrito().conPlayeraYCecilia()
        vm.quitarDescuentoDelCliente()

        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-15", "Socio", "PERCENTAGE", 15.0)))

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `R5 un PIN que llega tarde para el descuento viejo se descarta y no quita el manual`() {
        // D6: el manual lo puso alguien con «Aplicar descuentos»; después entra quien no lo tiene.
        permisos = listOf("discounts:apply")
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        permisos = listOf("orders:read")
        vm.setSelectedCustomer(cecilia)
        val gerente = CompletableDeferred<Boolean>()
        coEvery { coordinador.preauthorize("discounts:apply", llaveCecilia, any()) } coAnswers { gerente.await() }
        every { coordinador.tomarPreautorizado("discounts:apply", llaveCecilia) } returns "tok-viejo"
        vm.usarDescuentoDelCliente() // el teclado del PIN queda abierto para el d-10

        vm.setSelectedCustomer(ceciliaCon(DescuentoDelCliente("d-15", "Socio", "PERCENTAGE", 15.0)))
        gerente.complete(true) // el gerente autoriza el d-10, que ya no es el de Cecilia

        assertNull(vm.cartState.value.autorizacionDelDescuento)
        assertEquals("m-5", vm.cartState.value.orderDiscount?.id)
        assertNull(vm.avisoDeDescuento.value)
        val aviso = vm.avisoDescuentoDelCliente.value!!
        assertEquals(
            "FULLTEST-Cecilia tiene 15 % de descuento. Tu puesto no puede aplicarlo; con la autorización se quita «Manual 5 %».",
            aviso.texto,
        )
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, aviso.accion)
    }

    @Test
    fun `6k D9 el PIN del gerente que llega con el cobro abierto no se pone en la venta que se cobra`() {
        permisos = listOf("orders:read")
        val vm = carrito().conPlayeraYCecilia()
        val respuesta = kotlinx.coroutines.CompletableDeferred<Boolean>()
        coEvery { coordinador.preauthorize("discounts:apply", llaveCecilia, any()) } coAnswers { respuesta.await() }
        every { coordinador.tomarPreautorizado("discounts:apply", llaveCecilia) } returns "tok-1"
        vm.pedirAutorizacionDelDescuento()
        vm.abrirCobro()
        val antes = vm.cartState.value

        respuesta.complete(true)

        assertEquals(antes, vm.cartState.value)
        assertNull(vm.cartState.value.autorizacionDelDescuento)
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(AVISO_COBRO_ABIERTO, vm.avisoDelCobroAbierto.value)
    }

    // MARK: - hz:9520ac8a:D4 · B · al escanear la tarjeta, la clienta llega con su ficha (como desde «Clientes»)

    @Test
    fun `D4B la tarjeta escaneada con su ficha pone su descuento, como al elegirla en Clientes`() {
        val vm = carrito()
        vm.addProduct(playera)

        vm.setSelectedCustomerConSuFicha("c-cecilia", "FULLTEST-Cecilia", FichaDelEscaneo(DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 10.0)))

        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, vm.cartState.value.orderDiscount?.source)
        assertEquals(9000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D4B escanear otra vez cuando el panel le quito el descuento lo quita (la ficha dice null)`() {
        val vm = carrito().conPlayeraYCecilia()
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)

        vm.setSelectedCustomerConSuFicha("c-cecilia", "FULLTEST-Cecilia", FichaDelEscaneo())

        assertNull(vm.cartState.value.orderDiscount)
        assertNull(vm.selectedCustomer.value?.descuentoDelCliente)
    }

    @Test
    fun `D4B la respuesta del escaneo trae la ficha, null es ya no tiene y sin ficha es servidor viejo`() {
        val json = Json { ignoreUnknownKeys = true }
        val leer = { s: String -> json.decodeFromString<com.avoqado.pos.loyalty.data.WalletScanResponse>(s) }
        val cliente = """{"found":true,"customer":{"id":"c1","firstName":"Ana","lastName":null}"""

        val conDescuento = leer(cliente + ""","ficha":{"descuentoDelCliente":{"discountId":"p-15","name":"Premio","type":"PERCENTAGE","value":15,"maxDiscountAmount":null}}}""")
        assertEquals(DescuentoDelCliente("p-15", "Premio", "PERCENTAGE", 15.0, null), conDescuento.ficha?.descuentoDelCliente)

        val yaNoTiene = leer(cliente + ""","ficha":{"descuentoDelCliente":null}}""")
        assertTrue(yaNoTiene.ficha != null)
        assertNull(yaNoTiene.ficha?.descuentoDelCliente)

        assertNull(leer("$cliente}").ficha)
    }

    @Test
    fun `D4B la tarjeta leida sin su ficha avisa a quien puede ver clientes, y a quien no, nada`() {
        permisos = listOf("discounts:apply", "customers:read")
        val vm = carrito()
        vm.avisarFichaSinLeer("FULLTEST-Cecilia")
        assertEquals(textoFichaSinLeer("FULLTEST-Cecilia"), vm.avisoDeDescuento.value)

        permisos = listOf("discounts:apply")
        val sinVer = carrito()
        sinVer.avisarFichaSinLeer("FULLTEST-Cecilia")
        assertNull(sinVer.avisoDeDescuento.value)
    }

    @Test
    fun `D4B cada eleccion de cliente sube la revision, aunque repita los mismos datos (un escaneo leido antes ya es viejo)`() {
        val vm = carrito().conPlayeraYCecilia()
        val antes = vm.revisionDeCliente

        vm.setSelectedCustomer(cecilia)

        assertTrue(vm.revisionDeCliente > antes)
    }

    // MARK: - hz:2c557f40:D1 · la clase de «Inscribir y cobrar» entra a nombre de su clienta

    private fun claseDe(clienta: Customer?, reserva: String = "res-${clienta?.id}", venue: String = "venue-1") = ClassCheckoutSeed.Seed(
        productId = "yoga", quantity = 1, reservationId = reserva, persona = clienta?.fullName ?: "Invitada", venueId = venue, clienta = clienta,
    )

    /** El mostrador con esas clases recién inscritas en la fila; [antes] es lo que ya traía el carrito. */
    private fun mostradorCon(vararg clases: ClassCheckoutSeed.Seed, antes: CartViewModel.() -> Unit = {}): CartViewModel {
        val yoga = Product(id = "yoga", name = "Yoga", priceValue = 100.0)
        every { productsRepository.products } returns MutableStateFlow(listOf(yoga, playera, gorra))
        val fila = ClassCheckoutSeed()
        clases.forEach(fila::put)
        return carrito(semilla = fila).apply { antes(); consumePendingClassSeed() }
    }

    private fun CartViewModel.renglones() = cartState.value.items.map { it.name }

    @Test
    fun `D1 la clase entra con su clienta y su descuento, tambien sin red`() {
        conectado.value = false
        val vm = mostradorCon(claseDe(cecilia))

        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
        assertEquals("FULLTEST-Cecilia", vm.selectedCustomer.value?.name)
        assertEquals("res-c-cecilia", vm.cartState.value.reservationId)
        assertEquals("d-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(9000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D1 sin permiso su descuento no se pone solo - avisa, pide el PIN como a mano y la clase se puede cobrar`() {
        permisos = listOf("orders:read")
        val vm = mostradorCon(claseDe(cecilia))

        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10000, vm.cartState.value.totalCents)
        assertTrue(vm.puedeCrearOrdenConDescuentoDelCliente())
        assertEquals(AvisoDescuentoDelCliente.Accion.PEDIR_AUTORIZACION, vm.avisoDescuentoDelCliente.value?.accion)

        autorizarConPin(vm)
        assertEquals(9000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D1 si la venta ya trae otra clienta, no la pisa`() {
        val vm = mostradorCon(claseDe(cecilia)) { setSelectedCustomer(ernesto) }

        assertEquals(listOf("Yoga"), vm.renglones())
        assertEquals("c-ernesto", vm.selectedCustomer.value?.id)
        assertEquals("d-50", vm.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `D1 una invitada sin ficha entra sin clienta, como siempre`() {
        val vm = mostradorCon(claseDe(null, reserva = "res-invitada"))

        assertEquals(listOf("Yoga"), vm.renglones())
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `D1 dos clases de dos personas - cada una sale a nombre de la suya`() {
        val vm = mostradorCon(claseDe(cecilia), claseDe(ernesto))
        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
        assertEquals(listOf(claseDe(ernesto)), vm.clasesPendientesDeEsteNegocio())

        vm.vaciarDesdeElCobro() // se cobró la de Cecilia
        assertNull(vm.selectedCustomer.value)
        assertNull(vm.agregarClasePendiente(claseDe(ernesto)))

        assertEquals("c-ernesto", vm.selectedCustomer.value?.id)
        assertEquals("d-50", vm.cartState.value.orderDiscount?.id)
        assertEquals(5000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D1 la clase de otra sucursal no pone aqui a su clienta`() {
        val vm = mostradorCon(claseDe(cecilia, venue = "venue-norte"))

        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `D1 al quitar la clase se va su clienta - la siguiente venta no nace a su nombre`() {
        val vm = mostradorCon(claseDe(cecilia), claseDe(ernesto))

        vm.quitarPorElCajero(vm.cartState.value.items.single().id)

        assertNull(vm.selectedCustomer.value)
        assertNull("y la clase pendiente entra sin pedir que la quiten", vm.agregarClasePendiente(claseDe(ernesto)))
        assertEquals("c-ernesto", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `D1 si se quita la clase y queda lo de otra persona, su clienta tambien se va (Opus r1 #1)`() {
        val vm = mostradorCon(claseDe(cecilia)) { addProduct(playera); addProduct(gorra) }
        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)

        vm.quitarPorElCajero(vm.cartState.value.items.single { it.name == "Gorra" }.id)
        assertEquals("quitar otra cosa no la quita", "c-cecilia", vm.selectedCustomer.value?.id)

        vm.quitarPorElCajero(vm.cartState.value.items.single { it.name == "Yoga" }.id)
        assertEquals(listOf("Playera"), vm.renglones())
        assertNull(vm.selectedCustomer.value)
        assertNull("ni su descuento", vm.cartState.value.orderDiscount)
    }

    @Test
    fun `D1 su clase ya se cobro y falta lo demas - quitar algo agregado no le quita la venta (Opus r2)`() {
        val vm = mostradorCon(claseDe(cecilia)) { addProduct(playera) }
        vm.removeItem(vm.cartState.value.items.single { it.name == "Yoga" }.id) // así quita el cobro lo ya pagado
        vm.markPendingSplitOrder("orden-1")
        assertNull(vm.cartState.value.reservationId)

        vm.addProduct(gorra)
        vm.quitarPorElCajero(vm.cartState.value.items.single { it.name == "Gorra" }.id)

        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `D1 si la clase quedo dentro de un combo, su clienta se va al quitar el combo (Opus r1 #1)`() {
        val clases = dosPorUno.copy(groups = dosPorUno.groups.map { g -> g.copy(options = g.options.map { it.copy(productId = "yoga", productName = "Yoga") }) })
        val vm = mostradorCon(claseDe(cecilia)).apply { aplicarPromocion(clases, emptyMap()) }

        vm.quitarPorElCajero(vm.cartState.value.items.first { !it.isPromotionLine }.id)
        assertEquals("el combo todavia trae su clase", "c-cecilia", vm.selectedCustomer.value?.id)

        vm.quitarPromocion(vm.cartState.value.items.first { it.isPromotionLine }.promotionInstanceId!!)
        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `D1 la clienta de un carrito guardado la eligio la cajera - quitar un renglon no la quita`() {
        val repo = SavedCartsRepository(PrefsDeDosCapas().context)
        assertTrue(carrito(repo).conPlayeraYCecilia().apply { addProduct(gorra) }.saveCurrentCart("Cecilia"))
        val vm = mostradorCon(claseDe(cecilia))

        vm.restoreSavedCart(repo.savedCarts.value.single())
        vm.quitarPorElCajero(vm.cartState.value.items.single { it.name == "Gorra" }.id)

        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `D1 con una membresia sin dueno en el carrito no se pone sola - Cobrar pregunta de quien es (Opus r1 #3)`() {
        val membresia = com.avoqado.pos.articles.data.model.CreditPack(id = "pack-10", name = "Membresía 10 clases", price = 500.0)
        val vm = mostradorCon(claseDe(cecilia)) { addCreditPack(membresia) }

        assertEquals(listOf("Membresía 10 clases", "Yoga"), vm.renglones())
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `D1 a la clienta que eligio la cajera no la quita nadie, como siempre`() {
        val vm = mostradorCon(claseDe(cecilia))
        vm.setSelectedCustomer(cecilia) // la vuelve a elegir desde «Agregar cliente»

        vm.quitarPorElCajero(vm.cartState.value.items.single().id)

        assertEquals("c-cecilia", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `D1 la mesa que se quedo cobrando no se lleva a la clienta de la clase`() {
        val vm = mostradorCon(claseDe(cecilia))
        mesa.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.PAYING))

        vm.consumePendingTableCobrar()

        assertEquals("la clase sigue a su nombre", "c-cecilia", vm.selectedCustomer.value?.id)
        assertNull(mesa.current())
    }

    // ── hz:427d8cf9:D1: con una parte cobrada, el descuento ya no se mueve ───────────────────────

    @Test
    fun `P1 con una parte cobrada cambiar o quitar a la clienta conserva el descuento que ya lleva la orden`() = runTest {
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(cecilia)
        vm.markPendingSplitOrder("order-1")
        assertEquals(9_000, vm.cartState.value.totalCents)

        vm.setSelectedCustomer(ernesto)
        assertEquals("con otra clienta", 9_000, vm.cartState.value.totalCents)
        vm.setSelectedCustomer(null)
        assertEquals("sin clienta", 9_000, vm.cartState.value.totalCents)
        assertFalse("el saldo se sigue cobrando", vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `P1 con una parte cobrada cambiar a la clienta conserva el premio que ya se canjeo en la orden`() = runTest {
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer("c-1", "Ana")
        vm.setPendingStampReward(PremioPorAplicar("rw1", "Premio", "FIXED_AMOUNT", 20.0))
        vm.markPendingSplitOrder("order-1")

        vm.setSelectedCustomer("c-2", "Bea")

        assertEquals(8_000, vm.cartState.value.totalCents)
        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `P1 con una parte cobrada un referido no agrega su descuento ni quitarlo lo mueve`() = runTest {
        coEvery { validarReferido(any(), any(), any()) } returns
            Result.success(ReferralValidationResult.Valid("Pepe", 15, "c-pepe"))
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer("c-1", "Ana")
        vm.markPendingSplitOrder("order-1")

        vm.onReferralCodeChange("PEPE15")
        vm.validateReferralCode()

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(PRECIO_CON_PARTE_COBRADA, vm.avisoDeDescuento.value)
        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `P1 con una parte cobrada quitar el codigo del referido conserva el descuento que ya lleva la orden`() = runTest {
        coEvery { validarReferido(any(), any(), any()) } returns
            Result.success(ReferralValidationResult.Valid("Pepe", 15, "c-pepe"))
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer("c-1", "Ana")
        vm.onReferralCodeChange("PEPE15")
        vm.validateReferralCode()
        vm.markPendingSplitOrder("order-1")
        assertEquals(8_500, vm.cartState.value.totalCents)

        vm.clearReferral()

        // Dice por qué y la tarjeta «Referido por…» se queda: su descuento sigue en la venta.
        assertEquals(PRECIO_CON_PARTE_COBRADA, vm.avisoDeDescuento.value)
        assertEquals("PEPE15", vm.referralCode.value)
        assertEquals(8_500, vm.cartState.value.totalCents)
        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `P1 con una parte cobrada agregar un combo y quitarlo conserva el descuento de la clienta y el saldo se cobra`() = runTest {
        val vm = carrito()
        vm.addProduct(playera)
        vm.setSelectedCustomer(cecilia)
        vm.markPendingSplitOrder("order-1")

        vm.aplicarPromocion(dosPorUno, emptyMap())
        assertTrue("lo que se agrega se vende aparte", vm.detenerCobroDeVentaCambiada())
        vm.quitarPromocion(vm.cartState.value.items.first { it.isPromotionLine }.promotionInstanceId!!)

        assertEquals(9_000, vm.cartState.value.totalCents)
        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `P1 D4 un combo que falta por cobrar no se quita`() = runTest {
        val vm = carrito()
        vm.aplicarPromocion(dosPorUno, emptyMap())
        vm.markPendingSplitOrder("order-1")
        val antes = vm.cartState.value

        vm.quitarPromocion(antes.items.first().promotionInstanceId!!)
        assertEquals(LO_QUE_FALTA_NO_SE_QUITA, vm.avisoDeVales.value)
        assertFalse(vm.quitarPorElCajero(antes.items.first().id))

        assertEquals(antes, vm.cartState.value)
        assertEquals("order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `P1 el PIN del gerente que llega con una parte ya cobrada no pone el descuento`() = runTest {
        permisos = listOf("orders:create")
        val teclado = CompletableDeferred<Boolean>()
        coEvery { coordinador.preauthorize(any(), any(), any()) } coAnswers { teclado.await() }
        every { coordinador.tomarPreautorizado(any(), any()) } returns "tok"
        val vm = carrito()
        vm.addProduct(playera)
        vm.applyOrderDiscount(manual)
        vm.markPendingSplitOrder("order-1")

        teclado.complete(true)

        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(10_000, vm.cartState.value.totalCents)
    }
}
