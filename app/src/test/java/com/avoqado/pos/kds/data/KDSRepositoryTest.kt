package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.Repartidor
import com.avoqado.pos.kds.domain.RetiroRespuesta
import com.avoqado.pos.kds.domain.TextosDeReparto
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Las rutas de la pantalla de cocina contra un servidor HTTP DE VERDAD (MockWebServer): qué URL, qué método y qué
 * cuerpo viajan, y cómo se lee lo que vuelve. Contrato: servidor de la fase 3.1 (spec 2026-09-27 §3).
 */
class KDSRepositoryTest {

    private val server = MockWebServer()
    private val secureStorage = mockk<SecureStorage>()
    private lateinit var repo: KDSRepository

    @Before
    fun arrancar() {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        every { secureStorage.venueId } returns "v1"
        every { secureStorage.accessToken } returns "tok"
        repo = KDSRepository(secureStorage, OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build())
    }

    @After
    fun apagar() {
        System.clearProperty("avoqado.test.baseUrl")
        runCatching { server.shutdown() }
    }

    private fun comanda(sourceKey: String? = null, printStationId: String? = null, extraJson: String = "", itemJson: String = ""): String {
        val extra = buildString {
            sourceKey?.let { append(",\"sourceKey\":\"$it\"") }
            printStationId?.let { append(",\"printStationId\":\"$it\"") }
            append(extraJson)
        }
        return "{\"id\":\"k1\",\"orderNumber\":\"101\",\"orderType\":\"DINE_IN\",\"orderId\":\"o1\",\"status\":\"NEW\"," +
            "\"createdAt\":\"2026-09-27T12:00:00.000Z\"," +
            "\"items\":[{\"id\":\"i1\",\"productName\":\"Taco\",\"quantity\":2,\"modifiers\":[]$itemJson}]$extra}"
    }

    private fun lista(vararg comandas: String) = "{\"success\":true,\"data\":[${comandas.joinToString(",")}]}"


