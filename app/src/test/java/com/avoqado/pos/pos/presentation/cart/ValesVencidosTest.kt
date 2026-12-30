package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketEnvelope
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketSession
import com.avoqado.pos.areatickets.data.CheckoutData
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * 🔴 DINERO (hz:4683c57c:D1). La cuenta de vales vencía con la venta abierta y sus vales se salían del carrito sin decir nada: de $130 a $30
 * (CPAD, 30-dic). El SERVIDOR de estas pruebas contesta como el de verdad: la vencida joven revive con el latido; la muerta contesta 409 la
 * primera vez y «EXPIRED» desde la segunda.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ValesVencidosTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val api = mockk<ApiService>()
    private val session = AreaTicketSession(secureStorage)
    private val vales = AreaTicketRepository(api = api, secureStorage = secureStorage, session = session, payloadCache = mockk(relaxed = true))
    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)

    private var muerta = false
    private var sinRed = false
    private var estado = "OPEN"

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns VENUE
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers {
            if (sinRed) throw IOException("sin red")
            if (muerta && estado == "OPEN") { estado = "EXPIRED"; throw yaVencio() }
            ok(cuenta(vence = VIVA).copy(status = estado, version = 2))
        }
    }

    @Test
    fun `la cuenta vencio con otro producto en la venta - los vales salen y la caja lo dice`() = runTest {
        val vm = caja()
        muerta = true
        vm.heartbeatAreaTicketSession()
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.valesVencidos.value)

        advanceUntilIdle()
        assertEquals("no se quita solo", AVISO, vm.valesVencidos.value)
        vm.consumeValesVencidos()
        assertNull(vm.valesVencidos.value)
    }

    @Test
    fun `volver a Cobrar tras unos minutos no saca los vales que el SERVIDOR todavia tiene apartados`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA))
        vm.restoreAreaTicketSession()
        advanceUntilIdle()
        assertEquals("el reloj de la tablet no decide", 3, vm.renglones().size)

        vm.heartbeatAreaTicketSession()
        advanceUntilIdle()
        assertEquals(3, vm.renglones().size)
        assertNull(vm.valesVencidos.value)
    }

    @Test
    fun `volver a Cobrar sin red deja los vales, y al volver la red dice que vencieron`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA))
        sinRed = true
        vm.restoreAreaTicketSession()
        runCatching { vm.heartbeatAreaTicketSession() }
        advanceUntilIdle()
        assertEquals(3, vm.renglones().size)

        sinRed = false
        muerta = true
        vm.heartbeatAreaTicketSession()
        advanceUntilIdle()
        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.valesVencidos.value)
    }

    /** Salió del cobro sin red con la cuenta ya armada: al volver, vencida, se suelta en el SERVIDOR y los vales también salían callados. */
    @Test
    fun `volver a Cobrar con la cuenta armada y vencida la suelta y lo dice`() = runTest {
        val vm = caja()
        val orden = AreaTicketCheckoutOrder(id = "orden", orderNumber = "1", paymentStatus = "PENDING", status = "PENDING", paidAmount = "0.00", total = "130.00")
        session.update(VENUE, cuenta(vence = VENCIDA).copy(status = "MATERIALIZED", order = orden))
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } returns ok(cuenta(VENCIDA).copy(status = "CANCELLED"))
        vm.restoreAreaTicketSession()
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.valesVencidos.value)
    }

    @Test
    fun `la que otra caja cobro o cancelo no se dice vencida`() = runTest {
        for (final in listOf("PAID", "CANCELLED")) {
            val vm = caja()
            estado = final
            vm.heartbeatAreaTicketSession()
            advanceUntilIdle()
            assertEquals(final, listOf("Refresco" to 3_000), vm.renglones())
            assertNull(final, vm.valesVencidos.value)
            estado = "OPEN"
        }
    }

    @Test
    fun `lo que la cajera pidio no avisa`() = runTest {
        val vm = caja()
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } returns ok(cuenta(VIVA).copy(status = "CANCELLED"))
        vales.cancel()
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertNull(vm.valesVencidos.value)
    }

    /** Una venta recuperada trae sus renglones de vale sin apartado: siguen en la cuenta y el cobro la detiene. Decir «salieron» sería mentira. */
    @Test
    fun `si no salio nada de la cuenta no se dice que salio`() = runTest {
        val vm = caja()
        val foto = vm.fotoDeLaVenta()
        session.clear()
        vm.clearCart()
        advanceUntilIdle()
        check(vm.restaurarFoto(foto) && vm.renglones().size == 3)
        vm.restoreAreaTicketSession()
        advanceUntilIdle()

        assertEquals(3, vm.renglones().size)
        assertNull(vm.valesVencidos.value)
    }

    @Test
    fun `el vencimiento de la venta anterior no avisa en la nueva`() = runTest {
        val vm = caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); ok(cuenta(VENCIDA).copy(status = "EXPIRED")) }
        val latido = async { vm.heartbeatAreaTicketSession() }
        runCurrent()
        session.clear()
        vm.clearCart()
        vm.addCustomAmount(name = "Café", amountCents = 4_000)
        respuesta.complete(Unit)
        latido.await()
        advanceUntilIdle()

        assertEquals(listOf("Café" to 4_000), vm.renglones())
        assertNull(vm.valesVencidos.value)
    }

    /** Un producto normal de $30 y dos vales de $50, como en la CPAD. */
    private fun caja(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = savedCartsRepository,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk(relaxed = true),
        orderRepository = mockk(relaxed = true),
        staffRepository = staffRepository,
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = vales,
        walletScanRepository = mockk(relaxed = true),
    ).also {
        session.clear()
        it.addCustomAmount(name = "Refresco", amountCents = 3_000)
        session.update(VENUE, cuenta(vence = VIVA))
        it.traerValesDeLaSesion()
        check(it.renglones().size == 3)
    }

    private fun CartViewModel.renglones() = cartState.value.items.map { it.name to it.totalPrice }

    private fun vale(id: String) = AreaTicket(
        id = id, code = "V-$id", status = "CLAIMED", fulfillmentArea = AreaTicketArea("area", "Cremería", "HOLD_UNTIL_PAID"),
        subtotal = "50.00", total = "50.00", issuedAt = "2026-12-30T10:00:00Z",
        lines = listOf(AreaTicketLine(id = "l-$id", clientLineId = "c-$id", productNameSnapshot = "Jamón", quantity = "1", unitPrice = "50.00", total = "50.00")),
    )

    private fun cuenta(vence: String) = AreaTicketCheckout(
        id = "S", status = "OPEN", version = 1, expiresAt = vence, createdAt = "2026-12-30T10:00:00Z",
        tickets = listOf(vale("a"), vale("b")), totals = AreaTicketCheckoutTotals("100.00", "0.00", "100.00"),
    )

    private fun ok(c: AreaTicketCheckout) = AreaTicketEnvelope(success = true, data = CheckoutData(c))

    private fun yaVencio() = HttpException(
        Response.error<Unit>(409, """{"success":false,"error":{"code":"CHECKOUT_SESSION_STALE","message":"venció"}}""".toResponseBody()),
    )

    private companion object {
        const val VENUE = "venue-vales"
        const val VIVA = "2999-01-01T00:00:00Z"
        const val VENCIDA = "2020-01-01T00:00:00Z"
        const val AVISO = "Esta venta estuvo abierta demasiado tiempo y salieron de la cuenta 2 vales por $100.00. Vuelve a escanearlos antes de cobrar."
    }
}
