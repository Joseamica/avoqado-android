package com.avoqado.pos.onlineorders

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.HuellaDeFolio
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.conLoCobradoEnElAparato
import com.avoqado.pos.onlineorders.presentation.filtrarFolios
import com.avoqado.pos.onlineorders.presentation.formatoPesos
import com.avoqado.pos.onlineorders.presentation.hayAbono
import com.avoqado.pos.onlineorders.presentation.esperaSuHora
import com.avoqado.pos.onlineorders.presentation.huellaDe
import com.avoqado.pos.onlineorders.presentation.ocultosQueSiguen
import com.avoqado.pos.onlineorders.presentation.numeroDeSeccion
import com.avoqado.pos.onlineorders.presentation.numeroDelMenu
import com.avoqado.pos.onlineorders.presentation.sinLosYaAtendidos
import com.avoqado.pos.onlineorders.presentation.yaEstaListo
import com.avoqado.pos.onlineorders.presentation.textoDeVencimiento
import com.avoqado.pos.onlineorders.presentation.yaPagadoCents
import io.mockk.coVerify
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** «Por pagar» / «Por entregar» (tienda híbrida, etapa 1) contra `GET online-orders/to-pay`, con MockWebServer. */
class PorPagarTest {

    private val server = MockWebServer()
    private val secureStorage = mockk<SecureStorage>()
    private val guardado = mutableMapOf<String, String>()
    private val cache = mockk<PayloadCache>().also { c ->
        coEvery { c.save(any(), any(), any()) } answers { guardado["${firstArg<String>()}|${secondArg<String>()}"] = thirdArg() }
        // R101: la copia de «Por pagar» se escribe con `saveDurable` (sabe si quedó).
        coEvery { c.saveDurable(any(), any(), any()) } answers { guardado["${firstArg<String>()}|${secondArg<String>()}"] = thirdArg() }
        coEvery { c.load(any(), any()) } answers { guardado["${firstArg<String>()}|${secondArg<String>()}"]?.let { PayloadCache.Cached(it, 0L) } }
    }
    private lateinit var repo: OnlineOrdersRepository

