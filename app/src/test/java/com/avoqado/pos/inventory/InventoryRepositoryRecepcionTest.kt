package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionEnDuda
import com.avoqado.pos.inventory.data.RecepcionYaResuelta
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:a66e7173:D1, familia 2a v11 — «Confirmar recepcion» lleva un número de envío.
 *
 * Si la respuesta se pierde, el reintento (o la corrección) va con el MISMO número y el SERVIDOR contesta «ya entró» en vez
 * de sumar otra vez. El envío pendiente vive en el repositorio (uno por app) y sólo se borra con una respuesta definitiva.
 */
class InventoryRepositoryRecepcionTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository

    private val dos = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2))
    private val tres = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 3))

    @Before
    fun setUp() {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        val secure = mockk<SecureStorage>(relaxed = true)
        every { secure.venueId } returns "venue-1"
        val client = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        repo = InventoryRepository(secure, client, mockk(relaxed = true), mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    private fun recepcion() = server.takeRequest(2, TimeUnit.SECONDS)!!.also {
        assertTrue(it.path!!.endsWith("/purchase-orders/po-1/receive"))
    }

    /** Tras un 200 el repositorio vuelve a pedir la lista de órdenes: se le contesta lo que sea. */
    private fun listaDeOrdenes() = server.enqueue(MockResponse().setResponseCode(500))

    private fun error(code: Int, cuerpo: String) = MockResponse().setResponseCode(code).setBody(cuerpo)

    @Test
    fun `P1 el reintento tras una respuesta perdida va con el mismo numero`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val primera = repo.receivePurchaseOrder("po-1", dos)

        assertTrue(primera.exceptionOrNull() is RecepcionEnDuda)
        assertEquals(
            "No se pudo confirmar. Vuelve a tocar «Confirmar recepcion»: si ya entró, no se suma dos veces.",
            primera.exceptionOrNull()!!.message,
        )
        val llave = recepcion().getHeader("Idempotency-Key")
        assertNotNull(llave)
        assertTrue(repo.recepcionesPendientes.value.getValue("po-1").enDuda)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)

        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
        assertNull(repo.recepcionesPendientes.value["po-1"])
    }

    @Test
    fun `sin duda un rechazo del servidor se porta como hoy y suelta el numero`() = runBlocking {
        server.enqueue(error(400, """{"message":"No se puede recibir 2 KILOGRAM de \"Harina\": excede la cantidad ordenada"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)

        assertTrue(r.exceptionOrNull()!!.message!!.startsWith("No se puede recibir 2"))
        val llave = recepcion().getHeader("Idempotency-Key")
        assertNull(repo.recepcionesPendientes.value["po-1"])

        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", dos)
        assertNotEquals(llave, recepcion().getHeader("Idempotency-Key"))
    }

    @Test
    fun `P1 con la duda abierta un 403 conserva el numero para otra sesion o el PIN`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val llave = recepcion().getHeader("Idempotency-Key")

        server.enqueue(error(403, """{"error":"Forbidden","message":"Permiso requerido"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertEquals("Permiso requerido", r.exceptionOrNull()!!.message)
        assertEquals(llave, repo.recepcionesPendientes.value.getValue("po-1").llave)
    }

    @Test
    fun `una respuesta sin el cuerpo del servidor pone en duda`() = runBlocking {
        server.enqueue(error(403, "<html>Cloudflare</html>"))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionesPendientes.value.getValue("po-1").enDuda)
    }

    @Test
    fun `P1 el 409 RECEIVE_KEY_REUSED suelta el numero aunque haya duda y ensena el texto del servidor`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        server.enqueue(
            error(409, """{"message":"Ese envío ya había entrado con otras cantidades. Revisa «Ya recibidos».","code":"RECEIVE_KEY_REUSED"}"""),
        )
        listaDeOrdenes()
        val r = repo.receivePurchaseOrder("po-1", tres)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionYaResuelta)
        assertEquals("Ese envío ya había entrado con otras cantidades. Revisa «Ya recibidos».", r.exceptionOrNull()!!.message)
        assertNull(repo.recepcionesPendientes.value["po-1"])
    }

    @Test
    fun `P1 un 200 que no es del servidor no da por recibido y conserva el numero`() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>Mantenimiento</html>"))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionesPendientes.value.getValue("po-1").enDuda)
    }

    @Test
    fun `un 200 con success false no da por recibido`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":false,"message":"Mantenimiento"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
    }

    @Test
    fun `P1 con la duda abierta un rechazo del servidor conserva el numero`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val llave = recepcion().getHeader("Idempotency-Key")

        server.enqueue(error(400, """{"message":"No se puede recibir stock en estado CANCELLED"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)

        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
        assertEquals("No se puede recibir stock en estado CANCELLED", r.exceptionOrNull()!!.message)
        assertEquals(llave, repo.recepcionesPendientes.value.getValue("po-1").llave)
    }

    @Test
    fun `P1 con un envio guardado se repite su cuerpo aunque llegue otro`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val primera = recepcion()

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", tres)
        val segunda = recepcion()

        assertEquals(primera.getHeader("Idempotency-Key"), segunda.getHeader("Idempotency-Key"))
        assertEquals(primera.body.readUtf8(), segunda.body.readUtf8())
    }

    @Test
    fun `P1 un 200 sin success true queda en duda`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"message":"Mantenimiento"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionesPendientes.value.getValue("po-1").enDuda)
    }

    private fun orden(recibido: Int) =
        """{"id":"po-1","venueId":"venue-1","supplierName":"Proveedor","status":"${if (recibido > 0) "PARTIAL" else "SENT"}",""" +
            """"createdAt":"2026-12-04","createdByName":"","items":[{"id":"item-1","quantityOrdered":10,"quantityReceived":$recibido}]}"""

    @Test
    fun `P1 la orden del acuse queda en la lista aunque la recarga falle`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}"""))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":${orden(2)}}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        recepcion()

        assertEquals(2, repo.purchaseOrders.value.single().items.single().receivedQuantity)
    }

    @Test
    fun `P1 una lista pedida antes del acuse no lo pisa`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}"""))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)

        // La lista vieja (Recibido 0) llega tarde: el despachador la sirve después del acuse.
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}""").setBodyDelay(500, TimeUnit.MILLISECONDS))
        val vieja = async(kotlinx.coroutines.Dispatchers.IO) { repo.fetchPurchaseOrders() }
        server.takeRequest(2, TimeUnit.SECONDS)
        server.enqueue(MockResponse().setBody("""{"success":true,"data":${orden(2)}}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        vieja.await()

        assertEquals(2, repo.purchaseOrders.value.single().items.single().receivedQuantity)
    }

    @Test
    fun `P1 la orden con recepcion sin confirmar sigue en la lista aunque salga de la pagina`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}"""))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}"""))
        repo.fetchPurchaseOrders()

        assertEquals("po-1", repo.purchaseOrders.value.single().id)
    }
}
