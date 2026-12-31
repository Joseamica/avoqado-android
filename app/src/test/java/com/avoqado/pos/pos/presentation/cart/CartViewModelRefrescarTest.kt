package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * hz:30fbc2d6:D1 · el ⟳ de «Cobrar» traía los productos pero NO los descuentos: un descuento por categoría creado en el panel
 * (30-nov) no salía en la ficha del producto («Este artículo no tiene descuentos propios») hasta reabrir la app, porque el
 * carrito sólo pide los descuentos al nacer y al cambiar de sucursal.
 */
class CartViewModelRefrescarTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val monitor = mockk<ConnectivityMonitor>(relaxed = true)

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
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.giftCardRequestsJson } returns null
        every { monitor.isConnected } returns MutableStateFlow(true)
        every { monitor.isServerReachable } returns MutableStateFlow(true)
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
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
        planManager = PlanManager(secureStorage),
        tableSession = TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true),
        walletScanRepository = mockk(relaxed = true),
        connectivityMonitor = monitor,
        payLaterQueue = mockk<PayLaterQueue>(relaxed = true),
        managerOverrideCoordinator = mockk<ManagerOverrideCoordinator>(relaxed = true),
    )

    @Test
    fun `P2 el boton de refrescar de Cobrar tambien vuelve a pedir los descuentos`() {
        val vm = carrito()
        // Al nacer pide una vez cada lista (loadData).
        coVerify(exactly = 1) { discountsRepository.fetchDiscounts(any()) }

        vm.refreshProducts()

        coVerify(exactly = 2) { discountsRepository.fetchDiscounts(any()) }
    }

    @Test
    fun `P2 el boton de refrescar sigue trayendo los productos`() {
        val vm = carrito()
        coVerify(exactly = 1) { productsRepository.fetchProducts(any(), any()) }

        vm.refreshProducts()

        coVerify(exactly = 2) { productsRepository.fetchProducts(any(), any()) }
    }

    /**
     * hz:7f6c365e:D3: con el servidor sin contestar, lo que «Cobrar» pide en fila (productos, descuentos, equipo) terminaba cuando ya había
     * entrado otra persona, y a la de cocina le salía «Se necesita autorización · Para ver al equipo» sin haber tocado nada.
     */
    @Test
    fun `P2 si entra otra persona, el Cobrar de quien se fue ya no pide nada con su sesion`() {
        val servidor = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cambioDeSucursal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        coEvery { productsRepository.fetchProducts(any(), any()) } coAnswers { servidor.await() }
        every { authRepository.venueSwitched } returns cambioDeSucursal
        val deLaCajera = carrito()
        deLaCajera.refreshProducts()

        every { secureStorage.userId } returns "cocinera"
        servidor.complete(Unit)
        cambioDeSucursal.tryEmit(Unit)

        coVerify(exactly = 0) { discountsRepository.fetchDiscounts(any(), any()) }
        coVerify(exactly = 0) { staffRepository.getActiveStaff(any()) }
    }

    @Test
    fun `P2 lo que pide Cobrar viaja con la sesion de quien lo abrio`() {
        val sellos = mutableListOf<Long?>()
        every { secureStorage.generacion } returns 7L
        coEvery { discountsRepository.fetchDiscounts(any(), any()) } coAnswers { sellos += selloDeLaPasadaEnCurso() }
        coEvery { staffRepository.getActiveStaff(any()) } coAnswers { sellos += selloDeLaPasadaEnCurso(); Result.success(emptyList()) }

        carrito().refreshProducts()

        org.junit.Assert.assertEquals("al abrir: descuentos y equipo; el botón de actualizar: descuentos", listOf<Long?>(7L, 7L, 7L), sellos)
    }

    @Test
    fun `P2 con la misma persona, la fila de Cobrar llega hasta el equipo aunque el servidor tarde`() {
        val servidor = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { productsRepository.fetchProducts(any(), any()) } coAnswers { servidor.await() }
        carrito()
        coVerify(exactly = 0) { staffRepository.getActiveStaff(any()) }

        servidor.complete(Unit)

        coVerify(exactly = 1) { discountsRepository.fetchDiscounts(any(), enFondo = false) }
        coVerify(exactly = 1) { staffRepository.getActiveStaff(deFondo = false) }
    }

    /** hz:23ae0a89:D3: la sucursal se dice sólo a quien tiene varias, y cambia con la sucursal y con la persona. */
    @Test
    fun `el carrito dice en que sucursal se vende, solo con varias, y sigue al cambio de sucursal y de persona`() {
        val sesion = MutableStateFlow(0L)
        val norte = com.avoqado.pos.core.data.local.StoredVenue(id = "venue-1", name = "Norte")
        val centro = com.avoqado.pos.core.data.local.StoredVenue(id = "venue-2", name = "Centro")
        every { secureStorage.generacionDeSesion } returns sesion
        every { secureStorage.venuesList } returns listOf(centro, norte)
        val vistas = mutableListOf<String?>()
        val alcance = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        alcance.launch { carrito().sucursal.collect { vistas += it } }

        every { secureStorage.venueId } returns "venue-2"
        sesion.value = 1
        every { secureStorage.venuesList } returns listOf(centro)
        sesion.value = 2
        alcance.cancel()

        org.junit.Assert.assertEquals(listOf("Norte", "Centro", null), vistas)
    }

    /**
     * hz:b0c28cec:D15 · el ⟳ no volvía a pedir los paquetes: uno apagado en el panel seguía en la cuadrícula y, al cobrarlo, el
     * SERVIDOR contestaba «El paquete no está activo» con el dinero ya cobrado. La cuadrícula los vuelve a pedir cada vez que el
     * carrito cuenta una recarga del catálogo.
     */
    @Test
    fun `P2 el boton de refrescar cuenta una recarga para que la cuadricula vuelva a pedir los paquetes`() {
        val vm = carrito()
        val antes = vm.recargasDelCatalogo.value

        vm.refreshProducts()

        org.junit.Assert.assertEquals(antes + 1, vm.recargasDelCatalogo.value)
        val cuadricula = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/product/ProductGridView.kt").readText()
        org.junit.Assert.assertTrue(
            "La cuadrícula ya no vuelve a pedir los paquetes al recargar el catálogo.",
            cuadricula.contains("LaunchedEffect(onPackTap != null, recargasDelCatalogo)"),
        )
    }

    /**
     * hz:afea9bc6:D11 · el ⟳ tampoco volvía a pedir las promociones: un «3 por $100» retirado en el panel se seguía vendiendo a $100
     * (y uno nuevo no salía) hasta reabrir la app. Desde D12, tampoco las sugerencias «¿Algo más?».
     */
    @Test
    fun `P3 el boton de refrescar tambien vuelve a pedir las promociones y las sugerencias`() {
        val cobrar = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        org.junit.Assert.assertTrue(
            "«Cobrar» ya no vuelve a pedir las promociones y las sugerencias al recargar el catálogo.",
            cobrar.contains("LaunchedEffect(recargasDelCatalogo) { promotionsViewModel.refresh(); upsellViewModel.refresh() }"),
        )
    }
}
