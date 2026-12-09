package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.inventory.data.ArticuloYaPedido
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.OrdenQueYaLoTrae
import com.avoqado.pos.inventory.data.lineasDeYaPedido
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:77bc0e80:D54 — «Ya pedido» en la hoja «Nueva orden de compra»: bajo cada artículo que ya viene en otra orden abierta de la
 * sucursal sale su cantidad pendiente, el folio y el estado de esa orden. Sólo avisa: si la consulta falla, no sale nada.
 */
class YaPedidoTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val secure = mockk<SecureStorage>(relaxed = true)

    @Before
    fun setUp() {
        // 127.0.0.1 literal: en GitHub «localhost» tiene dos direcciones y, tras una respuesta cortada, OkHttp prueba la otra.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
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

    private fun orden(id: String, folio: String, estado: String, pendiente: Double, unidad: String, presentacion: String? = null) =
        OrdenQueYaLoTrae(id = id, orderNumber = folio, status = estado, pendiente = pendiente, unit = unidad, presentationName = presentacion)

    // ---- El texto ----

    @Test
    fun `P1 la linea dice cantidad, unidad, folio y el estado guardado de la orden, sin afirmar que ya salio`() {
        val pedido = ArticuloYaPedido(productId = "p1", totalDeOrdenes = 1, ordenes = listOf(orden("o1", "OC-12", "SENT", 30.0, "KILOGRAM")))
        assertEquals(listOf("Ya pedido: 30 kg en la orden OC-12 · Enviada al proveedor"), lineasDeYaPedido(pedido))
    }

    @Test
    fun `P1 cada unidad o presentacion va en su linea y nunca se suman`() {
        val pedido = ArticuloYaPedido(
            productId = "p1",
            totalDeOrdenes = 2,
            ordenes = listOf(
                orden("o1", "OC-12", "DRAFT", 2.0, "UNIT", "Caja de 12"),
                orden("o1", "OC-12", "DRAFT", 1.5, "KILOGRAM"),
                orden("o2", "OC-13", "PARTIAL", 4.0, "UNIT"),
            ),
        )
        assertEquals(
            listOf(
                "Ya pedido: 2 Caja de 12 en la orden OC-12 · Borrador",
                "Ya pedido: 1.5 kg en la orden OC-12 · Borrador",
                "Ya pedido: 4 pza en la orden OC-13 · Recibida en parte",
            ),
            lineasDeYaPedido(pedido),
        )
    }

    @Test
    fun `P2 si hay mas ordenes de las que llegaron, lo dice con su numero`() {
        val tres = listOf(orden("o1", "OC-1", "SENT", 1.0, "UNIT"), orden("o2", "OC-2", "SENT", 1.0, "UNIT"), orden("o3", "OC-3", "SENT", 1.0, "UNIT"))
        assertEquals("y 1 orden abierta más", lineasDeYaPedido(ArticuloYaPedido(productId = "p1", totalDeOrdenes = 4, ordenes = tres)).last())
        assertEquals("y 4 órdenes abiertas más", lineasDeYaPedido(ArticuloYaPedido(productId = "p1", totalDeOrdenes = 7, ordenes = tres)).last())
        assertEquals(3, lineasDeYaPedido(ArticuloYaPedido(productId = "p1", totalDeOrdenes = 3, ordenes = tres)).size)
    }

    @Test
    fun `P2 un estado o una unidad que la app no conoce sale tal cual, sin tronar`() {
        val pedido = ArticuloYaPedido(productId = "p1", totalDeOrdenes = 1, ordenes = listOf(orden("o1", "OC-9", "ALGO_NUEVO", 0.25, "BARREL")))
        assertEquals(listOf("Ya pedido: 0.25 BARREL en la orden OC-9 · ALGO_NUEVO"), lineasDeYaPedido(pedido))
    }

    // ---- La consulta ----

    @Test
    fun `P1 pregunta por los articulos de la hoja en una sola llamada de fondo y lee la respuesta`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"success":true,"data":[{"rawMaterialId":null,"productId":"p1","totalDeOrdenes":1,"algoNuevo":true,
                   "ordenes":[{"id":"o1","orderNumber":"OC-12","status":"SENT","pendiente":30,"unit":"KILOGRAM","presentationName":null}]}]}""",
            ),
        )

        val r = repo.fetchYaPedido(listOf("p1", "p2", "p1", " "))

        val pedido = r.getOrThrow().single()
        assertEquals("p1", pedido.productId)
        assertEquals(30.0, pedido.ordenes.single().pendiente, 0.0)
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", req.method)
        assertTrue(req.requestUrl!!.encodedPath.endsWith("/mobile/venues/venue-1/purchase-orders/on-order"))
        assertEquals("p1,p2", req.requestUrl!!.queryParameter("productIds"))
        // De fondo: un 403 no abre el diálogo de permisos encima de la hoja.
        assertNotNull(req.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `P2 sin articulos no toca la red`() = runBlocking {
        assertTrue(repo.fetchYaPedido(emptyList()).getOrThrow().isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `P2 mas de cien articulos se preguntan por lotes de cien`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[{"productId":"p0","totalDeOrdenes":1,"ordenes":[]}]}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[{"productId":"p100","totalDeOrdenes":1,"ordenes":[]}]}"""))

        val r = repo.fetchYaPedido((0..100).map { "p$it" })

        assertEquals(listOf("p0", "p100"), r.getOrThrow().map { it.productId })
        assertEquals(100, server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("productIds")!!.split(",").size)
        assertEquals("p100", server.takeRequest(2, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("productIds"))
    }

    @Test
    fun `P1 sin permiso, con el servidor caido o sin red la consulta falla y quien llama no ensena nada`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Sin permiso"}"""))
        assertTrue(repo.fetchYaPedido(listOf("p1")).isFailure)

        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        assertTrue(repo.fetchYaPedido(listOf("p1")).isFailure)

        server.enqueue(MockResponse().setBody("esto no es json"))
        assertTrue(repo.fetchYaPedido(listOf("p1")).isFailure)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(repo.fetchYaPedido(listOf("p1")).isFailure)
    }

    @Test
    fun `P2 sin sucursal activa falla sin tocar la red`() = runBlocking {
        every { secure.venueId } returns null
        assertTrue(repo.fetchYaPedido(listOf("p1")).isFailure)
        assertEquals(0, server.requestCount)
    }
}
