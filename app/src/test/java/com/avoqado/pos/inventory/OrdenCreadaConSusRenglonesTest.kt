package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import com.avoqado.pos.inventory.data.CreatePOItemRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:eec8fb74:D1 — la orden de compra recién creada se guardaba en la copia de la tablet SIN renglones y la lista se pedía
 * enseguida; si esa carga fallaba (red que se cae en ese segundo, 503), la copia decía «0 artículos». Ahora se guarda con lo que
 * contesta el SERVIDOR al crearla.
 */
class OrdenCreadaConSusRenglonesTest {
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

    private val ordenCreada =
        """{"success":true,"data":{"id":"po-1","venueId":"venue-1","supplierName":"Proveedor","status":"DRAFT",""" +
            """"createdAt":"2026-12-15","createdByName":"","notes":"Para el lunes","items":[""" +
            """{"id":"po-1-1","quantityOrdered":10,"quantityReceived":0},""" +
            """{"id":"po-1-2","quantityOrdered":1.5,"quantityReceived":0}]}}"""

    private val pedido = listOf(
        CreatePOItemRequest(productId = "rm-1", productName = "Harina", orderedQuantity = 10, unitCost = 5.0),
        CreatePOItemRequest(productId = "rm-2", productName = "Queso", orderedQuantity = 2, unitCost = 8.0),
    )

    @Test
    fun `D1 la orden creada se guarda con sus 2 renglones aunque la lista falle`() = runBlocking {
        val guardada = slot<PurchaseOrderEntity>()
        coEvery { dao.insert(capture(guardada)) } returns Unit
        // Lo que lee la tablet cuando la lista falla: lo último que se guardó en su copia.
        every { dao.getByVenue("venue-1") } answers { flowOf(listOfNotNull(if (guardada.isCaptured) guardada.captured else null)) }
        server.enqueue(MockResponse().setBody(ordenCreada))
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}")) // la recarga de la lista

        val resultado = repo.createPurchaseOrder("Proveedor", pedido, notes = "Para el lunes")

        assertTrue("crear: ${resultado.exceptionOrNull()}", resultado.isSuccess)
        assertEquals("renglones de lo creado", 2, resultado.getOrThrow().items.size)
        assertEquals(1.5, resultado.getOrThrow().items[1].orderedQuantity, 0.0)
        // Lo que queda en la copia de la tablet (lo que se ve sin red): los 2 renglones, no «0 artículos».
        assertTrue("copia guardada: ${guardada.captured.itemsJson}", guardada.captured.itemsJson!!.contains("po-1-2"))
        assertEquals("la lista cae a lo guardado", listOf("po-1"), repo.purchaseOrders.value.map { it.id })
        assertEquals("renglones en la lista", 2, repo.purchaseOrders.value.single().items.size)
    }

    @Test
    fun `D1 una respuesta sin renglones legibles sigue guardando la orden como antes`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"success":true,"data":{"id":"po-2","venueId":"venue-1","supplier":{"name":"Proveedor"},"status":"DRAFT",""" +
                    """"orderDate":"2026-12-15"}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))

        val resultado = repo.createPurchaseOrder("Proveedor", pedido)

        assertTrue(resultado.isSuccess)
        assertEquals("po-2", resultado.getOrThrow().id)
        assertEquals("Proveedor", resultado.getOrThrow().supplierName)
    }
}
