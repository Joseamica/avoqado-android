package com.avoqado.pos.cashdrawer

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * 🔴 D7 (hz:ddfcd1d0:D7): con el WiFi bien y el SERVIDOR colgado, el corte parcial tardaba ~90 s en salir.
 *
 * **CAJERA** toca «Imprimir corte parcial» → la tablet pregunta la caja abierta (30 s sin respuesta), luego el desglose
 * (otros 30 s) y los vales (3 s). Con el tope de cada LECTURA en 15 s (founder, 2-dic: «A»), ≈33 s como mucho y el ticket
 * sale marcado «sin confirmar». Los envíos (abrir, cerrar, retiros) no cambian.
 */
class CorteNoEsperaAlServidorColgadoTest {

    // MARK: - Las tres lecturas salen con su tope

    @Test
    fun `caja abierta, historial y desglose salen con el tope de 15 s`() = runTest {
        val topes = mutableMapOf<String, Timeout>()
        val cliente: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                val ruta = request.url.encodedPath.substringAfterLast("/cash-drawer/")
                val tope = Timeout()
                topes[ruta] = tope
                llamadaFalsa().also { llamada ->
                    every { llamada.timeout() } returns tope
                    every { llamada.execute() } returns ok(request, cuerpoDe(ruta))
                }
            }
        }
        val repo = cashDrawerRepo(dao = FakeCashDrawerDao(), client = cliente, secureStorage = cashDrawerSecureStorageConCola())

        assertTrue("la sincronización contestó", repo.syncFromApi())
        repo.getTenderBreakdown(haceMinutos(60), haceMinutos(0))

        // El número va ESCRITO (no la constante): si alguien mueve el tope, esta prueba se pone roja.
        val quinceSegundos = TimeUnit.SECONDS.toNanos(15)
        listOf("current", "history", "tender-breakdown").forEach { ruta ->
            assertEquals("tope de «$ruta»", quinceSegundos, topes[ruta]?.timeoutNanos())
        }
    }

    // MARK: - Con un servidor de verdad que no contesta

    private lateinit var servidor: MockWebServer

    @Before
    fun levantar() {
        servidor = MockWebServer().apply { start() }
    }

    @After
    fun bajar() {
        runCatching { servidor.shutdown() }
    }

    /**
     * El cliente de producción espera 30 s por lectura (NetworkModule). Aquí el servidor acepta la conexión y nunca contesta:
     * la sincronización se rinde a los ~15 s, no a los 30, y dice «no se pudo» (el corte sale «sin confirmar»).
     */
    @Test
    fun `con el servidor colgado la sincronizacion se rinde a los 15 s y no a los 30`() = runBlocking {
        repeat(3) { servidor.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val repo = cashDrawerRepo(dao = FakeCashDrawerDao(), client = clienteDeProduccionHacia(servidor), secureStorage = cashDrawerSecureStorageConCola())

        val inicio = System.nanoTime()
        val confirmado = repo.syncFromApi()
        val segundos = (System.nanoTime() - inicio) / 1_000_000_000.0

        assertFalse("sin respuesta no hay confirmación", confirmado)
        assertTrue("se rindió en $segundos s; tenía que ser ≈15 s", segundos in 14.0..22.0)
    }

    /**
     * Codex r3 #3: el historial son las cajas CERRADAS. Si sólo él tarda o falla, la caja abierta ya quedó confirmada por
     * `/current`: el corte parcial no puede salir «SIN CONEXIÓN» con el servidor sano.
     */
    @Test
    fun `si solo falla el historial la caja abierta queda confirmada`() = runBlocking {
        servidor.enqueue(MockResponse().setBody("""{"success":true,"data":null}"""))
        repeat(3) { servidor.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val repo = cashDrawerRepo(dao = FakeCashDrawerDao(), client = clienteDeProduccionHacia(servidor), secureStorage = cashDrawerSecureStorageConCola())

        assertTrue("la caja abierta contestó; el historial no decide", repo.syncFromApi())
        assertEquals("primero se preguntó la caja abierta", "/current", servidor.takeRequest(1, TimeUnit.SECONDS)?.requestUrl?.encodedPath?.substringAfterLast("/cash-drawer"))
    }

    @Test
    fun `con el servidor colgado el desglose dice «no se pudo» a los 15 s`() = runBlocking {
        servidor.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val repo = cashDrawerRepo(dao = FakeCashDrawerDao(), client = clienteDeProduccionHacia(servidor), secureStorage = cashDrawerSecureStorageConCola())

        val inicio = System.nanoTime()
        val desglose = repo.getTenderBreakdown(haceMinutos(60), haceMinutos(0))
        val segundos = (System.nanoTime() - inicio) / 1_000_000_000.0

        assertNull("«no se pudo», nunca «no hubo cobros»", desglose)
        assertTrue("se rindió en $segundos s; tenía que ser ≈15 s", segundos in 14.0..22.0)
    }

    /** Los mismos 30 s de NetworkModule; el repositorio arma su URL con la base de la app, así que se reescribe el destino. */
    private fun clienteDeProduccionHacia(servidor: MockWebServer): OkHttpClient {
        val destino = servidor.url("/")
        return OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val url = chain.request().url.newBuilder().scheme(destino.scheme).host(destino.host).port(destino.port).build()
                chain.proceed(chain.request().newBuilder().url(url).build()).conEco(chain.request())
            }
            .build()
    }

    private fun cuerpoDe(ruta: String) = when (ruta) {
        "current" -> """{"success":true,"data":null}"""
        "history" -> """{"success":true,"sessions":[]}"""
        else -> """{"success":true,"data":{"tenderBreakdown":[]}}"""
    }

    private fun ok(request: Request, cuerpo: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(cuerpo.toResponseBody("application/json".toMediaType()))
        .build()
}
