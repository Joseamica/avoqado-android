package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.inventory.data.DesenlaceDeAlta
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:99a60f18:D1: la tablet manda la orden con su llave (`operationId`). «Reintentar» manda EL MISMO texto: si la primera sí entró, el
 * SERVIDOR devuelve la misma orden en vez de crear otra. Lo que no salió del aparato se dice distinto de lo que salió sin respuesta.
 */
class InventoryRepositoryAltaDeOrdenTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val purchaseOrderDao = mockk<PurchaseOrderDao>(relaxed = true)
    private val secure = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()

    private val cuerpo =
        """{"operationId":"7d0c1c8e-0f6b-4d38-9a43-2f1c4b9e0a11","supplierId":"clproveedor00000000000001","orderDate":"2026-12-09T18:00:00Z",""" +
            """"items":[{"rawMaterialId":"clinsumo000000000000000001","quantity":6,"unitCost":12.5,"unit":"KILOGRAM","ivaCompra":"IVA_0"}]}"""

    private val creada =
        """{"success":true,"data":{"id":"po-1","venueId":"venue-1","orderNumber":"OC-007","supplierName":"Proveedor","status":"DRAFT",""" +
            """"createdAt":"2026-12-09T18:00:00.000Z","createdByName":"","subtotal":7500,"taxAmount":0,"total":7500,""" +
            """"items":[{"id":"i-1","rawMaterialId":"clinsumo000000000000000001","quantityOrdered":6,"quantityReceived":0,"unitCost":12.5,""" +
            """"unit":"KILOGRAM","itemKind":"RAW_MATERIAL","ivaCompra":"IVA_0","total":7500}]}}"""

    @Before
    fun setUp() {
        // 127.0.0.1 literal: en GitHub «localhost» tiene dos direcciones y, tras una respuesta cortada, OkHttp prueba la otra.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
        every { secure.venueId } returns "venue-1"
        every { secure.selloYAccess() } returns (5L to "token")
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(secure))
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

    @Test
    fun `201 da la orden con sus renglones y el cuerpo sale tal cual se armo`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody(creada))

        val r = repo.crearOrden(cuerpo, sello = 5L)

        val orden = (r as DesenlaceDeAlta.Creada).orden
        assertEquals("OC-007", orden.orderNumber)
        assertEquals(6.0, orden.items.single().orderedQuantity, 0.0)
        val enviada = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertTrue(enviada.path!!.endsWith("/mobile/venues/venue-1/purchase-orders"))
        assertEquals(cuerpo, enviada.body.readUtf8())
    }

    @Test
    fun `crearOrden no toca la copia local - la guarda quien llama`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody(creada))

        repo.crearOrden(cuerpo, sello = 5L)

        coVerify(exactly = 0) { purchaseOrderDao.insert(any()) }
        coVerify(exactly = 0) { purchaseOrderDao.insertAll(any()) }
    }

    @Test
    fun `respuesta cortada queda en duda`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

        assertEquals(DesenlaceDeAlta.EnDuda, repo.crearOrden(cuerpo, sello = 5L))
    }

    @Test
    fun `un 5xx o un 2xx que no es del SERVIDOR quedan en duda`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad gateway</html>"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        assertEquals(DesenlaceDeAlta.EnDuda, repo.crearOrden(cuerpo, sello = 5L))
        assertEquals(DesenlaceDeAlta.EnDuda, repo.crearOrden(cuerpo, sello = 5L))
    }

    @Test
    fun `un 400 con su texto es rechazo con ese texto`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"success":false,"message":"Unidad PIECE no cuadra: el artículo se lleva en KILOGRAM (Queso)"}"""))

        val r = repo.crearOrden(cuerpo, sello = 5L)

        assertEquals(DesenlaceDeAlta.Rechazada("Unidad PIECE no cuadra: el artículo se lleva en KILOGRAM (Queso)"), r)
    }

    @Test
    fun `un 403 se queda en la puerta - no dice nada de un intento anterior`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"message":"No tienes permiso para esta acción."}"""))

        assertEquals(DesenlaceDeAlta.Rechazada("No tienes permiso para esta acción.", enLaPuerta = true), repo.crearOrden(cuerpo, sello = 5L))
    }

    @Test
    fun `con el SERVIDOR apagado la peticion no salio`() = runBlocking {
        server.shutdown()

        assertEquals(DesenlaceDeAlta.NoSalio, repo.crearOrden(cuerpo, sello = 5L))
    }

    @Test
    fun `si entro otra persona no sale ninguna peticion`() = runBlocking {
        assertEquals(DesenlaceDeAlta.NoSalio, repo.crearOrden(cuerpo, sello = 4L))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `costosSugeridos parte 150 articulos en dos consultas de 100 y 50`() = runBlocking {
        fun respuesta(ids: List<String>) = MockResponse().setBody(
            """{"success":true,"data":[${ids.joinToString(",") { """{"id":"$it","tipo":"RAW_MATERIAL","nombre":"x","ivaCompra":"IVA_16","comprable":true}""" }}]}""",
        )
        val ids = (1..150).map { "id$it" }
        server.enqueue(respuesta(ids.take(100)))
        server.enqueue(respuesta(ids.drop(100)))

        val r = repo.costosSugeridos("clproveedor00000000000001", ids).getOrThrow()

        assertEquals(150, r.size)
        val primera = server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!
        val segunda = server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!
        assertTrue(primera.encodedPath.endsWith("/purchase-orders/costos-sugeridos"))
        assertEquals(100, primera.queryParameter("ids")!!.split(",").size)
        assertEquals(50, segunda.queryParameter("ids")!!.split(",").size)
        assertEquals("clproveedor00000000000001", primera.queryParameter("supplierId"))
    }
}
