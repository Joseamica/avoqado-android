package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.buildOrderItemRequests
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ca384958:D14 (y Codex r5 #2 de D8/D9): al crear la venta, sólo un 4xx que contestó NUESTRO SERVIDOR es un «no» sobre la venta
 * (`ServerException.rechazoDeLaApi`). El SERVIDOR pone `X-Correlation-ID` en cada respuesta (medido el 5-dic en local y en
 * producción, detrás de Cloudflare y Render). Un 408/429, una página de un intermediario o un JSON sin esa marca no dicen nada de
 * la venta: la orden pudo crearse con la respuesta perdida, y quien cobra conserva la llave para que el reintento la deduplique.
 */
class CreacionCon4xxDelCaminoTest {

    private val playera = CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Playera", unitPrice = 10000)
    private val pedido = CreateOrderRequest(
        items = buildOrderItemRequests(listOf(playera)), subtotal = 10000, total = 10000, paymentMethod = "CASH",
    )

    private fun rechazo(vararg respuestas: MockResponse): OrderRepository.ServerException = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "venue-A"
            every { storage.accessToken } returns "token-QA"
            val repository = OrderRepository(storage, OkHttpClient()).apply {
                baseUrl = server.url("/api/v1").toString().trimEnd('/')
            }
            respuestas.forEach(server::enqueue)
            val error = repository.createOrder(pedido, "staff-A", externalId = "venta-A").exceptionOrNull()
            error as? OrderRepository.ServerException ?: throw AssertionError("se esperaba ServerException, llegó $error")
        } finally { server.shutdown() }
    }

    private fun json(code: Int, cuerpo: String, delServidor: Boolean) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json; charset=utf-8")
        .apply { if (delServidor) setHeader("X-Correlation-ID", "c0rr3l4c10n") }
        .setBody(cuerpo)

    @Test
    fun `un rechazo de NUESTRA API (JSON con X-Correlation-ID) es un no sobre la venta`() {
        val e = rechazo(json(400, """{"message":"Producto inválido"}""", delServidor = true))
        assertEquals(400, e.code)
        assertTrue(e.rechazoDeLaApi)
        assertEquals("Producto inválido", e.message)
    }

    @Test
    fun `408 y 429 son transitorios aunque traigan la marca del servidor`() {
        // OkHttp repite solo un 408 una vez (misma llave, sin daño): el intermediario contesta 408 las dos.
        val timeout = { json(408, """{"message":"Request Timeout"}""", delServidor = true) }
        assertFalse(rechazo(timeout(), timeout()).rechazoDeLaApi)
        assertFalse(rechazo(json(429, """{"message":"Too many requests"}""", delServidor = true)).rechazoDeLaApi)
    }

    @Test
    fun `un 404 en JSON de un intermediario (sin X-Correlation-ID) no es un no de la API - Codex r5 #2`() {
        val e = rechazo(json(404, """{"error":"not_found","status":404}""", delServidor = false))
        assertEquals(404, e.code)
        assertFalse(e.rechazoDeLaApi)
    }

    @Test
    fun `una pagina HTML de un proxy o portal no es un no de la API`() {
        val e = rechazo(MockResponse().setResponseCode(403).setHeader("Content-Type", "text/html").setBody("<html>Bloqueado</html>"))
        assertFalse(e.rechazoDeLaApi)
    }

    @Test
    fun `un tunel de ngrok caido no es un no de la API`() {
        val e = rechazo(json(404, """{"message":"Tunnel not found"}""", delServidor = false).setHeader("ngrok-error-code", "ERR_NGROK_3200"))
        assertFalse(e.rechazoDeLaApi)
    }

    @Test
    fun `el 409 sintetico tras un 201 sin la cortesia confirmada no es un no - la orden SI existe`() {
        val cortesia = playera.copy(isCortesia = true, cortesiaReason = "Invitación de la casa")
        val conCortesia = CreateOrderRequest(items = buildOrderItemRequests(listOf(cortesia)), subtotal = 10000, total = 0, paymentMethod = "CASH")
        val e = runBlocking {
            val server = MockWebServer().apply { start() }
            try {
                val storage = mockk<SecureStorage>(relaxed = true)
                every { storage.venueId } returns "venue-A"
                every { storage.accessToken } returns "token-QA"
                val repository = OrderRepository(storage, OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }
                // Un servidor viejo: crea la orden (201) pero no guarda la cortesía.
                server.enqueue(MockResponse().setResponseCode(201).setHeader("X-Correlation-ID", "c").setBody("""{"success":true,"data":{"id":"orden-A","total":100}}"""))
                repository.createOrder(conCortesia, "staff-A", externalId = "venta-A").exceptionOrNull() as OrderRepository.ServerException
            } finally { server.shutdown() }
        }
        assertEquals(409, e.code)
        assertFalse("la orden A ya existe: la llave se conserva para no crear otra", e.rechazoDeLaApi)
    }

    @Test
    fun `401 y 403 con la marca no son un no sobre la venta - la ruta los contesta antes de buscar la llave (Codex r1 #1)`() {
        assertFalse(rechazo(json(403, """{"message":"No tienes permiso"}""", delServidor = true)).rechazoDeLaApi)
        assertFalse(rechazo(json(401, """{"message":"Sesión vencida"}""", delServidor = true)).rechazoDeLaApi)
    }

    @Test
    fun `la llave ya era de una orden CANCELADA - es un no y el siguiente intento estrena llave (Codex r1 #2)`() {
        for (estado in listOf("CANCELLED", "DELETED")) {
            val e = rechazo(
                MockResponse().setResponseCode(201).setHeader("Content-Type", "application/json").setHeader("X-Correlation-ID", "c")
                    .setBody("""{"success":true,"order":{"id":"orden-A","total":100,"status":"$estado"}}"""),
            )
            assertEquals(409, e.code)
            assertTrue("$estado: la orden A no se cobra; la llave se estrena", e.rechazoDeLaApi)
            assertEquals(OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE, e.message)
        }
    }

    @Test
    fun `regresion - la orden de la llave sigue abierta y se devuelve como hoy`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "venue-A"
            every { storage.accessToken } returns "token-QA"
            val repository = OrderRepository(storage, OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }
            server.enqueue(MockResponse().setResponseCode(201).setHeader("X-Correlation-ID", "c")
                .setBody("""{"success":true,"order":{"id":"orden-A","total":100,"status":"PENDING"}}"""))
            assertEquals("orden-A", repository.createOrder(pedido, "staff-A", externalId = "venta-A").getOrThrow().data?.id)
        } finally { server.shutdown() }
    }
}
