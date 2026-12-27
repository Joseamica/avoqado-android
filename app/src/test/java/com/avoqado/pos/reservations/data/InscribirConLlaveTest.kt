package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.EnvioConLlave
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** hz:99e19f75:D3: inscribir descuenta de su paquete, así que va con llave: perder la respuesta no la inscribe ni le descuenta dos veces. */
class InscribirConLlaveTest {
    private lateinit var server: MockWebServer
    private lateinit var api: ClassSessionApi
    private val plazos = mutableListOf<Int>()
    private val ana = AddAttendeeRequest(guestName = "Ana Gómez", customerId = "c1", usePackage = true)
    private val corte get() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private val inscrita = MockResponse().setResponseCode(201).setBody(
        """{"id":"r1","partySize":1,"packageUse":{"used":true,"packName":"8 clases","creditsUsed":1,"remaining":4,"unlimited":false,
            "expiresAt":null,"message":"Se usó 1 clase de «8 clases»: le quedan 4."}}""",
    )

    @Before fun setUp() {
        // 127.0.0.1 literal: «localhost» tiene dos direcciones en GitHub y, tras un corte, el segundo envío se iba a la otra.
        server = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
        api = ClassSessionApi(
            mockk<SecureStorage>().also { every { it.venueId } returns "v1"; every { it.generacion } returns 1L },
            OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(30, TimeUnit.SECONDS)
                .addInterceptor { plazos += it.readTimeoutMillis(); it.proceed(it.request()) }.build(),
        ) { "http://127.0.0.1:${server.port}/api/v1" }
    }

    @After fun tearDown() = server.shutdown()

