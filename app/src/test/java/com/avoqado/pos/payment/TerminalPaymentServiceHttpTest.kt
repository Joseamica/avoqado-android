package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.payment.data.BloqueadorDeCobro
import com.avoqado.pos.payment.data.ResultadoDeDeclaracion
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * El PEGAMENTO donde vivía el bug: el `when (responseCode)` de `sendPaymentToTerminal` y el
 * mapeo de `getPaymentStatus`. La decisión pura ya está cubierta aparte; esto prueba que los
 * códigos HTTP reales entran por la puerta correcta — que es lo que falló el 2026-08-10, cuando
 * un 503 de ngrok cayó al `else` ciego y se declaró "Error en el pago".
 *
 * Va contra un MockWebServer real, no contra mocks del servicio.
 *
 * ⚠️ `runBlocking`, no `runTest`: el reloj VIRTUAL de `runTest` salta hacia adelante mientras la
 * llamada HTTP real está bloqueada, y dispara el tope de reconciliación (35 s) antes de que el
 * servidor alcance a contestar — daba `Undetermined` en todo. Aquí el tiempo tiene que ser real.
 */
class TerminalPaymentServiceHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var service: TerminalPaymentService
    private val secureStorage = mockk<SecureStorage>(relaxed = true)

    // La lista durable de verdad vive en disco; aquí se emula con una variable, con la MISMA lógica pura de producción.
    private var pendientes: String? = null
    private fun idsPendientes() = PendientesDeTarjeta.leer(pendientes).map { it.requestId }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.accessToken } returns "token-1"
        every { secureStorage.pendingCardChargesJson } answers { pendientes }
        every { secureStorage.persistPendingCardCharge(any(), any(), any()) } answers {
            pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg()); true
        }
        every { secureStorage.persistCobroQueSiPaso(any(), any(), any(), any()) } answers {
            pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg(), cobrado = true, cobradoEn = arg(3)); true
        }
        every { secureStorage.removePendingCardCharge(any()) } answers {
            pendientes = PendientesDeTarjeta.quitar(pendientes, firstArg())
        }
        service = TerminalPaymentService(secureStorage, OkHttpClient())
        service.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueue(code: Int, body: String = "{}") {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    @Test
    fun `P1 con TIMED_OUT AUTO_RELEASED y UNRESOLVED la terminal esta libre y la venta sigue en duda`() = runBlocking {
        terminalLibreCon("AUTO_RELEASED")
    }

    @Test
    fun `P1 con MANUAL_RELEASE de soporte la terminal esta libre y la venta sigue en duda`() = runBlocking {
        terminalLibreCon("MANUAL_RELEASE")
    }

    private suspend fun terminalLibreCon(code: String) {
        pendientes = PendientesDeTarjeta.agregar(null, "pending", null, "{}")
        enqueue(200, """{"status":"TIMED_OUT","inProgress":false,"failureCode":"$code","outcome":"UNRESOLVED"}""")
        val result = service.resolveOutcome("pending")
        assertTrue("la venta sigue pendiente", result is TerminalPaymentResult.Undetermined)
        assertEquals(listOf("pending"), idsPendientes())
        assertTrue("terminal libre con $code", (result as TerminalPaymentResult.Undetermined).terminalLibreVentaEnDuda)
    }

    @Test
    fun `P2 UNKNOWN servidor viejo y otros codigos no afirman terminal libre`() = runBlocking {
        for (body in listOf(
            """{"status":"UNKNOWN","failureCode":"AUTO_RELEASED","outcome":"UNRESOLVED"}""",
            """{"status":"CANCEL_REQUESTED","failureCode":"MANUAL_RELEASE","outcome":"UNRESOLVED"}""",
            """{"status":"TIMED_OUT","outcome":"UNRESOLVED"}""",
            """{"status":"TIMED_OUT","failureCode":"AUTO_RELEASED"}""",
            """{"status":"TIMED_OUT","failureCode":"FUTURE_CODE","outcome":"UNRESOLVED"}""",
        )) {
            enqueue(200, body)
            val result = service.resolveOutcome("pending")
            assertTrue(result is TerminalPaymentResult.Undetermined)
            assertFalse(body, (result as TerminalPaymentResult.Undetermined).terminalLibreVentaEnDuda)
        }
    }

    // hz:9934d7f6:D2: la búsqueda que se repite sola daba por caído al SERVIDOR y le cerraba «Seleccionar terminal» a la cajera.
    @Test
    fun `D2 la busqueda que se repite sola no dice nada de la conexion, y las demas si`() = runBlocking {
        val monitor = mockk<com.avoqado.pos.core.util.ConnectivityMonitor>(relaxed = true)
        val cliente = OkHttpClient.Builder().addInterceptor(com.avoqado.pos.core.data.network.ConnectivityInterceptor(monitor))
            .retryOnConnectionFailure(false).build()
        val servicio = TerminalPaymentService(secureStorage, cliente).apply { baseUrl = service.baseUrl }
        val respuestas = listOf(
            MockResponse().setResponseCode(500),
            MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST),
            MockResponse().setResponseCode(200).setBody("""{"terminals":[]}"""),
        )
        respuestas.forEach { server.enqueue(it); servicio.fetchOnlineTerminals(background = true, sinOpinar = true) }
        io.mockk.verify { monitor wasNot io.mockk.Called }

        enqueue(500)
        servicio.fetchOnlineTerminals(background = true) // la del arranque del cobro, igual que siempre
        io.mockk.verify(exactly = 1) { monitor.reportServerError() }
    }

    // hz:15ec4b14:D12 (visto en WINDOWS): si se corta sin contestar, «Seleccionar terminal» decía «Error de conexión» en vez de que la tarjeta necesita internet.
    @Test
    fun `D12 el corte sin respuesta es sin red, y una respuesta con error no`() = runBlocking {
        val cliente = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val servicio = TerminalPaymentService(secureStorage, cliente).apply { baseUrl = service.baseUrl }
        // El 500 va primero: tras un corte en una conexión nueva, OkHttp prueba la otra dirección de «localhost» (::1), donde nadie contesta.
        enqueue(500)
        assertEquals(false, (servicio.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error).sinRed)
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(true, (servicio.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error).sinRed)
    }

    private suspend fun charge() = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25)

    @Test
    fun `P1 recupera la cuenta no cobrable desde el resultado de su misma solicitud`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "pending", null, "{}")
        enqueue(200, """{"status":"FAILED","inProgress":false,"failureCode":"REJECTED_ORDER_PAID","outcome":"NOT_CHARGED"}""")
        val result = service.resolveOutcome("pending") as TerminalPaymentResult.Error
        assertTrue(result.cuentaNoCobrable)
        assertEquals("pending", result.requestId)
        assertTrue(idsPendientes().isEmpty())
    }

    @Test
    fun `P1 recupera la orden inexistente desde el rechazo de admision guardado`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "pending", null, "{}")
        enqueue(200, """{"status":"FAILED","inProgress":false,"failureCode":"REJECTED_ORDER_NOT_FOUND","outcome":"NOT_CHARGED"}""")
        val result = service.resolveOutcome("pending") as TerminalPaymentResult.Error
        assertTrue(result.cuentaNoCobrable)
        assertTrue(result.cuentaInexistente)
        assertTrue(idsPendientes().isEmpty())
    }

    @Test
    fun `legacy cancellation or rejected cancellation does not prove no charge`() = runBlocking {
        for (status in listOf("CANCELLED", "FAILED")) {
            pendientes = PendientesDeTarjeta.agregar(null, "pending", null, "{}")
            enqueue(200, """{"status":"$status","inProgress":false,"cancelDisposition":"ACTIVE"}""")
            val result = service.resolveOutcome("pending")
            assertTrue(result is TerminalPaymentResult.Undetermined)
            assertEquals(listOf("pending"), idsPendientes())
            // Drain unused responses if a terminal disposition was resolved immediately.
        }
    }

    @Test
    fun `HTTP success carrying unknown status must not clear protection`() = runBlocking {
        enqueue(200, """{"success":false,"status":"unknown"}""")
        repeat(3) { enqueue(404) }
        assertTrue(charge() is TerminalPaymentResult.Undetermined)
        assertTrue(idsPendientes().isNotEmpty())
    }

    @Test
    fun `late original unknown cannot resurrect an authoritatively resolved request`() = runBlocking {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var queried = 0
        var requestId = ""
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "POST") {
                    requestId = org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                    arrived.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return MockResponse().setBody("""{"status":"unknown"}""")
                }
                queried++
                return MockResponse().setBody(if (queried == 1) """{"status":"COMPLETED","inProgress":false,"paymentId":"paid"}""" else """{"status":"UNKNOWN","inProgress":false}""")
            }
        }
        val posting = async(kotlinx.coroutines.Dispatchers.IO) { charge() }
        assertTrue(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(service.resolveOutcome(requestId) is TerminalPaymentResult.Success)
        release.countDown()
        val late = posting.await()
        assertTrue(late is TerminalPaymentResult.Success)
        // H2 (26-sep): lo probado queda MARCADO hasta que el flujo lo aplique como su pago; lo que no puede es volver a la duda.
        assertEquals(listOf(true), cobrados())
        assertTrue(service.unresolvedRequestIds.isEmpty())
        assertEquals(1, queried)
    }

    @Test
    fun `late A completion preserves B cancellation handle`() = runBlocking {
        val aArrived = java.util.concurrent.CountDownLatch(1)
        val bArrived = java.util.concurrent.CountDownLatch(1)
        val releaseA = java.util.concurrent.CountDownLatch(1)
        val releaseB = java.util.concurrent.CountDownLatch(1)
        var aId = ""
        var bId = ""
        var cancelId: String? = null
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.path!!.endsWith("/cancel")) {
                    cancelId = org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                    releaseB.countDown()
                    return MockResponse().setBody("{}")
                }
                if (request.method == "GET") return MockResponse().setBody("""{"status":"COMPLETED","inProgress":false,"paymentId":"paid-a"}""")
                val id = org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                if (aId.isEmpty()) {
                    aId = id
                    aArrived.countDown()
                    releaseA.await(5, java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    bId = id
                    bArrived.countDown()
                    releaseB.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return MockResponse().setBody("""{"status":"success","paymentId":"paid","requestId":"$id"}""")
            }
        }
        val a = async(kotlinx.coroutines.Dispatchers.IO) { charge() }
        assertTrue(aArrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
        service.resolveOutcome(aId)
        val b = async(kotlinx.coroutines.Dispatchers.IO) { service.sendPaymentToTerminal("t2", 50) }
        assertTrue(bArrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
        releaseA.countDown()
        a.await()
        service.cancelCurrentPayment()
        b.await()
        assertEquals(bId, cancelId)
    }

    @Test
    fun `concurrent service recovery shares one bounded GET cycle`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "pending", null, "{}")
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val queries = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                queries.incrementAndGet()
                arrived.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"status":"COMPLETED","inProgress":false,"paymentId":"paid"}""")
            }
        }
        val first = async(kotlinx.coroutines.Dispatchers.IO) { service.resolveOutcome("pending") }
        assertTrue(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = async { service.resolveOutcome("pending") }
        kotlinx.coroutines.delay(100)
        release.countDown()
        assertTrue(first.await() is TerminalPaymentResult.Success)
        assertTrue(second.await() is TerminalPaymentResult.Success)
        assertEquals(1, queries.get())
    }

    @Test
    fun `success without payment evidence recovers status and retains journal`() = runBlocking {
        enqueue(200, """{"status":"success"}""")
        enqueue(200, """{"status":"UNKNOWN","inProgress":false}""")
        assertTrue(charge() is TerminalPaymentResult.Undetermined)
        assertTrue(idsPendientes().isNotEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `cancel after venue switch targets original attempt venue`() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val postSeen = java.util.concurrent.CountDownLatch(1)
        var cancelPath: String? = null
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.path!!.endsWith("/cancel")) {
                    cancelPath = request.path
                    gate.countDown()
                    return MockResponse().setBody("{}")
                }
                postSeen.countDown()
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setBody("""{"status":"success","paymentId":"paid"}""")
            }
        }
        val charging = async(kotlinx.coroutines.Dispatchers.IO) { charge() }
        assertTrue(postSeen.await(5, java.util.concurrent.TimeUnit.SECONDS))
        every { secureStorage.venueId } returns "other-venue"
        service.cancelCurrentPayment()
        charging.await()
        assertEquals("/api/v1/mobile/venues/venue-1/terminal-payment/cancel", cancelPath)
    }

    @Test
    fun `failed durable write sends no authorization`() = runBlocking {
        every { secureStorage.persistPendingCardCharge(any(), any(), any()) } returns false
        val result = charge()
        assertTrue(result is TerminalPaymentResult.Error)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `recovery after venue switch uses original venue`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(
            null, "original-request", null, """{"requestId":"original-request","venueId":"original-venue"}""",
        )
        enqueue(200, """{"status":"COMPLETED","inProgress":false,"paymentId":"paid"}""")
        service.resolveOutcome("original-request")
        assertEquals("/api/v1/mobile/venues/original-venue/terminal-payment/original-request", server.takeRequest().path)
    }

    @Test
    fun `accepted cancellation permits a deliberate new attempt`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "cancelled-request", null, "{}")
        enqueue(200, """{"status":"CANCELLED","inProgress":false,"cancelDisposition":"ACCEPTED"}""")
        assertTrue(service.resolveOutcome("cancelled-request") is TerminalPaymentResult.Error)
        assertTrue(idsPendientes().isEmpty())
        enqueue(200, """{"success":true,"status":"success","paymentId":"new-payment"}""")
        assertTrue(charge() is TerminalPaymentResult.Success)
    }

    // MARK: - sendPaymentToTerminal: el `when (responseCode)`

    @Test
    fun `un 503 NO es fracaso — va a consultar el estado durable`() = runBlocking {
        // 1) el cobro: 503 (ngrok mientras el backend reiniciaba)
        enqueue(503, """{"message":"Service Unavailable"}""")
        // 2) la consulta: el server SÍ tenía el pago COMPLETED
        enqueue(200, """{"success":true,"inProgress":false,"status":"COMPLETED","paymentId":"pay-tarde"}""")

        val result = charge()

        assertTrue("un 503 con la terminal ya cobrada debe ser ÉXITO", result is TerminalPaymentResult.Success)
        assertEquals("pay-tarde", (result as TerminalPaymentResult.Success).paymentId)
        assertEquals(2, server.requestCount) // cobró una vez y preguntó una vez
        assertTrue("desenlace resuelto ⇒ entrada liberada", service.unresolvedRequestIds.isEmpty())
    }

    @Test
    fun `un 503 con el cobro rechazado se propaga como error real`() = runBlocking {
        enqueue(503)
        enqueue(200, """{"success":true,"inProgress":false,"status":"FAILED"}""")

        val result = charge()

        assertTrue(result is TerminalPaymentResult.Error)
        assertTrue("consta que no se cobró", service.unresolvedRequestIds.isEmpty())
    }

    @Test
    fun `un 503 con el server tambien caido queda INDETERMINADO y conserva la llave`() = runBlocking {
        enqueue(503)
        repeat(3) { enqueue(500) } // la consulta tampoco se puede responder

        val result = charge()

        assertTrue("sin poder saber, jamás fracaso", result is TerminalPaymentResult.Undetermined)
        // 🔴 La entrada SOBREVIVE: es lo que frena el siguiente cobro a ciegas de ESA venta.
        assertEquals(listOf((result as TerminalPaymentResult.Undetermined).requestId), service.unresolvedRequestIds)
    }

    @Test
    fun `404 and generic 409 after POST remain unknown`() = runBlocking {
        for (code in listOf(400, 404, 409, 422)) {
            pendientes = null
            enqueue(code)
            repeat(3) { enqueue(404) }
            val result = charge()
            assertTrue(result is TerminalPaymentResult.Undetermined)
            assertEquals(listOf((result as TerminalPaymentResult.Undetermined).requestId), idsPendientes())
        }
    }

    // MARK: - 409 TERMINAL_BUSY al CREAR el intento: correlacionado por request

    /**
     * El cuerpo del 409. Con [scope] es el del SERVIDOR del 20-oct en adelante (`details` lleva el bloqueador y el alcance,
     * `terminal-payment.mobile.controller.ts`); sin él, el de un servidor viejo, que no manda `details`.
     */
    private fun busyBody(blockerId: String, scope: String? = null): String {
        val bloqueador = """{"requestId":"$blockerId","amountCents":12550,"senderDevice":"Sunmi D3","ageSeconds":200}"""
        val details = scope?.let { ""","details":{"blockingRequest":$bloqueador,"scope":"$it"}""" }.orEmpty()
        return """{"success":false,"status":"failed","code":"TERMINAL_BUSY","errorMessage":"La terminal t1 está ocupada por un cobro de ${'$'}125.50 enviado hace 3 min desde Sunmi D3","message":"La terminal t1 está ocupada por un cobro de ${'$'}125.50 enviado hace 3 min desde Sunmi D3","blockingRequest":$bloqueador$details}"""
    }

    // MARK: - C1 (22-oct): «Terminal ocupada» con salida — el id del cobro que ocupa viaja hasta la pantalla

    @Test
    fun `P1 el 409 ocupada conserva el id del cobro que ocupa la terminal`() = runBlocking {
        // Servidor nuevo (con `details.scope`) y servidor viejo (sin `details`): el id del bloqueador llega igual; el
        // alcance es opcional y sin él queda en null.
        for ((cuerpo, alcance) in listOf(busyBody("otra-solicitud", scope = "TERMINAL") to "TERMINAL", busyBody("otra-solicitud") to null)) {
            enqueue(409, cuerpo)
            val antes = server.requestCount
            val result = charge()
            assertTrue("$result", result is TerminalPaymentResult.Error)
            val error = result as TerminalPaymentResult.Error
            assertEquals(BloqueadorDeCobro(requestId = "otra-solicitud", scope = alcance), error.bloqueador)
            // Lo de siempre no cambia: consta que ESTE cobro no se creó, no se guarda nada y no se pregunta nada.
            assertTrue(error.noSeCreo)
            assertTrue(error.message, error.message.contains("NO se envió"))
            assertTrue(idsPendientes().isEmpty())
            assertEquals(antes + 1, server.requestCount)
        }
    }

    @Test
    fun `P1 el 409 de la orden llega del servidor con su texto y el id de su cobro pendiente`() = runBlocking {
        enqueue(409, busyBody("cobro-de-la-orden", scope = "ORDER"))
        val result = charge()
        assertTrue("$result", result is TerminalPaymentResult.Error)
        val error = result as TerminalPaymentResult.Error
        assertEquals("Esta venta tiene un cobro pendiente de confirmar.", error.message)
        assertEquals(BloqueadorDeCobro(requestId = "cobro-de-la-orden", scope = "ORDER"), error.bloqueador)
        assertTrue(idsPendientes().isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `P1 la consulta que nunca recibe respuesta es sin red y un 500 no lo es`() = runBlocking {
        // Fix round 1 de C1 (O1): el MISMO criterio que ya usa la app (`ConsultaDeEstado.sinRespuesta`). Sólo la ausencia de
        // TODA respuesta es falta de red; un 5xx es el servidor contestando.
        repeat(3) { enqueue(500) }
        val conServidor = service.resolveOutcome("r-x")
        assertTrue("$conServidor", conServidor is TerminalPaymentResult.Undetermined)
        assertFalse("un 500 SÍ es una respuesta del servidor", (conServidor as TerminalPaymentResult.Undetermined).sinRed)

        // Nadie escucha en ese puerto: ninguna de las tres consultas recibe respuesta.
        val puertoCerrado = java.net.ServerSocket(0).use { it.localPort }
        service.baseUrl = "http://127.0.0.1:$puertoCerrado/api/v1"
        val sinRespuesta = service.resolveOutcome("r-x")
        assertTrue("$sinRespuesta", sinRespuesta is TerminalPaymentResult.Undetermined)
        assertTrue("sin ninguna respuesta = sin red", (sinRespuesta as TerminalPaymentResult.Undetermined).sinRed)
    }

    @Test
    fun `un 409 TERMINAL_BUSY que nombra OTRA solicitud no es incertidumbre — se libera la llave y no se pregunta`() = runBlocking {
        enqueue(409, busyBody("otra-solicitud"))
        repeat(3) { enqueue(404) } // si el servicio fuera a preguntar, esto lo volvería Undetermined
        val result = charge()
        assertTrue("$result", result is TerminalPaymentResult.Error)
        val message = (result as TerminalPaymentResult.Error).message
        assertTrue(message, message.contains("\$125.50") && message.contains("3 min") && message.contains("Sunmi D3"))
        assertTrue(message, message.contains("NO se envió"))
        assertTrue(idsPendientes().isEmpty())
        assertEquals(1, server.requestCount) // ni una consulta de estado: consta que nada se envió
    }

    @Test
    fun `un 409 TERMINAL_BUSY que nombra ESTA MISMA solicitud sigue siendo incertidumbre`() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "GET") return MockResponse().setResponseCode(404)
                val id = org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                return MockResponse().setResponseCode(409).setBody(busyBody(id))
            }
        }
        val result = charge()
        assertTrue("$result", result is TerminalPaymentResult.Undetermined)
        assertEquals(listOf((result as TerminalPaymentResult.Undetermined).requestId), idsPendientes())
    }

    @Test
    fun `un 409 TERMINAL_BUSY sin solicitud nombrada (server viejo) sigue siendo incertidumbre`() = runBlocking {
        enqueue(409, """{"success":false,"status":"failed","code":"TERMINAL_BUSY","message":"ocupada"}""")
        repeat(3) { enqueue(404) }
        val result = charge()
        assertTrue("$result", result is TerminalPaymentResult.Undetermined)
        assertEquals(listOf((result as TerminalPaymentResult.Undetermined).requestId), idsPendientes())
    }

    @Test
    fun `tras cancelar, un 409 que nombra OTRA solicitud sigue sin ser incertidumbre — este intento nunca se creo`() = runBlocking {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.path!!.endsWith("/cancel")) {
                    release.countDown()
                    return MockResponse().setResponseCode(404).setBody("{}")
                }
                if (request.method == "GET") return MockResponse().setResponseCode(404)
                arrived.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setResponseCode(409).setBody(busyBody("otra-solicitud"))
            }
        }
        val inFlight = async(kotlinx.coroutines.Dispatchers.IO) { charge() }
        assertTrue(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
        service.cancelCurrentPayment()
        val result = inFlight.await()
        assertTrue("$result", result is TerminalPaymentResult.Error)
        assertTrue(idsPendientes().isEmpty())
    }

    @Test
    fun `unresolved sale cannot POST again on another terminal after restart`() = runBlocking {
        // 🔴 Founder, 25-sep: lo que frena es el pendiente de ESA venta, en cualquier terminal. Antes CUALQUIER pendiente
        // frenaba CUALQUIER cobro (la llave era una sola); el de otra venta ya no — ver las pruebas de abajo.
        pendientes = PendientesDeTarjeta.agregar(null, "old-request", "order-9", """{"requestId":"old-request","orderId":"order-9"}""")
        enqueue(200, """{"success":true,"status":"success"}""")
        val result = service.sendPaymentToTerminal(terminalId = "t2", amountCents = 25, orderId = "order-9")
        assertTrue(result is TerminalPaymentResult.Undetermined)
        assertEquals(listOf("old-request"), idsPendientes())
        assertEquals(0, server.requestCount)
    }

    // MARK: - Varios pendientes: sólo espera la MISMA venta (founder, 25-sep)

    @Test
    fun `P1 un pendiente de OTRA venta no impide mandar el cobro de esta`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "r-viejo", "orden-7", """{"requestId":"r-viejo","orderId":"orden-7"}""")
        enqueue(200, """{"success":true,"status":"success","paymentId":"new-payment"}""")

        val resultado = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "orden-8")

        assertTrue("el cobro de ESTA venta salió", resultado is TerminalPaymentResult.Success)
        assertEquals("POST", server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)?.method)
        assertTrue("el pendiente de la otra venta se conserva", "r-viejo" in idsPendientes())
    }

    @Test
    fun `P1 un pendiente de ESTA venta sí frena el cobro`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "r-viejo", "orden-8", """{"requestId":"r-viejo","orderId":"orden-8"}""")

        val resultado = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "orden-8")

        assertTrue(resultado is TerminalPaymentResult.Undetermined)
        assertEquals("r-viejo", (resultado as TerminalPaymentResult.Undetermined).requestId)
        assertEquals("no salió ningún POST", 0, server.requestCount)
    }

    @Test
    fun `P1 un desenlace tardío sólo toca SU cobro`() {
        pendientes = PendientesDeTarjeta.agregar(null, "r1", "orden-7", "{}")
        pendientes = PendientesDeTarjeta.agregar(pendientes, "r2", "orden-8", "{}")

        service.aplicarDesenlaceTardio("r1", com.avoqado.pos.payment.domain.CardChargeOutcome.NotCharged("no se cobró"))

        assertEquals(listOf("r2"), service.unresolvedRequestIds)
    }

    @Test
    fun `P1 un exito tardio re-armado sigue siendo de SU venta y conserva su importe`() = runBlocking {
        // 🔴 El pasillo 2 del 2026-08-10: el cajero canceló, la terminal cobró tarde. Desde N1 el éxito MARCA la entrada al
        // llegar (antes la soltaba y el ViewModel la volvía a poner); re-armarla conserva SU orden y SU importe — sin eso,
        // la MISMA venta ya no esperaba.
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-tarde"}""")
        val exito = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "orden-8")
        val rid = (exito as TerminalPaymentResult.Success).requestId!!
        assertEquals("N1: el éxito la MARCA hasta que el flujo la adopte", listOf(true), cobrados())

        service.aplicarDesenlaceTardio(rid, CardChargeOutcome.Charged("pay-tarde"), aunSiFueDeclarado = true)

        assertEquals("la MISMA venta vuelve a esperar", rid, service.pendienteDeLaVenta("orden-8"))
        assertEquals(25, service.contextoDe(rid)?.amountCents)
    }

    @Test
    fun `P2 una llave en blanco nunca se escribe`() {
        // No se puede consultar (el GET iría sin id) y la venta siguiente se quedaría con un aviso que nadie resuelve.
        service.aplicarDesenlaceTardio("   ", CardChargeOutcome.Charged("pay-1"), aunSiFueDeclarado = true)

        assertTrue(idsPendientes().isEmpty())
    }

    @Test
    fun `P1 un desenlace tardio INCIERTO re-arma SU entrada ya soltada, con su venta e importe`() = runBlocking {
        // Revisión de B2 (Minor 8): también el camino de la DUDA (no declarado, entrada ya soltada) re-arma, y el
        // contexto vuelve de lo que el proceso recordó al soltarla. (Desde N1 un éxito ya no suelta: la suelta un «no se cobró».)
        enqueue(503)
        enqueue(200, """{"success":true,"inProgress":false,"status":"FAILED","outcome":"NOT_CHARGED","outcomeEvidence":"PROCESSOR_DECLINED"}""")
        val rechazo = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "orden-8")
        val rid = (rechazo as TerminalPaymentResult.Error).requestId!!
        assertTrue("consta que no se cobró: se suelta", idsPendientes().isEmpty())

        assertTrue(service.aplicarDesenlaceTardio(rid, CardChargeOutcome.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE)))

        assertTrue(rid in service.unresolvedRequestIds)
        assertEquals("orden-8", service.contextoDe(rid)?.orderId)
        assertEquals(25, service.contextoDe(rid)?.amountCents)
    }

    @Test
    fun `P2 si el disco no escribe, el desenlace tardio lo dice con false`() {
        every { secureStorage.persistPendingCardCharge(any(), any(), any()) } returns false

        assertFalse(service.aplicarDesenlaceTardio("r1", CardChargeOutcome.Undetermined("sin confirmar")))
        assertTrue(idsPendientes().isEmpty())
    }

    @Test
    fun `resolving an old request does not clear a newer pending charge`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "new-request", null, "{}")
        enqueue(200, """{"status":"COMPLETED","inProgress":false,"paymentId":"old-payment"}""")
        service.resolveOutcome("old-request")
        assertEquals("el más nuevo sigue en duda", listOf("new-request"), service.unresolvedRequestIds)
        // N2 (Codex r2): ausencia no es «Entendido» — el viejo que SÍ pasó vuelve, confirmado, dentro de su ventana.
        assertEquals(listOf("new-request" to false, "old-request" to true), PendientesDeTarjeta.leer(pendientes).map { it.requestId to it.cobrado })
    }

    @Test
    fun `un cobro exitoso libera la llave y trae los datos del recibo`() = runBlocking {
        enqueue(
            200,
            """{"success":true,"status":"success","paymentId":"pay-1","transactionId":"tx-1",
               "cardDetails":{"lastFour":"4242","brand":"VISA"},
               "receipt":{"receiptUrl":"https://dash/r/abc","receiptAccessKey":"abc"}}""",
        )

        val result = charge()

        val success = result as TerminalPaymentResult.Success
        assertEquals("pay-1", success.paymentId)
        assertEquals("4242", success.cardLastFour)
        assertEquals("https://dash/r/abc", success.receiptUrl)
        assertTrue(service.unresolvedRequestIds.isEmpty())
    }

    // MARK: - getPaymentStatus: el mapeo

    @Test
    fun `200 se mapea a Known con su estado y paymentId`() = runBlocking {
        enqueue(200, """{"success":true,"inProgress":false,"status":"COMPLETED","paymentId":"pay-9"}""")

        val probe = service.getPaymentStatus("req-1")

        assertEquals(ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "pay-9"), probe)
    }

    @Test
    fun `200 en curso se mapea a Known inProgress`() = runBlocking {
        enqueue(200, """{"success":true,"inProgress":true,"status":"SENT"}""")

        val probe = service.getPaymentStatus("req-1")

        assertEquals(ChargeStatusProbe.Known("SENT", inProgress = true, paymentId = null), probe)
    }

    @Test
    fun `404 se mapea a NotFound — y NO a Unreachable`() = runBlocking {
        enqueue(404, """{"success":false,"status":"NOT_FOUND"}""")

        assertEquals(ChargeStatusProbe.NotFound, service.getPaymentStatus("req-1"))
    }

    @Test
    fun `un 5xx en la consulta es Unreachable, NUNCA NotFound`() = runBlocking {
        // Colapsar los dos era el bug de fondo: un server caído parecía "no se cobró".
        enqueue(500)

        assertEquals(ChargeStatusProbe.Unreachable, service.getPaymentStatus("req-1"))
    }

    @Test
    fun `un 401 en la consulta tambien es Unreachable`() = runBlocking {
        enqueue(401)

        assertEquals(ChargeStatusProbe.Unreachable, service.getPaymentStatus("req-1"))
    }

    @Test
    fun `sin sesion no se inventa un desenlace`() = runBlocking {
        every { secureStorage.venueId } returns null

        assertEquals(ChargeStatusProbe.Unreachable, service.getPaymentStatus("req-1"))
    }

    // MARK: - resolveOutcome sobre HTTP real

    /**
     * D2 (mesas40, 14-oct): la consulta AUTOMÁTICA de «Cobro sin confirmar» corre sola cada 5 s. Con el interceptor REAL:
     * un 403 suyo no puede sacar el aviso global de permisos encima de la pantalla del cajero — y sigue sin saberse.
     */
    @Test
    fun `D2 un 403 de la consulta en segundo plano no abre el aviso de permisos y queda sin saberse`() = runBlocking {
        val avisos = com.avoqado.pos.core.data.network.ErrorNotifier()
        val conInterceptor = TerminalPaymentService(
            secureStorage,
            OkHttpClient.Builder()
                .addInterceptor(ForbiddenInterceptor(avisos, mockk(relaxed = true)))
                .build(),
        )
        conInterceptor.baseUrl = server.url("/api/v1").toString().trimEnd('/')
        val prohibido = """{"error":"Forbidden","message":"Permission 'payments:read' required","required":"payments:read"}"""
        repeat(3) { enqueue(403, prohibido) }

        val result = conInterceptor.resolveOutcome("req-1", enSegundoPlano = true)

        assertTrue("un 403 no prueba nada del cobro: $result", result is TerminalPaymentResult.Undetermined)
        assertNull("sin aviso de permisos encima del cajero", avisos.forbiddenError.value)
        repeat(3) { assertEquals("1", server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER)) }

        // Control: la consulta del BOTÓN sí lo muestra (el cajero la pidió), así que el interceptor está vivo en esta prueba.
        enqueue(403, prohibido)
        conInterceptor.getPaymentStatus("req-1")
        assertEquals(null, server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertTrue(avisos.forbiddenError.value != null)
    }

    @Test
    fun `resolveOutcome insiste mientras la solicitud siga en curso`() = runBlocking {
        enqueue(200, """{"success":true,"inProgress":true,"status":"PENDING"}""")
        enqueue(200, """{"success":true,"inProgress":true,"status":"SENT"}""")
        enqueue(200, """{"success":true,"inProgress":false,"status":"COMPLETED","paymentId":"pay-3"}""")

        val result = service.resolveOutcome("req-1")

        assertEquals("pay-3", (result as TerminalPaymentResult.Success).paymentId)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `un 404 sostenido NO declara que no se cobro — queda indeterminado`() = runBlocking {
        repeat(3) { enqueue(404) }

        val result = service.resolveOutcome("req-1")

        // Ausencia ≠ prueba: entre que el request llega y la fila se escribe hay una ventana.
        assertTrue(result is TerminalPaymentResult.Undetermined)
    }

    // MARK: - EL CLIENTE de la venta viaja en el cuerpo del relay
    //
    // 🔴 El defecto: el cajero elegía "Juan Pérez" en el carrito, cobraba $100 con
    // TARJETA sin productos, y la orden `FAST-*` nacía anónima. El EFECTIVO sí lo
    // mandaba (`recordFastCashPayment(..., customerId = attachedCustomerId)`); la
    // tarjeta, no. Se perdían historial de compra, CFDI y atribución — y nadie se
    // entera, porque el ticket sale perfecto.
    //
    // Se prueba sobre el cuerpo REAL que sale por el socket (MockWebServer), no sobre
    // un constructor paralelo: es el único que garantiza lo que ve el server.

    private fun cuerpoDelCobro(): String = server.takeRequest().body.readUtf8()

    @Test
    fun `el relay lleva el cliente congelado de la venta`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, customerId = "cmcustomer123")

        val cuerpo = cuerpoDelCobro()
        assertTrue("el cuerpo debe llevar el cliente, y no lo lleva: $cuerpo", cuerpo.contains("\"customerId\":\"cmcustomer123\""))
    }

    @Test
    fun `una venta anonima NO manda la llave customerId`() = runBlocking {
        // Regresión del contrato: la venta anónima es el 99% de los cobros. Mandar
        // `customerId: null` NO es equivalente a no mandarlo — el cuerpo de siempre se
        // conserva byte a byte porque la llave sencillamente no aparece.
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25)

        val cuerpo = cuerpoDelCobro()
        assertFalse("una venta anónima no puede mandar la llave: $cuerpo", cuerpo.contains("customerId"))
    }

    @Test
    fun `un cliente en blanco vale como venta anonima`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, customerId = "   ")

        val cuerpo = cuerpoDelCobro()
        assertFalse("un id en blanco no es un cliente: $cuerpo", cuerpo.contains("customerId"))
    }

    /** hz:f0195707:D2: quien recomendó viaja junto a la clienta; sin él, el cuerpo no cambia. */
    @Test
    fun `el relay lleva el codigo de quien recomendo, y sin el no manda la llave`() = runBlocking {
        repeat(2) { enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""") }

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, customerId = "cmcustomer123", referralCode = "ANA-2026")
        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, customerId = "cmcustomer123")

        assertTrue(cuerpoDelCobro().contains("\"referralCode\":\"ANA-2026\""))
        assertFalse(cuerpoDelCobro().contains("referralCode"))
    }

    // MARK: - D53: el cobro de vales lleva el saldo que la caja espera (hz:e9ce0be7:D53)

    @Test
    fun `D53 el cobro lleva el saldo esperado de la orden cuando se lo pasan`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 8000, orderId = "order-vales", expectedBalanceBeforeCents = 8000)

        val cuerpo = cuerpoDelCobro()
        assertTrue("el cuerpo debe llevar el saldo esperado: $cuerpo", cuerpo.contains("\"expectedBalanceBeforeCents\":8000"))
    }

    @Test
    fun `D53 un cobro que no es de vales NO manda la llave expectedBalanceBeforeCents`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")

        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "order-1")

        val cuerpo = cuerpoDelCobro()
        assertFalse("el cuerpo de siempre no lleva la llave: $cuerpo", cuerpo.contains("expectedBalanceBeforeCents"))
    }

    @Test
    fun `D5 Pedidos Cobrar manda lo que faltaba segun su pantalla en el cuerpo, y un cobro sin el dato no lleva la llave`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")
        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 2500, orderId = "orden-abierta", expectedRemainingCents = 2500)
        val conDato = cuerpoDelCobro()
        assertTrue("el cuerpo debe llevar lo que faltaba: $conDato", conDato.contains("\"expectedRemainingCents\":2500"))
        assertFalse("el dato de vales no viaja: $conDato", conDato.contains("expectedBalanceBeforeCents"))
    }

    @Test
    fun `D5 un cobro sin lectura de pantalla NO manda la llave expectedRemainingCents`() = runBlocking {
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-1"}""")
        service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "order-1")
        val cuerpo = cuerpoDelCobro()
        assertFalse("el cuerpo de siempre no lleva la llave: $cuerpo", cuerpo.contains("expectedRemainingCents"))
    }

    @Test
    fun `P1 D53 el 412 de la cuenta que cambio se ensena tal cual y suelta la llave porque el cobro no se creo`() = runBlocking {
        val texto = "La cuenta AREA-80 cambió mientras se cobraba: ahora falta \$79.50. No se cobró la tarjeta. Sal del cobro y cobra el saldo pendiente."
        server.enqueue(MockResponse().setResponseCode(412).setBody(
            """{"success":false,"status":"failed","code":"ORDER_BALANCE_CHANGED","message":"$texto","errorMessage":"$texto","details":{"requestId":"__RID__","remainingCents":7950,"expectedBalanceBeforeCents":8000}}""",
        ))

        val result = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 8000, orderId = "order-vales", expectedBalanceBeforeCents = 8000)

        assertTrue("$result", result is TerminalPaymentResult.Error)
        assertEquals(texto, (result as TerminalPaymentResult.Error).message)
        assertTrue("la llave se soltó: el SERVIDOR no creó el cobro", idsPendientes().isEmpty())
    }

    // MARK: - hz:bdd815fd:D4 · la cuenta cambió: «no se creó» y el saldo nuevo viajan al flujo

    private fun respondeCuentaCambio(remainingCents: Int, nombrar: (String) -> String = { it }) {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "GET") return MockResponse().setResponseCode(404)
                val id = org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                val texto = "La cuenta AREA-80 cambió mientras se cobraba: ahora falta \$79.50. No se cobró la tarjeta."
                return MockResponse().setResponseCode(412).setBody(
                    """{"success":false,"code":"ORDER_BALANCE_CHANGED","message":"$texto","errorMessage":"$texto","details":{"requestId":"${nombrar(id)}","remainingCents":$remainingCents,"expectedBalanceBeforeCents":8000}}""",
                )
            }
        }
    }

    @Test
    fun `P1 D4 el 412 de la cuenta que cambio nombrando ESTA solicitud consta como no creado y trae el saldo del SERVIDOR`() = runBlocking {
        respondeCuentaCambio(remainingCents = 7950)

        val result = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 8000, orderId = "order-vales", expectedBalanceBeforeCents = 8000)

        val error = result as TerminalPaymentResult.Error
        assertTrue("el SERVIDOR no creó el cobro", error.noSeCreo)
        assertTrue("es la cuenta que cambió", error.cuentaCambio)
        assertEquals("el 412 conserva el saldo numérico", 7950, error.remainingCents)
        assertTrue(error.message, error.message.startsWith("La cuenta AREA-80 cambió"))
        assertTrue("la llave se soltó", idsPendientes().isEmpty())
        assertEquals("no hay nada que consultar", 1, server.requestCount)
    }

    @Test
    fun `D4 un 412 de la cuenta que cambio que nombra OTRA solicitud no se toma como la salida de esta`() = runBlocking {
        respondeCuentaCambio(remainingCents = 7950) { "otra-solicitud" }

        val result = service.sendPaymentToTerminal(terminalId = "t1", amountCents = 8000, orderId = "order-vales", expectedBalanceBeforeCents = 8000)

        val error = result as TerminalPaymentResult.Error
        assertFalse("sin correlación no prueba nada de ésta", error.cuentaCambio)
        assertFalse(error.noSeCreo)
        assertNull(error.remainingCents)
    }

    // MARK: - La sonda de terminales corre SOLA
    //
    // Medido el 2026-08-16 en hardware: un CASHIER cobrando veía, en la pantalla
    // de PROPINA, el modal "No tienes permiso — pídele a un administrador que te
    // active «tpv:read»". Nadie pidió esa consulta: la dispara el arranque del
    // cobro para saber si hay terminales conectadas, y `tpv:read` es el permiso
    // de ADMINISTRAR terminales, que un cajero no tiene. Marcada como de fondo,
    // el interceptor global la deja pasar sin diálogo.

    @Test
    fun `la sonda automatica viaja marcada como tarea de fondo`() = runBlocking {
        enqueue(200, """{"success":true,"terminals":[]}""")

        service.fetchOnlineTerminals(background = true)

        assertEquals("1", server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `elegir Cobrar con terminal NO va marcada — ese 403 si tiene que verse`() = runBlocking {
        enqueue(200, """{"success":true,"terminals":[]}""")

        service.fetchOnlineTerminals()

        assertNull(server.takeRequest().getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `P2 la lista de terminales usa el cliente corto`() = runBlocking {
        // C4 (P7, 22-oct): la lista iba por el cliente de 310 s, el del cobro, que espera a que alguien pase la tarjeta.
        // Una CONSULTA no espera a nadie: un servidor que acepta la conexión y no contesta dejaba «Buscando terminales…»
        // minutos. Con el cliente corto en la RED (`listClient`: 5 s de conexión, 8 s sin recibir nada) se rinde y ofrece
        // «Reintentar». Sin tope de llamada entera: la espera del PIN del override no cuenta (prueba de abajo).
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"success":true,"terminals":[]}""")
                .setHeadersDelay(12, java.util.concurrent.TimeUnit.SECONDS),
        )

        val inicio = System.nanoTime()
        val r = service.fetchOnlineTerminals()
        val ms = (System.nanoTime() - inicio) / 1_000_000

        assertTrue("una lista que no contesta es un error, no una lista (fue $r)", r is TerminalListResult.Error)
        assertTrue("y se rinde en 11 s como mucho (tardó $ms ms)", ms <= 11_000)
    }

    @Test
    fun `P1 sin payments create la lista de terminales abre el teclado del gerente y con el PIN lista`() = runBlocking {
        // C4, fix 0 (duda 3): el tope corto de P7 mide la RED, no la llamada entera. Un mesero sin `payments:create` toca
        // «Cobrar con terminal»: el 403 overridable abre el teclado del override (dentro del `ForbiddenInterceptor`, que
        // bloquea el hilo de red hasta que el gerente teclea) y el reintento con el token lista. El gerente tarda MÁS de
        // 10 s en llegar: con un tope de llamada entera (`callTimeout`) o con la marca de no esperar PIN, esto moría.
        val gerente = object : com.avoqado.pos.core.data.network.ManagerOverrideCoordinator(mockk(relaxed = true)) {
            var pidio: String? = null
            override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
                pidio = permission
                Thread.sleep(11_000) // el gerente viene del otro lado del local
                return "tok-gerente"
            }
        }
        val conOverride = TerminalPaymentService(
            secureStorage,
            OkHttpClient.Builder()
                .addInterceptor(ForbiddenInterceptor(com.avoqado.pos.core.data.network.ErrorNotifier(), gerente))
                .build(),
        )
        conOverride.baseUrl = service.baseUrl
        enqueue(
            403,
            """{"error":"Forbidden","message":"Permission 'payments:create' required","required":"payments:create","userRole":"WAITER","overridable":true}""",
        )
        enqueue(200, """{"success":true,"terminals":[{"terminalId":"t1","name":"Terminal 1"}]}""")

        val r = conOverride.fetchOnlineTerminals()

        assertEquals("se pidió el PIN del gerente para ESTE permiso", "payments:create", gerente.pidio)
        assertTrue("con el PIN, la lista llega aunque el gerente tardó más de 10 s (fue $r)", r is TerminalListResult.Success)
        assertEquals(listOf("t1"), (r as TerminalListResult.Success).terminals.map { it.terminalId })
        server.takeRequest()
        assertEquals("el reintento lleva el token del gerente", "tok-gerente", server.takeRequest().getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
    }

    @Test
    fun `D28 con el PIN el 503 de admision del reenvio se sigue reintentando con el MISMO requestId y cobra`() = runBlocking {
        // hz:a3cf9914:D28: el reenvío con el PIN sale marcado (encabezado propio). El reintento de admisión del cobro lee su
        // 503 igual que siempre: la marca no le cambia nada.
        val gerente = object : com.avoqado.pos.core.data.network.ManagerOverrideCoordinator(mockk(relaxed = true)) {
            override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? = "tok-gerente"
        }
        val conOverride = TerminalPaymentService(
            secureStorage,
            OkHttpClient.Builder()
                .addInterceptor(ForbiddenInterceptor(com.avoqado.pos.core.data.network.ErrorNotifier(), gerente))
                .build(),
        )
        conOverride.baseUrl = service.baseUrl
        val ids = mutableListOf<String>()
        val tokens = mutableListOf<String?>()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.method == "GET") return MockResponse().setResponseCode(404)
                ids += org.json.JSONObject(request.body.readUtf8()).getString("requestId")
                tokens += request.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER)
                return when (ids.size) {
                    1 -> MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(
                        """{"error":"Forbidden","message":"Permission 'payments:create' required","required":"payments:create","userRole":"WAITER","overridable":true}""",
                    )
                    2 -> MockResponse().setResponseCode(503)
                        .setBody("""{"success":false,"code":"TERMINAL_PAYMENT_ADMISSION_RETRY","message":"Vuelve a intentarlo"}""")
                    else -> MockResponse().setBody("""{"success":true,"status":"success","paymentId":"pay-1"}""")
                }
            }
        }

        val r = conOverride.sendPaymentToTerminal(terminalId = "t1", amountCents = 25)

        assertTrue("$r", r is TerminalPaymentResult.Success)
        assertEquals(3, ids.size)
        assertEquals("los tres POST son el mismo cobro", 1, ids.toSet().size)
        assertEquals(listOf(null, "tok-gerente"), tokens.take(2))
    }
    // ══════════════════════════════════════════════════════════════════════════════════════
    // La declaración del cajero, contra un SERVIDOR REAL. Las del ViewModel sustituyen el
    // servicio entero, así que no ven nada de esto — crítica de Codex que resultó exacta: un
    // sabotaje sobre el mapeo del 401 no tumbaba ninguna prueba.
    // ══════════════════════════════════════════════════════════════════════════════════════

    @Test
    fun `una declaracion aceptada libera y suelta la llave`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(200, """{"success":true,"released":true,"status":"FAILED"}""")

        val r = service.declararNoCobrado("req-1")

        assertEquals(ResultadoDeDeclaracion.Liberada, r)
        assertTrue("la entrada se suelta sólo cuando el servidor lo acredita", idsPendientes().isEmpty())
        val pedido = server.takeRequest()
        assertEquals("POST", pedido.method)
        assertTrue(pedido.path!!.endsWith("/terminal-payment/req-1/release"))
        // 🔴 P1 de Codex: la petición prohíbe el reenvío automático tras refrescar la sesión.
        assertEquals("1", pedido.getHeader("X-No-Auto-Retry"))
    }

    // hz:736a17d8:D6 (Codex r3 #1): la respuesta de la declaración se perdió y la mesa se enteró al reabrir; una consulta anterior seguía en vuelo.
    @Test
    fun `si la mesa se entera al reabrir, un INDETERMINADO viejo tampoco repone la llave y un cobro tardio si`() {
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", "orden-8", "{}")

        service.soltarSinCobro("req-1")
        service.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE))
        assertTrue("la consulta vieja no la revive", idsPendientes().isEmpty())
        assertNull(service.pendienteDeLaVenta("orden-8"))

        service.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Charged("pay-1"), aunSiFueDeclarado = true)
        assertTrue("el dinero probado manda", service.yaCobrado("req-1"))
    }

    @Test
    fun `tras declarar, rearmar con un resultado INDETERMINADO viejo NO repone la llave`() = runBlocking {
        // 🔴 P2 de Codex (20-sep): mi cierre anterior puso la guarda en `armarLlaveSiLibre`, pero la
        // ruta REAL del callback obsoleto era `rearmUnresolvedCharge` (hoy `aplicarDesenlaceTardio`).
        // Flujo A vivo → otro flujo declara A y libera → llega `Undetermined(A)` al flujo viejo → la
        // siguiente venta volvía a mostrar el pendiente que se acababa de liberar.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(200, """{"released":true}""")
        service.declararNoCobrado("req-1")
        assertTrue(idsPendientes().isEmpty())

        service.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE))

        assertTrue("lo declarado no vuelve a la lista por la ruta obsoleta", idsPendientes().isEmpty())
    }

    @Test
    fun `pero un EXITO tardio SI repone la llave — hay dinero y alguien tiene que enterarse`() = runBlocking {
        // 🔴 El otro lado de la misma regla, y es el que protege el dinero: si el cobro SÍ pasó, la
        // declaración del cajero no puede silenciarlo. Se repone para que la próxima venta lo muestre.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(200, """{"released":true}""")
        service.declararNoCobrado("req-1")
        assertTrue(idsPendientes().isEmpty())

        service.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Charged("pay-1"), aunSiFueDeclarado = true)

        assertEquals("un éxito tardío manda sobre la declaración", listOf("req-1"), idsPendientes())
        // H2 (26-sep): vuelve MARCADO — ya consta, así que no es «sin resolver», y toda venta lo ve hasta su «Entendido».
        assertTrue(
            "y la venta siguiente lo VE: la declaración no lo esconde",
            service.pendientesDeOtrasVentas(null).single().cobrado,
        )
    }

    @Test
    fun `la declaracion SOBREVIVE a una conexion reciclada que el servidor ya cerro`() = runBlocking {
        // 🔴 MEDIDO EN UNA SUNMI D3 (21-sep), y es el defecto que este test existe para impedir.
        // Ayer puse el cuerpo en «un solo envío» y apagué `retryOnConnectionFailure` para que OkHttp
        // no pudiera reenviar la declaración ante un 408/503. Con eso, en una red NORMAL el POST
        // moría con `unexpected end of stream` y NUNCA llegaba al servidor (0 registros), mientras
        // la pantalla culpaba a la red: «Necesitas conexión». El servidor manda `Keep-Alive:
        // timeout=5`; entre dos toques del cajero pasan más de 5 s, así que reusar una conexión ya
        // cerrada es el caso NORMAL.
        //
        // Reintento de CONEXIÓN ≠ reenvío por RESPUESTA: aquí el servidor no recibió nada, así que
        // repetir es seguro SIEMPRE. Contra el reenvío protege la idempotencia del servidor
        // (`resolutionId` determinista + dedup por `bodyHash`), no romper la reconexión.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        // La PRIMERA petición deja una conexión en el pool y el servidor la cierra al terminar —
        // igual que su `Keep-Alive: timeout=5` en producción.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"status":"unknown"}""")
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END),
        )
        service.resolveOutcome("req-0")
        // Y ahora la declaración: reusa esa conexión ya muerta. Un cliente sano reconecta y llega.
        enqueue(200, """{"released":true}""")

        val r = service.declararNoCobrado("req-1")

        assertEquals("con la conexión rancia, reconecta y la declaración LLEGA", ResultadoDeDeclaracion.Liberada, r)
        assertFalse("y al liberarse suelta SU entrada", "req-1" in idsPendientes())
    }

    @Test
    fun `P1 un ganador NEGATIVO cacheado NO puede tapar un cobro acreditado del POST`() {
        // 🔴 P1 de Codex (21-sep), hermano del de iOS: el ganador cacheado se consultaba ANTES de leer
        // la respuesta. Mientras el POST viajaba, una consulta concurrente podía ver la fila ya
        // declarada y guardar un `Error` — y entonces un POST que vuelve con `success` + `paymentId` se
        // descartaba sin decodificarlo. El dinero se perdía ANTES de llegar a `staleOutcome`.
        //
        // La carrera se reproduce donde ocurre: el ganador se siembra MIENTRAS el POST está en vuelo,
        // desde el propio dispatcher, con el `requestId` que el servicio acaba de generar.
        @Suppress("UNCHECKED_CAST")
        val cache = TerminalPaymentService::class.java.getDeclaredField("recoveredPosts")
            .apply { isAccessible = true }
            .get(service) as MutableMap<String, TerminalPaymentResult>
        val lock = TerminalPaymentService::class.java.getDeclaredField("attemptLock").apply { isAccessible = true }.get(service)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val cuerpo = request.body.readUtf8()
                val rid = Regex("\"requestId\"\\s*:\\s*\"([^\"]+)\"").find(cuerpo)?.groupValues?.get(1) ?: ""
                synchronized(lock) {
                    cache[rid] = TerminalPaymentResult.Error("El cobro se canceló. No se cobró la tarjeta.", requestId = rid)
                }
                return MockResponse().setResponseCode(200)
                    .setBody("""{"status":"success","requestId":"$rid","paymentId":"pay-real","transactionId":"tx-1"}""")
            }
        }

        val r = runBlocking { service.sendPaymentToTerminal("t1", 1000) }

        assertTrue("el cobro CONSTA: no lo tapa una declaración cacheada (fue $r)", r is TerminalPaymentResult.Success)
        assertEquals("pay-real", (r as TerminalPaymentResult.Success).paymentId)
    }

    @Test
    fun `una sesion vencida NO se disfraza de falta de conexion`() = runBlocking {
        // 🔴 P1 de Codex: el transporte refrescaba y REENVIABA el POST solo. Ahora la sesión se
        // renueva pero la declaración no se repite — y el 401 tiene su propio desenlace, porque
        // decir «sin conexión» sería falso: la red funcionó.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(401, """{"message":"Token expirado"}""")

        val r = service.declararNoCobrado("req-1")

        assertEquals(ResultadoDeDeclaracion.SesionRenovada, r)
        assertEquals("la entrada se conserva: nada se resolvió", listOf("req-1"), idsPendientes())
    }

    @Test
    fun `un rechazo del servidor conserva el pendiente y su mensaje`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(409, """{"success":false,"released":false,"code":"POSITIVE_EVIDENCE_EXISTS","message":"Este cobro sí tiene señales de haber pasado."}""")

        val r = service.declararNoCobrado("req-1")

        assertEquals(
            ResultadoDeDeclaracion.Rechazada("Este cobro sí tiene señales de haber pasado.", "POSITIVE_EVIDENCE_EXISTS"),
            r,
        )
        assertEquals("un rechazo NO suelta la entrada", listOf("req-1"), idsPendientes())
    }

    // MARK: - C4 (22-oct, P4): el mesero declara con el PIN de un gerente

    private val pideGerente =
        """{"success":false,"released":false,"code":"SUPERVISOR_AUTHORIZATION_REQUIRED","message":"Pide a un gerente que ingrese su PIN para confirmar que este cobro no pasó."}"""

    @Test
    fun `P1 la declaracion manda supervisorPin solo cuando hay PIN`() = runBlocking {
        // El mesero no tiene `payments:reconcile-uncharged`: el servidor contesta 403 SUPERVISOR_AUTHORIZATION_REQUIRED y la
        // MISMA declaración se repite con el PIN del gerente en el CUERPO. Sin PIN, la llave ni siquiera viaja: los cuerpos de
        // siempre, que el servidor viejo y el nuevo ya conocen.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(403, pideGerente)
        enqueue(200, """{"success":true,"released":true,"status":"FAILED"}""")

        val sinPin = service.declararNoCobrado("req-1")
        val conPin = service.declararNoCobrado("req-1", supervisorPin = "4321")

        assertEquals(
            ResultadoDeDeclaracion.Rechazada(
                "Pide a un gerente que ingrese su PIN para confirmar que este cobro no pasó.",
                "SUPERVISOR_AUTHORIZATION_REQUIRED",
            ),
            sinPin,
        )
        assertEquals(ResultadoDeDeclaracion.Liberada, conPin)
        val primero = server.takeRequest()
        val segundo = server.takeRequest()
        val cuerpo1 = kotlinx.serialization.json.Json.parseToJsonElement(primero.body.readUtf8()) as kotlinx.serialization.json.JsonObject
        val cuerpo2 = kotlinx.serialization.json.Json.parseToJsonElement(segundo.body.readUtf8()) as kotlinx.serialization.json.JsonObject
        assertFalse("sin PIN la llave no viaja, ni siquiera en null: $cuerpo1", "supervisorPin" in cuerpo1)
        assertEquals("4321", (cuerpo2["supervisorPin"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
        // Es la MISMA declaración: el servidor la reconoce por su `resolutionId` (el PIN no entra a su huella).
        assertEquals(cuerpo1["resolutionId"], cuerpo2["resolutionId"])
        // 🔴 El PIN sólo en el cuerpo: nunca en la URL ni en una cabecera.
        assertFalse(segundo.path!!.contains("4321"))
        assertFalse(segundo.headers.toString().contains("4321"))
        assertTrue("liberada con el PIN, la entrada se suelta", idsPendientes().isEmpty())
    }

    @Test
    fun `P1 el PIN del gerente no se escribe en el registro de depuracion`() = runBlocking {
        // En las compilaciones de depuración el cliente compartido registra los CUERPOS (`HttpLoggingInterceptor`, BODY:
        // `NetworkModule`). Con la declaración con PIN, eso escribiría el PIN del gerente en logcat.
        val renglones = java.util.Collections.synchronizedList(mutableListOf<String>())
        val registro = okhttp3.logging.HttpLoggingInterceptor { renglones.add(it) }
            .apply { level = okhttp3.logging.HttpLoggingInterceptor.Level.BODY }
        val conRegistro = TerminalPaymentService(secureStorage, OkHttpClient.Builder().addInterceptor(registro).build())
        conRegistro.baseUrl = service.baseUrl
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(403, pideGerente)
        enqueue(403, pideGerente)

        conRegistro.declararNoCobrado("req-1")
        assertTrue("montaje: el registro sí ve los cuerpos", renglones.any { "resolutionId" in it })
        conRegistro.declararNoCobrado("req-1", supervisorPin = "90817263")

        server.takeRequest()
        assertTrue("montaje: el PIN sí llegó al servidor", "90817263" in server.takeRequest().body.readUtf8())
        assertTrue(
            "el PIN no aparece en ningún renglón del registro: ${renglones.filter { "90817263" in it }}",
            renglones.none { "90817263" in it },
        )
    }

    @Test
    fun `tras declarar, un desenlace indeterminado viejo NO vuelve a armar la llave`() = runBlocking {
        // 🔴 P2 de Codex: el POST original seguía vivo; declarar soltaba la llave y aquel resultado
        // viejo (UNKNOWN) la re-armaba ⇒ la venta siguiente volvía a bloquearse por el cobro que se
        // acababa de liberar.
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(200, """{"released":true}""")
        service.declararNoCobrado("req-1")
        assertTrue(idsPendientes().isEmpty())

        // Llega el resultado viejo e intenta re-armar.
        assertTrue(service.armarLlave("req-1"))

        assertTrue("lo declarado no vuelve a la lista", idsPendientes().isEmpty())
        assertTrue(service.yaDeclaradoSinCobro("req-1"))
    }

    // MARK: - Lote final de arreglos (26-sep): H2, H6, H8, B7b-5

    private fun cobrados() = PendientesDeTarjeta.leer(pendientes).map { it.cobrado }

    @Test
    fun `H8 la terminal que no inicio el cobro dice su motivo en la respuesta inmediata`() = runBlocking {
        // QA-1 (26-sep): la N86 con el lector abierto contestó ESTE 422. El GET de la recuperación trae la evidencia pero
        // NO el mensaje (el servidor sólo expone los que escribe él), así que el motivo sale del cuerpo del POST.
        enqueue(422, """{"success":false,"requestId":"x","status":"failed","errorMessage":"Ya hay un pago en proceso en el terminal","outcomeEvidence":"PRE_AUTHORIZATION"}""")
        enqueue(200, """{"status":"FAILED","inProgress":false,"outcome":"NOT_CHARGED","outcomeEvidence":"PRE_AUTHORIZATION","failureCode":"TPV_CONFIRMED_NO_CHARGE"}""")

        val r = charge()

        assertEquals("Ya hay un pago en proceso en el terminal", (r as TerminalPaymentResult.Error).message)
        assertTrue("consta que no se cobró: la entrada se suelta como siempre", idsPendientes().isEmpty())
    }

    @Test
    fun `H8 la recuperacion de un cobro que la terminal no inicio dice que no lo inicio, nunca rechazado`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(null, "req-1", null, "{}")
        enqueue(200, """{"status":"FAILED","inProgress":false,"outcome":"NOT_CHARGED","outcomeEvidence":"PRE_AUTHORIZATION"}""")

        val r = service.resolveOutcome("req-1")

        assertEquals(CardChargeDecision.NO_INICIADO_RESPALDO, (r as TerminalPaymentResult.Error).message)
    }

    @Test
    fun `H2 una consulta que prueba el cobro lo MARCA en disco, no lo borra`() = runBlocking {
        pendientes = PendientesDeTarjeta.agregar(
            null, "r-otra", "orden-7", """{"requestId":"r-otra","orderId":"orden-7","amountCents":1500,"tipCents":0}""",
        )
        enqueue(200, """{"status":"COMPLETED","inProgress":false,"paymentId":"pay-7"}""")

        assertTrue(service.resolveOutcome("r-otra") is TerminalPaymentResult.Success)

        assertEquals("sigue en disco hasta «Entendido»", listOf("r-otra"), idsPendientes())
        assertEquals(listOf(true), cobrados())
        assertTrue("ya no está SIN resolver", service.unresolvedRequestIds.isEmpty())
        assertTrue(service.yaCobrado("r-otra"))
        val aviso = service.pendientesDeOtrasVentas("orden-8").single()
        assertTrue("toda venta nueva lo sigue recibiendo, marcado", aviso.cobrado)
        assertEquals(1500, aviso.amountCents)
    }

    @Test
    fun `H2 un no se cobro posterior no suelta un cobro que SI paso, y Entendido quita solo ese`() {
        pendientes = PendientesDeTarjeta.agregar(null, "r1", "orden-7", "{}", cobrado = true)
        pendientes = PendientesDeTarjeta.agregar(pendientes, "r2", "orden-8", "{}", cobrado = true)

        service.aplicarDesenlaceTardio("r1", CardChargeOutcome.NotCharged("no se cobró"))
        assertEquals("el dinero probado manda sobre un «no se cobró» posterior", listOf("r1", "r2"), idsPendientes())

        service.reconocerCobro("r1")
        assertEquals("«Entendido» quita SÓLO ése", listOf("r2"), idsPendientes())
    }

    @Test
    fun `N1 el exito directo del POST MARCA la entrada, no la borra, y sobrevive a recrear el servicio`() = runBlocking {
        // Codex r2 (N1): el POST acreditaba el cobro y el servicio BORRABA la entrada antes de devolverle el resultado al
        // flujo. Si el flujo ya no estaba (canceló) o el proceso moría en medio, se perdía el aviso. Ahora la MARCA: la quita
        // la adopción del flujo que lo mandó (`applyCardCharged`) o «Entendido», y si nadie la adopta, dura su ventana.
        enqueue(200, """{"success":true,"status":"success","paymentId":"pay-directo"}""")
        val rid = (service.sendPaymentToTerminal(terminalId = "t1", amountCents = 25, orderId = "orden-8") as TerminalPaymentResult.Success)
            .requestId!!

        assertEquals("sin adopción del consumidor, sigue guardada y marcada", listOf(rid), idsPendientes())
        assertEquals(listOf(true), cobrados())
        val tras = TerminalPaymentService(secureStorage, OkHttpClient()) // reiniciar la app: servicio nuevo, mismo disco
        assertTrue("dentro de su ventana, la venta siguiente lo ve", tras.pendientesDeOtrasVentas("orden-9").single().cobrado)
        assertEquals("y sigue protegiendo SU venta", rid, tras.pendienteDeLaVenta("orden-8"))
    }

    @Test
    fun `H6 la revision de fondo rota - los consultados hace mas tiempo primero`() {
        // El más nuevo primero, como los entrega `pendientesDeOtrasVentas`.
        val todos = listOf("r4", "r3", "r2", "r1").map { com.avoqado.pos.payment.data.ContextoDeCobro(it, "v", "t1", "orden-$it") }

        assertEquals(listOf("r4", "r3", "r2"), service.loteDeRevision(todos).map { it.requestId })
        assertEquals("el que nunca tuvo turno va primero", listOf("r1", "r4", "r3"), service.loteDeRevision(todos).map { it.requestId })
        assertEquals(listOf("r2", "r4", "r3"), service.loteDeRevision(todos).map { it.requestId })
    }

    @Test
    fun `B7b-5 sin red la lista de terminales lo dice, y un 5xx sigue siendo error del servidor`() = runBlocking {
        enqueue(503, "{}")
        assertFalse((service.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error).sinRed)

        service.baseUrl = "http://127.0.0.1:1/api/v1" // nadie escucha: la conexión no sale, como un WiFi sin internet
        assertTrue((service.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error).sinRed)
    }


    @Test
    fun `N4 si el disco no acepta la marca, el SI paso se conserva en memoria y se reintenta en la siguiente lectura`() = runBlocking {
        // Codex r2 (N4): `marcarCobrado` devolvía false y el llamador seguía como si se hubiera guardado. El aviso quedaba
        // confirmado sólo en la pantalla; en la venta siguiente volvía a ser una duda y a los 10 min, sin red, se callaba.
        pendientes = PendientesDeTarjeta.agregar(
            null, "A", "orden-7", """{"requestId":"A","orderId":"orden-7","amountCents":1500,"tipCents":0}""",
        )
        every { secureStorage.persistCobroQueSiPaso(any(), any(), any(), any()) } returns false
        enqueue(200, """{"status":"COMPLETED","inProgress":false,"paymentId":"pay-a"}""")

        assertTrue(service.resolveOutcome("A") is TerminalPaymentResult.Success)

        assertEquals("el disco sigue con la duda", listOf(false), cobrados())
        assertTrue("pero el aviso ya dice que SÍ pasó (memoria)", service.pendientesDeOtrasVentas("orden-8").single().cobrado)
        assertEquals("y sigue protegiendo su venta", "A", service.pendienteDeLaVenta("orden-7"))
        assertFalse(
            "no se presenta como guardado",
            service.aplicarDesenlaceTardio("A", CardChargeOutcome.Charged("pay-a"), aunSiFueDeclarado = true),
        )

        every { secureStorage.persistCobroQueSiPaso(any(), any(), any(), any()) } answers {
            pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg(), cobrado = true, cobradoEn = arg(3)); true
        }
        service.pendientesDeOtrasVentas("orden-8") // la siguiente lectura natural reintenta
        assertEquals("se guardó en cuanto el disco lo aceptó", listOf(true), cobrados())
    }

    @Test
    fun `el SI paso dura 10 min como las dudas - dentro se conserva, al vencer se purga del disco`() {
        // Founder, 26-sep: la MISMA ventana que las dudas, desde el cobro (`creadoEn`; si falta, desde que se confirmó). Nunca
        // pegajoso: al vencer sale del disco. Una DUDA nunca se purga (sigue frenando su venta).
        val ahora = System.currentTimeMillis()
        fun ctx(id: String, hace: Long?) = org.json.JSONObject().put("requestId", id).put("orderId", "orden-$id").put("amountCents", 1500)
            .apply { if (hace != null) put("creadoEn", ahora - hace) }.toString()
        val min = 60_000L
        pendientes = PendientesDeTarjeta.agregar(null, "viejo", "orden-viejo", ctx("viejo", 11 * min), cobrado = true, cobradoEn = ahora)
        pendientes = PendientesDeTarjeta.agregar(pendientes, "nuevo", "orden-nuevo", ctx("nuevo", 3 * min), cobrado = true, cobradoEn = ahora)
        pendientes = PendientesDeTarjeta.agregar(pendientes, "sf-viejo", "orden-sf-viejo", ctx("sf-viejo", null), cobrado = true, cobradoEn = ahora - 11 * min)
        pendientes = PendientesDeTarjeta.agregar(pendientes, "sf-nuevo", "orden-sf-nuevo", ctx("sf-nuevo", null), cobrado = true, cobradoEn = ahora - 3 * min)
        pendientes = PendientesDeTarjeta.agregar(pendientes, "duda-vieja", "orden-duda-vieja", ctx("duda-vieja", 60 * min))

        assertEquals(listOf("duda-vieja", "sf-nuevo", "nuevo"), service.pendientesDeOtrasVentas(null).map { it.requestId })
        assertEquals("los vencidos salieron del disco; la duda se queda", listOf("nuevo", "sf-nuevo", "duda-vieja"), idsPendientes())
        assertNull("un SÍ pasó vencido ya no frena su venta", service.pendienteDeLaVenta("orden-viejo"))
    }

    @Test
    fun `N6 un 503 con el cuerpo cortado es error del servidor, no sin red`() = runBlocking {
        // Codex r2 (N6): llegaron las cabeceras (503) y se cortó el cuerpo: el servidor SÍ contestó. Antes salía «sin red».
        server.enqueue(
            MockResponse().setResponseCode(503).setBody("x".repeat(64 * 1024))
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val r = service.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error

        assertFalse(r.sinRed)
        assertEquals("se conserva el estado HTTP conocido", "Error al buscar terminales (503)", r.message)
    }

    @Test
    fun `N6 una conexion cortada o un apreton SSL fallido es sin red`() = runBlocking {
        for (falla in listOf(java.net.SocketException("Connection reset"), java.io.IOException("unexpected end of stream"), javax.net.ssl.SSLHandshakeException("handshake"))) {
            val cortado = TerminalPaymentService(secureStorage, OkHttpClient.Builder().addInterceptor { throw falla }.build())
            cortado.baseUrl = server.url("/api/v1").toString().trimEnd('/')
            assertTrue("$falla", (cortado.fetchOnlineTerminals() as com.avoqado.pos.payment.data.TerminalListResult.Error).sinRed)
        }
    }
    @Test
    fun `receipt HTTP preserves service charge and omits it for an ordinary sale`() = runBlocking {
        val charged = com.avoqado.pos.printing.data.model.ReceiptData(
            orderNumber = "A-1", orderType = "En tienda", items = emptyList(),
            subtotal = 10000, taxAmount = 0, tipAmount = 1000, total = 12500,
            venueName = "Negocio A", serviceChargeAmount = 1500,
        )
        for (receipt in listOf(charged, charged.copy(subtotal = 8000, tipAmount = null, total = 8000, serviceChargeAmount = null))) {
            enqueue(200, "{}")
            assertTrue(service.printReceiptOnTerminal("terminal-A", receipt).isSuccess)
            val request = requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("/api/v1/mobile/venues/venue-1/terminals/terminal-A/print-receipt", request.path)
            val body = org.json.JSONObject(request.body.readUtf8()).getJSONObject("receipt")
            assertEquals(receipt.subtotal, body.getInt("subtotal"))
            assertEquals(receipt.total, body.getInt("total"))
            assertEquals(0, body.getInt("taxAmount"))
            assertFalse(body.has("discountAmount"))
            if (receipt.serviceChargeAmount != null) {
                assertEquals(1500, body.getInt("serviceChargeAmount"))
                assertEquals(1000, body.getInt("tipAmount"))
            } else {
                assertFalse(body.has("serviceChargeAmount"))
                assertFalse(body.has("tipAmount"))
            }
        }
        assertEquals(2, server.requestCount)
    }

    /** hz:ea7cb746:D2 (Codex r2 #2): la terminal no tiene renglón de peso; la PAX corta el nombre a 16 letras: los
     *  kilos van en la nota, que sale entera. */
    @Test
    fun `receipt HTTP carries the weight in the item note`() = runBlocking {
        val pesado = com.avoqado.pos.printing.data.model.ReceiptItem("Arrachera", 1, 42000, 31500, weightSummary = "0.750 kg × $420.00/kg")
        enqueue(200, "{}")
        assertTrue(service.printReceiptOnTerminal("terminal-A", com.avoqado.pos.printing.data.model.ReceiptData(
            orderNumber = "A-1", orderType = "En tienda", items = listOf(pesado, pesado.copy(note = "en trozos"),
                pesado.copy(weightSummary = null, note = "sin hielo"), pesado.copy(weightSummary = null)),
            subtotal = 31500, taxAmount = 0, total = 31500, venueName = "Negocio A")).isSuccess)
        val items = org.json.JSONObject(requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8())
            .getJSONObject("receipt").getJSONArray("items")
        assertEquals(listOf("0.750 kg", "0.750 kg, en trozos", "sin hielo", ""), (0 until items.length()).map { items.getJSONObject(it).optString("note") })
        assertEquals("Arrachera", items.getJSONObject(0).getString("name"))
    }

    /** hz:eee2741e:D2: la terminal no sabe de combos: las piezas van en la nota del combo y nunca como renglones de $0.00. */
    @Test
    fun `receipt HTTP carries the combo pieces in its note`() = runBlocking {
        fun renglon(nombre: String, cents: Int) = com.avoqado.pos.printing.data.model.ReceiptItem(nombre, 1, cents, cents)
        val pieza = renglon("Papas", 0).copy(isComboComponent = true)
        enqueue(200, "{}")
        service.printReceiptOnTerminal("terminal-A", com.avoqado.pos.printing.data.model.ReceiptData(orderNumber = "A-1", orderType = "En tienda",
            items = listOf(renglon("Combo", 9000).copy(isComboHeader = true),
                pieza.copy(name = "Hamburguesa", modifiers = listOf("Queso"), note = "sin cebolla"), pieza.copy(quantity = 2), renglon("Agua", 2000)),
            subtotal = 11000, taxAmount = 0, total = 11000, venueName = "Negocio A"))
        val items = org.json.JSONObject(requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8())
            .getJSONObject("receipt").getJSONArray("items")
        assertEquals(listOf("Combo|9000|1x Hamburguesa [Queso,\n       sin cebolla]\n       2x Papas", "Agua|2000|"), (0 until items.length()).map {
            val i = items.getJSONObject(it); "${i.getString("name")}|${i.getInt("totalPrice")}|${i.optString("note")}" })
        // La PAX sin actualizar imprime «      (nota)» de un jalón y corta a 32 letras: ningún renglón puede pasarse.
        assertTrue("      (${items.getJSONObject(0).getString("note")})".lines().all { it.length <= 32 })
    }

    /** hz:eee2741e:D3: los nombres de los descuentos viajan a la terminal en centavos; sin ellos, la llave no existe. */
    @Test
    fun `receipt HTTP carries the discount names`() = runBlocking {
        val base = com.avoqado.pos.printing.data.model.ReceiptData(orderNumber = "A-1", orderType = "En tienda", items = emptyList(),
            subtotal = 12000, taxAmount = 0, discountAmount = 1500, total = 10500, venueName = "Negocio A")
        fun enviado() = org.json.JSONObject(requireNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS)).body.readUtf8())
            .getJSONObject("receipt")
        enqueue(200, "{}")
        service.printReceiptOnTerminal("terminal-A",
            base.copy(discounts = listOf(com.avoqado.pos.printing.receiptlayout.ReceiptDiscount("Martes 2x1", 1500))))
        val uno = enviado().getJSONArray("discounts").getJSONObject(0)
        assertEquals("Martes 2x1" to 1500L, uno.getString("name") to uno.getLong("amount"))
        enqueue(200, "{}")
        service.printReceiptOnTerminal("terminal-A", base)
        assertFalse(enviado().has("discounts"))
    }

    @Test
    fun `exchange card body uses exact reserved amount zero tip and skips terminal review`() = runBlocking {
        enqueue(200, """{"success":true,"paymentId":"pay-exchange","status":"completed"}""")
        service.sendPaymentToTerminal("terminal", amountCents=125, tipCents=0, orderId="new-exchange-order")
        val request=server.takeRequest()
        val body=org.json.JSONObject(request.body.readUtf8())
        assertEquals(125,body.getInt("amountCents"))
        assertEquals(0,body.getInt("tipCents"))
        assertTrue(body.getBoolean("skipReview"))
        assertEquals("new-exchange-order",body.getString("orderId"))
    }

    /** hz:736a17d8:D1 (Codex r2 #2): la terminal ya no preguntó; sin la llave recuperada el cliente se quedaba sin estrellas y sin QR. */
    @Test
    fun `si se pierde la respuesta del cobro la consulta trae tambien la llave del ticket`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        enqueue(200, """{"status":"COMPLETED","inProgress":false,"paymentId":"pay-1","receiptAccessKey":"ticket-1"}""")
        val r = service.sendPaymentToTerminal("terminal", amountCents = 125) as TerminalPaymentResult.Success
        assertEquals("pay-1" to "ticket-1", r.paymentId to r.receiptAccessKey)
    }

    /** hz:736a17d8:D1: sólo viaja cuando la caja se encarga de la calificación; si no, el cuerpo es el de siempre. */
    @Test
    fun `quien pregunta la calificacion viaja solo si es la caja`() = runBlocking {
        for ((aviso, esperado) in listOf(true to true, null to null)) {
            enqueue(200, """{"success":true,"paymentId":"pay-$aviso","status":"completed"}""")
            service.sendPaymentToTerminal("terminal", amountCents = 125, posHandlesReview = aviso)
            // Entre un cobro y otro hay consultas sin cuerpo: aquí sólo importa el envío.
            val envio = generateSequence { server.takeRequest() }.first { it.method == "POST" }.body.readUtf8()
            assertEquals(esperado, org.json.JSONObject(envio).opt("posHandlesReview"))
        }
    }
}
