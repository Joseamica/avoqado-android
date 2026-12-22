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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** hz:16b4e757:D3: canjear un crédito prepagado, con la respuesta que se pierde. Un toque = un canje. */
class CanjeDeCreditoUnaVezTest {
    private lateinit var server: MockWebServer
    private var antes: () -> Unit = {}
    private lateinit var repo: ArticlesRepository

    private val hecho = """{"success":true,"transaction":{"id":"mov-1","type":"REDEEM","quantity":-1}}"""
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
        repo = ArticlesRepository(
            mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L }, cliente, mockk(relaxed = true),
        )
    }

    @After fun tearDown() = server.shutdown()

    private fun responde(codigo: Int, cuerpo: String) = server.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))
    /** Con tope: si el envío no llegó, la prueba falla; no se queda colgada. */
    private fun peticion() = server.takeRequest(5, TimeUnit.SECONDS)!!
    private fun llave() = peticion().getHeader("Idempotency-Key")

    @Test fun `el canje va a su saldo con su llave`() = runTest {
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1"))
        val p = peticion()
        assertTrue(p.path!!, p.path!!.endsWith("/mobile/venues/venue-1/credit-balances/saldo-1/redeem"))
        assertEquals(36, p.getHeader("Idempotency-Key")!!.length)
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `P1 si se corta la respuesta se repite sola con la misma llave`() = runTest {
        server.enqueue(corte)
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1"))
        assertEquals(llave(), llave())
    }

    @Test fun `P1 perdida dos veces queda en duda, y el siguiente toque termina ESE canje aunque pasen horas`() = runTest {
        var ahora = 0L
        repo.canjes.reloj = { ahora }
        repeat(2) { server.enqueue(corte) }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1"))
        assertTrue(repo.canjeEnDuda("saldo-1"))
        assertFalse("la duda es de ese saldo", repo.canjeEnDuda("saldo-2"))

        ahora = TimeUnit.HOURS.toNanos(3)
        assertTrue(repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1"))
        val primera = llave()
        assertEquals(listOf(primera, primera), listOf(llave(), llave()))

        // Ya resuelto: el siguiente es otro canje.
        assertFalse(repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        repo.redeemCredit("saldo-1")
        assertNotEquals(primera, llave())
    }

    @Test fun `un 200 que no es de nuestra ruta no es un si`() = runTest {
        repeat(2) { responde(200, "<html>Acepta los términos del WiFi</html>") }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1"))
        assertTrue(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `un no del SERVIDOR trae su motivo y no deja duda`() = runTest {
        responde(400, """{"success":false,"message":"Los créditos han expirado"}""")
        assertEquals(ResultadoDeCanje.Error("Los créditos han expirado"), repo.redeemCredit("saldo-1"))
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `sin red no salio - lo dice y no deja duda`() = runTest {
        antes = { throw ConnectException("sin red") }
        assertEquals(ResultadoDeCanje.SinRed, repo.redeemCredit("saldo-1"))
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `si entra otra persona a media repeticion, la duda se queda`() = runTest {
        server.enqueue(corte)
        var vueltas = 0
        antes = { if (++vueltas == 2) throw SesionCambiada() }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1"))
        assertTrue(repo.canjeEnDuda("saldo-1"))
    }
}
