package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.LA_ORDEN_CAMBIO
import com.avoqado.pos.inventory.data.LA_ORDEN_CAMBIO_SIN_RECARGA
import com.avoqado.pos.inventory.data.NO_SUPIMOS_SIN_RECARGA
import com.avoqado.pos.inventory.data.NO_SUPIMOS_SI_SE_GUARDO
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionRepetida
import com.avoqado.pos.inventory.data.RecepcionYaResuelta
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:b269897f:D1, camino D (founder, 8-dic) — «Confirmar recepcion» lleva los «Ya recibidos» que vio quien capturó.
 *
 * La tablet no guarda el envío ni lo repite: si la respuesta se pierde, relee la orden y vuelve a la lista con «No supimos si se
 * guardó». Volver a capturar no suma dos veces porque el SERVIDOR compara lo que vio quien capturó y contesta «La orden cambió».
 */
class InventoryRepositoryRecepcionTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val purchaseOrderDao = mockk<PurchaseOrderDao>(relaxed = true)
    private val secure = mockk<SecureStorage>(relaxed = true)
    private lateinit var client: OkHttpClient

    private val dos = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2, quantityReceivedBefore = 0))
    private val ordenCambio = """{"message":"La orden cambió. Vuelve a abrirla.","code":"RECEIVE_ORDER_CHANGED"}"""

    @Before
    fun setUp() {
        // 127.0.0.1 literal: en GitHub «localhost» tiene dos direcciones y, tras una respuesta cortada, OkHttp prueba la otra.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
        every { secure.venueId } returns "venue-1"
        client = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        repo = InventoryRepository(secure, client, purchaseOrderDao, mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    private fun recepcion() = server.takeRequest(2, TimeUnit.SECONDS)!!.also {
        assertTrue(it.path!!.endsWith("/purchase-orders/po-1/receive"))
    }

    private fun lista() = server.takeRequest(2, TimeUnit.SECONDS)!!.also { assertTrue(it.path!!.endsWith("/purchase-orders")) }

    private fun error(code: Int, cuerpo: String) = MockResponse().setResponseCode(code).setBody(cuerpo)

    private fun orden(recibido: Int) =
        """{"id":"po-1","venueId":"venue-1","supplierName":"Proveedor","status":"${if (recibido > 0) "PARTIAL" else "SENT"}",""" +
            """"createdAt":"2026-12-04","createdByName":"","items":[{"id":"item-1","quantityOrdered":10,"quantityReceived":$recibido}]}"""

    private fun listaCon(recibido: Int) = MockResponse().setBody("""{"success":true,"data":[${orden(recibido)}]}""")

    private fun ordenSola(recibido: Int) = MockResponse().setBody("""{"success":true,"data":${orden(recibido)}}""")

    private fun laOrden() = server.takeRequest(2, TimeUnit.SECONDS)!!.also { assertTrue(it.path!!.endsWith("/purchase-orders/po-1")) }

    @Test
    fun `D1 el cuerpo lleva lo que vio y un numero nuevo en cada toque`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        server.enqueue(listaCon(2))
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        val primera = recepcion()
        assertEquals(
            """{"items":[{"purchaseOrderItemId":"item-1","receivedQuantity":2,"quantityReceivedBefore":0}]}""",
            primera.body.readUtf8(),
        )
        lista()

        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        server.enqueue(listaCon(4))
        repo.receivePurchaseOrder("po-1", listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2, quantityReceivedBefore = 2)))
        assertNotEquals(primera.getHeader("Idempotency-Key"), recepcion().getHeader("Idempotency-Key"))
    }

    @Test
    fun `D1 sin respuesta no guarda nada, relee la orden y dice que no se supo`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(listaCon(2)) // la copia sí entró: la lista lo enseña
        server.enqueue(ordenSola(2))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()
        lista()
        laOrden()

        assertTrue(r.exceptionOrNull() is RecepcionYaResuelta)
        assertEquals(NO_SUPIMOS_SI_SE_GUARDO, r.exceptionOrNull()!!.message)
        assertEquals(2.0, repo.purchaseOrders.value.single().items.single().receivedQuantity, 0.0)
    }

    @Test
    fun `D1 recapturar lo que ya entro choca con La orden cambio`() = runBlocking {
        // Quien vio «Ya recibidos: 0» vuelve a mandar las 2 cajas que ya entraron: el SERVIDOR (que tiene 2) contesta 409 sin escribir.
        server.enqueue(error(409, ordenCambio))
        server.enqueue(listaCon(2))
        server.enqueue(ordenSola(2))
        val r = repo.receivePurchaseOrder("po-1", dos)
        assertTrue(recepcion().body.readUtf8().contains(""""quantityReceivedBefore":0"""))

        assertEquals(LA_ORDEN_CAMBIO, r.exceptionOrNull()!!.message)
        assertEquals(2.0, repo.purchaseOrders.value.single().items.single().receivedQuantity, 0.0)
    }

    @Test
    fun `una pagina que no es del servidor o un 5xx o un 200 sin success no dan por recibido`() = runBlocking {
        for (respuesta in listOf(
            MockResponse().setBody("<html>Mantenimiento</html>"),
            MockResponse().setResponseCode(503).setBody("""{"message":"caido"}"""),
            MockResponse().setBody("""{"success":false,"message":"Mantenimiento"}"""),
        )) {
            server.enqueue(respuesta)
            server.enqueue(listaCon(0))
            server.enqueue(ordenSola(0))
            val r = repo.receivePurchaseOrder("po-1", dos)
            recepcion()
            lista()
            laOrden()
            assertEquals(NO_SUPIMOS_SI_SE_GUARDO, r.exceptionOrNull()!!.message)
        }
    }

    @Test
    fun `un rechazo del servidor deja la hoja con el motivo y no relee`() = runBlocking {
        server.enqueue(error(400, """{"message":"La cantidad excede lo pedido"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertFalse(r.exceptionOrNull() is RecepcionYaResuelta)
        assertEquals("La cantidad excede lo pedido", r.exceptionOrNull()!!.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `P1 la orden del acuse queda en la lista aunque la recarga falle`() = runBlocking {
        server.enqueue(listaCon(0))
        repo.fetchPurchaseOrders()
        lista()

        server.enqueue(MockResponse().setBody("""{"success":true,"data":${orden(2)}}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        recepcion()

        assertEquals(2.0, repo.purchaseOrders.value.single().items.single().receivedQuantity, 0.0)
    }

    @Test
    fun `D1 sin red la recarga no se queda colgada en la copia del aparato`() = runBlocking {
        // Room nunca termina su Flow: leerlo con collect dejaba «Enviando...» girando para siempre.
        every { purchaseOrderDao.getByVenue(any()) } returns flow<List<PurchaseOrderEntity>> {
            emit(emptyList())
            awaitCancellation()
        }
        for ((respuesta, aviso) in listOf(error(409, ordenCambio) to LA_ORDEN_CAMBIO_SIN_RECARGA, error(503, "{}") to NO_SUPIMOS_SIN_RECARGA)) {
            server.enqueue(respuesta)
            // Corta la lectura de la lista ya enviada (en la conexión reusada, DISCONNECT_AT_START contestaría un 200 vacío).
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

            val inicio = System.nanoTime()
            val r = withTimeoutOrNull(5_000) { repo.receivePurchaseOrder("po-1", dos) }
            assertTrue("tardó ${(System.nanoTime() - inicio) / 1_000_000} ms", System.nanoTime() - inicio < 2_000_000_000L)
            // La lista no se recargó: el aviso no manda a abrir la orden vieja, dice que la actualice.
            assertEquals(aviso, r!!.exceptionOrNull()!!.message)
            recepcion()
            lista()
            laOrden()
        }
    }

    @Test
    fun `r16 si falla la lista igual se relee la orden y queda para abrirla`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(error(500, "{}"))
        server.enqueue(ordenSola(2))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()
        lista()
        laOrden()

        assertEquals(NO_SUPIMOS_SI_SE_GUARDO, r.exceptionOrNull()!!.message)
        assertEquals(2.0, repo.purchaseOrders.value.first { it.id == "po-1" }.items.single().receivedQuantity, 0.0)
    }

    @Test
    fun `r14 la orden fuera de la pagina 1 se relee sola y queda en la lista para abrirla`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0).replace("po-1", "po-otra")}]}"""))
        server.enqueue(ordenSola(2))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()
        lista()
        laOrden()

        assertEquals(NO_SUPIMOS_SI_SE_GUARDO, r.exceptionOrNull()!!.message)
        assertEquals(2.0, repo.purchaseOrders.value.first { it.id == "po-1" }.items.single().receivedQuantity, 0.0)
    }

    @Test
    fun `r14 una lista o una orden sin success no cuentan como recargadas`() = runBlocking {
        for (laOrdenDice in listOf("{}", """{"success":false}""", """{"success":true,"data":${orden(2).replace("po-1", "po-otra")}}""")) {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setBody(laOrdenDice))
            val r = repo.receivePurchaseOrder("po-1", dos)
            recepcion()
            lista()
            laOrden()
            assertEquals(laOrdenDice, NO_SUPIMOS_SIN_RECARGA, r.exceptionOrNull()!!.message)
        }
    }

    @Test
    fun `r14 un renglon Danado o No se tramitara sin mercancia no se ofrece al recibir`() {
        val renglon = { estado: String?, recibido: Int ->
            com.avoqado.pos.inventory.data.model.PurchaseOrderItem(id = "i", receivedQuantity = recibido.toDouble(), orderedQuantity = 10.0, receiveStatus = estado)
        }
        assertTrue(renglon("DAMAGED", 0).cerradoSinMercancia)
        assertTrue(renglon("NOT_PROCESSED", 0).cerradoSinMercancia)
        assertFalse(renglon("DAMAGED", 4).cerradoSinMercancia) // la mitad que falta sí se recibe, como en el panel
        assertFalse(renglon("PENDING", 0).cerradoSinMercancia)
        assertFalse(renglon(null, 0).cerradoSinMercancia) // un SERVIDOR viejo no lo manda: como antes
    }

    // hz:b269897f:D1, founder 8-dic «A»: el SERVIDOR pregunta «¿Son otras?» si la misma cantidad entró hace minutos.
    private val repetida = """{"message":"¿Son otras?","code":"RECEIVE_LOOKS_REPEATED","details":{"repetidos":[""" +
        """{"itemId":"item-1","nombre":"Harina","cantidad":2,"unidad":"KILOGRAM","recibidoEn":"2026-12-08T10:00:00.000Z","por":"Ana López"}]}}"""

    @Test
    fun `D1 la misma cantidad otra vez pregunta Son otras, con quien y cuando, de inmediato y sin releer la orden`() = runBlocking {
        server.enqueue(error(409, repetida))
        val antes = server.requestCount
        // La captura manda «vi 2»: sólo así el SERVIDOR puede preguntar (Codex r21 #4).
        val r = repo.receivePurchaseOrder("po-1", dos.map { it.copy(quantityReceivedBefore = 2) })
        // Una sola petición, el envío: la pregunta no espera a la lista ni a la orden (Codex r20 #2).
        assertEquals(1, server.requestCount - antes)
        assertTrue(r.exceptionOrNull() is RecepcionRepetida)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("ya se registraron 2 kg de Harina, por Ana López."))
        assertFalse(recepcion().body.readUtf8().contains("confirmarRepetida"))
    }

    @Test
    fun `D1 Si llegaron otras manda la confirmacion`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        server.enqueue(listaCon(4))
        // Como la manda la hoja: con lo que se vio en el renglón («vi 2») Y la confirmación (Codex r22 #3).
        assertTrue(repo.receivePurchaseOrder("po-1", dos.map { it.copy(quantityReceivedBefore = 2) }, confirmarRepetida = true).isSuccess)
        val cuerpo = recepcion().body.readUtf8()
        assertTrue(cuerpo, cuerpo.contains(""""quantityReceivedBefore":2"""))
        assertTrue(cuerpo, cuerpo.endsWith(""","confirmarRepetida":true}"""))
    }

    @Test
    fun `D1 el texto dice hace cuantos minutos`() {
        val t = com.avoqado.pos.inventory.data.textoDeRepetida(
            org.json.JSONObject(repetida),
            ahoraMs = java.time.Instant.parse("2026-12-08T10:03:10Z").toEpochMilli(),
        )
        assertEquals("Hace 3 min ya se registraron 2 kg de Harina, por Ana López.", t)
    }

    @Test
    fun `D1 traslados - la unidad sale como en la captura, también caja y galón (Codex r4 #5)`() {
        val t = com.avoqado.pos.inventory.data.textoDeRepetida(
            org.json.JSONObject(
                """{"details":{"repetidos":[{"nombre":"Vasos","cantidad":2,"unidad":"BOX","recibidoEn":"2026-12-08T10:00:00Z"},""" +
                    """{"nombre":"Aceite","cantidad":1,"unidad":"GALLON","recibidoEn":"2026-12-08T10:00:00Z"}]}}""",
            ),
            ahoraMs = java.time.Instant.parse("2026-12-08T10:03:10Z").toEpochMilli(),
        )
        assertEquals("Hace 3 min ya se registraron 2 caja de Vasos.\nHace 3 min ya se registró 1 gal de Aceite.", t)
    }

    @Test
    fun `r22 con muchos renglones repetidos el texto los nombra a todos, uno por linea`() {
        val uno = { n: Int -> """{"itemId":"i$n","nombre":"Insumo $n","cantidad":1,"recibidoEn":"2026-12-08T10:00:00.000Z"}""" }
        val t = com.avoqado.pos.inventory.data.textoDeRepetida(
            org.json.JSONObject("""{"details":{"repetidos":[${(1..5).joinToString(",") { uno(it) }}]}}"""),
            ahoraMs = java.time.Instant.parse("2026-12-08T10:03:10Z").toEpochMilli(),
        )
        assertEquals((1..5).map { "Hace 3 min ya se registró 1 de Insumo $it." }, t.lines())
    }
}
