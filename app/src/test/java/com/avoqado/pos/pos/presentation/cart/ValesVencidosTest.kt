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
import io.mockk.coVerify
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    private val orden = AreaTicketCheckoutOrder(id = "orden", orderNumber = "1", paymentStatus = "PENDING", status = "PENDING", paidAmount = "0.00", total = "130.00")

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
            if (muerta && estado == "OPEN") { estado = "EXPIRED"; throw rechazo("CHECKOUT_SESSION_STALE") }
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
        assertEquals(AVISO, vm.aviso)

        advanceUntilIdle()
        assertEquals("no se quita solo", AVISO, vm.aviso)
        vm.consumeValesVencidos()
        assertNull(vm.aviso)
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
        assertNull(vm.aviso)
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
        assertEquals(AVISO, vm.aviso)
    }

    /** Salió del cobro sin red con la cuenta ya armada: al volver, vencida, se suelta en el SERVIDOR y los vales también salían callados. */
    @Test
    fun `volver a Cobrar con la cuenta armada y vencida la suelta y lo dice`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA).copy(status = "MATERIALIZED", order = orden))
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } returns ok(cuenta(VENCIDA).copy(status = "CANCELLED"))
        vm.restoreAreaTicketSession()
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
    }

    @Test
    fun `la que otra caja cobro o cancelo no se dice vencida`() = runTest {
        for (final in listOf("PAID", "CANCELLED")) {
            val vm = caja()
            estado = final
            vm.heartbeatAreaTicketSession()
            advanceUntilIdle()
            assertEquals(final, listOf("Refresco" to 3_000), vm.renglones())
            assertNull(final, vm.aviso)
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
        assertNull(vm.aviso)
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
        assertNull(vm.aviso)
    }

    // MARK: - Codex r1

    /** #1: vaciada sin red, el apartado de la venta anterior quedó en la caja. Conservarlo no dejaba escanear ningún vale en la siguiente. */
    @Test
    fun `la cuenta vencida de otra venta se olvida como siempre y no avisa en ésta`() = runTest {
        val vm = caja()
        session.anotarVentaDuena("otra-venta")
        session.update(VENUE, cuenta(vence = VENCIDA))
        vm.restoreAreaTicketSession()
        advanceUntilIdle()

        assertNull(session.current())
    }

    /** #2: dos vales al salir la pregunta, uno al llegar la respuesta: se cuenta lo que de verdad sale. */
    @Test
    fun `el aviso cuenta los vales que salen y no los que habia al preguntar`() = runTest {
        val vm = caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); ok(cuenta(VENCIDA).copy(status = "EXPIRED")) }
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "S", "a", any()) } returns ok(cuenta(VIVA).copy(version = 2, tickets = listOf(vale("b"))))
        val latido = async { vm.heartbeatAreaTicketSession() }
        runCurrent()
        vm.cambiarVales(listOf(quitarElVale(vm.cartState.value.items, "a")))
        runCurrent()
        check(vm.renglones().size == 2)
        respuesta.complete(Unit)
        latido.await()
        advanceUntilIdle()

        assertEquals(
            "Esta venta estuvo abierta demasiado tiempo y salió de la cuenta 1 vale por $50.00. Vuelve a escanearlo antes de cobrar.",
            vm.aviso,
        )
    }

    /** #3: otra caja la cobró mientras ésta la soltaba. */
    @Test
    fun `si al soltarla resulta pagada no se dice vencida`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA).copy(status = "MATERIALIZED", order = orden))
        val soltar = CompletableDeferred<Unit>()
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } coAnswers { soltar.await(); throw rechazo("CHECKOUT_HAS_PAYMENT") }
        vm.restoreAreaTicketSession()
        runCurrent()
        estado = "PAID"
        vm.heartbeatAreaTicketSession()
        soltar.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertNull(vm.aviso)
    }

    /** #4: quitar un vale descubre que la cuenta venció y salen todos: el mismo aviso, no uno que se quita a los 6 segundos. */
    @Test
    fun `quitar un vale con la cuenta vencida deja el aviso con todos los que salieron`() = runTest {
        val vm = caja()
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "S", any(), any()) } throws rechazo("CHECKOUT_SESSION_STALE")
        muerta = true
        estado = "EXPIRED"
        vm.cambiarVales(listOf(quitarElVale(vm.cartState.value.items, "a")))
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
        assertNull("un solo aviso", vm.avisoDeVales.value)
    }

    /** #5: tras unos minutos en otra pantalla, el SERVIDOR no deja agregar a la vencida que el latido todavía revive. */
    @Test
    fun `escanear otro vale con la cuenta por revivir la revive y lo agrega`() = runTest {
        caja()
        session.update(VENUE, cuenta(vence = VENCIDA))
        var veces = 0
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers {
            if (++veces == 1) throw rechazo("CHECKOUT_SESSION_STALE") else ok(cuenta(VIVA).copy(version = 3, tickets = listOf(vale("a"), vale("b"), vale("c"))))
        }

        assertEquals(listOf("a", "b", "c"), vales.addTicket("V-c").tickets.map { it.id })
    }

    /** El SERVIDOR lo dice de dos maneras: «ya venció» la primera vez y «ya se congeló» cuando la terminó antes (Codex r2 #5). */
    @Test
    fun `escanear otro vale con la cuenta muerta saca los de antes con su aviso y pide escanear el nuevo`() = runTest {
        for (rechazo in listOf("CHECKOUT_SESSION_STALE", "CHECKOUT_SESSION_FROZEN")) {
            val vm = caja()
            muerta = true
            estado = if (rechazo == "CHECKOUT_SESSION_STALE") "OPEN" else "EXPIRED"
            coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } throws rechazo(rechazo)

            val error = runCatching { vales.addTicket("V-c") }.exceptionOrNull()
            advanceUntilIdle()

            assertTrue(rechazo, error?.message.orEmpty().contains("Vuelve a escanear el vale"))
            assertEquals(rechazo, listOf("Refresco" to 3_000), vm.renglones())
            assertEquals(rechazo, AVISO, vm.aviso)
        }
        coVerify(exactly = 0) { api.createAreaTicketCheckout(any(), any()) }
    }

    // MARK: - Codex r2

    /** #1: vació la venta mientras se preguntaba si la cuenta revivía; reintentar metía el vale en la del siguiente cliente, o se la cancelaba. */
    @Test
    fun `el escaneo de la venta anterior no toca la cuenta de la siguiente`() = runTest {
        caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.addAreaTicketToCheckout(VENUE, any(), any()) } throws rechazo("CHECKOUT_SESSION_STALE")
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); ok(cuenta(VIVA).copy(version = 2)) }
        val escaneo = async { runCatching { vales.addTicket("V-c") } }
        runCurrent()
        session.clear()
        session.update(VENUE, cuenta(VIVA).copy(id = "B", tickets = listOf(vale("y"))))
        respuesta.complete(Unit)

        assertTrue(escaneo.await().isFailure)
        assertEquals("B", session.current()?.id)
        coVerify(exactly = 0) { api.addAreaTicketToCheckout(VENUE, "B", any()) }
    }

    /** #2: dos disparos a la cuenta muerta; el rechazo del segundo llega cuando la caja ya abrió otra, todavía vacía. */
    @Test
    fun `el rechazo atrasado de la cuenta anterior no olvida la de ahora`() = runTest {
        caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); throw rechazo("CHECKOUT_SESSION_STALE") }
        val escaneo = async { runCatching { vales.addTicket("V-c") } }
        runCurrent()
        session.clear()
        session.update(VENUE, cuenta(VIVA).copy(id = "N", tickets = emptyList()))
        respuesta.complete(Unit)

        assertTrue(escaneo.await().isFailure)
        assertEquals("N", session.current()?.id)
    }

    /** #3: el apartado vacío venció (nada que avisar) y luego «Deshacer» no pudo por la red: eso sí se dice. */
    @Test
    fun `un vencimiento anterior no calla el error de Deshacer`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(VENCIDA).copy(version = 2, tickets = emptyList()))
        vm.traerValesDeLaSesion()
        vm.restoreAreaTicketSession()
        advanceUntilIdle()
        check(session.current() == null && vm.aviso == null)

        coEvery { api.resolveAreaTicketScan(VENUE, any()) } throws IOException("sin red")
        vm.cambiarVales(listOf(CambioDeVale.TraerVale("V-a")), regresando = "Quitaste Jamón")
        advanceUntilIdle()

        assertNotNull(vm.avisoDeVales.value)
    }

    /** #4: al volver, el latido se entera de que la soltó antes que quien la soltó. */
    @Test
    fun `la armada y vencida que se suelta avisa aunque el latido lo sepa primero`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA).copy(status = "MATERIALIZED", order = orden))
        val soltar = CompletableDeferred<Unit>()
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } coAnswers { soltar.await(); ok(cuenta(VENCIDA).copy(status = "CANCELLED")) }
        vm.restoreAreaTicketSession()
        runCurrent()
        estado = "CANCELLED"
        vm.heartbeatAreaTicketSession()
        soltar.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
    }

    /** #6: volvió y el latido no pasó; «Cobrar» pregunta antes de ofrecer cómo pagar, como con un cambio sin respuesta (hz:afea9bc6:D7). */
    @Test
    fun `la que se conservo pasada de tiempo queda por comprobar al Cobrar`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA))
        vm.restoreAreaTicketSession()
        advanceUntilIdle()

        assertEquals("S", session.cambioSinRespuesta)
    }

    /** #7: venció justo entre quitar el vale y contestar: la respuesta buena trae la cuenta ya terminada y sin vales. */
    @Test
    fun `quitar un vale que contesta con la cuenta ya vencida tambien avisa`() = runTest {
        val vm = caja()
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "S", "a", any()) } returns
            ok(cuenta(VENCIDA).copy(status = "EXPIRED", version = 3, tickets = emptyList()))
        vm.cambiarVales(listOf(quitarElVale(vm.cartState.value.items, "a")))
        advanceUntilIdle()

        assertNull(session.current())
        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertNotNull(vm.aviso)
    }

    /** #8: nadie tocó «Entendido» y venció otra: se leen las dos. */
    @Test
    fun `el segundo vencimiento no borra el primero que nadie leyo`() = runTest {
        val vm = caja()
        session.clear(vencida = true)
        advanceUntilIdle()
        check(vm.aviso == AVISO)
        session.update(VENUE, cuenta(VIVA).copy(id = "N", tickets = listOf(vale("c"))))
        vm.traerValesDeLaSesion()
        advanceUntilIdle()
        session.clear(vencida = true)
        advanceUntilIdle()

        assertTrue(vm.aviso.orEmpty().startsWith(AVISO))
        assertTrue(vm.aviso.orEmpty().contains("1 vale por $50.00"))
    }

    /** #7: el aviso es de SU venta: cualquier camino que empiece otra se lo lleva. */
    @Test
    fun `el aviso no pasa a la venta siguiente`() = runTest {
        val vm = caja()
        muerta = true
        vm.heartbeatAreaTicketSession()
        advanceUntilIdle()
        check(vm.aviso == AVISO)
        vm.clearCart()
        advanceUntilIdle()

        assertNull(vm.aviso)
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
        assertNull(vm.aviso)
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

    private val CartViewModel.aviso get() = cartState.value.valesVencidos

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

    private fun rechazo(codigo: String) = HttpException(
        Response.error<Unit>(409, """{"success":false,"error":{"code":"$codigo","message":"no"}}""".toResponseBody()),
    )

    private companion object {
        const val VENUE = "venue-vales"
        const val VIVA = "2999-01-01T00:00:00Z"
        const val VENCIDA = "2020-01-01T00:00:00Z"
        const val AVISO = "Esta venta estuvo abierta demasiado tiempo y salieron de la cuenta 2 vales por $100.00. Vuelve a escanearlos antes de cobrar."
    }
}
