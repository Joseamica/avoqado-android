package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.cantidadLegible
import com.avoqado.pos.inventory.data.model.renglonConDecimales
import com.avoqado.pos.inventory.presentation.purchaseorders.capturaDe
import com.avoqado.pos.inventory.presentation.purchaseorders.porRecibir
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:8a5afd58:D2 — una sola orden de 1.5 kg dejaba la lista en «Sin órdenes de compra»: la tablet leía las cantidades como
 * enteros y el «1.5» tumbaba la lista entera. Ahora se leen con decimales, y si la carga falla la pantalla lo dice.
 */
class OrdenesDeCompraConDecimalesTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val secure = mockk<SecureStorage>(relaxed = true)
    private val dao = mockk<PurchaseOrderDao>(relaxed = true)

    @Before
    fun setUp() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
        every { secure.venueId } returns "venue-1"
        val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        repo = InventoryRepository(secure, client, dao, mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    private fun orden(id: String, pedido: String) =
        """{"id":"$id","venueId":"venue-1","supplierName":"Proveedor","status":"SENT","createdAt":"2026-12-09",""" +
            """"createdByName":"","items":[{"id":"$id-1","quantityOrdered":$pedido,"quantityReceived":0}]}"""

    @Test
    fun `D2 una orden de 1_5 kg no vacia la lista`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden("po-1", "10")},${orden("po-2", "1.5")}]}"""))
        assertTrue(repo.fetchPurchaseOrders().isSuccess)
        val ordenes = repo.purchaseOrders.value
        assertEquals(2, ordenes.size)
        assertEquals(1.5, ordenes.first { it.id == "po-2" }.items.single().orderedQuantity, 0.0)
        assertFalse(repo.purchaseOrdersLoadFailed.value)
    }

    @Test
    fun `D2 si la carga falla queda marcado y se limpia al cargar bien`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        assertTrue(repo.fetchPurchaseOrders().isFailure)
        assertTrue(repo.purchaseOrdersLoadFailed.value)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}"""))
        assertTrue(repo.fetchPurchaseOrders().isSuccess)
        assertFalse(repo.purchaseOrdersLoadFailed.value)
    }

    @Test
    fun `D2 un renglon con decimales no se captura en la tablet`() {
        val kilos = PurchaseOrderItem(id = "a", orderedQuantity = 1.5, receivedQuantity = 0.0)
        val piezas = PurchaseOrderItem(id = "b", orderedQuantity = 10.0, receivedQuantity = 4.0)
        assertTrue(renglonConDecimales(kilos))
        assertFalse(renglonConDecimales(piezas))
        assertEquals(0, porRecibir(kilos))
        assertEquals(6, porRecibir(piezas))
        // Aunque alguien teclee en el renglón de kilos, no viaja; el de piezas sí, topado a lo que falta.
        val envio = capturaDe(listOf(kilos, piezas), mapOf("a" to "2", "b" to "99"))
        assertEquals(listOf("b"), envio.map { it.purchaseOrderItemId })
        assertEquals(6, envio.single().receivedQuantity)
        assertEquals(4, envio.single().quantityReceivedBefore)
    }

    @Test
    fun `D2 las cantidades se leen como las escribe una persona`() {
        assertEquals("1.5", cantidadLegible(1.5))
        assertEquals("10", cantidadLegible(10.0))
        assertEquals("1.125", cantidadLegible(1.125))
        assertEquals("0", cantidadLegible(0.0))
    }

    @Test
    fun `D2 un 503 con la lista vacia ensena lo guardado y marca el fallo`() = runBlocking {
        every { dao.getByVenue("venue-1") } returns flowOf(
            listOf(
                PurchaseOrderEntity(
                    id = "po-9", venueId = "venue-1", supplierName = "Guardado", status = "SENT",
                    itemsJson = """[{"id":"i","quantityOrdered":1.5,"quantityReceived":0}]""",
                    createdAt = "2026-12-09", createdByName = "",
                ),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        assertTrue(repo.fetchPurchaseOrders().isFailure)
        assertEquals(listOf("po-9"), repo.purchaseOrders.value.map { it.id })
        assertEquals(1.5, repo.purchaseOrders.value.single().items.single().orderedQuantity, 0.0)
        assertTrue(repo.purchaseOrdersLoadFailed.value)
    }

    @Test
    fun `D2 cancelar la carga no prende el aviso`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}""").setHeadersDelay(3, TimeUnit.SECONDS))
        val carga = launch(Dispatchers.Default) { repo.fetchPurchaseOrders() }
        // El GET ya salió; al cancelar, termina con el tiempo agotado (1 s) y aun así no es un fallo (Codex D2 r2 #3).
        server.takeRequest(2, TimeUnit.SECONDS)!!
        carga.cancel()
        carga.join()
        assertFalse(repo.purchaseOrdersLoadFailed.value)
    }

    @Test
    fun `D2 un fallo viejo que llega despues de una carga buena no prende el aviso`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden("po-1", "1.5")}]}"""))
        val vieja = launch(Dispatchers.Default) { repo.fetchPurchaseOrders() }
        server.takeRequest(2, TimeUnit.SECONDS)!!
        assertTrue(repo.fetchPurchaseOrders().isSuccess)
        vieja.join()
        assertFalse(repo.purchaseOrdersLoadFailed.value)
        assertEquals(listOf("po-1"), repo.purchaseOrders.value.map { it.id })
    }
}
