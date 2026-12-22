package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionCambiada
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** hz:16b4e757:D3: canjear un crédito prepagado. Cada ventana es UN canje: tocar otra vez en ella lo repite, nunca hace otro. */
class CanjeDeCreditoUnaVezTest {
    private lateinit var server: MockWebServer
    private var antes: () -> Unit = {}
    private lateinit var repo: ArticlesRepository

    private val hecho = """{"success":true,"transaction":{"id":"mov-2","type":"REDEEM","quantity":-1}}"""
    private val corte = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Before fun setUp() {
        server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
        // La dirección del SERVIDOR es una constante: aquí sólo se cambia a dónde llega.
        val alServidorDePrueba = Interceptor { cadena ->
            antes()
            val url = cadena.request().url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()
            cadena.proceed(cadena.request().newBuilder().url(url).build())
        }
        val cliente = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(300, TimeUnit.MILLISECONDS)
            .addInterceptor(alServidorDePrueba).build()
        val sesion = mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L }
        repo = ArticlesRepository(sesion, cliente, mockk(relaxed = true))
    }

    @After fun tearDown() = server.shutdown()

    private fun responde(codigo: Int, cuerpo: String) = server.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))

    /** La llave y el cuerpo: con eso el SERVIDOR sabe si es el mismo canje. Con tope: si no llegó, la prueba falla y no se cuelga. */
    private fun mandado() = server.takeRequest(5, TimeUnit.SECONDS)!!.let { it.getHeader("Idempotency-Key") to it.body.readUtf8() }

    @Test fun `el canje va a su saldo con su llave, y dice que no ha ensenado ningun otro`() = runTest {
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", null))
        val p = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("""{"lastSeenTransactionId":null}""", p.body.readUtf8())
        assertTrue(p.path!!, p.path!!.endsWith("/mobile/venues/venue-1/credit-balances/saldo-1/redeem"))
        assertEquals(36, p.getHeader("Idempotency-Key")!!.length)
    }

    @Test fun `P1 si se corta la respuesta se repite sola con la misma llave`() = runTest {
        server.enqueue(corte)
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", null))
        assertEquals(mandado(), mandado())
    }

    @Test fun `P1 perdida dos veces - otro toque en la misma ventana repite ESE canje, y otra ventana es otro`() = runTest {
        repeat(2) { server.enqueue(corte) }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", null))
        val primero = mandado()
        assertEquals(primero, mandado())
        repeat(2) { server.enqueue(corte) }
        repo.redeemCredit("saldo-1", null)
        assertEquals(primero, mandado())
        assertEquals(primero, mandado())

        // La hija, o la misma clienta horas después: con la llave de antes, el SERVIDOR lo daría por hecho y no descontaría nada.
        repo.abrirCanje()
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", null))
        val otro = mandado()
        assertNotEquals(primero.first, otro.first)
        assertEquals("""{"lastSeenTransactionId":null}""", otro.second)
    }

    // Codex código r8 #1: a los 10 min la llave se cambiaba sola, y la PC amaneció con la ventana en «No supimos si quedó».
    @Test fun `P1 la ventana que se quedo abierta toda la noche repite ESE canje, tambien si el que se perdio fue el si`() = runTest {
        for (visto in listOf(null, "mov-1")) {
            repo.abrirCanje()
            repeat(2) { server.enqueue(corte) }
            assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", visto))
            val primero = mandado()
            assertEquals(primero, mandado())
            val manana = System.nanoTime() + TimeUnit.HOURS.toNanos(13)
            repo.canje.reloj = { manana }
            responde(200, hecho)
            assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", visto))
            assertEquals(primero, mandado())
        }
    }

    @Test fun `P1 ya se le habia descontado - trae la pregunta del SERVIDOR, y el si va sobre ese movimiento`() = runTest {
        val texto = "Lupita ya descontó 1 de Yoga a las 9:55 a.m. Quedan 4."
        responde(409, """{"message":"$texto","code":"CREDIT_LOOKS_REPEATED","details":{"lastTransactionId":"mov-1","quantity":-1,"remaining":4}}""")
        assertEquals(ResultadoDeCanje.Repetido(texto, "mov-1"), repo.redeemCredit("saldo-1", null))
        mandado()
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", "mov-1"))
        assertEquals("""{"lastSeenTransactionId":"mov-1"}""", mandado().second)
    }

    // La tabla completa (Codex código r9 y r10): con el primero en duda, qué deja cada respuesta del siguiente toque. Sólo la resuelve lo que el
    // SERVIDOR contesta después de mirar la llave; el permiso va después de ella, así que un 403 nuestro sí dice que no quedó.
    @Test fun `P1 en la duda - que deja cada respuesta del siguiente toque`() = runTest {
        suspend fun enDuda(): String {
            repo.abrirCanje()
            repeat(2) { server.enqueue(corte) }
            assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", null))
            mandado()
            return mandado().first!!
        }
        for ((codigo, cuerpo) in listOf(
            200 to "<html>WiFi</html>", 401 to "{}", 403 to "<html>Access denied</html>", 408 to "{}", 429 to "{}", 503 to "{}",
            409 to """{"error":"IDEMPOTENCY_IN_FLIGHT"}""",
            // El «no» de un intermediario: el SERVIDOR ni se enteró de este toque.
            400 to "<html>Bad Request</html>", 404 to """{"title":"Not Found"}""",
        )) {
            val llave = enDuda()
            repeat(2) { responde(codigo, cuerpo) } // la suya y la de la repetición sola
            assertEquals("$codigo", ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", null))
            responde(200, hecho)
            assertEquals("$codigo", ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", null))
            repeat(3) { assertEquals("$codigo", llave, mandado().first) }
        }
        for (codigo in listOf(400, 403, 404)) {
            val llave = enDuda()
            responde(codigo, """{"success":false,"message":"No se puede"}""")
            assertEquals("$codigo", ResultadoDeCanje.Error("No se puede"), repo.redeemCredit("saldo-1", null))
            assertEquals("$codigo", llave, mandado().first)
        }
    }

    @Test fun `un 200 que no es de nuestra ruta no es un si`() = runTest {
        repeat(2) { responde(200, "<html>Acepta los términos del WiFi</html>") }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", null))
    }

    @Test fun `un no del SERVIDOR trae su motivo`() = runTest {
        responde(400, """{"success":false,"message":"Los créditos han expirado"}""")
        assertEquals(ResultadoDeCanje.Error("Los créditos han expirado"), repo.redeemCredit("saldo-1", null))
    }

    @Test fun `sin red no salio`() = runTest {
        antes = { throw ConnectException("sin red") }
        assertEquals(ResultadoDeCanje.SinRed, repo.redeemCredit("saldo-1", null))
    }

    @Test fun `si entra otra persona a media repeticion, no se sabe si quedo`() = runTest {
        server.enqueue(corte)
        var vueltas = 0
        antes = { if (++vueltas == 2) throw SesionCambiada() }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", null))
    }
}