    @Before
    fun arrancar() {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        every { secureStorage.venueId } returns "v1"
        every { secureStorage.accessToken } returns "tok"
        repo = OnlineOrdersRepository(secureStorage, OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false).build(), cache)
    }

    @After
    fun apagar() {
        System.clearProperty("avoqado.test.baseUrl")
        runCatching { server.shutdown() }
    }

    private fun folio(id: String = "o1", number: String = "W7KQ2", status: String = "PENDING_ACCEPTANCE", total: String = "186.10",
                      remaining: String = "66.10", pago: String = "PARTIAL") =
        """{"orderId":"$id","onlineOrderId":"oo-$id","orderNumber":"$number","status":"$status","paymentMode":"PAY_AT_PICKUP",
        "customerName":"María","customerPhone":null,"note":null,"createdAt":"2026-11-06T18:00:00.000Z",
        "acceptDeadlineAt":"2026-11-06T18:30:00.000Z","estimatedReadyAt":null,"total":$total,"remaining":$remaining,"paymentStatus":"$pago",
        "cardStatus":null,"card":null,"rejectReason":null,"requiresAcceptance":false,"channel":"QR","needsPrint":false,
        "items":[{"productId":"p1","categoryId":"c1","name":"Flautas","quantity":2,"note":null,"modifiers":[{"name":"Salsa verde","quantity":1}]}]}"""

    private fun cuerpo(porPagar: String = folio(), porEntregar: String = "", cursorPagar: String? = null, cursorEntregar: String? = null) =
        """{"success":true,"data":{"serverTime":"2026-11-06T18:10:00.000Z","enabled":true,"requiresAcceptance":false,"showTile":true,
        "pollSeconds":30,"counts":{"toPay":2,"toDeliver":1},"toPay":[$porPagar],"toDeliver":[$porEntregar],
        "nextCursors":{"toPay":${cursorPagar?.let { "\"$it\"" } ?: "null"},"toDeliver":${cursorEntregar?.let { "\"$it\"" } ?: "null"}},
        "store":{"status":"OPEN","reason":null,"pausedUntil":null,"manualPause":false}}}"""

    /** hz:a5bfc2b4:D1: con ella se sabe a qué hora debió salir cada comanda, aunque el reloj de la caja esté mal. */
    @Test
    fun `P1 la lista trae la hora del SERVIDOR, y sin ella se lee igual`() = runTest {
        server.enqueue(MockResponse().setBody(cuerpo()))
        assertEquals(Instant.parse("2026-11-06T18:10:00Z"), repo.porPagar(conLatido = false).getOrThrow().horaDelServidor)
        server.enqueue(MockResponse().setBody(cuerpo().replace(""""serverTime":"2026-11-06T18:10:00.000Z",""", "")))
        assertNull(repo.porPagar(conLatido = false).getOrThrow().horaDelServidor)
    }

    @Test
    fun `porPagar parsea folios con saldo en centavos exactos`() = runTest {
        server.enqueue(MockResponse().setBody(cuerpo(porEntregar = folio("o2", "WAB23", "ACCEPTED", "50", "0", "PAID"))))
        val lista = repo.porPagar(conLatido = false).getOrThrow()
        val f = lista.porPagar.single()
        assertEquals("W7KQ2", f.orderNumber); assertEquals("o1", f.orderId); assertEquals("PARTIAL", f.paymentStatus)
        assertEquals(18610L, f.totalCents); assertEquals(6610L, f.remainingCents)
        assertEquals(false, f.requiresAcceptance); assertEquals("QR", f.channel)
        assertEquals("María", f.customerName); assertNotNull(f.acceptDeadlineAt); assertEquals("Flautas", f.items.single().name)
        val e = lista.porEntregar.single()
        assertEquals(5000L, e.totalCents); assertEquals(0L, e.remainingCents)
        assertEquals(2, lista.counts.toPay); assertEquals(1, lista.counts.toDeliver)
        assertTrue(lista.disponible); assertTrue(lista.showTile); assertEquals(30, lista.pollSeconds)
        assertNull(lista.nextCursors.toPay); assertNull(lista.nextCursors.toDeliver)
        assertNull(lista.guardadoHaceMin)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/to-pay", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `porPagar no pierde un centavo con cantidades de punto flotante dificiles`() = runTest {
        server.enqueue(MockResponse().setBody(cuerpo(folio(total = "1.15", remaining = "0.29"))))
        val f = repo.porPagar(conLatido = false).getOrThrow().porPagar.single()
        assertEquals(115L, f.totalCents); assertEquals(29L, f.remainingCents)
    }

    @Test
    fun `403 deja la seccion no disponible sin error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"error":"Forbidden"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"success":false,"error":"Not found"}"""))
        for (i in 0..1) {
            val lista = repo.porPagar(conLatido = true).getOrThrow()
            assertFalse(lista.disponible); assertFalse(lista.showTile)
            assertTrue(lista.porPagar.isEmpty()); assertTrue(lista.porEntregar.isEmpty())
        }
    }

    @Test
    fun `con conLatido manda x-online-orders-to-pay 1 y sin el no`() = runTest {
        server.enqueue(MockResponse().setBody(cuerpo()))
        server.enqueue(MockResponse().setBody(cuerpo()))
        repo.porPagar(conLatido = true).getOrThrow()
        repo.porPagar(conLatido = false).getOrThrow()
        assertEquals("1", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-to-pay"))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-to-pay"))
    }

    @Test
    fun `D661 to-pay sends the card-alert header and reads tarjetasPorAbrir in pesos and comandasPorImprimir`() = runTest {
        val d661 = ""","tarjetasPorAbrir":[
            {"orderId":"t1","orderNumber":"T-0042","customerName":"Ana N.","total":250.5,"createdAt":"2026-11-20T18:00:00.000Z","cobrando":false},
            {"orderNumber":"roto"},
            {"orderId":"t2","orderNumber":"T-0043","customerName":"","total":0.29,"createdAt":"2026-11-20T18:01:00.000Z","cobrando":true}],
            "comandasPorImprimir":[{"orderId":"c1","orderNumber":"T-0040"},{"orderNumber":"sin id"}]"""
        server.enqueue(MockResponse().setBody(cuerpo().replace("\"pollSeconds\":30", "\"pollSeconds\":30$d661")))
        server.enqueue(MockResponse().setBody(cuerpo()))
        val lista = repo.porPagar(conLatido = false, avisaTarjetas = { true }).getOrThrow()
        // R2-1: el compás del vigilante a la vista se anuncia como caja que avisa (el SERVIDOR revisa orders:update).
        assertEquals("1", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-card-alert"))
        // Ruling 13: el total llega en PESOS y aquí va en centavos exactos; un renglón dañado se salta.
        assertEquals(listOf("t1", "t2"), lista.tarjetasPorAbrir.map { it.orderId })
        val t1 = lista.tarjetasPorAbrir[0]
        assertEquals("T-0042", t1.orderNumber); assertEquals("Ana N.", t1.customerName); assertEquals(25050L, t1.totalCents)
        assertEquals(Instant.parse("2026-11-20T18:00:00Z"), t1.createdAt); assertFalse(t1.cobrando)
        val t2 = lista.tarjetasPorAbrir[1]
        assertNull("sin nombre es null, no una cadena vacía", t2.customerName); assertEquals(29L, t2.totalCents); assertTrue(t2.cobrando)
        assertEquals(listOf("c1"), lista.comandasPorImprimir.map { it.orderId })
        assertEquals("T-0040", lista.comandasPorImprimir.single().orderNumber)
        // La copia guardada las trae igual (para enseñarlas sin red; nunca para sonar).
        assertEquals(listOf("t1", "t2"), repo.porPagarGuardado()!!.tarjetasPorAbrir.map { it.orderId })
        // Un SERVIDOR viejo no las manda: listas vacías, sin error.
        val vieja = repo.porPagar(conLatido = true).getOrThrow()
        assertTrue(vieja.tarjetasPorAbrir.isEmpty()); assertTrue(vieja.comandasPorImprimir.isEmpty())
        // R2-1: la lectura de la pantalla (con el latido de folios) ya no se anuncia.
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-card-alert"))
    }

    /** R2-1 (Ruling 35): una visita a la bandeja o «Cargar más» nunca le dicen al SERVIDOR que esta caja avisa. */
    @Test
    fun `R2-1 only the watcher read sends the card-alert header - the screen and its pagination never do`() = runTest {
        repeat(4) { server.enqueue(MockResponse().setBody(cuerpo(cursorPagar = "c1"))) }
        repo.porPagar(conLatido = true).getOrThrow() // la bandeja visible de quien cobra
        repo.porPagar(conLatido = false).getOrThrow() // la bandeja de quien no cobra
        repo.porPagar(conLatido = false, seccion = "toPay", cursor = "c1").getOrThrow() // «Cargar más»
        repo.porPagar(conLatido = true, avisaTarjetas = { true }).getOrThrow() // el compás del vigilante, a la vista
        val pedidas = List(4) { server.takeRequest(1, TimeUnit.SECONDS)!! }
        assertEquals(listOf(null, null, null, "1"), pedidas.map { it.getHeader("x-online-orders-card-alert") })
        // El latido de folios sigue igual que antes.
        assertEquals(listOf("1", null, null, "1"), pedidas.map { it.getHeader("x-online-orders-to-pay") })
    }

    @Test
    fun `porPagar manda seccion y cursor y no pisa lo guardado con otra pagina`() = runTest {
        server.enqueue(MockResponse().setBody(cuerpo(folio("o1"), cursorPagar = "c1")))
        server.enqueue(MockResponse().setBody(cuerpo(folio("o7"))))
        val primera = repo.porPagar(conLatido = false).getOrThrow()
        assertEquals("c1", primera.nextCursors.toPay)
        repo.porPagar(conLatido = false, seccion = "toPay", cursor = primera.nextCursors.toPay).getOrThrow()
        server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/to-pay?section=toPay&cursor=c1", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
        assertEquals(listOf("o1"), repo.porPagarGuardado()!!.porPagar.map { it.orderId })
    }

    @Test
    fun `porPagar guarda la primera pagina y sin red se lee guardada con su edad`() = runTest {
        assertNull(repo.porPagarGuardado())
        server.enqueue(MockResponse().setBody(cuerpo()))
        repo.porPagar(conLatido = false).getOrThrow()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(repo.porPagar(conLatido = false).isFailure)
        val viejo = repo.porPagarGuardado()!!
        assertEquals(6610L, viejo.porPagar.single().remainingCents)
        assertNotNull(viejo.guardadoHaceMin)
    }

    @Test
    fun `un folio dañado se salta y el resto sobrevive`() = runTest {
        val roto = folio("o8").replace("\"orderId\":\"o8\",", "")
        server.enqueue(MockResponse().setBody(cuerpo(porPagar = folio("o1") + "," + roto)))
        assertEquals(listOf("o1"), repo.porPagar(conLatido = false).getOrThrow().porPagar.map { it.orderId })
    }
}

/**
 * Task A2: la pantalla «Pedidos en línea» con las secciones «Por pagar» y «Por entregar» (ViewModel y lógica pura, sin red).
 * Cobrar y cancelar un folio son de A3: aquí sólo la lista, «Listo»/«Entregado», el buscador, «Cargar más» y los números.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PorPagarBandejaTest {

    private val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
    private val repo = mockk<OnlineOrdersRepository>()

    private data class Llamada(val conLatido: Boolean, val seccion: String?, val cursor: String?)

    private val llamadas = mutableListOf<Llamada>()
    private var respuesta: Result<ListaPorPagar> = Result.success(lista())
    private var respuestasPorCursor = mutableMapOf<String?, Result<ListaPorPagar>>()
    private var guardada: ListaPorPagar? = null
    private var puedeCobrar = true
    private var reloj = 1_000_000L

    @Before fun setUp() {
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(inbox())
    }

    @After fun tearDown() { kotlinx.coroutines.Dispatchers.resetMain() }

    private fun folio(
        id: String, numero: String = "W${id.uppercase()}AAA".take(5), nombre: String? = "Ana", status: OnlineOrderStatus = OnlineOrderStatus.PENDING_ACCEPTANCE,
        total: Long = 13400, falta: Long = 13400, pago: String = "PENDING", requiere: Boolean? = false,
        vence: String? = "2026-11-06T18:30:00Z",
    ) = OnlineOrder(
        orderId = id, onlineOrderId = "oo-$id", orderNumber = numero, status = status, paymentMode = "PAY_AT_PICKUP", paymentStatus = pago,
        customerName = nombre, customerPhone = null, note = null, createdAt = Instant.parse("2026-11-06T18:00:00Z"),
        acceptDeadlineAt = vence?.let { Instant.parse(it) }, estimatedReadyAt = null, totalCents = total, remainingCents = falta,
        needsPrint = false, items = emptyList(), requiresAcceptance = requiere, channel = "QR",
    )

    private fun lista(
        porPagar: List<OnlineOrder> = emptyList(), porEntregar: List<OnlineOrder> = emptyList(),
        toPay: Int = porPagar.size, toDeliver: Int = porEntregar.size,
        cursorPagar: String? = null, cursorEntregar: String? = null, disponible: Boolean = true, hace: Long? = null,
    ) = ListaPorPagar(disponible, true, 30, ConteosPorPagar(toPay, toDeliver), porPagar, porEntregar, CursoresPorPagar(cursorPagar, cursorEntregar), hace)

    private fun inbox(vararg pedidos: OnlineOrder) = Inbox(
        Instant.parse("2026-11-06T18:00:00Z"), 0, pedidos.size, 0, pedidos.toList(), storeOff = false, truncated = false, nextCursor = null,
    )

    private fun armar() = OnlineOrdersViewModel(
        repositorio = repo,
        permisoActualizar = { true },
        permisoCancelar = { true },
        tienePlan = { true },
        hayPedidosAbiertos = { true },
        ventanaALaVista = kotlinx.coroutines.flow.MutableStateFlow(true),
        permisoCobrar = { puedeCobrar },
        leerPorPagar = { latido, seccion, cursor ->
            llamadas += Llamada(latido, seccion, cursor)
            if (cursor != null) respuestasPorCursor[cursor] ?: Result.failure(IOException("sin red")) else respuesta
        },
        foliosGuardados = { guardada },
        ahoraMs = { reloj },
    )

    // MARK: - Por entregar y por pagar

    @Test
    fun `Por entregar lists paid folios and Entregado or Listo take them out`() = runTest(dispatcher) {
        val leo = folio("e1", "W8M2C", "Leo", OnlineOrderStatus.ACCEPTED, 6900, 0, "PAID")
        respuesta = Result.success(lista(porPagar = listOf(folio("p1")), porEntregar = listOf(leo)))
        coEvery { repo.delivered("e1") } returns AccionResultado.Hecho
        coEvery { repo.ready("e1") } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        assertEquals(listOf("e1"), vm.porPagar.value!!.porEntregar.map { it.orderId })

        respuesta = Result.success(lista(porPagar = listOf(folio("p1"))))
        vm.entregarFolio(leo)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.delivered("e1") }
        assertTrue(vm.porPagar.value!!.porEntregar.isEmpty())
        assertEquals("W8M2C entregado a Leo", vm.aviso.value)

        vm.marcarListo("e1")
        advanceUntilIdle()
        coVerify(exactly = 1) { repo.ready("e1") }
    }

    /**
     * Ruling 71: un «Entregado» que el SERVIDOR rechaza con `ORDER_CLOSED_NOT_DELIVERED` (devuelto o «No lo recogió») llega como
     * `Error` con su texto (`OnlineOrdersRepositoryTest › R71 …`). En los DOS caminos —la tarjeta del folio y la de la bandeja— se dice
     * ese texto, la tarjeta se queda (nada se esconde) y se relee.
     */
    @Test
    fun `R71 a delivery refused as closed not delivered keeps the card in both paths and rereads`() = runTest(dispatcher) {
        val texto = "Este pedido ya se devolvió («Devuelto»): no se marca entregado. No se aplicó nada."
        val leo = folio("e1", "W8M2C", "Leo", OnlineOrderStatus.ACCEPTED, 6900, 0, "PAID")
        val marcado = folio("r1", "R1AAA", "Ana", OnlineOrderStatus.READY, 6900, 0, "PAID", requiere = null)
            .copy(refundedAt = Instant.parse("2026-11-21T10:00:05Z"))
        respuesta = Result.success(lista(porEntregar = listOf(leo)))
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(inbox(marcado))
        coEvery { repo.delivered(any()) } returns AccionResultado.Error(texto)
        val vm = armar()
        vm.refrescar()
        assertEquals(listOf("r1"), vm.secciones.value.listos.map { it.orderId })

        // La tarjeta del folio.
        val lecturas = llamadas.size
        vm.entregarFolio(leo)
        advanceUntilIdle()
        assertEquals(texto, vm.aviso.value)
        assertTrue("nada se esconde", vm.ocultos.value.isEmpty())
        assertEquals(listOf("e1"), sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.map { it.orderId })
        assertTrue("se relee", llamadas.size > lecturas)

        // La tarjeta de la bandeja.
        vm.cerrarAviso()
        vm.marcarEntregado("r1")
        advanceUntilIdle()
        assertEquals(texto, vm.aviso.value)
        assertTrue(vm.ocultos.value.isEmpty())
        assertEquals(listOf("r1"), vm.secciones.value.listos.map { it.orderId })
        coVerify(exactly = 2) { repo.delivered(any()) }
        coVerify(atLeast = 3) { repo.inbox(any(), any(), any()) }
    }

    @Test
    fun `the delivered notice drops the name when the folio has none`() {
        assertEquals("W8M2C entregado", TextosPedidosEnLinea.folioEntregado("W8M2C", null))
        assertEquals("W8M2C entregado", TextosPedidosEnLinea.folioEntregado("W8M2C", "  "))
        assertEquals("W8M2C entregado a Leo", TextosPedidosEnLinea.folioEntregado("W8M2C", "Leo"))
    }

    /** R98 (A): un folio READY vive en «Por entregar» (con su etiqueta «Listo» y sólo «Entregado»), nunca también en «Listos». */
    @Test
    fun `a folio does not repeat in Listos`() = runTest(dispatcher) {
        val folioListo = folio("f1", status = OnlineOrderStatus.READY, pago = "PAID", falta = 0, requiere = false)
        val delEquipo = folio("t1", status = OnlineOrderStatus.READY, requiere = true)
        val viejo = folio("v1", status = OnlineOrderStatus.READY, requiere = null)
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(inbox(folioListo, delEquipo, viejo))
        val vm = armar()
        vm.refrescar()
        assertEquals(listOf("t1", "v1"), vm.secciones.value.listos.map { it.orderId })
    }

    /** R98 + Codex #3: tras «Listo» el folio se sigue viendo, como READY en «Por entregar», aunque la Bandeja esté fallando. */
    @Test
    fun `P2 after Listo the folio shows READY in Por entregar even while the Inbox read fails`() = runTest(dispatcher) {
        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(IllegalStateException("500"))
        coEvery { repo.ready("f1") } returns AccionResultado.Hecho
        respuesta = Result.success(lista(porEntregar = listOf(folio("f1", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0))))
        val vm = armar()
        vm.refrescar()

        respuesta = Result.success(lista(porEntregar = listOf(folio("f1", status = OnlineOrderStatus.READY, pago = "PAID", falta = 0))))
        vm.marcarListo("f1")
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.ready("f1") }
        val enPantalla = vm.porPagar.value!!.porEntregar.single()
        assertEquals("f1", enPantalla.orderId)
        assertEquals(OnlineOrderStatus.READY, enPantalla.status)
        assertTrue(vm.secciones.value.listos.isEmpty())

        // SERVIDOR viejo (READY fuera de `toDeliver`): sale de la lista sin tronar nada.
        respuesta = Result.success(lista())
        vm.refrescar()
        assertTrue(vm.porPagar.value!!.porEntregar.isEmpty())
    }

    /**
     * R100 (Codex r2 #3), la regla de la TPV y del DASHBOARD: la huella se toma ANTES de la acción; confirmada la acción, la tarjeta de
     * antes no vuelve con sus botones mientras la lista la traiga igual, aunque la relectura falle. Vuelve en cuanto cambia.
     */
    @Test
    fun `P2 Listo confirmed and the re-read fails - no live Listo, and a READY read brings it back with only Entregado`() = runTest(dispatcher) {
        val aceptado = folio("f1", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)
        respuesta = Result.success(lista(porEntregar = listOf(aceptado)))
        coEvery { repo.ready("f1") } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()

        respuesta = Result.failure(IllegalStateException("500"))
        vm.marcarListo("f1")
        advanceUntilIdle()
        assertEquals("la lista de antes se conserva", listOf("f1"), vm.porPagar.value!!.porEntregar.map { it.orderId })
        assertTrue("pero sin su «Listo» vivo", sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.isEmpty())

        // Una lectura que lo sigue trayendo igual tampoco lo devuelve.
        respuesta = Result.success(lista(porEntregar = listOf(aceptado)))
        vm.refrescar()
        assertTrue(sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.isEmpty())

        // El SERVIDOR lo trae READY: vuelve, con la etiqueta «Listo» y sólo «Entregado».
        respuesta = Result.success(lista(porEntregar = listOf(aceptado.copy(status = OnlineOrderStatus.READY))))
        vm.refrescar()
        val vuelve = sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.single()
        assertEquals(OnlineOrderStatus.READY, vuelve.status)
        assertTrue(yaEstaListo(vuelve))
        assertTrue("la huella se suelta", vm.ocultos.value.isEmpty())
    }

    @Test
    fun `a rejected Cancelar folio keeps its card, a confirmed one hides it and is pruned when the folio leaves`() = runTest(dispatcher) {
        respuesta = Result.success(lista(porPagar = listOf(folio("p1"))))
        coEvery { repo.cancel("p1") } returns AccionResultado.Error("Este folio ya tiene un cobro")
        val vm = armar()
        vm.refrescar()
        vm.cancelar("p1")
        advanceUntilIdle()
        assertTrue("no se hizo: nada se esconde", vm.ocultos.value.isEmpty())

        coEvery { repo.cancel("p1") } returns AccionResultado.Hecho
        respuesta = Result.failure(IOException("sin red"))
        vm.cancelar("p1")
        advanceUntilIdle()
        assertTrue("sin red, la lista vieja no devuelve «Cancelar folio»", sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porPagar.isEmpty())

        respuesta = Result.success(lista())
        vm.refrescar()
        assertTrue("ya no está en ninguna lista: se poda", vm.ocultos.value.isEmpty())
    }

    @Test
    fun `a folio does not repeat in En preparacion`() = runTest(dispatcher) {
        val folioPagado = folio("f1", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0, requiere = false)
        val delEquipo = folio("t1", status = OnlineOrderStatus.ACCEPTED, requiere = true)
        val viejo = folio("v1", status = OnlineOrderStatus.ACCEPTED, requiere = null)
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(inbox(folioPagado, delEquipo, viejo))
        val vm = armar()
        vm.refrescar()
        assertEquals(listOf("t1", "v1"), vm.secciones.value.enPreparacion.map { it.orderId })
    }

    @Test
    fun `cold start without network shows the saved folios`() = runTest(dispatcher) {
        guardada = lista(porPagar = listOf(folio("p1")), hace = 4)
        respuesta = Result.failure(IOException("sin red"))
        val vm = armar()
        vm.descubrirPorPagar()
        val mostrada = vm.porPagar.value!!
        assertEquals(listOf("p1"), mostrada.porPagar.map { it.orderId })
        assertEquals(4L, mostrada.guardadoHaceMin)
        assertTrue("la lista sale de lo guardado: aviso de sin conexión", vm.sinConexion.value)
        assertFalse(vm.errorFolios.value)
    }

    @Test
    fun `a failed read never wipes the list and says how old it is`() = runTest(dispatcher) {
        respuesta = Result.success(lista(porPagar = listOf(folio("p1"))))
        val vm = armar()
        vm.refrescar()
        assertNull(vm.porPagar.value!!.guardadoHaceMin)

        reloj += 3 * 60_000
        respuesta = Result.failure(IOException("sin red"))
        vm.refrescar()
        assertEquals(listOf("p1"), vm.porPagar.value!!.porPagar.map { it.orderId })
        assertEquals(3L, vm.porPagar.value!!.guardadoHaceMin)
        assertTrue(vm.sinConexion.value)

        respuesta = Result.failure(IllegalStateException("JSON roto"))
        vm.refrescar()
        assertEquals("una lectura rota tampoco borra", listOf("p1"), vm.porPagar.value!!.porPagar.map { it.orderId })
        assertTrue(vm.noSePudoLeer.value)
    }

    @Test
    fun `without any list a broken read shows the error with Reintentar and a good one clears it`() = runTest(dispatcher) {
        respuesta = Result.failure(IllegalStateException("500"))
        val vm = armar()
        vm.descubrirPorPagar()
        assertNull(vm.porPagar.value)
        assertTrue(vm.errorFolios.value)

        respuesta = Result.success(lista(porPagar = listOf(folio("p1"))))
        vm.reintentarFolios()
        advanceUntilIdle()
        assertFalse(vm.errorFolios.value)
        assertEquals(1, vm.porPagar.value!!.porPagar.size)
    }

    @Test
    fun `the server saying not available hides the section even with a saved list`() = runTest(dispatcher) {
        guardada = lista(porPagar = listOf(folio("p1")), hace = 2)
        respuesta = Result.success(lista(disponible = false))
        val vm = armar()
        vm.descubrirPorPagar()
        assertFalse(vm.porPagar.value!!.disponible)
        assertTrue(vm.porPagar.value!!.porPagar.isEmpty())
    }

    @Test
    fun `the offline notice is a single text`() {
        assertEquals(
            "Sin conexión: no llegan pedidos nuevos. El efectivo se guarda en el aparato y se sube solo. " +
                "«Cancelar», «Listo» y «Entregado» vuelven con la conexión.",
            TextosPedidosEnLinea.SIN_CONEXION_FOLIOS,
        )
        assertEquals("(de hace 4 min)", TextosPedidosEnLinea.deHaceMin(4))
        assertEquals("(de hace un momento)", TextosPedidosEnLinea.deHaceMin(0))
    }

    // MARK: - Cargar más

    @Test
    fun `with 101 por entregar Cargar mas brings the 101st with nextCursors toDeliver`() = runTest(dispatcher) {
        val cien = (1..100).map { folio("e$it", "W${"%04d".format(it).replace('0', 'A')}", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0) }
        respuesta = Result.success(lista(porEntregar = cien, toDeliver = 101, cursorEntregar = "c1"))
        respuestasPorCursor["c1"] = Result.success(lista(porEntregar = listOf(folio("e101", "WZZZZ", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 101))
        val vm = armar()
        vm.refrescar()
        assertEquals(100, vm.porPagar.value!!.porEntregar.size)

        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        advanceUntilIdle()

        assertTrue(llamadas.contains(Llamada(false, "toDeliver", "c1")))
        assertEquals(101, vm.porPagar.value!!.porEntregar.size)
        assertNull("ya no hay más", vm.porPagar.value!!.nextCursors.toDeliver)

        // La lectura del siguiente compás vuelve a recorrer la página extra: no se tira.
        vm.refrescar()
        assertEquals(101, vm.porPagar.value!!.porEntregar.size)
    }

    // MARK: - Los que esperan la hora de su salida (hz:a5bfc2b4:D1)

    /** Pagado y de salida; con [espera], todavía sin soltar. */
    private fun deSalida(id: String, espera: Boolean = true) = folio(id, status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0).copy(
        esDeSalida = true,
        salida = SalidaDeClase(Instant.parse("2026-11-06T19:00:00Z"), "Yoga", sale = Instant.parse("2026-11-06T18:45:00Z")).takeIf { espera },
    )

    private fun ListaPorPagar.conEspera(n: Int) = copy(counts = counts.copy(enEspera = n))

    @Test
    fun `P1 Cargar mas trae los que esperan de la pagina siguiente y cuantos son`() = runTest(dispatcher) {
        respuesta = Result.success(lista(porEntregar = listOf(deSalida("e1"), folio("e2", pago = "PAID", falta = 0)), toDeliver = 3, cursorEntregar = "c1").conEspera(1))
        respuestasPorCursor["c1"] = Result.success(lista(porEntregar = listOf(deSalida("e3")), toDeliver = 4).conEspera(2))
        val vm = armar()
        vm.refrescar()
        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        advanceUntilIdle()

        val leida = vm.porPagar.value!!
        assertEquals(listOf("e1", "e2", "e3"), leida.porEntregar.map { it.orderId })
        assertEquals("los dos números, de la misma lectura", 4 to 2, leida.counts.toDeliver to leida.counts.enEspera)
    }

    @Test
    fun `P1 lo escondido y lo cobrado aqui mueven cada conteo y no pierden los demas`() {
        val porCobrar = folio("p1").copy(esDeSalida = true, salida = SalidaDeClase(Instant.parse("2026-11-06T19:00:00Z")))
        val base = lista(porPagar = listOf(porCobrar, folio("p2")), porEntregar = listOf(deSalida("e1"), folio("e2", pago = "PAID", falta = 0)), toPay = 9, toDeliver = 80)
            .let { it.copy(counts = it.counts.copy(enEspera = 61, alLlegar = 5)) }

        // Efectivo cobrado aquí que aún no sube: el de salida se va con los que esperan; el otro, con los que toca entregar.
        val cobrados = conLoCobradoEnElAparato(base, setOf("p1", "p2"))
        assertEquals(listOf("p1", "p2", "e1", "e2"), cobrados.porEntregar.map { it.orderId })
        assertEquals(base.counts.copy(toPay = 7, toDeliver = 82, enEspera = 62), cobrados.counts)

        // Escondido tras su acción, cada uno se resta sólo de su grupo.
        fun sin(id: String) = sinLosYaAtendidos(base, mapOf(id to huellaDe(base, id)!!)).counts
        assertEquals(base.counts.copy(toDeliver = 79, enEspera = 60), sin("e1"))
        assertEquals(base.counts.copy(toDeliver = 79), sin("e2"))
        assertEquals(base.counts.copy(toPay = 8), sin("p1"))
    }

    @Test
    fun `P1 el que se adelanto se ve y se cuenta con los que toca entregar mientras la lista lo traiga esperando`() {
        val espera = lista(porEntregar = listOf(deSalida("e1"), deSalida("e3")), toDeliver = 80).conEspera(61)
        val suelto = lista(porEntregar = listOf(deSalida("e1", espera = false), deSalida("e3")), toDeliver = 80).conEspera(60)
        // «Se está preparando», o en otra caja ya le dieron «Listo».
        for (estado in listOf(OnlineOrderStatus.ACCEPTED, OnlineOrderStatus.READY)) {
            val ocultos = mapOf("e1" to HuellaDeFolio("toDeliver", OnlineOrderStatus.ACCEPTED, 0, quedo = estado))
            val vista = sinLosYaAtendidos(espera, ocultos)
            assertEquals(
                listOf(Triple("e1", estado, false), Triple("e3", OnlineOrderStatus.ACCEPTED, true)),
                vista.porEntregar.map { Triple(it.orderId, it.status, esperaSuHora(it)) },
            )
            assertEquals("uno menos espera, y el total es el mismo", espera.counts.copy(enEspera = 60), vista.counts)
            assertEquals("la marca dura mientras lo traiga así", ocultos, ocultosQueSiguen(ocultos, espera))

            assertEquals("ya suelto: tal cual lo dice el SERVIDOR", suelto, sinLosYaAtendidos(suelto, ocultos))
            assertTrue("y la marca se suelta", ocultosQueSiguen(ocultos, suelto).isEmpty())
        }
        // La huella dice cómo venía, espere o no.
        assertEquals(HuellaDeFolio("toDeliver", OnlineOrderStatus.ACCEPTED, 0), huellaDe(espera, "e1"))
        val porPagar = lista(porPagar = listOf(folio("p1").copy(salida = SalidaDeClase(Instant.parse("2026-11-06T19:00:00Z")))))
        assertEquals(HuellaDeFolio("toPay", OnlineOrderStatus.PENDING_ACCEPTANCE, 13400), huellaDe(porPagar, "p1"))
    }

    /** A5 (Codex fase 3-4 r1 #4, regla A2): una relectura a la que le falla una página extra nunca recorta lo que ya se veía. */
    @Test
    fun `P2 an incomplete re-read never truncates - the 101st stays visible with an error flag`() = runTest(dispatcher) {
        val cien = (1..100).map { folio("e$it", "W${"%04d".format(it).replace('0', 'A')}", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0) }
        respuesta = Result.success(lista(porEntregar = cien, toDeliver = 101, cursorEntregar = "c1"))
        respuestasPorCursor["c1"] = Result.success(lista(porEntregar = listOf(folio("e101", "WZZZZ", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 101))
        val vm = armar()
        vm.refrescar()
        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        advanceUntilIdle()
        assertEquals(101, vm.porPagar.value!!.porEntregar.size)
        assertFalse(vm.noSePudoLeer.value)

        // El siguiente sondeo: la primera página contesta, la segunda truena.
        respuestasPorCursor["c1"] = Result.failure(IllegalStateException("500"))
        vm.refrescar()
        advanceUntilIdle() // R105: las páginas extra se releen en su propio trabajo, después de publicar la página 1
        assertEquals("el 101 no desaparece", 101, vm.porPagar.value!!.porEntregar.size)
        assertTrue(vm.porPagar.value!!.porEntregar.any { it.orderId == "e101" })
        assertNull("«Cargar más» no vuelve a ofrecer lo que ya se ve", vm.porPagar.value!!.nextCursors.toDeliver)
        assertTrue("la lectura no se da por buena", vm.noSePudoLeer.value)

        // Sin red en la segunda página: igual, y lo dice como «sin conexión».
        respuestasPorCursor["c1"] = Result.failure(IOException("sin red"))
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(101, vm.porPagar.value!!.porEntregar.size)
        assertTrue(vm.sinConexion.value)

        // Una relectura completa vuelve a ser la verdad.
        respuestasPorCursor["c1"] = Result.success(lista(porEntregar = listOf(folio("e101", "WZZZZ", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 101))
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(101, vm.porPagar.value!!.porEntregar.size)
        assertFalse(vm.noSePudoLeer.value)
        assertFalse(vm.sinConexion.value)
    }

    /** R105 (c): «Reintentar» no se queda detrás de una página extra atorada; la lectura nueva la corta. */
    @Test
    fun `Reintentar proceeds while an extra page is stuck`() = runTest(dispatcher) {
        val atorada = kotlinx.coroutines.CompletableDeferred<Result<ListaPorPagar>>()
        respuesta = Result.success(lista(porEntregar = listOf(folio("e1", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 2, cursorEntregar = "c1"))
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true }, hayPedidosAbiertos = { true },
            ventanaALaVista = kotlinx.coroutines.flow.MutableStateFlow(true),
            leerPorPagar = { latido, seccion, cursor ->
                llamadas += Llamada(latido, seccion, cursor)
                if (cursor != null) atorada.await() else respuesta
            },
        )
        vm.refrescar()
        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        advanceUntilIdle()
        assertTrue("la extra está en el aire", llamadas.any { it.cursor == "c1" })

        val antes = llamadas.count { it.cursor == null }
        respuesta = Result.success(lista(porPagar = listOf(folio("n1")), porEntregar = listOf(folio("e1", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 2, cursorEntregar = "c1"))
        vm.reintentarFolios()
        advanceUntilIdle()
        assertTrue("«Reintentar» leyó la página 1", llamadas.count { it.cursor == null } > antes)
        assertTrue("y el folio nuevo ya se ve", vm.porPagar.value!!.porPagar.any { it.orderId == "n1" })
        atorada.complete(Result.failure(IOException("sin red")))
        advanceUntilIdle()
    }

    @Test
    fun `searching the 101st folio offers Cargar mas and finds it after loading`() = runTest(dispatcher) {
        val cien = (1..100).map { folio("e$it", "W${"%04d".format(it).replace('0', 'A')}", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0) }
        respuesta = Result.success(lista(porEntregar = cien, toDeliver = 101, cursorEntregar = "c1"))
        respuestasPorCursor["c1"] = Result.success(lista(porEntregar = listOf(folio("e101", "WZZZZ", nombre = "Zoe", status = OnlineOrderStatus.ACCEPTED, pago = "PAID", falta = 0)), toDeliver = 101))
        val vm = armar()
        vm.refrescar()
        val antes = vm.porPagar.value!!
        assertTrue("no está entre los cargados", filtrarFolios(antes.porEntregar, "zzzz").isEmpty())
        assertNotNull("pero «Cargar más» sigue disponible: la pantalla no puede decir «no encontramos»", antes.nextCursors.toDeliver)
        assertEquals("Sin resultados entre los 100 cargados", TextosPedidosEnLinea.sinResultadosEntre(100))

        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        advanceUntilIdle()
        assertEquals(listOf("e101"), filtrarFolios(vm.porPagar.value!!.porEntregar, "zzzz").map { it.orderId })
    }

    @Test
    fun `an offline read is never also a read error and reading is announced until the first answer`() = runTest(dispatcher) {
        respuesta = Result.failure(IllegalStateException("500"))
        val vm = armar()
        assertTrue("antes de la primera lectura se anuncia", vm.leyendoFolios.value)
        vm.descubrirPorPagar()
        assertTrue(vm.errorFolios.value)
        assertFalse(vm.leyendoFolios.value)

        respuesta = Result.failure(IOException("sin red"))
        vm.reintentarFolios()
        advanceUntilIdle()
        assertFalse("sin red no es error de lectura", vm.errorFolios.value)
        assertTrue(vm.sinConexion.value)
    }

    // MARK: - Latido

    @Test
    fun `the heartbeat only goes with payments create and a visible window`() = runTest(dispatcher) {
        val vm = armar()
        puedeCobrar = true
        vm.refrescar(comoBandeja = true)
        puedeCobrar = false
        vm.refrescar(comoBandeja = true)
        puedeCobrar = true
        vm.refrescar(comoBandeja = false)
        assertEquals(listOf(true, false, false), llamadas.map { it.conLatido })
    }

    // MARK: - Números

    @Test
    fun `the menu number adds por aceptar and por pagar`() {
        assertEquals(5, numeroDelMenu(porAceptar = 2, porPagar = 3))
        assertEquals(0, numeroDelMenu(0, 0))
    }

    @Test
    fun `D661 the menu number adds the paid orders to open`() {
        assertEquals(6, numeroDelMenu(porAceptar = 2, porPagar = 3, porAbrir = 1))
        assertEquals(1, numeroDelMenu(0, 0, porAbrir = 1))
    }

    @Test
    fun `a number never contradicts the list it heads`() {
        // El servidor cuenta 3 pero un folio dañado se saltó: la lista tiene 2 y no hay más páginas ⇒ el número es 2.
        assertEquals(2, numeroDeSeccion(conteo = 3, mostrados = 2, hayMas = false))
        // Con más páginas por traer el número es el exacto del servidor.
        assertEquals(101, numeroDeSeccion(conteo = 101, mostrados = 100, hayMas = true))
        assertEquals(100, numeroDeSeccion(conteo = 99, mostrados = 100, hayMas = true))
    }

    // MARK: - Buscador

    @Test
    fun `search by folio ignores case the W and dashes and needs 3 characters`() {
        val a = folio("a", "W7KQ2", "Ana")
        val b = folio("b", "W9D5F", "Pau")
        val todos = listOf(a, b)
        assertEquals(listOf("a"), filtrarFolios(todos, "7kq").map { it.orderId })
        assertEquals(listOf("a"), filtrarFolios(todos, "W7KQ2").map { it.orderId })
        assertEquals(listOf("a"), filtrarFolios(todos, "w-7k-q").map { it.orderId })
        assertEquals("con menos de 3 caracteres no filtra", todos, filtrarFolios(todos, "7k"))
        assertEquals(todos, filtrarFolios(todos, "  "))
        assertTrue(filtrarFolios(todos, "zzz").isEmpty())
    }

    @Test
    fun `search by name ignores accents and case`() {
        val a = folio("a", "W7KQ2", "María José")
        val b = folio("b", "W9D5F", "Pau")
        assertEquals(listOf("a"), filtrarFolios(listOf(a, b), "MARIA").map { it.orderId })
        assertEquals(listOf("a"), filtrarFolios(listOf(a, b), "josé").map { it.orderId })
    }

    // MARK: - Vencimiento y dinero

    @Test
    fun `expiry says minutes online and a fixed hour offline and amber from 5 minutes`() {
        val ahora = Instant.parse("2026-11-06T18:00:00Z")
        val en3 = folio("a", vence = "2026-11-06T18:03:00Z")
        val en22 = folio("b", vence = "2026-11-06T18:22:00Z")
        assertEquals("Vence en 3 min", textoDeVencimiento(en3, ahora, sinConexion = false)!!.texto)
        assertTrue(textoDeVencimiento(en3, ahora, sinConexion = false)!!.pronto)
        assertEquals("Vence en 22 min", textoDeVencimiento(en22, ahora, sinConexion = false)!!.texto)
        assertFalse(textoDeVencimiento(en22, ahora, sinConexion = false)!!.pronto)
        assertTrue("justo 5 min ya es ámbar", textoDeVencimiento(folio("c", vence = "2026-11-06T18:05:00Z"), ahora, false)!!.pronto)
        // 4 min 20 s se dice 5 min (se redondea hacia arriba, nunca promete de más).
        assertEquals("Vence en 5 min", textoDeVencimiento(folio("d", vence = "2026-11-06T18:04:20Z"), ahora, false)!!.texto)
        assertTrue(textoDeVencimiento(en22, ahora, sinConexion = true)!!.texto.startsWith("Vence a las "))
        assertFalse(textoDeVencimiento(en22, ahora, sinConexion = true)!!.pronto)
        assertNull(textoDeVencimiento(folio("e", vence = null), ahora, false))
    }

    @Test
    fun `an expired folio says it expired and never counts down`() {
        val ahora = Instant.parse("2026-11-06T18:40:00Z")
        val v = textoDeVencimiento(folio("a", vence = "2026-11-06T18:30:00Z"), ahora, sinConexion = false)!!
        assertTrue(v.texto.startsWith("Venció a las "))
        assertFalse("nunca rojo ni ámbar", v.pronto)
    }

    /** A5 (Codex fase 3-4 r1 #5): el SERVIDOR conserva vivo un folio con dinero: sin cuenta regresiva y sin «Venció». */
    @Test
    fun `P2 a folio with a partial payment never counts down nor says it expired`() {
        val abono = folio("a", total = 18500, falta = 8500, pago = "PARTIAL", vence = "2026-11-06T18:30:00Z")
        assertNull("antes de la hora", textoDeVencimiento(abono, Instant.parse("2026-11-06T18:10:00Z"), sinConexion = false))
        assertNull("sin red", textoDeVencimiento(abono, Instant.parse("2026-11-06T18:10:00Z"), sinConexion = true))
        assertNull("pasada la hora", textoDeVencimiento(abono, Instant.parse("2026-11-06T18:40:00Z"), sinConexion = false))
        // Sin abono, como siempre.
        assertNotNull(textoDeVencimiento(folio("b", vence = "2026-11-06T18:30:00Z"), Instant.parse("2026-11-06T18:10:00Z"), false))
    }

    /** hz:a5bfc2b4:D1: su salida ya dice para cuándo es, y pueden faltar horas: «Vence en N min» sólo entra en la última media hora. */
    @Test
    fun `P2 un folio con su salida a la vista no dice Vence en N min si faltan mas de 30`() {
        val ahora = Instant.parse("2026-11-06T18:00:00Z")
        val salida = SalidaDeClase(Instant.parse("2026-11-06T18:01:00Z"), "Yoga")
        fun deSalida(vence: String) = folio("s", vence = vence).copy(esDeSalida = true, salida = salida)
        assertNull(textoDeVencimiento(deSalida("2026-11-06T18:30:01Z"), ahora, sinConexion = false))
        assertTrue("sin red, la hora fija de hoy", textoDeVencimiento(deSalida("2026-11-06T18:30:01Z"), ahora, sinConexion = true)?.texto.orEmpty().startsWith("Vence a las "))
        assertEquals("Vence en 30 min", textoDeVencimiento(deSalida("2026-11-06T18:30:00Z"), ahora, sinConexion = false)!!.texto)
        assertTrue(textoDeVencimiento(deSalida("2026-11-06T17:59:00Z"), ahora, sinConexion = false)!!.texto.startsWith("Venció a las "))
        // Con la clase cancelada (es de salida, pero no dice de cuál) y en uno de siempre, como hoy.
        assertEquals("Vence en 31 min", textoDeVencimiento(folio("c", vence = "2026-11-06T18:31:00Z").copy(esDeSalida = true), ahora, false)!!.texto)
        assertEquals("Vence en 31 min", textoDeVencimiento(folio("d", vence = "2026-11-06T18:31:00Z"), ahora, false)!!.texto)
    }

    /** hz:a5bfc2b4:D1: «hoy» y «mañana» de una salida se deciden con la hora del SERVIDOR: el reloj de la caja puede ir corrido. */
    @Test
    fun `P2 la hora del SERVIDOR sale de la ultima bandeja leida y avanza con el reloj de la caja`() = runTest(dispatcher) {
        val vm = armar()
        assertEquals("sin haber leído nada, la de la caja", Instant.ofEpochMilli(reloj), vm.horaDelServidor())
        vm.refrescar()
        assertEquals(Instant.parse("2026-11-06T18:00:00Z"), vm.horaDelServidor())
        reloj += 60_000
        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar()
        assertEquals("sin red sigue con lo último que supo", Instant.parse("2026-11-06T18:01:00Z"), vm.horaDelServidor())
    }

    @Test
    fun `partial payment says what was paid and what is missing`() {
        val abono = folio("a", total = 18500, falta = 8500, pago = "PARTIAL")
        assertTrue(hayAbono(abono))
        assertEquals("Ya pagó $100.00 de $185.00", TextosPedidosEnLinea.yaPago(formatoPesos(yaPagadoCents(abono)), formatoPesos(abono.totalCents)))
        assertEquals("Falta $85.00", TextosPedidosEnLinea.falta(formatoPesos(abono.remainingCents)))
        assertFalse(hayAbono(folio("b", total = 13400, falta = 13400)))
    }
}
