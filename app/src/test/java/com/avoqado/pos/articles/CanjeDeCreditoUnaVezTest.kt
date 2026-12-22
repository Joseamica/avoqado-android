package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.SesionCambiada
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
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
    private lateinit var cliente: OkHttpClient
    private lateinit var repo: ArticlesRepository

    /** El disco del aparato: sobrevive a que se cierre la app. */
    private val disco = mutableMapOf<String, CachedPayloadEntity>()
    private var leer: (String) -> CachedPayloadEntity? = { disco[it] }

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
        cliente = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(300, TimeUnit.MILLISECONDS)
            .addInterceptor(alServidorDePrueba).build()
        repo = abrirApp()
    }

    /** La app recién abierta: otra memoria, el mismo disco. */
    private fun abrirApp(): ArticlesRepository {
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { leer(firstArg<String>()) }
        coEvery { dao.upsert(any()) } answers {
            val fila = firstArg<CachedPayloadEntity>()
            disco[fila.cacheKey] = fila
        }
        coEvery { dao.delete(any()) } answers { disco.remove(firstArg<String>()); Unit }
        val sesion = mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L }
        return ArticlesRepository(sesion, cliente, PayloadCache(dao))
    }

    /** La clienta en pantalla: sus saldos se leen antes de poder tocar «Canjear». */
    private suspend fun ArticlesRepository.abrirClienta(quedan: Int) {
        responde(200, """{"success":true,"purchases":[{"id":"compra-1","itemBalances":[{"id":"saldo-1","originalQuantity":10,"remainingQuantity":$quedan}]}]}""")
        assertEquals(quedan, fetchCustomerCredits("clienta-1")!!.compras.single().itemBalances.single().remainingQuantity)
        peticion()
    }

    @After fun tearDown() = server.shutdown()

    private fun responde(codigo: Int, cuerpo: String) = server.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))
    /** Con tope: si el envío no llegó, la prueba falla; no se queda colgada. */
    private fun peticion() = server.takeRequest(5, TimeUnit.SECONDS)!!
    private fun llave() = peticion().getHeader("Idempotency-Key")
    /** La llave y el cuerpo: las dos cosas con las que el SERVIDOR sabe si es el mismo canje. */
    private fun mandado() = peticion().let { it.getHeader("Idempotency-Key") to it.body.readUtf8() }

    @Test fun `el canje va a su saldo con su llave y con los que ensenaba la ventana`() = runTest {
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", 5))
        val p = peticion()
        assertEquals("""{"expectedRemaining":5}""", p.body.readUtf8())
        assertTrue(p.path!!, p.path!!.endsWith("/mobile/venues/venue-1/credit-balances/saldo-1/redeem"))
        assertEquals(36, p.getHeader("Idempotency-Key")!!.length)
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `P1 si se corta la respuesta se repite sola con la misma llave`() = runTest {
        server.enqueue(corte)
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", 5))
        assertEquals(mandado(), mandado())
    }

    @Test fun `P1 perdida dos veces queda en duda, y el siguiente toque termina ESE canje aunque pasen horas y la lista ya diga 4`() = runTest {
        var ahora = 0L
        repo.canjes.reloj = { ahora }
        repeat(2) { server.enqueue(corte) }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", 5))
        assertTrue(repo.canjeEnDuda("saldo-1"))
        assertFalse("la duda es de ese saldo", repo.canjeEnDuda("saldo-2"))

        ahora = TimeUnit.HOURS.toNanos(23)
        assertTrue(repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        // Con el 4 y otra llave sería OTRO canje, y el SERVIDOR lo aceptaría.
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", 4))
        val primero = mandado()
        assertEquals("""{"expectedRemaining":5}""", primero.second)
        assertEquals(listOf(primero, primero), listOf(mandado(), mandado()))

        // Ya resuelto: el siguiente es otro canje, con lo que se ve ahora.
        assertFalse(repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        repo.redeemCredit("saldo-1", 4)
        val siguiente = mandado()
        assertNotEquals(primero.first, siguiente.first)
        assertEquals("""{"expectedRemaining":4}""", siguiente.second)
    }

    @Test fun `P1 se cierra la app con la duda abierta - al volver todavia la dice, y el toque termina ESE canje`() = runTest {
        repeat(2) { server.enqueue(corte) }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", 5))
        val primero = mandado().also { peticion() }

        repo = abrirApp()
        repo.abrirClienta(quedan = 4)
        assertTrue("la ventana lo dice antes de tocar", repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", 4))
        assertEquals("con el 4 y otra llave sería otro canje", primero, mandado())

        // Ya resuelto: no vuelve ni abriendo la app otra vez.
        repo = abrirApp()
        repo.abrirClienta(quedan = 4)
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `P1 se guarda ANTES de mandarlo - si la app muere a media peticion, al volver lo sabe`() = runTest {
        var guardadoAlSalir = false
        antes = { guardadoAlSalir = disco.keys.any { "saldo-1" in it } }
        responde(200, hecho)
        assertEquals(ResultadoDeCanje.Hecho, repo.redeemCredit("saldo-1", 5))
        assertTrue(guardadoAlSalir)
        assertTrue("con una respuesta cierta no queda nada", disco.isEmpty())
    }

    @Test fun `si la lectura del disco se corta o falla, la siguiente si recuerda la duda`() = runTest {
        repeat(2) { server.enqueue(corte) }
        repo.redeemCredit("saldo-1", 5)
        repeat(2) { peticion() }

        repo = abrirApp()
        // Se abrió otra clienta a media lectura.
        leer = { throw CancellationException() }
        responde(200, """{"success":true,"purchases":[{"id":"compra-1","itemBalances":[{"id":"saldo-1"}]}]}""")
        assertTrue(runCatching { repo.fetchCustomerCredits("clienta-1") }.exceptionOrNull() is CancellationException)
        peticion()
        // Un disco que falla no esconde el saldo.
        leer = { throw IllegalStateException("disco") }
        repo.abrirClienta(quedan = 4)
        leer = { disco[it] }
        repo.abrirClienta(quedan = 4)
        assertTrue(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `P1 a las 24 horas se olvida, con la app cerrada o abierta - el siguiente toque ya es otra visita`() = runTest {
        var ahora = 0L
        repo.canjes.reloj = { ahora }
        repeat(2) { server.enqueue(corte) }
        repo.redeemCredit("saldo-1", 5)
        val primero = mandado().also { peticion() }

        disco.replaceAll { _, fila -> fila.copy(updatedAt = fila.updatedAt - TimeUnit.HOURS.toMillis(24)) }
        val cerradaYAbierta = abrirApp()
        cerradaYAbierta.abrirClienta(quedan = 4)
        assertFalse(cerradaYAbierta.canjeEnDuda("saldo-1"))

        ahora = TimeUnit.HOURS.toNanos(24)
        assertFalse(repo.canjeEnDuda("saldo-1"))
        responde(200, hecho)
        repo.redeemCredit("saldo-1", 4)
        val siguiente = mandado()
        assertNotEquals(primero.first, siguiente.first)
        assertEquals("""{"expectedRemaining":4}""", siguiente.second)
    }

    @Test fun `P1 el saldo ya era otro - no se desconto nada, dice cuantos quedan y no deja duda`() = runTest {
        val cambio = "Este saldo cambió mientras lo veías: ahora quedan 4. No se movió nada; revísalo antes de volver a intentarlo."
        responde(409, """{"message":"$cambio","code":"CREDIT_BALANCE_CHANGED","details":{"remaining":4}}""")
        assertEquals(ResultadoDeCanje.Error(cambio, quedan = 4), repo.redeemCredit("saldo-1", 5))
        assertFalse(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `un 200 que no es de nuestra ruta no es un si`() = runTest {
        repeat(2) { responde(200, "<html>Acepta los términos del WiFi</html>") }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", 5))
        assertTrue(repo.canjeEnDuda("saldo-1"))
    }

    @Test fun `un no del SERVIDOR trae su motivo y no deja duda`() = runTest {
        responde(400, """{"success":false,"message":"Los créditos han expirado"}""")
        assertEquals(ResultadoDeCanje.Error("Los créditos han expirado"), repo.redeemCredit("saldo-1", 5))
        assertFalse(repo.canjeEnDuda("saldo-1"))
        assertTrue(disco.isEmpty())
    }

    @Test fun `sin red no salio - lo dice y no deja duda`() = runTest {
        antes = { throw ConnectException("sin red") }
        assertEquals(ResultadoDeCanje.SinRed, repo.redeemCredit("saldo-1", 5))
        assertFalse(repo.canjeEnDuda("saldo-1"))
        assertTrue(disco.isEmpty())
    }

    @Test fun `si entra otra persona a media repeticion, la duda se queda`() = runTest {
        server.enqueue(corte)
        var vueltas = 0
        antes = { if (++vueltas == 2) throw SesionCambiada() }
        assertEquals(ResultadoDeCanje.SinConfirmar, repo.redeemCredit("saldo-1", 5))
        assertTrue(repo.canjeEnDuda("saldo-1"))
        assertTrue("también si la app se cierra", disco.isNotEmpty())
    }
}
