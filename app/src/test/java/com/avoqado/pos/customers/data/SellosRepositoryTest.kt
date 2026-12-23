package com.avoqado.pos.customers.data

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class SellosRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repo: SellosRepository
    private val storage = mockk<SecureStorage>(relaxed = true)
    private val vista = TarjetaDeSellos(3, 8, "Cafe", 0, "card-1", 4, true)

    @Before fun setUp() {
        // 127.0.0.1 literal: «localhost» tiene dos direcciones en GitHub y, tras un corte, el segundo envío se iba a la otra.
        server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
        every { storage.venueId } returns "venue-1"
        repo = SellosRepository(storage, OkHttpClient.Builder().retryOnConnectionFailure(false).build())
        repo.baseUrl = server.url("/api/v1").newBuilder().host("127.0.0.1").build().toString().trimEnd('/')
    }

    @After fun tearDown() = server.shutdown()

    @Test
    fun `P1 stampsEnabled false con el JSON literal del servidor da null`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"stampsEarned":0,"stampsRequired":10,"rewardLabel":"","pendingRewards":0,"stampCardId":null,"version":0,"stampsEnabled":false,"rewardsToClaim":[],"otro":1}"""))
        assertNull(repo.obtener("c1").getOrThrow())
        assertEquals("/api/v1/mobile/venues/venue-1/customers/c1/stamp-card", server.takeRequest().path)
    }

    @Test
    fun `P1 con el programa apagado el carrito si recibe un premio ya ganado, y sin premios nada`() = runBlocking {
        fun cartilla(premios: Int) =
            """{"stampsEarned":0,"stampsRequired":10,"rewardLabel":"Cafe","pendingRewards":$premios,"stampCardId":null,"version":0,"stampsEnabled":false}"""
        server.enqueue(MockResponse().setBody(cartilla(1)))
        assertEquals(1, repo.obtener("c1", aunqueApagado = true).getOrThrow()?.pendingRewards)
        server.enqueue(MockResponse().setBody(cartilla(0)))
        assertNull(repo.obtener("c1", aunqueApagado = true).getOrThrow())
    }

    @Test
    fun `P1 403 de plan da null`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan"}"""))
        assertNull(repo.obtener("c1").getOrThrow())
    }

    @Test
    fun `P1 lectura con sellos devuelve la tarjeta`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"stampsEarned":3,"stampsRequired":8,"rewardLabel":"Cafe","pendingRewards":1,"stampCardId":"card-1","version":4,"stampsEnabled":true,"rewardsToClaim":[]}"""))
        assertEquals(vista.copy(pendingRewards = 1), repo.obtener("c1").getOrThrow())
    }

    @Test
    fun `P1 ajustar manda los expected y lee el resultado`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"stampCardId":"card-1","from":3,"to":8,"delta":5,"completed":true,"rewardId":"r1","stampsRequired":8}"""))
        val r = repo.ajustar("c1", 8, "  Migracion de sellos ", vista)
        assertEquals(ResultadoDeAjuste.Hecho(8, true), r)
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/venue-1/customers/c1/stamps/adjust", req.path)
        val b = req.body.readUtf8()
        assertTrue(b.contains("\"expectedStampCardId\":\"card-1\""))
        assertTrue(b.contains("\"expectedStampsEarned\":3"))
        assertTrue(b.contains("\"expectedVersion\":4"))
        // F1: la meta de la foto también viaja (el servidor la compara).
        assertTrue(b, b.contains("\"expectedStampsRequired\":8"))
        assertTrue(b.contains("\"reason\":\"Migracion de sellos\""))
    }

    @Test
    fun `P1 sin cartilla manda expectedStampCardId null y la meta de la foto`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"stampCardId":"card-n","from":0,"to":2,"delta":2,"completed":false,"stampsRequired":10}"""))
        repo.ajustar("c1", 2, "Migracion de sellos", TarjetaDeSellos(0, 10, "Cafe", 0, null, 0, true))
        val b = server.takeRequest().body.readUtf8()
        assertTrue(b, b.contains("\"expectedStampCardId\":null"))
        assertTrue(b, b.contains("\"expectedStampsRequired\":10"))
    }

    @Test
    fun `P1 409 STAMPS_CHANGED da Cambio con el numero nuevo`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"STAMPS_CHANGED","details":{"stampCardId":"card-1","stampsEarned":6,"stampsRequired":8,"version":5}}"""))
        assertEquals(ResultadoDeAjuste.Cambio(6), repo.ajustar("c1", 8, "Migracion de sellos", vista))
    }

    @Test
    fun `P1 409 STAMPS_DISABLED da Apagado`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"STAMPS_DISABLED"}"""))
        assertEquals(ResultadoDeAjuste.Apagado, repo.ajustar("c1", 8, "Migracion de sellos", vista))
    }

    @Test
    fun `P1 sin salir a la red da SinRed`() = runBlocking {
        repo.baseUrl = "http://no-existe.invalid/api/v1"
        assertEquals(ResultadoDeAjuste.SinRed, repo.ajustar("c1", 8, "Migracion de sellos", vista))
    }

    // hz:95925cb6:D3: la respuesta se perdió; la repetición con la misma llave la contesta el SERVIDOR.

    private val seCorta = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private val hecho = """{"stampCardId":"card-1","from":3,"to":8,"delta":5,"completed":true,"stampsRequired":8}"""

    @Test
    fun `P1 se guardo y se perdio la respuesta - la repeticion dice Hecho, con la misma llave`() = runTest {
        for (perdida in listOf(seCorta, MockResponse().setResponseCode(504), MockResponse().setBody("{"))) {
            server.enqueue(perdida)
            server.enqueue(MockResponse().setBody(hecho))
            assertEquals(ResultadoDeAjuste.Hecho(8, true), repo.ajustar("c1", 8, "Migracion de sellos", vista))
            assertEquals(server.takeRequest().getHeader("Idempotency-Key")!!, server.takeRequest().getHeader("Idempotency-Key"))
        }
    }

    @Test
    fun `P1 sigue sin respuesta - no se pudo confirmar, y el siguiente Guardar lleva la misma llave`() = runTest {
        repeat(2) { server.enqueue(seCorta) }
        assertEquals(ResultadoDeAjuste.SinConfirmar, repo.ajustar("c1", 8, "Migracion de sellos", vista))
        server.enqueue(MockResponse().setBody(hecho))
        assertEquals(ResultadoDeAjuste.Hecho(8, true), repo.ajustar("c1", 8, "Migracion de sellos", vista))
        assertEquals(1, List(3) { server.takeRequest().getHeader("Idempotency-Key") }.toSet().size)
    }

    @Test
    fun `P1 el segundo contesta que cambio - Cambio, nunca Hecho`() = runTest {
        server.enqueue(seCorta)
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Los sellos de este cliente cambiaron mientras tanto","code":"STAMPS_CHANGED","details":{"stampsEarned":6}}"""))
        assertEquals(ResultadoDeAjuste.Cambio(6), repo.ajustar("c1", 8, "Migracion de sellos", vista))
    }
}