    private fun inscribir(quien: AddAttendeeRequest = ana) = runBlocking { api.addAttendee("s1", quien) }
    private fun recibida(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
    private val RecordedRequest.llave get() = getHeader("Idempotency-Key")

    @Test fun `pide usar su paquete y lee lo que contesta el SERVIDOR`() {
        server.enqueue(inscrita)
        val r = inscribir().getOrThrow()
        assertEquals("Se usó 1 clase de «8 clases»: le quedan 4.", r.packageUse?.message)
        assertTrue(r.packageUse!!.used)
        val mandada = recibida()
        assertEquals("/api/v1/dashboard/venues/v1/class-sessions/s1/attendees", mandada.path)
        assertTrue("\"usePackage\":true" in mandada.body.readUtf8())
    }

    @Test fun `un invitado no lo pide, y un SERVIDOR anterior no contesta nada del paquete`() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"r1","partySize":1}"""))
        assertNull(inscribir(AddAttendeeRequest(guestName = "Eva")).getOrThrow().packageUse)
        assertFalse("usePackage" in recibida().body.readUtf8())
    }

    @Test fun `la respuesta se pierde - se repite sola con la misma llave y dice lo que paso`() {
        server.enqueue(corte)
        server.enqueue(inscrita)
        assertTrue(inscribir().getOrThrow().packageUse!!.used)
        assertEquals(recibida().llave, recibida().llave)
    }

    @Test fun `sigue sin confirmar - volver a tocar manda la misma llave`() {
        repeat(2) { server.enqueue(corte) }
        assertTrue(inscribir().exceptionOrNull() is InscripcionSinConfirmar)
        server.enqueue(inscrita)
        assertTrue(inscribir().isSuccess)
        assertEquals(1, List(3) { recibida().llave }.toSet().size)
    }

    /** La ventana «No se pudo confirmar» puede esperar abierta a que vuelva el internet. */
    @Test fun `sigue sin confirmar - media hora despues sigue siendo la misma inscripcion`() {
        val altas = ClassSessionApi::class.java.getDeclaredField("altas").apply { isAccessible = true }.get(api) as EnvioConLlave
        repeat(2) { server.enqueue(corte) }
        assertTrue(inscribir().exceptionOrNull() is InscripcionSinConfirmar)
        altas.reloj = { System.nanoTime() + TimeUnit.MINUTES.toNanos(30) }
        server.enqueue(inscrita)
        assertTrue(inscribir().isSuccess)
        assertEquals(1, List(3) { recibida().llave }.toSet().size)
    }

    @Test fun `quitarla y volverla a inscribir ya es otra inscripcion`() {
        repeat(2) { server.enqueue(corte) }
        inscribir()
        val primera = recibida().llave.also { recibida() }
        server.enqueue(MockResponse().setBody("{}"))
        runBlocking { api.removeAttendee("s1", "r1") }.getOrThrow()
        recibida()
        server.enqueue(inscrita)
        inscribir().getOrThrow()
        assertNotEquals(primera, recibida().llave)
    }

    @Test fun `ya tiene lugar o se le desconto a mano - llega como pregunta, y contestarla es otra llave`() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("{\"message\":\"Ya tiene lugar en esta clase.\",\"code\":\"ALREADY_ENROLLED\"}"))
        val yaEsta = inscribir().exceptionOrNull() as YaSeConto
        assertEquals("Ya tiene lugar en esta clase." to false, yaEsta.message to yaEsta.aMano)
        server.enqueue(MockResponse().setResponseCode(409).setBody("{\"message\":\"¿Fue por esta clase?\",\"code\":\"ALREADY_REDEEMED\"}"))
        assertTrue((inscribir().exceptionOrNull() as YaSeConto).aMano)
        server.enqueue(inscrita)
        inscribir(ana.copy(addAnother = true)).getOrThrow()
        val mandadas = List(3) { recibida() }
        assertEquals(3, mandadas.map { it.llave }.toSet().size)
        assertTrue("\"addAnother\":true" in mandadas.last().body.readUtf8())
    }

    @Test fun `un no del SERVIDOR se dice con su motivo`() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"La clase ya está llena"}"""))
        assertEquals("La clase ya está llena", inscribir().exceptionOrNull()?.message)
    }

    // MARK: - hz:0e9fdf20:D4 · quitar y cancelar, sin llave

    private fun quitar(deposit: String? = null) = runBlocking { api.removeAttendee("s1", "r1", deposit) }
    private fun cancelar() = runBlocking { api.cancel("s1") }
    private val noSabemos = "Sin conexión: no sabemos si se guardó. Revisa la clase."

    @Test fun `quitar lleva lo que se decidio de su deposito, y sin decision va como siempre`() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(204)) }
        quitar("REFUND").getOrThrow()
        quitar().getOrThrow()
        val conDeposito = recibida()
        assertEquals("DELETE" to "/api/v1/dashboard/venues/v1/class-sessions/s1/attendees/r1", conDeposito.method to conDeposito.path)
        assertEquals("{\"deposit\":\"REFUND\"}", conDeposito.body.readUtf8())
        assertEquals("", recibida().body.readUtf8())
    }

    @Test fun `P1 quitar o cancelar sin una respuesta cierta - no se sabe, y no se repite solo`() {
        listOf(corte, MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>")).forEach { sinRespuesta ->
            repeat(2) { server.enqueue(sinRespuesta) }
            assertEquals(noSabemos, quitar("KEEP").exceptionOrNull()?.message)
            assertEquals(noSabemos, cancelar().exceptionOrNull()?.message)
        }
        server.enqueue(MockResponse().setBody("<html>Entra a la red</html>"))
        assertEquals("un 2xx que no es la clase", noSabemos, cancelar().exceptionOrNull()?.message)
        assertEquals(5, server.requestCount)
    }

    @Test fun `quitar o cancelar que nunca llego dice lo de hoy`() {
        // Sin dejar la conexión abierta: por una ya abierta que se corta no se sabe si salió.
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403).setHeader("Connection", "close").setBody("<html>Blocked</html>")) }
        assertEquals("La red del local no dejó pasar la conexión con Avoqado", quitar().exceptionOrNull()?.message)
        assertEquals("La red del local no dejó pasar la conexión con Avoqado", cancelar().exceptionOrNull()?.message)
        server.shutdown()
        assertEquals("Sin conexión, intenta de nuevo", quitar().exceptionOrNull()?.message)
        assertEquals("Sin conexión, intenta de nuevo", cancelar().exceptionOrNull()?.message)
    }

    /** El SERVIDOR puede tardar 32 s en guardarla: con 30, la caja diría «no sabemos» de una que sí se va a cancelar. */
    @Test fun `P1 cancelar la clase espera 35 s, y quitar lo de siempre`() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(204)) }
        cancelar()
        quitar()
        assertEquals(listOf(35_000, 30_000), plazos)
    }

    @Test fun `quitarla sin respuesta - volverla a inscribir ya es otra inscripcion`() {
        repeat(3) { server.enqueue(corte) }
        inscribir()
        val primera = recibida().llave.also { recibida() }
        assertEquals(noSabemos, quitar().exceptionOrNull()?.message)
        recibida()
        server.enqueue(inscrita)
        inscribir().getOrThrow()
        assertNotEquals(primera, recibida().llave)
    }

    @Test fun `un no al quitar se dice con su motivo`() {
        server.enqueue(MockResponse().setResponseCode(409).setBody("{\"message\":\"Esto cambió. Revisa la reserva.\"}"))
        assertEquals("Esto cambió. Revisa la reserva.", quitar("REFUND").exceptionOrNull()?.message)
    }
}
