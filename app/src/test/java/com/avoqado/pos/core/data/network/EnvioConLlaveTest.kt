package com.avoqado.pos.core.data.network

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** hz:95925cb6:D3: los relojes de [EnvioConLlave]; lo demás lo prueban sus dos escritores (alta de cliente y sellos). */
class EnvioConLlaveTest {
    private lateinit var server: MockWebServer
    private val cliente = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(300, TimeUnit.MILLISECONDS).build()
    private val envio = EnvioConLlave(cliente)
    private var ahora = 0L
    private val corte = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Before fun setUp() {
        // 127.0.0.1 literal: «localhost» tiene dos direcciones en GitHub y, tras un corte, el segundo envío se iba a la otra.
        server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
        envio.reloj = { ahora }
    }

    @After fun tearDown() = server.shutdown()

    private val url get() = server.url("/x").newBuilder().host("127.0.0.1").build().toString()
    private suspend fun post() = envio.post(url, "{}", confirma = { it == "ok" })
    /** Con tope: si el envío no llegó, la prueba falla; no se queda colgada. */
    private fun llave() = server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Idempotency-Key")

    @Test fun `con el SERVIDOR colgado no se espera otro plazo igual`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(EnvioConLlave.Desenlace.SinConfirmar, post())
        assertEquals(1, server.requestCount)
    }

    @Test fun `la repeticion sola tiene su propio tope`() = runTest {
        val lento = EnvioConLlave(cliente.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()).also { it.plazoDeLaRepeticionMs = 200 }
        server.enqueue(corte)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val inicio = System.nanoTime()
        assertEquals(EnvioConLlave.Desenlace.SinConfirmar, lento.post(url, "{}", confirma = { true }))
        assertEquals(2, server.requestCount)
        assertTrue("no espero los 20 s", System.nanoTime() - inicio < 5_000_000_000L)
    }

    @Test fun `un 200 que no es de nuestra ruta no es un si, y conserva la llave`() = runTest {
        for (ajeno in listOf("", "{}", "<html>WiFi</html>")) {
            repeat(2) { server.enqueue(MockResponse().setBody(ajeno)) }
            assertEquals(ajeno, EnvioConLlave.Desenlace.SinConfirmar, post())
        }
        server.enqueue(MockResponse().setBody("ok"))
        assertEquals(EnvioConLlave.Desenlace.Respondio(200, "ok"), post())
        assertEquals(1, List(7) { llave() }.toSet().size)
    }

    @Test fun `una llave en duda vale 10 minutos`() = runTest {
        repeat(4) { server.enqueue(corte) }
        post()
        val primera = llave().also { llave() }
        ahora = 11 * 60_000_000_000L
        post()
        assertNotEquals(primera, llave())
    }

    @Test fun `la duda se puede preguntar - trae el cuerpo que se mando, y vence con su llave`() = runTest {
        assertNull(envio.enDuda(url))
        repeat(2) { server.enqueue(corte) }
        envio.post(url, """{"a":1}""", confirma = { true })
        assertEquals("""{"a":1}""", envio.enDuda(url))
        assertNull("otra dirección es otro envío", envio.enDuda("$url/y"))
        assertNull(envio.enDuda(url.dropLast(1)))
        ahora = 11 * 60_000_000_000L
        assertNull(envio.enDuda(url))
    }

    @Test fun `P1 cancelar el PIN del gerente no suelta la llave de lo que quedo en duda`() = runTest {
        val sinPermiso = """{"error":"Forbidden","message":"No tienes permiso","required":"creditPacks:redeem"}"""
        repeat(2) { server.enqueue(corte) }
        post()
        // Quien repite no tiene permiso y cancela el teclado: el «no» es de ESE toque, no del envío que se perdió.
        server.enqueue(MockResponse().setResponseCode(403).setBody(sinPermiso))
        assertEquals(EnvioConLlave.Desenlace.Respondio(403, sinPermiso), post())
        assertEquals("{}", envio.enDuda(url))
        server.enqueue(MockResponse().setBody("ok"))
        post()
        assertEquals(1, List(4) { llave() }.toSet().size)
    }

    @Test fun `un 403 sin nada en duda si es un no, y el siguiente es otro envio`() = runTest {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden"}""")) }
        post()
        assertNull(envio.enDuda(url))
        post()
        assertNotEquals(llave(), llave())
    }

    @Test fun `lo que quedo en duda antes de cerrar la app sale con su llave, y su edad cuenta`() = runTest {
        envio.recordar(url, "{}", "la-de-antes", edadMs = 9 * 60_000L)
        assertEquals("{}", envio.enDuda(url))
        server.enqueue(MockResponse().setBody("ok"))
        post()
        assertEquals("la-de-antes", llave())

        envio.recordar(url, "{}", "ya-vencida", edadMs = 10 * 60_000L)
        assertNull(envio.enDuda(url))
    }

    @Test fun `la llave se da a guardar antes de tocar la red, y solo la de un envio nuevo`() = runTest {
        val guardadas = mutableListOf<Pair<String, Int>>()
        repeat(2) { server.enqueue(corte) }
        repeat(2) { server.enqueue(MockResponse().setBody("ok")) }
        // Perdida dos veces, terminada con la misma, y luego otra.
        repeat(3) { envio.post(url, "{}", confirma = { true }, antesDeMandar = { guardadas += it to server.requestCount }) }
        val enviadas = List(4) { llave() }
        assertEquals(listOf(enviadas[0] to 0, enviadas[3] to 3), guardadas)
        assertEquals(1, enviadas.take(3).toSet().size)
    }

    @Test fun `no conectar es que no salio, salvo que otro intento pudiera llegar`() {
        assertTrue(nuncaSalio(ConnectException()))
        assertTrue(nuncaSalio(ConnectException().apply { addSuppressed(EnviadoConAutorizacion) }))
        assertFalse(nuncaSalio(ConnectException().apply { addSuppressed(java.io.IOException("unexpected end of stream")) }))
        assertFalse(nuncaSalio(java.net.SocketTimeoutException()))
    }
}
