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
    }

    /**
     * #5: tras unos minutos en otra pantalla, el SERVIDOR no deja agregar a la vencida que el latido todavía revive. El rechazo adelanta el latido y
     * el siguiente disparo entra. No se reintenta solo: después de esperar, la cuenta de ahora ya puede ser otra (Codex r2 a r5).
     */
    @Test
    fun `escanear otro vale con la cuenta por revivir la revive y el siguiente disparo entra`() = runTest {
        val vm = caja()
        reconoceElVale()
        session.update(VENUE, cuenta(vence = VENCIDA))
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers {
            if (session.current()?.version == 1) throw rechazo("CHECKOUT_SESSION_STALE")
            ok(cuenta(VIVA).copy(version = 3, tickets = listOf(vale("a"), vale("b"), vale("c"))))
        }

        assertTrue(vm.resolveScannedBarcode(CODIGO) is ScannedBarcodeResult.Error)
        coVerify(exactly = 1) { api.addAreaTicketToCheckout(any(), any(), any()) }
        coVerify(exactly = 0) { api.heartbeatAreaTicketCheckout(any(), any(), any()) }
        assertEquals("se lo pide a la pantalla", 1, vm.latidoPedido.value)
        vm.heartbeatAreaTicketSession() // el de la pantalla
        assertEquals("los de antes siguen", 3, vm.renglones().size)
        assertTrue(vm.resolveScannedBarcode(CODIGO) is ScannedBarcodeResult.AreaTicketsAdded)
        assertEquals(4, vm.renglones().size)
    }

    @Test
    fun `escanear otro vale con la cuenta muerta saca los de antes con su aviso y pide escanear el nuevo`() = runTest {
        val vm = caja()
        reconoceElVale()
        muerta = true
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } throws rechazo("CHECKOUT_SESSION_STALE")

        val leido = vm.resolveScannedBarcode(CODIGO)
        assertEquals(1, vm.latidoPedido.value)
        vm.heartbeatAreaTicketSession() // el de la pantalla
        advanceUntilIdle()

        assertTrue("$leido", (leido as ScannedBarcodeResult.Error).message.contains("Vuelve a escanear el vale"))
        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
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
        vm.cambiarVales(listOf(CambioDeVale.TraerVale(CODIGO)), regresando = "Quitaste Jamón")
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

    // MARK: - Codex r3

    /** #1: la segunda pregunta del latido es por la MISMA cuenta que la primera, aunque la caja ya haya abierto otra. */
    @Test
    fun `preguntar otra vez por la cuenta que vencio no toca la que se abrio despues`() = runTest {
        caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); throw rechazo("CHECKOUT_SESSION_STALE") }
        val pregunta = async { runCatching { vales.preguntarComoQuedo() } }
        runCurrent()
        session.clear()
        session.update(VENUE, cuenta(VIVA).copy(id = "B", tickets = listOf(vale("y"))))
        respuesta.complete(Unit)
        pregunta.await()

        assertEquals("B", session.current()?.id)
        coVerify(exactly = 0) { api.heartbeatAreaTicketCheckout(VENUE, "B", any()) }
    }

    /** #3: «Deshacer» descubre que venció: además del aviso por los que salieron, se dice que el que se quería regresar no entró. */
    @Test
    fun `Deshacer que descubre el vencimiento tambien dice que el vale no regreso`() = runTest {
        val vm = caja()
        muerta = true
        reconoceElVale()
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } throws rechazo("CHECKOUT_SESSION_STALE")
        vm.cambiarVales(listOf(CambioDeVale.TraerVale(CODIGO)), regresando = "Quitaste Jamón")
        advanceUntilIdle()
        assertEquals(1, vm.latidoPedido.value)
        vm.heartbeatAreaTicketSession() // el de la pantalla
        advanceUntilIdle()

        assertEquals(AVISO, vm.aviso)
        assertNotNull(vm.avisoDeVales.value)
    }

    /** #4: también si la suelta el cobro (salió sin red con la cuenta armada y volvió tarde). */
    @Test
    fun `soltar una cuenta armada que ya se paso de tiempo avisa la suelte quien la suelte`() = runTest {
        val vm = caja()
        session.update(VENUE, cuenta(vence = VENCIDA).copy(status = "MATERIALIZED", order = orden))
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } returns ok(cuenta(VENCIDA).copy(status = "CANCELLED"))
        vales.cancel(soloSi = "S")
        advanceUntilIdle()

        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
    }

    /** #7: el SERVIDOR agregó el vale y la cuenta venció antes de contestar: 200, «EXPIRED» y cero vales. Decía «¡Vale agregado!» con $30. */
    @Test
    fun `agregar un vale que contesta con la cuenta ya vencida avisa y no dice que entro`() = runTest {
        val vm = caja()
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } returns
            ok(cuenta(VENCIDA).copy(status = "EXPIRED", version = 3, tickets = emptyList()))

        assertTrue(runCatching { vales.addTicket("V-c") }.isFailure)
        advanceUntilIdle()
        assertNull(session.current())
        assertEquals(listOf("Refresco" to 3_000), vm.renglones())
        assertEquals(AVISO, vm.aviso)
    }

    // MARK: - Codex r4 y r5

    /** #1: «Quitar» contesta que A venció cuando la caja ya abrió B: no le pregunta nada a B. */
    @Test
    fun `quitar que contesta con la cuenta vencida no toca la que se abrio despues`() = runTest {
        caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "S", "a", any()) } coAnswers {
            respuesta.await(); ok(cuenta(VENCIDA).copy(status = "EXPIRED", version = 3, tickets = emptyList()))
        }
        val quitar = async { runCatching { vales.removeTicket("a") } }
        runCurrent()
        session.clear()
        session.update(VENUE, cuenta(VIVA).copy(id = "B", tickets = listOf(vale("y"))))
        respuesta.complete(Unit)

        assertTrue(quitar.await().isFailure)
        assertEquals("B", session.current()?.id)
        coVerify(exactly = 0) { api.heartbeatAreaTicketCheckout(VENUE, "B", any()) }
    }

    /** #2: la cuenta cambió desde que se mandó y ahora parece vacía, pero otro vale viene en camino: no se olvida. */
    @Test
    fun `el rechazo atrasado no olvida una cuenta que se vacio despues de mandarlo`() = runTest {
        caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); throw rechazo("CHECKOUT_SESSION_STALE") }
        val escaneo = async { runCatching { vales.addTicket("V-y") } }
        runCurrent()
        session.update(VENUE, cuenta(VIVA).copy(version = 3, tickets = emptyList()))
        respuesta.complete(Unit)

        assertTrue(escaneo.await().isFailure)
        assertEquals("S", session.current()?.id)
        coVerify(exactly = 0) { api.createAreaTicketCheckout(any(), any()) }
    }

    /** #1: una consulta atrasada trae el vale antes que su propia respuesta: se ve en la venta, aunque el escaneo diga que lo repita. */
    @Test
    fun `el vale que entro se ve aunque el latido traiga la cuenta antes que su respuesta`() = runTest {
        val vm = caja()
        reconoceElVale()
        val respuesta = CompletableDeferred<Unit>()
        val conElNuevo = cuenta(VIVA).copy(tickets = listOf(vale("a"), vale("b"), vale("c")))
        coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers { respuesta.await(); ok(conElNuevo.copy(version = 3)) }
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } returns ok(conElNuevo.copy(version = 4))
        val escaneo = async { vm.resolveScannedBarcode(CODIGO) }
        runCurrent()
        vm.heartbeatAreaTicketSession()
        respuesta.complete(Unit)
        escaneo.await()

        assertEquals(4, vm.renglones().size)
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

    /** hz:15ec4b14:D11 termina esa venta y la caja queda para la siguiente: el aviso no se va con ella. */
    @Test
    fun `los vales vencen en una venta de puros vales que la tarjeta ya cobro - la venta termina y el aviso no pide cobrarla`() = runTest {
        val vm = venceCon { venta ->
            every { ventaYaCobrada(venta) } returns true
            every { ventaCobradaEn(venta) } returns 1_000L
        }
        assertEquals(textoVentaYaCobrada(1_000L), vm.aviso)
    }

    /** Auditoría caja r7 #1: «vuelve a escanearlos antes de cobrar» salía solo, y la venta siguiente ya no pregunta por esa tarjeta. */
    @Test
    fun `los vales vencen con la tarjeta de esa venta sin confirmar - el aviso lo dice primero`() = runTest {
        val vm = venceCon { venta ->
            every { hayDudaDe(venta) } returns true
            every { porConfirmarDe(venta) } returns listOf(
                com.avoqado.pos.payment.data.ContextoDeCobro("r1", venueId = VENUE, terminalId = null, orderId = null, amountCents = 10_000),
            )
        }
        assertEquals("La tarjeta de $100.00 de esta venta quedó sin confirmar. Si la terminal dice que se aprobó, no la cobres otra vez.\n\n$AVISO", vm.aviso)
    }

    /** Auditoría caja r8 #1: con el cobro abierto la venta todavía no se suelta, y «Entendido» quitaba el aviso antes de que dijera lo de la tarjeta. */
    @Test
    fun `los vales vencen con el cobro abierto y la tarjeta sin confirmar - lo dice desde que sale y una sola vez`() = runTest {
        val vm = venceCon(cobrando = true) { venta ->
            every { hayDudaDe(venta) } returns true
            every { porConfirmarDe(venta) } returns listOf(
                com.avoqado.pos.payment.data.ContextoDeCobro("r1", venueId = VENUE, terminalId = null, orderId = null, amountCents = 10_000),
            )
        }
        val conLaTarjeta = "La tarjeta de $100.00 de esta venta quedó sin confirmar. Si la terminal dice que se aprobó, no la cobres otra vez.\n\n$AVISO"
        assertEquals(conLaTarjeta, vm.aviso)

        vm.cerrarCobro(correccion = null, premioTrasSalir = null)
        assertEquals(conLaTarjeta, vm.aviso)
    }

    /** Una venta de puros vales con lo que la caja sabe de su tarjeta, y su cuenta vence. */
    private suspend fun kotlinx.coroutines.test.TestScope.venceCon(
        cobrando: Boolean = false,
        tarjeta: com.avoqado.pos.payment.data.TerminalPaymentService.(venta: String) -> Unit,
    ): CartViewModel {
        val terminal = mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = caja(terminal)
        vm.quitarPorElCajero(vm.cartState.value.items.first { it.areaTicketId == null }.id)
        val venta = vm.cartState.value.identidadDeVenta
        terminal.tarjeta(vm.cartState.value.llaveParaLaMaquina)
        if (cobrando) vm.abrirCobro()
        muerta = true
        vm.heartbeatAreaTicketSession()
        advanceUntilIdle()

        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("la siguiente es otra venta, salvo con el cobro abierto", !cobrando, vm.cartState.value.identidadDeVenta != venta)
        return vm
    }

    /** Un producto normal de $30 y dos vales de $50, como en la CPAD. */
    private fun caja(terminal: com.avoqado.pos.payment.data.TerminalPaymentService? = null): CartViewModel = CartViewModel(
        terminalPaymentService = terminal,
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

    private fun reconoceElVale() {
        coEvery { api.resolveAreaTicketScan(VENUE, any()) } returns AreaTicketEnvelope(
            success = true, data = com.avoqado.pos.areatickets.data.AreaTicketScanData(type = "AREA_TICKET", code = CODIGO),
        )
        coEvery { api.getAreaTicketSettings(VENUE) } returns AreaTicketEnvelope(success = true, data = AJUSTES)
    }

    private fun rechazo(codigo: String) = HttpException(
        Response.error<Unit>(409, """{"success":false,"error":{"code":"$codigo","message":"no"}}""".toResponseBody()),
    )

    private companion object {
        const val VENUE = "venue-vales"
        const val VIVA = "2999-01-01T00:00:00Z"
        const val VENCIDA = "2020-01-01T00:00:00Z"
        const val CODIGO = "9470000015"
        val AJUSTES = com.avoqado.pos.areatickets.data.AreaTicketSettingsData(
            venueId = VENUE,
            areaTickets = com.avoqado.pos.areatickets.data.AreaTicketModuleSettings(entitled = true, enabled = true),
            terminal = com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities(id = "t1", name = "Caja"),
            scaleIntegration = com.avoqado.pos.areatickets.data.ScaleIntegrationSettings(entitled = false, enabled = false),
        )
        const val AVISO = "Esta venta estuvo abierta demasiado tiempo y salieron de la cuenta 2 vales por $100.00. Vuelve a escanearlos antes de cobrar."
    }
}
