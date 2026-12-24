package com.avoqado.pos.onlineorders

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.onlineorders.data.FolioCobradoConTarjeta
import com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.HuellaDeFolio
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.onlineorders.presentation.sinLosYaAtendidos
import com.avoqado.pos.onlineorders.presentation.yaEstaListo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R101 (Codex fase 3-4 r3): la copia guardada de «Por pagar» es lo que «Cobrar» usa sin red y lo que la pantalla enseña al reiniciar.
 * Con el repositorio REAL (MockWebServer) y la copia en un «disco» de memoria que imita `PayloadCache`:
 * - (1) una marca de tarjeta de folio sólo se suelta si ESA lectura quedó como copia guardada: ninguna copia vieja queda detrás;
 * - (2) lo escondido tras «Listo»/«Entregado»/«Cancelar folio» se guarda en la MISMA copia y vuelve al reiniciar.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CopiaGuardadaDeFoliosTest {

    private val server = MockWebServer()
    private val secureStorage = mockk<SecureStorage>()
    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private var falloAlGuardar = false
    private val cache = mockk<PayloadCache>().also { c ->
        coEvery { c.save(any(), any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), System.currentTimeMillis()) }
        coEvery { c.saveDurable(any(), any(), any()) } answers {
            if (falloAlGuardar) throw IllegalStateException("disco lleno")
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), System.currentTimeMillis())
        }
        coEvery { c.load(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
    }
    private lateinit var repo: OnlineOrdersRepository
    private val marcas = FoliosCobradosConTarjeta.enMemoria()

    /** Lo que contesta `to-pay` ahora mismo. */
    private var toPay: MockResponse = MockResponse().setResponseCode(500)

    /** R105: lo que contesta una página extra (con `cursor=`) y el refresco de sesión; y si la próxima página 1 da 401. */
    private var extra: MockResponse = MockResponse().setResponseCode(500)
    private var refresco: MockResponse = MockResponse().setResponseCode(500)
    private var proxima401 = java.util.concurrent.atomic.AtomicBoolean(false)

    /** R102: respuestas de `to-pay` retenidas, en el orden en que llegan las peticiones: cada una sale cuando se abre su compuerta. */
    private val retenidas = ConcurrentLinkedQueue<Pair<CountDownLatch, MockResponse>>()
    private val llegadasToPay = AtomicInteger()

    private suspend fun esperarLlegadas(n: Int) = withTimeout(5_000) { while (llegadasToPay.get() < n) delay(10) }

    @Before fun arrancar() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.endsWith("/mobile/auth/refresh") -> refresco
                request.path!!.contains("/online-orders/to-pay") && request.path!!.contains("cursor=") -> extra
                request.path!!.contains("/online-orders/to-pay") && proxima401.getAndSet(false) -> {
                    llegadasToPay.incrementAndGet()
                    MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized","message":"Token has expired"}""")
                }
                request.path!!.contains("/online-orders/to-pay") -> {
                    val retenida = retenidas.poll()
                    llegadasToPay.incrementAndGet()
                    if (retenida == null) toPay else retenida.first.await(5, TimeUnit.SECONDS).let { retenida.second }
                }
                request.path!!.contains("/online-orders/inbox") -> MockResponse().setBody(
                    """{"success":true,"data":{"serverTime":"2026-11-06T18:10:00.000Z","counts":{"pending":0,"active":0,"done":0},"orders":[]}}""",
                )
                listOf("/ready", "/cancel", "/preparar-ya").any { request.path!!.endsWith(it) } -> MockResponse().setBody("""{"success":true}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        every { secureStorage.venueId } returns "v1"
        every { secureStorage.accessToken } returns "tok"
        // Tras cancelar, OkHttp puede intentar la otra dirección de localhost, donde este servidor no escucha.
        repo = OnlineOrdersRepository(secureStorage, OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
            }).build(), cache)
    }

    @After fun apagar() {
        Dispatchers.resetMain()
        System.clearProperty("avoqado.test.baseUrl")
        runCatching { server.shutdown() }
    }

    /** Una pantalla nueva sobre el mismo disco (así se ve un reinicio de la app). */
    private fun pantalla() = OnlineOrdersViewModel(
        repositorio = repo,
        permisoActualizar = { true },
        permisoCancelar = { true },
        tienePlan = { true },
        hayPedidosAbiertos = { true },
        ventanaALaVista = MutableStateFlow(true),
        leerPorPagar = { latido, seccion, cursor -> repo.porPagar(latido, seccion, cursor) },
        foliosGuardados = { repo.porPagarGuardado() },
        guardarOcultos = { repo.guardarOcultos(it) },
        foliosConTarjeta = marcas,
        venueActual = { "v1" },
    )

    private fun folio(id: String, status: String, remaining: String, pago: String) =
        """{"orderId":"$id","onlineOrderId":"oo-$id","orderNumber":"W7K3P","status":"$status","paymentMode":"PAY_AT_PICKUP",
        "customerName":"Ana","customerPhone":null,"note":null,"createdAt":"2026-11-06T18:00:00.000Z",
        "acceptDeadlineAt":"2099-11-06T18:30:00.000Z","estimatedReadyAt":null,"total":134,"remaining":$remaining,"paymentStatus":"$pago",
        "cardStatus":null,"card":null,"rejectReason":null,"requiresAcceptance":false,"channel":"QR","needsPrint":false,"items":[]}"""

    private fun cuerpo(porPagar: String = "", porEntregar: String = "") = MockResponse().setBody(
        """{"success":true,"data":{"serverTime":"2026-11-06T18:10:00.000Z","enabled":true,"requiresAcceptance":false,"showTile":true,
        "pollSeconds":30,"counts":{"toPay":${if (porPagar.isEmpty()) 0 else 1},"toDeliver":${if (porEntregar.isEmpty()) 0 else 1}},
        "toPay":[$porPagar],"toDeliver":[$porEntregar],"nextCursors":{"toPay":null,"toDeliver":null},"store":null}}""",
    )

    private fun cuerpoConCursor(porPagar: String, porEntregar: String, cursorEntregar: String) =
        """{"success":true,"data":{"serverTime":"2026-11-06T18:10:00.000Z","enabled":true,"requiresAcceptance":false,"showTile":true,
        "pollSeconds":30,"counts":{"toPay":${if (porPagar.isEmpty()) 0 else 1},"toDeliver":2},
        "toPay":[$porPagar],"toDeliver":[$porEntregar],"nextCursors":{"toPay":null,"toDeliver":"$cursorEntregar"},"store":null}}"""

    private suspend fun esperarQueTermine(vm: OnlineOrdersViewModel, orderId: String) =
        withTimeout(5_000) { vm.ocupados.first { orderId !in it } }

    // MARK: - Un pedido para la salida de una clase, sin red (hz:a5bfc2b4:D1)

    @Test
    fun `P1 al reiniciar sin red la copia conserva para que salida es y se lee la que no trae esos campos`() = runBlocking {
        val yoga = """"salida":{"hora":"2026-12-24T15:00:00.000Z","clase":"Yoga"}"""
        val guardado = """{"guardadoId":"g1","folio":"W4K7","customerName":"Ana","total":84,"lines":[],"desenlace":null,$yoga}"""
        val deSalida = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING").dropLast(1) + ""","esDeSalida":true,$yoga}"""
        val comoAntes = folio("e1", "ACCEPTED", "0", "PAID")
        toPay = MockResponse().setBody(cuerpo(porPagar = deSalida, porEntregar = comoAntes).getBody()!!.readUtf8().replace(""""store":null""", """"alLlegar":[$guardado],"proximaSalida":"2026-12-24T14:45:00.000Z""""))
        repo.porPagar(conLatido = false).getOrThrow()

        server.shutdown()
        assertEquals("con ella el aparato no se duerme", java.time.Instant.parse("2026-12-24T14:45:00Z"), repo.porPagarGuardado()!!.proximaSalida)
        assertEquals("y con ésta sabe a qué hora debió salir cada comanda", java.time.Instant.parse("2026-11-06T18:10:00Z"), repo.porPagarGuardado()!!.horaDelServidor)
        val vm = pantalla()
        vm.descubrirPorPagar()

        val lista = vm.porPagar.value!!
        val salida = SalidaDeClase(java.time.Instant.parse("2026-12-24T15:00:00Z"), "Yoga")
        assertEquals(listOf(true to salida), lista.porPagar.map { it.esDeSalida to it.salida })
        assertEquals(listOf(salida), lista.alLlegar.map { it.salida })
        assertEquals(listOf(Triple("e1", false, null)), lista.porEntregar.map { Triple(it.orderId, it.esDeSalida, it.salida) })
        assertEquals("una copia sin ese conteo es como siempre", 0, lista.counts.enEspera)
    }

    /** hz:be9ff982:D1: la que guardó la versión anterior no trae `clave`, `orderId` ni `pagado`; la de ésta sí, y al reiniciar sin red se ve. */
    @Test
    fun `P1 al reiniciar sin red se lee la copia de antes y la que ya trae pagados`() = runBlocking {
        val deAntes = """{"guardadoId":"g1","folio":"W4K7","customerName":"Ana","total":84,"lines":[],"desenlace":null}"""
        val pagado = """{"clave":"p:o1","guardadoId":null,"orderId":"o1","pagado":true,"folio":"W4K7","customerName":"Ana","total":84,"lines":[],"desenlace":null}"""
        for ((renglones, claves) in listOf(deAntes to listOf("g:g1"), "$deAntes,$pagado" to listOf("g:g1", "p:o1"))) {
            toPay = MockResponse().setBody(cuerpo().getBody()!!.readUtf8().replace(""""store":null""", """"alLlegar":[$renglones]"""))
            repo.porPagar(conLatido = false).getOrThrow()
            assertEquals(claves, repo.porPagarGuardado()!!.alLlegar.map { it.clave })
        }
        server.shutdown()
        val vm = pantalla()
        vm.descubrirPorPagar()
        assertEquals(listOf(false, true), vm.porPagar.value!!.alLlegar.map { it.pagado })
    }

    private val sale = java.time.Instant.parse("2026-12-24T14:45:00Z")

    /** Ya pagado y de salida: esperando a que llegue su hora ([espera]) o ya suelto, que es igual pero sin `salida`. */
    private fun pagadoDeSalida(id: String, espera: Boolean) = folio(id, "ACCEPTED", "0", "PAID").dropLast(1) + ""","esDeSalida":true""" +
        (if (espera) ""","salida":{"hora":"2026-12-24T15:00:00.000Z","clase":"Yoga","sale":"2026-12-24T14:45:00.000Z"}""" else "") + "}"

    @Test
    fun `P1 al reiniciar sin red los que esperan su salida conservan a que hora salen y cuantos son`() = runBlocking {
        val dos = pagadoDeSalida("e1", espera = true) + "," + folio("e2", "READY", "0", "PAID")
        toPay = MockResponse().setBody(cuerpo(porEntregar = dos).getBody()!!.readUtf8().replace(""""toDeliver":1""", """"toDeliver":70,"enEspera":61"""))
        repo.porPagar(conLatido = false).getOrThrow()

        server.shutdown()
        val vm = pantalla()
        vm.descubrirPorPagar()

        val lista = vm.porPagar.value!!
        assertEquals(listOf("e1" to sale, "e2" to null), lista.porEntregar.map { it.orderId to it.salida?.sale })
        assertEquals(70 to 61, lista.counts.toDeliver to lista.counts.enEspera)
    }

    /** La copia guardada lo sigue trayendo esperando: sin su marca, tras reiniciar sin red se volvería a ofrecer «Preparar ya». */
    @Test
    fun `P1 el adelantado sin poder releer se ve ya suelto, tambien al reiniciar, y una sola vez cuando la lista lo trae suelto`() = runBlocking {
        fun aLaVista(vm: OnlineOrdersViewModel) = sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.map { it.orderId to it.salida }
        val yaSuelto = listOf("e1" to null)
        toPay = cuerpo(porEntregar = pagadoDeSalida("e1", espera = true))
        val antes = pantalla()
        antes.descubrirPorPagar()

        toPay = MockResponse().setResponseCode(500)
        antes.prepararYa(antes.porPagar.value!!.porEntregar.single())
        esperarQueTermine(antes, "e1")
        assertEquals("en este proceso", yaSuelto, aLaVista(antes))

        val tras = pantalla()
        tras.descubrirPorPagar()
        assertEquals("y al reiniciar", yaSuelto, aLaVista(tras))

        toPay = cuerpo(porEntregar = pagadoDeSalida("e1", espera = false))
        tras.refrescar()
        assertEquals(yaSuelto, aLaVista(tras))
        assertTrue("la lista ya lo dice sola", tras.ocultos.value.isEmpty())
        assertTrue(repo.porPagarGuardado()!!.ocultos.isEmpty())
    }

    /** Pagó con tarjeta en esta caja y se queda esperando su hora: verlo en «Por entregar» ya cuenta ese cobro. */
    @Test
    fun `P1 la marca de tarjeta se suelta al ver el folio en Por entregar aunque espere su salida`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        marcas.anotar(FolioCobradoConTarjeta("f1", 13400, 13400, enMs = 0, venueId = "v1", requestId = "req-1"))

        toPay = cuerpo(porEntregar = pagadoDeSalida("f1", espera = true))
        vm.refrescar()

        assertTrue("el SERVIDOR ya lo cuenta: se suelta", marcas.marcas().isEmpty())
        val copia = repo.porPagarGuardado()!!
        assertTrue(copia.porPagar.isEmpty())
        assertEquals(listOf("f1" to sale), copia.porEntregar.map { it.orderId to it.salida?.sale })
    }

    // MARK: - W-1 (full-testing de la tienda híbrida, 10-nov): sin red, la tarjeta dice lo mismo que «Cobrar» va a cobrar

    @Test
    fun `W-1 WSD8D tras un saldo parcial y sin red la tarjeta del folio dice lo que falta, igual que Cobrar`() = runBlocking {
        // La pantalla lee el folio: $297 por pagar.
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "297", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        assertEquals(29700L, vm.porPagar.value!!.porPagar.single().remainingCents)

        // Se cobran $243 con saldo y ~1 s después OTRO lector del mismo repositorio (el vigilante) lee «Por pagar»: faltan $54, y esa
        // lectura queda como la copia guardada.
        // El cobro con saldo deja su marca «aquí ya se cobró con saldo» (Codex r1 #3: sin red frena «Cobrar» hasta que la copia lo cuente).
        marcas.anotar(FolioCobradoConTarjeta("f1", montoCents = 24300, saldoAntesCents = 29700, enMs = 1, venueId = "v1",
            requestId = "llave-saldo", conSaldo = true))
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "54", "PARTIAL"))
        repo.porPagar(conLatido = false).getOrThrow()

        // Se cae la red: la pantalla ya no puede releer (ni la bandeja, ni «Por pagar», ni el saldo del folio): conexión rechazada.
        server.shutdown()
        vm.refrescar()

        val tarjeta = vm.porPagar.value!!.porPagar.single()
        assertEquals("la tarjeta dice lo que falta ($54), no el total viejo ($297)", 5400L, tarjeta.remainingCents)
        vm.cobrarFolio(tarjeta)
        esperarQueTermine(vm, "f1")
        val cobro = vm.cobroAbierto.value
        org.junit.Assert.assertNotNull("abre el cobro sin red (aviso: ${vm.aviso.value})", cobro)
        assertEquals("«Cobrar» sin red cobra lo mismo que dice la tarjeta", tarjeta.remainingCents.toInt(), cobro!!.saldoCents)
        assertTrue("la copia que ya cuenta el saldo suelta su marca", marcas.marcas().isEmpty())
    }

    @Test
    fun `W-1 una copia mas vieja que la lista de la pantalla no la pisa sin red`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "297", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar() // la copia queda en $297

        // La pantalla lee $54 pero el disco no acepta la copia: la lista es MÁS NUEVA que la copia.
        falloAlGuardar = true
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "54", "PARTIAL"))
        vm.refrescar()
        assertEquals(5400L, vm.porPagar.value!!.porPagar.single().remainingCents)

        server.shutdown()
        vm.refrescar()
        val tarjeta = vm.porPagar.value!!.porPagar.single()
        assertEquals("la copia vieja ($297) no regresa", 5400L, tarjeta.remainingCents)

        // Codex r1 #1 (rediseño r2): «Cobrar» sin red NO cobra con la copia vieja ($297) ni con la memoria: espera a la red.
        vm.cobrarFolio(tarjeta)
        esperarQueTermine(vm, "f1")
        org.junit.Assert.assertNull("nunca $297 con la tarjeta en $54", vm.cobroAbierto.value)
        assertEquals("Sin conexión: no se puede confirmar el saldo de este folio.", vm.aviso.value)
    }

    @Test
    fun `W-1 una marca de saldo que llega despues de la lectura se suelta con la misma copia al cobrar sin red`() = runBlocking {
        // Codex r2 #3: la pantalla ya leyó y guardó $54 (mismo número que la copia) y la respuesta del saldo llega DESPUÉS con su marca.
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "54", "PARTIAL"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        marcas.anotar(FolioCobradoConTarjeta("f1", montoCents = 24300, saldoAntesCents = 29700, enMs = 1, venueId = "v1",
            requestId = "llave-saldo", conSaldo = true))

        server.shutdown()
        vm.cobrarFolio(vm.porPagar.value!!.porPagar.single())
        esperarQueTermine(vm, "f1")
        val cobro = vm.cobroAbierto.value
        org.junit.Assert.assertNotNull("la copia ya cuenta el saldo: deja cobrar el resto (aviso: ${vm.aviso.value})", cobro)
        assertEquals(5400, cobro!!.saldoCents)
        assertTrue(marcas.marcas().isEmpty())
    }

    @Test
    fun `W-1 un no disponible del servidor no lo revive una copia de antes`() = runBlocking {
        // Codex r1 #2: una lectura buena deja la copia; luego el servidor dice 403 (sin la sección) y después se cae la red.
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "297", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        toPay = MockResponse().setResponseCode(403).setBody("""{"success":false,"error":"Forbidden"}""")
        vm.refrescar()
        assertFalse(vm.porPagar.value!!.disponible)

        server.shutdown()
        vm.refrescar()
        assertFalse("la sección sigue fuera", vm.porPagar.value!!.disponible)
        assertTrue(vm.porPagar.value!!.porPagar.isEmpty())
    }

    @Test
    fun `W-1 una copia leida antes de cambiar de sucursal no suelta las marcas de la otra`() = runBlocking {
        // Codex r3 #1: la copia de A se lee, la sucursal cambia a B durante la lectura y la copia de A (con «Por pagar» completo y sin
        // los folios de B) soltaba las marcas de B por ausencia: B podía volver a cobrar sin red un folio ya cobrado con tarjeta.
        toPay = cuerpo(porPagar = folio("f0", "PENDING_ACCEPTANCE", "100", "PENDING"))
        repo.porPagar(conLatido = false).getOrThrow()
        val marcaDeB = FolioCobradoConTarjeta("fB", 13400, 13400, enMs = 1, venueId = "vB", requestId = "r-b")
        marcas.anotar(marcaDeB)
        var sucursal = "v1"
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true },
            hayPedidosAbiertos = { true }, ventanaALaVista = MutableStateFlow(true),
            leerPorPagar = { latido, seccion, cursor -> repo.porPagar(latido, seccion, cursor) },
            foliosGuardados = { repo.porPagarGuardado().also { sucursal = "vB" } }, // se cambia de sucursal mientras se lee
            foliosConTarjeta = marcas, venueActual = { sucursal },
        )
        server.shutdown()
        vm.refrescar()

        assertEquals("la marca de B sigue", listOf(marcaDeB), marcas.marcas())
    }

    @Test
    fun `W-1 cancelar la lectura justo despues de guardar la copia no le deja el numero viejo`() = runBlocking {
        // Codex r4: el vigilante guarda $54 y se cancela (la app pasa a segundo plano) antes de anotar el número de esa copia: quedaban
        // $54 en disco con el número de la de $297, y sin red la tarjeta seguía en $297 mientras «Cobrar» abría $54.
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "297", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()

        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "54", "PARTIAL"))
        val escribio = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { cache.saveDurable(any(), any(), any()) } coAnswers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), System.currentTimeMillis())
            escribio.complete(Unit)
            delay(300) // el disco ya escribió; la llamada todavía no regresa
        }
        val vigilante = launch(Dispatchers.Default) { repo.porPagar(conLatido = false) }
        escribio.await()
        vigilante.cancel()
        vigilante.join()

        server.shutdown()
        vm.refrescar()
        assertEquals("la tarjeta toma la copia de $54", 5400L, vm.porPagar.value!!.porPagar.single().remainingCents)
    }

    @Test
    fun `W-1 cancelar la lectura mientras lee lo escondido no guarda la copia sin lo escondido`() = runBlocking {
        // Codex r5: `PayloadCache.load` se traga la cancelación (devuelve null) y la escritura protegida guardaba la copia SIN lo escondido.
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        repo.porPagar(conLatido = false).getOrThrow()
        val ocultos = mapOf("f1" to HuellaDeFolio("toDeliver", OnlineOrderStatus.ACCEPTED, 0))
        assertTrue(repo.guardarOcultos(ocultos))

        val leyendo = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { cache.load(any(), any()) } coAnswers {
            try {
                leyendo.complete(Unit)
                delay(300)
                disco["${firstArg<String>()}|${secondArg<String>()}"]
            } catch (e: kotlinx.coroutines.CancellationException) {
                null // como el `runCatching` de `PayloadCache.load`
            }
        }
        val vigilante = launch(Dispatchers.Default) { repo.porPagar(conLatido = false) }
        leyendo.await()
        vigilante.cancel()
        vigilante.join()
        coEvery { cache.load(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }

        assertEquals("lo escondido sigue en la copia", ocultos, repo.porPagarGuardado()!!.ocultos)
    }

    @Test
    fun `W-1 si la pantalla no tenia lista y el vigilante ya guardo una, sin red la ensena`() = runBlocking {
        // Codex r6 #1: al abrir no había copia; el vigilante guarda la primera; la lectura de la pantalla falla.
        val vm = pantalla()
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "54", "PARTIAL"))
        repo.porPagar(conLatido = false).getOrThrow()

        server.shutdown()
        vm.refrescar()
        assertEquals(5400L, vm.porPagar.value!!.porPagar.single().remainingCents)
    }

    // MARK: - (2) lo escondido sobrevive al reinicio

    @Test
    fun `P2 Listo confirmed, the re-read fails and a restart with a 500 brings no live Listo - a READY read shows it with Entregado`() = runBlocking {
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val antes = pantalla()
        antes.descubrirPorPagar()

        toPay = MockResponse().setResponseCode(500)
        antes.marcarListo("f1")
        esperarQueTermine(antes, "f1")
        assertTrue("en este proceso, escondido", sinLosYaAtendidos(antes.porPagar.value!!, antes.ocultos.value).porEntregar.isEmpty())

        // Reinicio: la lista guardada es la de antes de «Listo» y la lectura vuelve a dar 500.
        val tras = pantalla()
        tras.descubrirPorPagar()
        assertEquals("la copia guardada sigue trayendo el folio como estaba", OnlineOrderStatus.ACCEPTED, tras.porPagar.value!!.porEntregar.single().status)
        assertTrue("pero sin su «Listo» vivo", sinLosYaAtendidos(tras.porPagar.value!!, tras.ocultos.value).porEntregar.isEmpty())

        // El SERVIDOR lo trae READY: vuelve, con la etiqueta «Listo» y sólo «Entregado»; la huella se suelta, también en la copia.
        toPay = cuerpo(porEntregar = folio("f1", "READY", "0", "PAID"))
        tras.refrescar()
        val vuelve = sinLosYaAtendidos(tras.porPagar.value!!, tras.ocultos.value).porEntregar.single()
        assertEquals(OnlineOrderStatus.READY, vuelve.status)
        assertTrue(yaEstaListo(vuelve))
        assertTrue(tras.ocultos.value.isEmpty())
        assertTrue(repo.porPagarGuardado()!!.ocultos.isEmpty())
    }

    @Test
    fun `saving page 1 keeps the hides that still match and prunes the rest`() = runBlocking {
        toPay = cuerpo(porPagar = folio("p1", "PENDING_ACCEPTANCE", "134", "PENDING"), porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        repo.porPagar(conLatido = false).getOrThrow()
        val ocultos = mapOf(
            "p1" to HuellaDeFolio("toPay", OnlineOrderStatus.PENDING_ACCEPTANCE, 13400),
            "f1" to HuellaDeFolio("toDeliver", OnlineOrderStatus.ACCEPTED, 0),
        )
        assertTrue(repo.guardarOcultos(ocultos))
        assertEquals(ocultos, repo.porPagarGuardado()!!.ocultos)

        // f1 cambió (READY): se suelta; p1 sigue igual: se queda.
        toPay = cuerpo(porPagar = folio("p1", "PENDING_ACCEPTANCE", "134", "PENDING"), porEntregar = folio("f1", "READY", "0", "PAID"))
        repo.porPagar(conLatido = false).getOrThrow()
        assertEquals(ocultos.filterKeys { it == "p1" }, repo.porPagarGuardado()!!.ocultos)

        // p1 ya no está en ninguna lista completa: se poda.
        toPay = cuerpo(porEntregar = folio("f1", "READY", "0", "PAID"))
        repo.porPagar(conLatido = false).getOrThrow()
        assertTrue(repo.porPagarGuardado()!!.ocultos.isEmpty())
    }

    // MARK: - (1) la marca se suelta en el mismo paso que la copia nueva

    @Test
    fun `P1 a complete to-pay read that counts the card payment releases the marker and the saved copy drops the old balance`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        marcas.anotar(FolioCobradoConTarjeta("f1", 13400, 13400, enMs = 0, venueId = "v1", requestId = "req-1"))

        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        vm.refrescar()

        assertTrue("el SERVIDOR ya lo cuenta: se suelta", marcas.marcas().isEmpty())
        val copia = repo.porPagarGuardado()!!
        assertTrue("la copia guardada ya no dice «Por pagar $134»", copia.porPagar.none { it.orderId == "f1" })
        assertEquals(listOf("f1"), copia.porEntregar.map { it.orderId })
    }

    // MARK: - R102: la copia (y la lista en memoria) sólo avanza

    /**
     * R103 (Codex r5): el número de R102 mide cuándo SALIÓ la petición, no qué tan nueva es la foto del servidor: con dos lecturas a la
     * vez, el servidor puede atender la #2 antes que la #1. Por eso la página 1 de `to-pay` se lee ENTERA bajo un candado del
     * repositorio único: la lectura de la bandeja no sale hasta que la del vigilante ya se aplicó, y su foto es posterior.
     */
    @Test
    fun `P1 the tray and the watcher never overlap a to-pay read - the second request is not sent until the first response is applied`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        marcas.anotar(FolioCobradoConTarjeta("f1", 13400, 13400, enMs = 0, venueId = "v1", requestId = "req-1"))

        // El vigilante lee antes del pago; el servidor tarda en contestarle.
        val compuerta = CountDownLatch(1)
        retenidas.add(compuerta to cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING")))
        val antes = llegadasToPay.get()
        val delVigilante = async(Dispatchers.IO) { repo.porPagar(conLatido = false) }
        esperarLlegadas(antes + 1)

        // La bandeja quiere leer (ya después del pago): espera su turno, no sale a la red.
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val deLaBandeja = async(Dispatchers.IO) { vm.refrescar() }
        delay(400)
        assertEquals("la segunda lectura no sale mientras la primera sigue en el aire", antes + 1, llegadasToPay.get())
        assertEquals("y nada se soltó todavía", 1, marcas.marcas().size)

        compuerta.countDown()
        assertTrue(delVigilante.await().getOrThrow().copiaGuardada)
        deLaBandeja.await()
        assertEquals(antes + 2, llegadasToPay.get())
        assertTrue("la lectura posterior al pago es la última: suelta la marca", marcas.marcas().isEmpty())
        assertTrue("y la copia dice pagado", repo.porPagarGuardado()!!.porPagar.none { it.orderId == "f1" })

        // Reinicio sin red: la lista guardada no ofrece «Cobrar» de ese folio.
        toPay = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        val tras = pantalla()
        tras.descubrirPorPagar()
        assertTrue(tras.porPagar.value!!.porPagar.none { it.orderId == "f1" })
        assertEquals(listOf("f1"), tras.porPagar.value!!.porEntregar.map { it.orderId })
    }

    /**
     * D661 · Ruling 93 (Codex ANDROID r4, regresión del 78): el sondeo de regreso decidía anunciarse ANTES de esperar el candado de la
     * página 1. Con la bandeja leyendo, la cajera vuelve a la caja (el vigilante despierta y espera su turno) y la vuelve a tapar: la
     * petición que sale al soltarse la lectura de la bandeja ya NO lleva la cabecera. Si la caja se queda al frente, el regreso sí la lleva.
     */
    @Test
    fun `R93 the wake-up read decides the card-alert header when it is built - covered again while it waited, it goes without it`() = runBlocking {
        toPay = cuerpo()
        // El mismo repositorio para la bandeja y el vigilante (comparten el candado), con un plazo de lectura que aguanta la espera del
        // regreso (≤ 3 s): con el de 2 s de las demás pruebas, la lectura retenida de la bandeja vencía y soltaba el candado antes.
        val compartido = OnlineOrdersRepository(secureStorage, OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
            }).build(), cache)
        val activa = AtomicBoolean(false) // la caja de WINDOWS, tapada al arrancar
        val intentos = AtomicInteger()
        val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vigilante = VigilanteDePedidosEnLinea(
            consultar = { _, _ -> Result.failure(java.io.IOException("la bandeja de «Mi equipo» no entra en esta prueba")) },
            puedeLeer = { true }, tienePlan = { true }, sonar = {}, scope = alcance, venueActual = { "v1" },
            // El cableado de producción, contando cuándo llama el vigilante.
            consultarPorPagar = { conLatido, avisa -> intentos.incrementAndGet(); compartido.porPagar(conLatido, avisaTarjetas = avisa) },
            seVe = { true }, ventanaActiva = { activa.get() },
        )
        val owner = mockk<LifecycleOwner>(relaxed = true)
        try {
            vigilante.onStart(owner)
            esperarLlegadas(1) // su primera lectura, tapada: sin cabecera

            // La bandeja lee y el servidor le tarda: tiene el candado de la página 1.
            val compuerta = CountDownLatch(1)
            retenidas.add(compuerta to cuerpo())
            val deLaBandeja = async(Dispatchers.IO) { compartido.porPagar(conLatido = true) }
            esperarLlegadas(2)

            // La cajera vuelve a la caja: el vigilante despierta (≤ 3 s) y espera su turno detrás de la bandeja.
            activa.set(true)
            withTimeout(5_000) { while (intentos.get() < 2) delay(10) }
            delay(100)
            assertEquals("todavía no sale: espera el candado de la página 1", 2, llegadasToPay.get())

            // La vuelve a tapar antes de que se suelte la lectura de la bandeja.
            activa.set(false)
            compuerta.countDown()
            deLaBandeja.await().getOrThrow()
            esperarLlegadas(3)
            val pedidas = List(3) { server.takeRequest(1, TimeUnit.SECONDS)!! }
            assertEquals(
                "la del regreso salió con la caja tapada otra vez: sin cabecera",
                listOf<String?>(null, null, null), pedidas.map { it.getHeader("x-online-orders-card-alert") },
            )

            // Si la caja se queda al frente, el siguiente regreso sí se anuncia.
            activa.set(true)
            esperarLlegadas(4)
            assertEquals("1", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-card-alert"))
        } finally {
            vigilante.onStop(owner)
            alcance.cancel()
        }
    }

    /** R103: una lectura que se abandona (cancelada) suelta el candado al instante y nunca se aplica. */
    @Test
    fun `a cancelled to-pay read releases the lock at once and is never applied`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING"))
        repo.porPagar(conLatido = false).getOrThrow()

        val compuerta = CountDownLatch(1)
        retenidas.add(compuerta to cuerpo(porPagar = folio("f9", "PENDING_ACCEPTANCE", "99", "PENDING")))
        val antes = llegadasToPay.get()
        val abandonada = async(Dispatchers.IO) { repo.porPagar(conLatido = false) }
        esperarLlegadas(antes + 1)
        abandonada.cancel()

        // Antes de que venza el plazo de lectura (2 s): la siguiente lectura ya pasa.
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val siguiente = withTimeout(1_500) { repo.porPagar(conLatido = false).getOrThrow() }
        assertTrue(siguiente.copiaGuardada)
        compuerta.countDown()
        assertTrue(abandonada.isCancelled)
        val copia = repo.porPagarGuardado()!!
        assertTrue("la abandonada no se aplicó", copia.porPagar.none { it.orderId == "f9" })
        assertEquals(listOf("f1"), copia.porEntregar.map { it.orderId })
    }

    /**
     * R104 (Codex r6 #2, regresión de A9): una respuesta que llega a gotas no vence el plazo de LECTURA (cada gota llega a tiempo) y
     * retenía el candado sin fin. La página 1 lleva un plazo TOTAL: al vencer se cancela, suelta el candado y no se aplica.
     */
    @Test
    fun `a slow-drip to-pay response is cut by the total deadline and the tray reads`() = runBlocking {
        repo.plazoTotalDeFoliosMs = 1_000
        val gotas = cuerpo(porPagar = folio("f9", "PENDING_ACCEPTANCE", "99", "PENDING")).throttleBody(16, 250, TimeUnit.MILLISECONDS)
        retenidas.add(CountDownLatch(0) to gotas)
        val antes = llegadasToPay.get()
        val delVigilante = async(Dispatchers.IO) { repo.porPagar(conLatido = false) }
        esperarLlegadas(antes + 1)

        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val deLaBandeja = withTimeout(4_000) { repo.porPagar(conLatido = false).getOrThrow() }
        assertTrue(deLaBandeja.copiaGuardada)
        assertTrue("la lectura a gotas venció y no se aplicó", delVigilante.await().isFailure)
        assertTrue(repo.porPagarGuardado()!!.porPagar.none { it.orderId == "f9" })
    }

    // MARK: - R105: todo lo que esta pantalla espera lleva plazo TOTAL

    /**
     * R105 (a) (Codex r7 #2): la página 1 recibe 401 y el autenticador renueva la sesión con su cliente propio; esa renovación llega a
     * gotas. Cancelar la llamada original no la corta, así que sin un plazo total propio la página 1 se quedaba con el candado.
     */
    @Test
    fun `a slow-drip session refresh after a 401 releases the page-1 lock within its deadline`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true).also { every { it.refreshToken } returns "refresh-viejo" }
        val autenticador = com.avoqado.pos.core.data.network.TokenRefreshAuthenticator(sesion, com.avoqado.pos.core.data.network.RefrescoExclusivo())
        autenticador.refreshBaseUrl = server.url("/api/v1").toString().trimEnd('/')
        autenticador.plazoTotalDelRefrescoMs = 1_000
        autenticador.reportarFallo = {}
        val conSesion = OnlineOrdersRepository(
            secureStorage, OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).authenticator(autenticador).build(), cache,
        )
        refresco = MockResponse().setBody("""{"accessToken":"a","refreshToken":"r","padding":"${"x".repeat(400)}"}""").throttleBody(8, 250, TimeUnit.MILLISECONDS)
        proxima401.set(true)
        val antes = llegadasToPay.get()
        val conRenovacion = async(Dispatchers.IO) { conSesion.porPagar(conLatido = false) }
        esperarLlegadas(antes + 1)

        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val luego = withTimeout(3_500) { conSesion.porPagar(conLatido = false).getOrThrow() }
        assertTrue("la página 1 siguiente sí pasó", luego.copiaGuardada)
        assertTrue("la renovación vencida falla como sin red, sin cerrar sesión", conRenovacion.await().isFailure)
        io.mockk.verify(exactly = 0) { sesion.clearSessionSiSigue(any()) }
    }

    @Test
    fun `the session refresh client has a total deadline by default`() {
        val autenticador = com.avoqado.pos.core.data.network.TokenRefreshAuthenticator(mockk(relaxed = true), com.avoqado.pos.core.data.network.RefrescoExclusivo())
        assertEquals(15_000L, autenticador.plazoTotalDelRefrescoMs)
    }

    /**
     * R105 (b) y (c) (Codex r7 #1): una página extra que llega a gotas no retrasa la página 1 (un folio nuevo por cobrar sale YA) y la
     * corta su propio plazo total; lo que ya se veía de las extras no se borra.
     */
    @Test
    fun `a slow-drip extra page does not delay page 1 and is cut by its deadline`() = runBlocking {
        repo.plazoTotalDeFoliosMs = 1_000
        toPay = MockResponse().setBody(cuerpoConCursor(porPagar = "", porEntregar = folio("e1", "ACCEPTED", "0", "PAID"), cursorEntregar = "d1"))
        extra = cuerpo(porEntregar = folio("e2", "ACCEPTED", "0", "PAID"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR)
        withTimeout(5_000) { while (vm.porPagar.value!!.porEntregar.none { it.orderId == "e2" }) delay(20) }

        // La extra ahora gotea; la página 1 trae un folio NUEVO por cobrar.
        extra = cuerpo(porEntregar = folio("e2", "ACCEPTED", "0", "PAID")).throttleBody(8, 250, TimeUnit.MILLISECONDS)
        toPay = MockResponse().setBody(
            cuerpoConCursor(porPagar = folio("n1", "PENDING_ACCEPTANCE", "50", "PENDING"), porEntregar = folio("e1", "ACCEPTED", "0", "PAID"), cursorEntregar = "d1"),
        )
        withTimeout(800) { vm.refrescar() }
        assertTrue("el folio nuevo sale sin esperar a la extra", vm.porPagar.value!!.porPagar.any { it.orderId == "n1" })
        assertTrue("y lo de la extra no se borra mientras", vm.porPagar.value!!.porEntregar.any { it.orderId == "e2" })

        // El plazo total corta la extra: se dice, y la lista no se recorta.
        withTimeout(4_000) { while (!vm.sinConexion.value && !vm.noSePudoLeer.value) delay(20) }
        assertTrue(vm.porPagar.value!!.porEntregar.any { it.orderId == "e2" })
    }

    @Test
    fun `reads are applied in order - a later read still replaces an earlier one`() = runBlocking {
        val primera = CountDownLatch(1)
        retenidas.add(primera to cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING")))
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val a = async(Dispatchers.IO) { repo.porPagar(conLatido = false) }
        esperarLlegadas(1)
        val b = async(Dispatchers.IO) { repo.porPagar(conLatido = false) }
        delay(200)
        assertEquals("la segunda espera su turno", 1, llegadasToPay.get())

        primera.countDown()
        assertTrue(a.await().getOrThrow().copiaGuardada)
        val luego = b.await().getOrThrow()
        assertTrue(luego.copiaGuardada)
        assertFalse(luego.masViejaQueLaCopia)
        assertTrue(repo.porPagarGuardado()!!.porPagar.none { it.orderId == "f1" })
    }

    @Test
    fun `if the saved copy cannot be written the marker stays`() = runBlocking {
        toPay = cuerpo(porPagar = folio("f1", "PENDING_ACCEPTANCE", "134", "PENDING"))
        val vm = pantalla()
        vm.descubrirPorPagar()
        marcas.anotar(FolioCobradoConTarjeta("f1", 13400, 13400, enMs = 0, venueId = "v1", requestId = "req-1"))

        falloAlGuardar = true
        toPay = cuerpo(porEntregar = folio("f1", "ACCEPTED", "0", "PAID"))
        val leida = repo.porPagar(conLatido = false).getOrThrow()
        assertFalse("la lectura dice que su copia no quedó", leida.copiaGuardada)
        vm.refrescar()
        assertEquals("la copia vieja ($134) sigue en el disco: la marca se queda", 1, marcas.marcas().size)
        assertEquals(13400L, repo.porPagarGuardado()!!.porPagar.single().remainingCents)
    }
}
