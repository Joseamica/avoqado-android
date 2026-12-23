package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.OrderRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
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

/**
 * hz:62375354:D2: al abrir el cobro de una cita, la app le pregunta al SERVIDOR si todavía se puede cobrar. Con OkHttp real: sólo un «no»
 * claro con su texto frena; cualquier otra cosa (SERVIDOR viejo, sin permiso, error, ilegible, sin respuesta) es «sigue como siempre».
 */
class RevisarCitaAntesDeCobrarHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: OrderRepository
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val conexion = mockk<ConnectivityMonitor>(relaxed = true)
    private var renovaciones = 0

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.accessToken } returns "token-1"
        repository = OrderRepository(
            secureStorage,
            OkHttpClient.Builder().addInterceptor(ConnectivityInterceptor(conexion)).authenticator { _, _ -> renovaciones++; null }.build(),
        )
        repository.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() = server.shutdown()

    private fun revisar(respuesta: MockResponse): OrderRepository.RechazoDeLaCita? = runBlocking {
        server.enqueue(respuesta)
        repository.motivoParaNoCobrarLaCita("res-1", esperaMs = 400)
    }

    @Test
    fun `un no del SERVIDOR trae su texto y su codigo`() {
        val texto = "Esta cita ya se pagó en la cuenta RES-1: no se cobra otra vez. Si vendes algo más, hazlo en una venta nueva."
        assertEquals(
            OrderRepository.RechazoDeLaCita(texto, "RESERVATION_ORDER_EXISTS"),
            revisar(
                MockResponse().setBody("""{"success":true,"chargeable":false,"code":"RESERVATION_ORDER_EXISTS","message":"$texto"}"""),
            ),
        )
        val pedido = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/venue-1/orders/reservation-check/res-1", pedido.path)
        // Es de fondo: un 403 no abre el aviso de «sin permiso» ni el teclado del PIN encima del cobro.
        assertEquals("1", pedido.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `hz539f3754 D1 - con las personas del carrito las manda en la consulta`() {
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"success":true,"chargeable":true}"""))
            repository.motivoParaNoCobrarLaCita("res-1", esperaMs = 400, personasYLugares = 1 to 2)
        }
        assertEquals("/api/v1/mobile/venues/venue-1/orders/reservation-check/res-1?personas=1&lugares=2", server.takeRequest().path)
    }

    @Test
    fun `la cita se puede cobrar`() = assertNull(revisar(MockResponse().setBody("""{"success":true,"chargeable":true}""")))

    @Test
    fun `lo que no es un no claro nunca frena - SERVIDOR viejo, sin permiso, error o ilegible`() {
        val html = MockResponse().setResponseCode(404).setHeader("Content-Type", "text/html").setBody("<pre>Cannot GET</pre>")
        assertNull("SERVIDOR sin esta consulta", revisar(html))
        for (code in listOf(400, 401, 403, 404, 409, 500, 503)) {
            assertNull("$code", revisar(MockResponse().setResponseCode(code).setBody("""{"chargeable":false,"message":"No"}""")))
        }
        for (cuerpo in listOf("", "no es json", "[]", "{}", """{"chargeable":"quién sabe"}""", """{"chargeable":false}""", """{"chargeable":false,"message":" "}""")) {
            assertNull("«$cuerpo»", revisar(MockResponse().setBody(cuerpo)))
        }
    }

    @Test
    fun `sin respuesta se rinde sola`() {
        val inicio = System.nanoTime()
        assertNull(revisar(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)))
        val ms = (System.nanoTime() - inicio) / 1_000_000
        assertTrue("tardó $ms ms", ms < 3_000)
    }

    @Test
    fun `P1 su falla no le estorba al cobro - ni SERVIDOR caido ni renovar la sesion (Codex plan r1 #1 y #2)`() {
        revisar(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        revisar(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        revisar(MockResponse().setResponseCode(500))
        revisar(MockResponse().setResponseCode(401))
        Thread.sleep(300) // la llamada cancelada termina en el hilo de OkHttp
        verify(exactly = 0) { conexion.reportServerError() }
        assertEquals("un 401 no renueva la sesión", 0, renovaciones)
    }
}