    @Test fun `board page exposes total and next page while requesting priority before the server limit`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[${comanda()}],"page":{"total":250,"offset":100,"limit":100,"nextOffset":101}}"""))
        val page = repo.fetchBoardPage("st-barra", 100).getOrThrow()
        assertEquals(250, page.total); assertEquals(101, page.nextOffset); assertEquals(1, page.items.size)
        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!
        assertEquals("1", url.queryParameter("urgencyVersion")); assertEquals("100", url.queryParameter("offset"))
        // Pantalla nueva (D17): sin esto el servidor le manda lo que la cocina terminó y lo archivado al cerrar el día.
        assertEquals("1", url.queryParameter("kitchenDoneVersion"))
        // hz:6ee38407:D2 #7: cambiar de página no pide los folios cerrados (cuestan al SERVIDOR); sólo la vuelta del sondeo.
        assertNull(url.queryParameter("finishVersion"))
        assertEquals(emptyList<String>(), page.cerradasRecientes)
    }
    @Test fun `D2 numero 7 la vuelta del sondeo pide los cerrados en cualquier pagina`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[],"page":{"total":250,"offset":100,"limit":100,"nextOffset":null}}"""))
        repo.fetchBoardPage("st-barra", 100, conCerradas = true).getOrThrow()
        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!
        // Regla D: sólo quien lo pide recibe los folios que la cocina cerró (las apps viejas no lo mandan).
        assertEquals("1", url.queryParameter("finishVersion")); assertEquals("100", url.queryParameter("offset"))
    }
    @Test fun `D4 la vuelta del sondeo pregunta por sus folios locales, y cambiar de pagina no`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[],"page":{"total":0,"offset":0,"limit":100,"nextOffset":null}}"""))
        repo.fetchBoardPage("st-barra", 0, conCerradas = true, folios = listOf("round:a:st-barra", "sale:b c:st-barra")).getOrThrow()
        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!
        assertEquals(listOf("round:a:st-barra", "sale:b c:st-barra"), url.queryParameterValues("folios"))
        server.enqueue(MockResponse().setBody("""{"data":[],"page":{"total":0,"offset":0,"limit":100,"nextOffset":null}}"""))
        repo.fetchBoardPage("st-barra", 100, conCerradas = false, folios = listOf("round:a:st-barra")).getOrThrow()
        assertEquals(emptyList<String>(), server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!.queryParameterValues("folios"))
    }
    @Test fun `D2 la lectura del tablero trae los folios cerrados en la ultima hora`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[${comanda()}],"page":{"total":1,"offset":0,"limit":100,"nextOffset":null},""" +
            """"cerradasRecientes":["round:a:st-barra","sale:b:st-barra"]}"""))
        val page = repo.fetchBoardPage("st-barra").getOrThrow()
        assertEquals(listOf("round:a:st-barra", "sale:b:st-barra"), page.cerradasRecientes)
        assertEquals(1, page.items.size)
    }
    @Test fun `QA 3 el orden dentro de la tarjeta es el de la ronda, no el que devuelve la base`() = runTest {
        val dos = "{\"id\":\"k1\",\"orderNumber\":\"101\",\"orderType\":\"DINE_IN\",\"orderId\":\"o1\",\"status\":\"NEW\",\"createdAt\":\"2026-11-21T07:00:00.000Z\"," +
            "\"items\":[{\"id\":\"cmwq2b\",\"productName\":\"Cerveza\",\"quantity\":1,\"modifiers\":[]}," +
            "{\"id\":\"cmwq2a\",\"productName\":\"Jugo\",\"quantity\":1,\"modifiers\":[]}]}"
        server.enqueue(MockResponse().setBody(lista(dos)))
        assertEquals(listOf("Jugo", "Cerveza"), repo.fetchOrders("st-barra").getOrThrow().single().items.map { it.productName })
    }
    @Test fun `D15 el renglon anulado en la caja trae removedAt y el viejo no`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(itemJson = ",\"removedAt\":\"2026-11-20T18:00:00.000Z\""), comanda(itemJson = ",\"removedAt\":null"), comanda())))
        val items = repo.fetchOrders("st-barra").getOrThrow().map { it.items.single().removedAt }
        assertEquals(listOf("2026-11-20T18:00:00.000Z", null, null), items)
    }
    @Test fun `D17 cada platillo trae en cuantas estaciones se prepara (1 si el servidor no lo dice)`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(itemJson = ",\"stationCount\":2"), comanda())))
        val items = repo.fetchOrders("st-barra").getOrThrow().map { it.items.single().stationCount }
        assertEquals(listOf(2, null), items) // sin el dato no se sabe: la cocina no ofrece «Liberar»
    }
    @Test
    fun `la lista del vigilante pide las mas nuevas sin estacion ni urgencia`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(extraJson = ",\"needsPrint\":true"))))

        val c = repo.fetchLasMasNuevas().getOrThrow().single()

        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!
        assertEquals("/api/v1/mobile/venues/v1/kds/orders", url.encodedPath)
        assertEquals("NEW,PREPARING,READY", url.queryParameter("status"))
        assertNull(url.queryParameter("urgencyVersion"))
        assertNull(url.queryParameter("stationId"))
        assertTrue(c.needsPrint)
    }

    @Test
    fun `canales para imprimir falla con un 403 y lee el estado de cada canal`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"sin permiso"}"""))
        server.enqueue(MockResponse().setBody("""{"channels":[{"id":"l1","provider":"RAPPI","status":"PAUSED","snoozedUntil":null}]}"""))

        assertTrue(repo.leerCanalesParaImprimir().isFailure)
        val primera = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/delivery/channels", primera.requestUrl!!.encodedPath)
        assertEquals("1", primera.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        val canal = repo.leerCanalesParaImprimir().getOrThrow().single()
        assertEquals("RAPPI", canal.proveedor)
        assertEquals("PAUSED", canal.estado)
    }

    @Test
    fun `el tablero pide SU estacion y lee el folio y la estacion de cada comanda`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda("sale:ext-1:st-barra", "st-barra"))))

        val comandas = repo.fetchOrders("st-barra").getOrThrow()

        val pedido = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", pedido.method)
        assertEquals("/api/v1/mobile/venues/v1/kds/orders", pedido.requestUrl!!.encodedPath)
        assertEquals("NEW,PREPARING,READY", pedido.requestUrl!!.queryParameter("status"))
        assertEquals("st-barra", pedido.requestUrl!!.queryParameter("stationId"))
        assertEquals("1", pedido.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertEquals("sale:ext-1:st-barra", comandas.single().sourceKey)
        assertEquals("st-barra", comandas.single().printStationId)
    }

    @Test
    fun `P1 un servidor anterior a la etapa 3 (sin folio ni estacion) se lee sin romper`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda())))

        val c = repo.fetchOrders("st-barra").getOrThrow().single()

        assertNull(c.sourceKey)
        assertNull(c.printStationId)
        assertEquals("101", c.orderNumber)
        // Sin mesa: «En el local», como siempre, y sin tiempos.
        assertEquals("En el local", c.orderType)
        assertNull(c.items.single().course)
    }

    @Test
    fun `KDS 3_6 la comanda de una mesa dice Mesa 8 y trae el tiempo de cada platillo`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(extraJson = ",\"tableNumber\":\"8\"", itemJson = ",\"course\":\"Aperitivos\""))))

        val c = repo.fetchOrders("st-barra").getOrThrow().single()

        assertEquals("Mesa 8", c.orderType)
        assertEquals("Aperitivos", c.items.single().course)
    }

    @Test
    fun `hz15ec4b14 D25 la comanda trae la nota de la cuenta, y sin nota o con un servidor viejo no dice nada`() = runTest {
        server.enqueue(MockResponse().setBody(lista(
            comanda(extraJson = ",\"specialRequests\":\"alérgico a la nuez\""),
            comanda(extraJson = ",\"specialRequests\":null"),
            comanda(),
        )))

        assertEquals(listOf("alérgico a la nuez", null, null), repo.fetchOrders("st-barra").getOrThrow().map { it.nota })
    }

    /** hz:0dc01bdd:D1: con mesa sólo se leía la mesa, aunque el SERVIDOR sí mandara el tipo. */
    @Test
    fun `D1 la comanda de una mesa para llevar lo dice, y la de siempre no`() = runTest {
        val mesa = ",\"tableNumber\":\"8\""
        server.enqueue(MockResponse().setBody(lista(
            comanda(extraJson = mesa).replace("\"DINE_IN\"", "\"TAKEOUT\""),
            comanda(extraJson = "$mesa,\"etiqueta\":\"Juan\"").replace("\"DINE_IN\"", "\"PICKUP\""),
            comanda(extraJson = mesa),
        )))

        assertEquals(listOf("Mesa 8 · Para llevar", "Juan · Recoger", "Mesa 8"), repo.fetchOrders("st-barra").getOrThrow().map { it.orderType })
    }

    @Test
    fun `impresionReparto se lee tal cual y los null no se vuelven la cadena null`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(extraJson = ",\"impresionReparto\":{\"proveedor\":\"RAPPI\",\"estacionUnicaId\":\"cA\",\"empaque\":false,\"empaqueEstacionId\":null}"))))
        val c = repo.fetchOrders("st-barra").getOrThrow().single()
        assertEquals(com.avoqado.pos.kds.domain.ImpresionReparto("RAPPI", "cA", false, null), c.impresionReparto)
    }

    @Test
    fun `impresionReparto sin la llave empaque imprime el empaque (default true)`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(extraJson = ",\"impresionReparto\":{\"proveedor\":\"RAPPI\",\"estacionUnicaId\":null}"))))
        val c = repo.fetchOrders("st-barra").getOrThrow().single()
        assertEquals(com.avoqado.pos.kds.domain.ImpresionReparto("RAPPI", null, true, null), c.impresionReparto)
    }

    @Test
    fun `impresionReparto con estacionUnicaId null da null y sin la llave da null`() = runTest {
        server.enqueue(MockResponse().setBody(lista(
            comanda(extraJson = ",\"impresionReparto\":{\"proveedor\":\"UBER_EATS\",\"estacionUnicaId\":null,\"empaque\":true,\"empaqueEstacionId\":null}"),
            comanda(),
        )))
        val (a, b) = repo.fetchOrders("st-barra").getOrThrow()
        assertEquals(com.avoqado.pos.kds.domain.ImpresionReparto("UBER_EATS", null, true, null), a.impresionReparto)
        assertNull(b.impresionReparto)
    }

    @Test
    fun `KDS 3_6 una mesa y un tiempo en null se leen como sin mesa y sin tiempo`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(extraJson = ",\"tableNumber\":null", itemJson = ",\"course\":null"))))

        val c = repo.fetchOrders("st-barra").getOrThrow().single()

        assertEquals("En el local", c.orderType)
        assertNull(c.items.single().course)
    }

    @Test
    fun `un pedido de la tienda web (PICKUP) dice Para recoger y uno de app de delivery dice A domicilio`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda().replace("\"DINE_IN\"", "\"PICKUP\""), comanda().replace("\"DINE_IN\"", "\"DELIVERY\""))))

        val tipos = repo.fetchOrders("st-barra").getOrThrow().map { it.orderType }

        assertEquals(listOf("Para recoger", "A domicilio"), tipos)
    }

    @Test
    fun `D17 deshacer de una comanda con tiempos manda la hora que vio, con milisegundos y en UTC`() = runTest {
        server.enqueue(MockResponse().setBody("{\"success\":true,\"data\":{}}"))
        repo.recall("k1", 1_763_669_400_123).getOrThrow()
        val deshacer = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/recall", deshacer.path)
        assertEquals("2025-11-20T20:10:00.123Z", JSONObject(deshacer.body.readUtf8()).getString("expectedDoneAt"))
    }

    @Test
    fun `recientes, deshacer y marcar todas usan sus rutas y sus cuerpos`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda())))
        server.enqueue(MockResponse().setBody("{\"success\":true,\"data\":{}}"))
        server.enqueue(MockResponse().setBody("{\"success\":true,\"data\":{\"completed\":2}}"))

        assertEquals(1, repo.fetchRecientes("st-barra").getOrThrow().size)
        repo.recall("k1").getOrThrow()
        assertEquals(2, repo.bumpBatch(listOf("k1", "k2")).getOrThrow())

        val recientes = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/kds/orders/recent", recientes.requestUrl!!.encodedPath)
        assertEquals("1", recientes.requestUrl!!.queryParameter("kitchenDoneVersion"))
        assertEquals("st-barra", recientes.requestUrl!!.queryParameter("stationId"))
        val deshacer = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", deshacer.method)
        assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/recall", deshacer.path)
        val lote = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/kds/orders/bump-batch", lote.path)
        val ids = JSONObject(lote.body.readUtf8()).getJSONArray("ids")
        assertEquals(listOf("k1", "k2"), (0 until ids.length()).map { ids.getString(it) })
        assertEquals("1", lote.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
    }

    @Test
    fun `P1 el rechazo de la puerta de lanzamiento llega con su codigo, no como error generico`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                "{\"message\":\"La pantalla de cocina todavía no está disponible para clientes.\"," +
                    "\"code\":\"KITCHEN_DISPLAY_NOT_RELEASED\"}",
            ),
        )

        val fallo = repo.setKitchenDisplay("st-barra", enabled = true).exceptionOrNull()

        val pedido = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", pedido.method)
        assertEquals("/api/v1/mobile/venues/v1/print-stations/st-barra/kitchen-display", pedido.path)
        assertEquals(true, JSONObject(pedido.body.readUtf8()).getBoolean("enabled"))
        assertEquals("1", pedido.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertTrue("fue $fallo", fallo is KdsHttpException)
        assertEquals(403, (fallo as KdsHttpException).status)
        assertEquals("KITCHEN_DISPLAY_NOT_RELEASED", fallo.codigo)
    }

    @Test
    fun `sin red LISTO falla como IOException - la pantalla sabe que fue la red`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val fallo = repo.bumpOrder("k1").exceptionOrNull()

        assertTrue("fue $fallo", fallo is IOException)
    }

    // MARK: - hz:6ee38407:D2 «Terminar comanda»: llamada directa, nunca por la cola

    private val vistas = listOf(FilaVista("i1", 3), FilaVista("i2", 0))

    @Test fun `D2 terminar manda lo que vio la cocina y lee la respuesta del servidor`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"kdsOrderId":"k1","orderId":"o1","terminada":false,""" +
            """"pendientesDeLiberar":["Flan"],"campoNuevo":1,"items":[{"id":"i1","preparation":{"HELD":1,"READY":1},"preparationRevision":4,"otro":true},""" +
            """{"id":"i2","preparation":{"READY":2,"urgency":null},"preparationRevision":1}]}}"""))
        val respuesta = repo.terminar("k1", vistas)
        val pedido = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", pedido.method)
        assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/finish", pedido.path)
        assertEquals("1", pedido.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        val enviadas = JSONObject(pedido.body.readUtf8()).getJSONArray("vistas")
        assertEquals(listOf("i1" to 3, "i2" to 0), (0 until enviadas.length()).map {
            enviadas.getJSONObject(it).let { v -> v.getString("id") to v.getInt("preparationRevision") } })
        assertEquals(TerminarRespuesta.Confirmado(terminada = false, pendientesDeLiberar = listOf("Flan"), items = listOf(
            com.avoqado.pos.kds.domain.PreparationLineaDelServidor("i1", com.avoqado.pos.kds.domain.PreparationCounts(HELD = 1, READY = 1), 4),
            com.avoqado.pos.kds.domain.PreparationLineaDelServidor("i2", com.avoqado.pos.kds.domain.PreparationCounts(READY = 2), 1))), respuesta)
    }

    @Test fun `D2 regla G sin respuesta, cualquier 5xx o cuerpo ilegible es incierto`() = runTest {
        // Sin red: el reintento único (conexión vieja) también falla.
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        assertEquals("sin red", TerminarRespuesta.Incierto, repo.terminar("k1", vistas))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals("sin respuesta (tiempo agotado)", TerminarRespuesta.Incierto, repo.terminar("k1", vistas))
        // Cualquier 5xx: un 500 no prueba que no se escribió (pudo tronar después del COMMIT).
        for (codigo in listOf(500, 501, 502, 503, 504, 505)) {
            server.enqueue(MockResponse().setResponseCode(codigo).setBody("<html>Bad gateway</html>"))
            assertEquals("servidor $codigo", TerminarRespuesta.Incierto, repo.terminar("k1", vistas))
        }
        server.enqueue(MockResponse().setBody("<html>no es json</html>"))
        assertEquals("200 ilegible", TerminarRespuesta.Incierto, repo.terminar("k1", vistas))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"items":[]}}"""))
        assertEquals("200 sin terminada", TerminarRespuesta.Incierto, repo.terminar("k1", vistas))
    }

    @Test fun `D2 numero 9 un 503 con Retry-After 0 no se reenvia solo - una sola peticion y queda incierto`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"terminada":true,"pendientesDeLiberar":[],"items":[]}}"""))

        assertEquals(TerminarRespuesta.Incierto, repo.terminar("k1", listOf(FilaVista("r1", 3))))
        assertEquals("OkHttp no reenvió el POST", 1, server.requestCount)
    }
    private val terminadaOk = """{"success":true,"data":{"terminada":true,"pendientesDeLiberar":[],"items":[]}}"""

    /** Aparato real (SAMSUNG): la primera conexión del pool estaba muerta y el POST nunca llegó; con el cuerpo de una sola vez OkHttp ya no reintenta. */
    @Test fun `D2 conexion vieja - la conexion se cae sin respuesta y el unico reintento confirma`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody(terminadaOk))

        assertEquals(TerminarRespuesta.Confirmado(true, emptyList(), emptyList()), repo.terminar("k1", listOf(FilaVista("r1", 3))))
        assertEquals(2, server.requestCount)
        // Mismo cuerpo y mismas vistas en los dos intentos.
        val primero = server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()
        assertEquals(primero, server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
    }
    @Test fun `D2 conexion vieja - dos caidas seguidas quedan inciertas con exactamente 2 peticiones`() = runTest {
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        server.enqueue(MockResponse().setBody(terminadaOk))

        assertEquals(TerminarRespuesta.Incierto, repo.terminar("k1", listOf(FilaVista("r1", 3))))
        assertEquals(2, server.requestCount)
    }
    /** Codex r5 #7: el primer intento pudo terminarla; un «no» del segundo no dice qué hizo el primero. */
    @Test fun `D2 conexion vieja - si el reintento no confirma es incierto, nunca su rechazo`() = runTest {
        for (segundo in listOf(
            MockResponse().setResponseCode(403).setBody("""{"code":"FORBIDDEN","message":"Tu rol no permite"}"""),
            MockResponse().setResponseCode(409).setBody("""{"code":"KDS_FINISH_STALE","message":"La comanda cambió. Revisa el tablero."}"""),
            MockResponse().setResponseCode(500),
            MockResponse().setBody("<html>no es json</html>"),
        )) {
            val antes = server.requestCount
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(segundo)
            assertEquals(segundo.status, TerminarRespuesta.Incierto, repo.terminar("k1", listOf(FilaVista("r1", 3))))
            assertEquals(segundo.status, 2, server.requestCount - antes)
        }
    }
    @Test fun `D2 un tiempo agotado no se reintenta - incierto con 1 peticion`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody(terminadaOk))

        assertEquals(TerminarRespuesta.Incierto, repo.terminar("k1", listOf(FilaVista("r1", 3))))
        assertEquals(1, server.requestCount)
    }
    @Test fun `D2 regla G un no del servidor trae su mensaje y su codigo`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"La comanda cambió. Revisa el tablero.","code":"KDS_FINISH_STALE"}"""))
        assertEquals(TerminarRespuesta.Rechazado("La comanda cambió. Revisa el tablero.", "KDS_FINISH_STALE"), repo.terminar("k1", vistas))
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertEquals(TerminarRespuesta.Rechazado("Error del servidor (403)", null), repo.terminar("k1", vistas))
    }

    // MARK: - Pedido de reparto: «Repartidor» y «No tengo este producto»

    private fun contesta(codigo: Int, cuerpo: String) = server.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))
    private fun sinContestar() = server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

    @Test fun `reparto - el renglon trae si se puede quitar y como va el aviso`() = runTest {
        server.enqueue(MockResponse().setBody(lista(
            comanda(itemJson = ",\"canReportOutOfStock\":true,\"lineActionState\":null,\"lineActionAttempts\":null,\"canRetryAt\":null"),
            comanda(itemJson = ",\"canReportOutOfStock\":false,\"lineActionState\":\"UNCERTAIN\",\"lineActionAttempts\":2,\"canRetryAt\":\"2026-12-29T18:15:00.000Z\""),
            comanda(),
        )))
        val (puede, enDuda, normal) = repo.fetchOrders("st-barra").getOrThrow().map { it.items.single() }
        assertEquals(true, puede.canReportOutOfStock)
        assertNull(puede.lineActionState); assertNull(puede.lineActionAttempts); assertNull(puede.canRetryAt)
        assertEquals("UNCERTAIN", enDuda.lineActionState)
        assertEquals(2, enDuda.lineActionAttempts)
        assertEquals(java.time.Instant.parse("2026-12-29T18:15:00Z").toEpochMilli(), enDuda.canRetryAt)
        assertEquals("una venta normal no gana nada nuevo", false, normal.canReportOutOfStock)
    }

    @Test fun `P1 una hora de reintento ilegible no ofrece reintentar ya`() = runTest {
        server.enqueue(MockResponse().setBody(lista(comanda(itemJson = ",\"lineActionState\":\"UNCERTAIN\",\"lineActionAttempts\":1,\"canRetryAt\":\"mañana\""))))
        assertNull(repo.fetchOrders("st-barra").getOrThrow().single().items.single().canRetryAt)
    }

    @Test fun `repartidor - pregunta por SU comanda y lee lo que haya`() = runTest {
        contesta(200, """{"success":true,"data":{"supported":true,"assigned":true,"courier":{"name":"Juan","phone":"+52 55 0000 0000","phoneCode":"123 45","vehicle":{"make":"Nissan","model":"March","licensePlate":"ABC-123"},"pictureUrl":"https://x/y.png"}}}""")
        assertEquals(EstadoRepartidor.Asignado(Repartidor("Juan", "Nissan March", "ABC-123", "+52 55 0000 0000", "123 45")), repo.repartidor("k1"))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", r.method); assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/courier", r.path)
        assertEquals("un 403 no abre el diálogo global sobre la cocina", "1", r.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        contesta(200, """{"success":true,"data":{"supported":true,"assigned":true,"courier":{"name":"Juan","phone":null,"vehicle":{"model":"March"}}}}""")
        assertEquals(EstadoRepartidor.Asignado(Repartidor(nombre = "Juan", vehiculo = "March")), repo.repartidor("k1"))
    }

    @Test fun `repartidor - sin asignar, sin esa funcion, sin respuesta de la app y sin red son cosas distintas`() = runTest {
        contesta(200, """{"success":true,"data":{"supported":true,"assigned":false}}""")
        assertEquals(EstadoRepartidor.SinAsignar, repo.repartidor("k1"))
        contesta(200, """{"success":true,"data":{"supported":true,"assigned":true,"courier":{}}}""")
        assertEquals("asignado pero sin un solo dato: no se enseña una ficha vacía", EstadoRepartidor.SinAsignar, repo.repartidor("k1"))
        contesta(200, """{"success":true,"data":{"supported":false,"assigned":false}}""")
        assertEquals(EstadoRepartidor.NoDisponible, repo.repartidor("k1"))
        contesta(502, """{"message":"El proveedor no respondió","code":"PROVIDER_UNAVAILABLE"}""")
        assertEquals(EstadoRepartidor.SinRespuesta, repo.repartidor("k1"))
        contesta(200, "<html>")
        assertEquals(EstadoRepartidor.SinRespuesta, repo.repartidor("k1"))
        contesta(404, """{"message":"Orden KDS no encontrada","errorName":"Error"}""")
        assertEquals(EstadoRepartidor.Rechazado("Orden KDS no encontrada"), repo.repartidor("k1"))
        // El SERVIDOR lo manda en inglés: la cocina lo lee en español.
        contesta(403, """{"error":"Forbidden","message":"Permission 'orders:read' required"}""")
        assertTrue((repo.repartidor("k1") as EstadoRepartidor.Rechazado).mensaje.startsWith("No tienes permiso"))
        contesta(401, """{"error":"Unauthorized","message":"Token has been revoked"}""")
        assertEquals(EstadoRepartidor.Rechazado("Tu sesión expiró. Vuelve a entrar."), repo.repartidor("k1"))
        sinContestar()
        assertEquals("con red y el SERVIDOR mudo no se dice «Sin conexión»", EstadoRepartidor.SinRespuesta, repo.repartidor("k1"))
        server.shutdown()
        assertEquals(EstadoRepartidor.SinConexion, repo.repartidor("k1"))
    }

    @Test fun `no tengo - el primer aviso va sin cuerpo que confunda y el reintento manda el intento que se vio`() = runTest {
        contesta(200, """{"success":true,"data":${comanda(itemJson = ",\"removedAt\":\"2026-12-29T18:00:00.000Z\"")}}""")
        val quitado = repo.noTengo("k1", "i1") as RetiroRespuesta.Retirado
        assertEquals("trae el renglón como quedó", "i1" to "2026-12-29T18:00:00.000Z", quitado.item.id to quitado.item.removedAt)
        server.takeRequest(1, TimeUnit.SECONDS)!!.let {
            assertEquals("POST", it.method); assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/items/i1/out-of-stock", it.path)
            assertEquals("1", it.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        }
        contesta(202, """{"success":true,"data":{"state":"UNCERTAIN","attempts":3,"since":"2026-12-29T18:00:00.000Z","canRetryAt":"2026-12-29T18:15:00.000Z"}}""")
        assertEquals(RetiroRespuesta.EnCurso("UNCERTAIN", 3, java.time.Instant.parse("2026-12-29T18:15:00Z").toEpochMilli()),
            repo.noTengo("k1", "i1", intentoVisto = 2))
        server.takeRequest(1, TimeUnit.SECONDS)!!.let {
            assertEquals("/api/v1/mobile/venues/v1/kds/orders/k1/items/i1/out-of-stock/retry", it.path)
            assertEquals(2, JSONObject(it.body.readUtf8()).getInt("expectedAttempt"))
        }
    }

    @Test fun `no tengo - un no del SERVIDOR se lee de error, que es lo unico que manda`() = runTest {
        contesta(409, """{"success":false,"code":"DELIVERY_OP_IN_PROGRESS","error":"Espera: se está marcando listo. Intenta en un momento."}""")
        assertEquals(RetiroRespuesta.Rechazado("Espera: se está marcando listo. Intenta en un momento."), repo.noTengo("k1", "i1"))
        contesta(503, """{"success":false,"code":"PROVIDER_NOT_CONTACTED","error":"No se pudo contactar a Uber; no se envió nada, intenta de nuevo."}""")
        assertEquals("no salió nada: se dice y se puede volver a pedir",
            RetiroRespuesta.Rechazado("No se pudo contactar a Uber; no se envió nada, intenta de nuevo."), repo.noTengo("k1", "i1"))
    }

    @Test fun `no tengo - el rechazo de la app de reparto no ensena su texto crudo`() = runTest {
        val crudo = """La app de delivery no aceptó retirar el producto: {\"code\":\"invalid_request\"}"""
        contesta(502, """{"success":false,"code":"PROVIDER_REJECTED","error":"$crudo"}""")
        assertEquals(RetiroRespuesta.NoAceptado(yaEstabaListo = false), repo.noTengo("k1", "i1"))
        contesta(502, """{"success":false,"code":"PROVIDER_REJECTED","reason":"ALREADY_READY","error":"$crudo"}""")
        assertEquals(RetiroRespuesta.NoAceptado(yaEstabaListo = true), repo.noTengo("k1", "i1"))
    }

    @Test fun `P1 no tengo - sin respuesta, 5xx sin codigo o cuerpo ilegible nunca dicen Retirado`() = runTest {
        contesta(500, """{"message":"x"}"""); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        contesta(502, "<html>bad gateway"); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        contesta(200, "<html>"); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        contesta(200, """{"success":true}"""); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        // Codex plan r1 #3: 200 pero el producto todavía no sale quitado.
        contesta(200, """{"success":true,"data":${comanda()}}"""); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        // Un reintento cuya primera respuesta se perdió: el «no» del segundo no dice qué hizo aquél.
        contesta(409, """{"success":false,"code":"RETRY_NOT_ELIGIBLE","error":"Todavía no se puede reintentar"}""")
        assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1", intentoVisto = 1))
        sinContestar(); assertEquals(RetiroRespuesta.Incierto, repo.noTengo("k1", "i1"))
        server.shutdown(); assertEquals("nunca salió del aparato: no hay duda que esperar", RetiroRespuesta.NoSalio, repo.noTengo("k1", "i1"))
    }

    @Test fun `listo contesta la comanda como quedo, y una respuesta ilegible no lo vuelve un fallo`() = runTest {
        contesta(200, """{"success":true,"data":${comanda(itemJson = ",\"lineActionState\":\"UNCERTAIN\"")}}""")
        assertEquals("UNCERTAIN", repo.bumpOrder("k1").getOrThrow()!!.items.single().lineActionState)
        contesta(200, """{"success":true}"""); assertEquals(null, repo.bumpOrder("k1").getOrThrow())
    }

    @Test fun `un error que no es texto no se le ensena crudo a la cocina`() = runTest {
        contesta(409, """{"error":{"code":"x","stack":"y"}}""")
        assertEquals("Error del servidor (409)", repo.bumpOrder("k1").exceptionOrNull()?.message)
    }

    // MARK: - D1: el cliente y «Cancelar pedido»

    @Test fun `reparto - la comanda trae de quien es y si se puede cancelar`() = runTest {
        server.enqueue(MockResponse().setBody(lista(
            comanda(extraJson = ",\"customerName\":\"Ana\",\"customerContact\":\"+52 55 0000 0000 · PIN 123\",\"canCancelDelivery\":true"),
            comanda(extraJson = ",\"customerName\":null,\"customerContact\":null"),
        )))
        val (uber, normal) = repo.fetchOrders("st-barra").getOrThrow()
        assertEquals(listOf<Any?>("Ana", "+52 55 0000 0000 · PIN 123", true), uber.run { listOf(customerName, customerContact, canCancelDelivery) })
        assertEquals(listOf<Any?>(null, null, false), normal.run { listOf(customerName, customerContact, canCancelDelivery) })
    }

    @Test fun `cancelar - manda SU pedido y el motivo, y solo el ok del SERVIDOR dice que si`() = runTest {
        contesta(200, """{"ok":true,"outcome":"CANCELLED"}""")
        assertTrue(repo.denyDeliveryOrder("o1", "TOO_BUSY", cancelarAceptado = true).isSuccess)
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method); assertEquals("/api/v1/mobile/venues/v1/orders/o1/delivery/deny", r.path)
        assertEquals("""{"cancelAccepted":true,"reason":"TOO_BUSY"}""", JSONObject(r.body.readUtf8()).run { """{"cancelAccepted":${getBoolean("cancelAccepted")},"reason":"${getString("reason")}"}""" })
        assertNull("con autorización de gerente activa, el «no» de permisos abre el teclado del PIN", r.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        contesta(200, "<html>portal del WiFi"); assertEquals(TextosDeReparto.PEDIDO_SIN_CONFIRMAR, repo.denyDeliveryOrder("o1").exceptionOrNull()?.message)
        assertFalse("«No puedo» no cancela uno que otra pantalla acaba de aceptar", JSONObject(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()).has("cancelAccepted"))
        contesta(200, """{"ok":false}"""); assertTrue(repo.acceptDeliveryOrder("o1").isFailure)
    }

    @Test fun `P1 cancelar - un no se dice con su texto y lo que no se sabe no se afirma`() = runTest {
        suspend fun fallo() = repo.denyDeliveryOrder("o1").exceptionOrNull()!!
        contesta(409, """{"ok":false,"code":"DELIVERY_OP_IN_PROGRESS","message":"Espera: se está marcando listo el pedido."}""")
        fallo().let { assertEquals("Espera: se está marcando listo el pedido.", it.message); assertTrue(it is KdsHttpException) }
        contesta(502, """{"ok":false,"code":"HTTP 400","message":"No se pudo avisarle a la app de delivery. Intenta de nuevo."}""")
        fallo().let { assertEquals("No se pudo avisarle a la app de delivery. Intenta de nuevo.", it.message); assertTrue(it is KdsHttpException) }
        contesta(403, """{"error":"Forbidden","message":"Permission 'orders:update' required"}""")
        assertTrue(fallo().message!!.startsWith("No tienes permiso"))
        for (sinSaber in listOf<() -> Unit>({ contesta(500, """{"message":"Internal server error"}""") }, { contesta(502, "<html>bad gateway") }, { sinContestar() },
            { contesta(502, """{"ok":false,"code":"RESULTADO_TARDIO","message":"No se pudo avisarle a la app de delivery. Intenta de nuevo."}""") },
            { contesta(502, """{"ok":false,"code":"HTTP 503","message":"No se pudo avisarle a la app de delivery. Intenta de nuevo."}""") })) {
            sinSaber()
            fallo().let { assertEquals(TextosDeReparto.PEDIDO_SIN_CONFIRMAR, it.message); assertFalse("no es un «no» del SERVIDOR", it is KdsHttpException) }
        }
        server.shutdown()
        assertEquals("ni el texto en inglés de la excepción", TextosDeReparto.PEDIDO_SIN_CONEXION, fallo().message)
    }

    // MARK: - D4: «Me saturé»

    @Test fun `me sature - frena y reanuda SU canal, y el no del SERVIDOR llega con su texto`() = runTest {
        contesta(200, """{"ok":true,"status":"PAUSED"}"""); contesta(200, """{"ok":true,"status":"ACTIVE"}""")
        contesta(409, """{"message":"El canal cambió mientras se procesaba la pausa. Recarga e inténtalo de nuevo."}""")
        assertTrue(repo.snoozeDelivery("l1", 40).isSuccess); assertTrue(repo.reanudarDelivery("l1").isSuccess)
        val (frenar, reanudar) = List(2) { server.takeRequest(1, TimeUnit.SECONDS)!! }
        assertEquals("POST /api/v1/mobile/venues/v1/delivery/channels/l1/snooze", "${frenar.method} ${frenar.path}")
        assertEquals(40, JSONObject(frenar.body.readUtf8()).getInt("minutos"))
        assertEquals("DELETE ${frenar.path}", "${reanudar.method} ${reanudar.path}")
        assertNull("sin permiso, el gerente autoriza con su PIN, como hoy", frenar.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        val no = repo.snoozeDelivery("l1", 40).exceptionOrNull()
        assertTrue(no is KdsHttpException); assertEquals("El canal cambió mientras se procesaba la pausa. Recarga e inténtalo de nuevo.", no!!.message)
    }
}
