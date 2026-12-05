package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.inventory.data.EnvioDeConteo
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.data.SIN_VENUE
import com.avoqado.pos.inventory.data.contadoHaceMs
import com.avoqado.pos.inventory.data.model.StockCountItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Fase 3, Task 2 — el cuerpo del conteo se serializa de verdad y los escritores
 * devuelven el codigo HTTP para que el ViewModel lo clasifique con `ConteoEnCurso`.
 *
 * El cuerpo se armaba concatenando strings: una nota con comillas o salto de linea
 * producia un JSON invalido que el servidor rechazaba con 400, y el cajero perdia
 * su avance sin saber por que.
 */
class InventoryRepositoryConteoTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository

    @Before
    fun setUp() {
        server.start()
        // ApiConstants.BASE_URL es fija: se apunta el venueBaseUrl a través de un SecureStorage falso NO basta.
        // El repositorio arma la URL con ApiConstants.BASE_URL; para probar el cuerpo y la clasificación
        // se sustituye la base con la propiedad de sistema que el repo lee en tests (ver Step 3).
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        val secure = mockk<SecureStorage>(relaxed = true)
        every { secure.venueId } returns "venue-1"
        val client = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(1, TimeUnit.SECONDS).build()
        repo = InventoryRepository(secure, client, mockk(relaxed = true), mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    /**
     * 🔴 Codex r10: una consulta VIEJA (p. ej. la recuperación de insumos al abrir un conteo) que llega DESPUÉS de la
     * más reciente pisaba la lista: tras una merma se veía 94 y la vieja la regresaba a 96. Gana la última pedida.
     */
    @Test
    fun `una consulta vieja de insumos que llega tarde no pisa la mas reciente`() = runBlocking {
        fun insumos(enMano: Int) = """{"success":true,"rawMaterials":[{"id":"rm-1","name":"Aceite","onHand":$enMano}]}"""
        server.enqueue(MockResponse().setBody(insumos(96)).setBodyDelay(600, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(insumos(94)))

        val vieja = async(Dispatchers.Default) { repo.fetchRawMaterials() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchRawMaterials()
        vieja.await()

        assertEquals(94.0, repo.countableRawMaterials.value.single().onHand, 0.0)
    }

    /** Lo mismo con las existencias de productos. */
    @Test
    fun `una consulta vieja de existencias que llega tarde no pisa la mas reciente`() = runBlocking {
        fun existencias(enMano: Int) = """{"success":true,"items":[{"id":"p-1","name":"Agua","onHand":$enMano}]}"""
        server.enqueue(MockResponse().setBody(existencias(96)).setBodyDelay(600, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(existencias(94)))

        val vieja = async(Dispatchers.Default) { repo.fetchStockOverview() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchStockOverview()
        vieja.await()

        assertEquals(94.0, repo.stockItems.value.single().onHand, 0.0)
    }

    /**
     * hz:a66e7173:D6 (Codex r1): lo mismo con la lista «Conteos». La lectura de al entrar, si llegaba DESPUÉS de la que se hace
     * al confirmar, regresaba la lista vieja y el conteo recién confirmado desaparecía.
     */
    @Test
    fun `una consulta vieja de conteos que llega tarde no pisa la mas reciente`() = runBlocking {
        fun conteos(vararg ids: String) = ids.joinToString(",", prefix = "{\"success\":true,\"counts\":[", postfix = "]}") { "{\"id\":\"$it\",\"status\":\"COMPLETED\"}" }
        server.enqueue(MockResponse().setBody(conteos("c1")).setBodyDelay(600, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(conteos("c2", "c1")))

        val vieja = async(Dispatchers.Default) { repo.fetchStockCounts() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchStockCounts()
        vieja.await()

        assertEquals(listOf("c2", "c1"), repo.stockCounts.value.map { it.id })
    }

    private fun listaDeConteos(vararg ids: String) =
        ids.joinToString(",", prefix = "{\"success\":true,\"counts\":[", postfix = "]}") { "{\"id\":\"$it\",\"status\":\"COMPLETED\"}" }

    /**
     * Codex r2 (D6): con «gana la última pedida», si la consulta más nueva FALLABA, la respuesta buena de la anterior se tiraba y
     * el conteo recién confirmado no aparecía. La más nueva que falla no tira lo que la anterior sí trajo.
     */
    @Test
    fun `una consulta de conteos mas nueva que falla no tira la lista que trajo la anterior`() = runBlocking {
        server.enqueue(MockResponse().setBody(listaDeConteos("c2", "c1")).setBodyDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(500))

        val anterior = async(Dispatchers.Default) { repo.fetchStockCounts() }
        server.takeRequest(2, TimeUnit.SECONDS)
        val nueva = repo.fetchStockCounts()

        assertTrue(nueva.isFailure)
        assertTrue(anterior.await().isSuccess)
        assertEquals(listOf("c2", "c1"), repo.stockCounts.value.map { it.id })
    }

    /**
     * El caso inverso (Codex r3): la que FALLA es la anterior, y la mas nueva ya trajo la lista. Quien pidio la anterior (el
     * cierre de un conteo) lee la lista en cuanto regresa: con la respuesta a la vista no puede salir «no se pudo comprobar».
     */
    @Test
    fun `una consulta de conteos que falla despues de que llego una mas nueva deja leer la lista`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setHeadersDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(listaDeConteos("c2", "c1")))

        val anterior = async(Dispatchers.Default) { repo.fetchStockCounts() }
        server.takeRequest(2, TimeUnit.SECONDS)
        val nueva = repo.fetchStockCounts()

        assertTrue(nueva.isSuccess)
        assertTrue(anterior.await().isSuccess)
        assertEquals(listOf("c2", "c1"), repo.stockCounts.value.map { it.id })
    }

    /** Lo mismo con las existencias (Codex r2, D7): la relectura del selector que falla no tira la de al entrar al conteo. */
    @Test
    fun `una consulta de existencias mas nueva que falla no tira lo que trajo la anterior`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"items":[{"id":"p-1","name":"Agua","onHand":94}]}""").setBodyDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(500))

        val anterior = async(Dispatchers.Default) { repo.fetchStockOverview() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchStockOverview()
        anterior.await()

        assertEquals(94.0, repo.stockItems.value.single().onHand, 0.0)
    }

    /** Y con los insumos. */
    @Test
    fun `una consulta de insumos mas nueva que falla no tira lo que trajo la anterior`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"rawMaterials":[{"id":"rm-1","name":"Aceite","onHand":94}]}""").setBodyDelay(400, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(500))

        val anterior = async(Dispatchers.Default) { repo.fetchRawMaterials() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchRawMaterials()
        anterior.await()

        assertEquals(94.0, repo.countableRawMaterials.value.single().onHand, 0.0)
    }

    /** Una lectura de conteos que venía en camino al cambiar de sucursal regresa como fallo y no deja la lista de la anterior. */
    @Test
    fun `una lectura de conteos en camino al cambiar de sucursal regresa sin dejar nada`() = runBlocking {
        server.enqueue(MockResponse().setBody(listaDeConteos("c1")).setBodyDelay(400, TimeUnit.MILLISECONDS))
        val enCamino = async(Dispatchers.Default) { repo.fetchStockCounts() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.clearCache()

        assertTrue(withTimeout(5_000) { enCamino.await() }.isFailure)
        assertTrue(repo.stockCounts.value.isEmpty())
    }

    /**
     * hz:a66e7173:D7 (Codex r1): al cambiar de sucursal se quedaban los insumos de la anterior y «Agregar artículos» los ofrecía.
     * Se van con el resto, y una lectura de la sucursal anterior que venía en camino no los regresa.
     */
    @Test
    fun `al cambiar de sucursal se van los insumos y una lectura en camino de la anterior no los regresa`() = runBlocking {
        fun insumos(enMano: Int) = """{"success":true,"rawMaterials":[{"id":"rm-1","name":"Aceite","onHand":$enMano}]}"""
        server.enqueue(MockResponse().setBody(insumos(96)))
        repo.fetchRawMaterials()
        server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(repo.isRawMaterial("rm-1"))

        server.enqueue(MockResponse().setBody(insumos(96)).setBodyDelay(600, TimeUnit.MILLISECONDS))
        val enCamino = async(Dispatchers.Default) { repo.fetchRawMaterials() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.clearCache()
        assertTrue(repo.countableRawMaterials.value.isEmpty())
        enCamino.await()

        assertTrue(repo.countableRawMaterials.value.isEmpty())
        assertTrue(!repo.isRawMaterial("rm-1"))
    }

    @Test
    fun `P1 enviarAvance manda id y counted por linea (y nada mas si no hay hora legible), con JSON de verdad`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        val r = repo.enviarAvance("c1", listOf(StockCountItem(id = "l1", productId = "p", productName = "x", counted = 2.5, countedAt = "t")))
        assertEquals(200, r.code)
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertTrue(req.path!!.endsWith("/mobile/venues/venue-1/inventory/stock-counts/c1"))
        val crudo = req.body.readUtf8()
        val body = JSONObject(crudo)
        assertEquals(1, body.getJSONArray("items").length())
        assertEquals("l1", body.getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals(2.5, body.getJSONArray("items").getJSONObject(0).getDouble("counted"), 0.0)
        // `getDouble` coerciona "2.5" a 2.5, asi que por si solo NO distingue numero de cadena:
        // se fija el tipo y el texto crudo. Un `counted` entrecomillado es otro cuerpo para el server.
        assertTrue(
            "counted viaja como numero, no como cadena",
            body.getJSONArray("items").getJSONObject(0).get("counted") is Number,
        )
        assertTrue("en el JSON crudo: $crudo", crudo.contains("\"counted\":2.5"))
        assertTrue("sin nota no viaja la llave note", !body.has("note"))
        assertTrue("con una hora ilegible no viaja contadoHaceMs", !body.getJSONArray("items").getJSONObject(0).has("contadoHaceMs"))
    }

    @Test
    fun `D10 cada linea viaja con hace cuanto se conto, como numero y sin hora legible la llave no viaja`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        val haceDiezMin = java.time.Instant.now().minusSeconds(600).toString()
        repo.enviarAvance(
            "c1",
            listOf(
                StockCountItem(id = "l1", productId = "p", productName = "x", counted = 10.0, countedAt = haceDiezMin),
                StockCountItem(id = "l2", productId = "q", productName = "y", counted = 3.0, countedAt = "no-es-hora"),
            ),
        )
        val items = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("items")
        val conHora = items.getJSONObject(0)
        assertTrue("contadoHaceMs viaja como numero", conHora.get("contadoHaceMs") is Number)
        val edad = conHora.getLong("contadoHaceMs")
        assertTrue("diez minutos, medidos con el reloj del aparato: $edad", edad in 600_000L..660_000L)
        assertTrue("sin hora legible no se inventa una edad", !items.getJSONObject(1).has("contadoHaceMs"))
    }

    // hz:fadcb147:D35 — el número viaja en el PUT y en el cancel; sin número el cuerpo no cambia (las llaves no viajan).
    @Test
    fun `D35 el avance, el final y el descarte llevan writeId y writeSeq y sin numero no viajan`() = runBlocking {
        val envio = EnvioDeConteo("c1", "cabcdefghijklmnopqrstuvwx", base = 4, seq = 3)
        repeat(4) { server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"revision":5}""")) }

        repo.enviarAvance("venue-1", "c1", emptyList(), 4, envio)
        val avance = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("cabcdefghijklmnopqrstuvwx", avance.getString("writeId"))
        assertEquals(3, avance.getInt("writeSeq"))
        assertEquals(4, avance.getInt("expectedRevision"))

        repo.enviarFinal("venue-1", "c1", emptyList(), "nota", 4, envio)
        val final = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("cabcdefghijklmnopqrstuvwx", final.getString("writeId"))
        assertEquals(3, final.getInt("writeSeq"))

        repo.cancelStockCount("venue-1", "c1", 4, envio)
        val cancel = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("cabcdefghijklmnopqrstuvwx", cancel.getString("writeId"))
        assertEquals(3, cancel.getInt("writeSeq"))
        assertEquals(4, cancel.getInt("expectedRevision"))

        repo.enviarAvance("venue-1", "c1", emptyList(), 4)
        val sinNumero = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(!sinNumero.has("writeId") && !sinNumero.has("writeSeq"))
    }

    @Test
    fun `D10 contadoHaceMs es una duracion acotada a cero y nula sin hora`() {
        val ahora = java.time.Instant.parse("2026-12-02T16:30:00Z")
        assertEquals(600_000L, contadoHaceMs("2026-12-02T16:20:00Z", ahora))
        assertEquals(0L, contadoHaceMs("2026-12-02T16:40:00Z", ahora))
        assertEquals(null, contadoHaceMs(null, ahora))
        assertEquals(null, contadoHaceMs("t", ahora))
    }

    @Test
    fun `updateStockCount escapa la nota por serializador, no a mano`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        val ok = repo.updateStockCount("c1", emptyList(), note = "estante \"3\"\nlínea nueva \\ fin")
        assertTrue(ok.isSuccess)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("estante \"3\"\nlínea nueva \\ fin", body.getString("note"))
    }

    @Test
    fun `enviarAvance devuelve el codigo tal cual y 0 sin transporte`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Conteo no encontrado o ya completado"}"""))
        assertEquals(404, repo.enviarAvance("c1", emptyList()).code)
        server.shutdown()
        assertEquals(0, repo.enviarAvance("c1", emptyList()).code)
    }

    @Test
    fun `cancelStockCount hace POST a cancel y devuelve el codigo`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Este conteo ya estaba cancelado"}"""))
        val r = repo.cancelStockCount("c1")
        assertEquals(409, r.code)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        // Ruta COMPLETA: `endsWith` de la cola dejaba pasar un `/dashboard/venues/...`, que es
        // justo el invariante en rojo del brief. El prefijo `/api/v1` lo pone el @Before.
        assertEquals("/api/v1/mobile/venues/venue-1/inventory/stock-counts/c1/cancel", req.path)
    }

    /**
     * Los dos escritores nuevos corren SOLOS (autoguardado mientras el cajero teclea, replay al
     * reconectar). Sin la marca de fondo, un 403 abre el modal de permisos y el teclado del PIN de
     * gerente encima de la pantalla en la que este el cajero (`ForbiddenInterceptor:94`).
     */
    @Test
    fun `enviarAvance y cancelStockCount van marcados de fondo, updateStockCount no`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        repo.enviarAvance("c1", emptyList())
        assertEquals("1", server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        repo.cancelStockCount("c1")
        assertEquals("1", server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))

        // Lo dispara un toque: conserva el modal y el teclado de gerente de siempre.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true}"""))
        repo.updateStockCount("c1", emptyList(), note = "hola")
        assertNull(server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    /**
     * Sin venue NO es sin red: con el 0 la pantalla diria "Sin conexion" con la red perfecta
     * (`_sinRedAlEnviar = (code == 0)`), que es un aviso falso con el que el cajero decide.
     */
    @Test
    fun `sin venue devuelve su propio codigo y no toca la red`() = runBlocking {
        val sinVenue = mockk<SecureStorage>(relaxed = true)
        every { sinVenue.venueId } returns null
        val repoSinVenue = InventoryRepository(sinVenue, OkHttpClient(), mockk(relaxed = true), mockk(relaxed = true))

        assertEquals(SIN_VENUE, repoSinVenue.enviarAvance("c1", emptyList()).code)
        assertEquals(SIN_VENUE, repoSinVenue.cancelStockCount("c1").code)
        assertEquals("no puede salir una peticion sin venue", 0, server.requestCount)
    }

    @Test
    fun `P1 transporte explicito usa venue y expectedRevision sin mutar el venue activo`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"revision":5}"""))

        val respuesta = repo.enviarAvance(
            venueId = "venue-inactivo",
            countId = "c9",
            items = emptyList(),
            expectedRevision = 4,
        )

        val request = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/venue-inactivo/inventory/stock-counts/c9", request.path)
        assertEquals(4, JSONObject(request.body.readUtf8()).getInt("expectedRevision"))
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertEquals(5, respuesta.revision)
    }

    @Test
    fun `P1 final manda borrado de nota vacia y confirm manda la revision reconocida`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"revision":5}"""))
        repo.enviarFinal("venue-1", "c1", emptyList(), note = "", expectedRevision = 4)
        val final = server.takeRequest()
        val finalBody = JSONObject(final.body.readUtf8())
        assertEquals("", finalBody.getString("note"))
        assertEquals(4, finalBody.getInt("expectedRevision"))
        assertNull(final.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"revision":6}"""))
        repo.confirmarConteo("venue-1", "c1", expectedRevision = 5)
        val confirm = server.takeRequest()
        assertEquals(5, JSONObject(confirm.body.readUtf8()).getInt("expectedRevision"))
    }

    @Test
    fun `P1 cancel explicito lleva revision y sigue marcado de fondo`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"success":true,"count":{"revision":8}}"""),
        )

        val respuesta = repo.cancelStockCount("venue-a", "c7", expectedRevision = 7)

        val request = server.takeRequest()
        assertEquals(7, JSONObject(request.body.readUtf8()).getInt("expectedRevision"))
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertEquals(8, respuesta.revision)
    }

    @Test
    fun `P1 RespuestaHttp conserva conflicto revision estructurado y codigo applying separado`() {
        val conflicto = RespuestaHttp(
            409,
            """{"message":"cambió","code":"INVENTORY_COUNT_REVISION_CONFLICT","details":{"venueId":"v","countId":"c","expectedRevision":2,"currentRevision":3,"status":"IN_PROGRESS"}}""",
        )
        assertEquals("INVENTORY_COUNT_REVISION_CONFLICT", conflicto.codigo)
        assertNotNull(conflicto.conflictoRevision)
        assertEquals(3, conflicto.conflictoRevision?.currentRevision)

        val applying = RespuestaHttp(
            409,
            """{"code":"STOCK_COUNT_APPLYING","details":{"currentRevision":3,"status":"APPLYING"}}""",
        )
        assertEquals("STOCK_COUNT_APPLYING", applying.codigo)
        assertNull(applying.conflictoRevision)
    }
}
