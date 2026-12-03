package com.avoqado.pos.customerdisplay

import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.conSello
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DisplayModeRemoteRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: DisplayModeRemoteRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = repositoryWith(OkHttpClient())
    }

    @After
    fun tearDown() {
        ResumenDelEquipo.cabecera = null
        server.shutdown()
    }

    @Test
    fun `capability PUT uses exact encoded path body and supplied identity interceptor`() = runTest {
        val sawUnadornedRepositoryRequest = AtomicBoolean(false)
        val suppliedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val incoming = chain.request()
                sawUnadornedRepositoryRequest.set(
                    incoming.headers("X-Device-ID").isEmpty() &&
                        incoming.headers("X-Device-Platform").isEmpty(),
                )
                chain.proceed(
                    incoming.newBuilder()
                        .addHeader("X-Device-ID", "device-from-shared-client")
                        .addHeader("X-Device-Platform", "ANDROID")
                        .build(),
                )
            }
            .build()
        val subject = repositoryWith(suppliedClient)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))

        val result = subject.reportCapabilities(
            venueId = "venue /café",
            snapshot = DisplayCapabilitySnapshot(present = true, invertible = false),
        )

        assertEquals(DisplayModeRemoteOutcome.Success(Unit), result)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertEquals(
            "/api/v1/mobile/venues/venue%20%2Fcaf%C3%A9/device-capabilities",
            request.path,
        )
        assertEquals(
            "{\"customerDisplay\":{\"present\":true,\"invertible\":false}," +
                "\"displayModeProtocolVersion\":1}",
            request.body.readUtf8(),
        )
        assertEquals("application/json; charset=utf-8", request.getHeader("Content-Type"))
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertTrue(sawUnadornedRepositoryRequest.get())
        assertEquals(listOf("device-from-shared-client"), request.headers.values("X-Device-ID"))
        assertEquals(listOf("ANDROID"), request.headers.values("X-Device-Platform"))
    }

    @Test
    fun `request GET ignores unknown fields and maps omitted status to PENDING`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "futureTop": true,
                  "data": {
                    "terminalId": "terminal-1",
                    "futureData": 99,
                    "request": {
                      "requestId": "request-1",
                      "desiredInverted": true,
                      "requestedAt": "2026-08-29T17:00:00Z",
                      "expiresAt": "2026-08-29T17:05:00Z",
                      "futureRequest": "ignored"
                    }
                  }
                }
                """.trimIndent(),
            ),
        )

        val result = repository.fetchDisplayModeRequest("venue /café")

        assertTrue(result is DisplayModeRemoteOutcome.Success)
        val data = (result as DisplayModeRemoteOutcome.Success).data
        assertEquals("terminal-1", data.terminalId)
        assertEquals("request-1", data.request.requestId)
        assertTrue(data.request.desiredInverted)
        assertEquals(RemoteDisplayModeRequest.STATUS_PENDING, data.request.status)
        assertEquals(Instant.parse("2026-08-29T17:00:00Z"), data.request.requestedAt)
        assertEquals(Instant.parse("2026-08-29T17:05:00Z"), data.request.expiresAt)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals(
            "/api/v1/mobile/venues/venue%20%2Fcaf%C3%A9/display-mode-request",
            request.path,
        )
        assertEquals(0L, request.bodySize)
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `request null returns NoRequest while retaining terminal binding`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"terminal-no-request\",\"request\":null}}",
            ),
        )

        val result = repository.fetchDisplayModeRequest("venue-1")

        assertEquals(DisplayModeRemoteOutcome.NoRequest("terminal-no-request"), result)
    }

    @Test
    fun `APPLIED ACK uses exact PATCH path and omits result code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))

        val result = repository.acknowledgeDisplayMode(
            venueId = "venue-1",
            terminalId = "terminal /uno",
            requestId = "request-1",
            customerDisplayInverted = true,
            acknowledgement = DisplayModeAcknowledgement.Applied,
        )

        assertEquals(DisplayModeRemoteOutcome.Success(Unit), result)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PATCH", request.method)
        assertEquals(
            "/api/v1/mobile/venues/venue-1/terminals/terminal%20%2Funo/display-mode",
            request.path,
        )
        assertEquals(
            "{\"customerDisplayInverted\":true,\"requestId\":\"request-1\"," +
                "\"outcome\":\"APPLIED\"}",
            request.body.readUtf8(),
        )
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `REJECTED ACK uses exact supported result code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val result = repository.acknowledgeDisplayMode(
            venueId = "venue-1",
            terminalId = "terminal-1",
            requestId = "request-2",
            customerDisplayInverted = false,
            acknowledgement = DisplayModeAcknowledgement.Rejected(
                DisplayModeAckResultCode.LOCAL_OVERRIDE,
            ),
        )

        assertEquals(DisplayModeRemoteOutcome.Success(Unit), result)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(
            "{\"customerDisplayInverted\":false,\"requestId\":\"request-2\"," +
                "\"outcome\":\"REJECTED\",\"resultCode\":\"LOCAL_OVERRIDE\"}",
            request.body.readUtf8(),
        )
    }

    @Test
    fun `401 becomes SessionInvalid without throwing`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("{\"code\":\"SESSION_EXPIRED\",\"message\":\"expired\"}"),
        )

        assertEquals(
            DisplayModeRemoteOutcome.SessionInvalid(),
            repository.fetchDisplayModeRequest("venue-1"),
        )
    }

    @Test
    fun `hz D7 un 401 marcado por un relevo por PIN no es sesion invalida sino reintentable`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("{\"message\":\"Sesión cerrada. Inicia sesión de nuevo.\",\"code\":\"SESSION_SWITCHED_USER\"}"),
        )

        assertEquals(DisplayModeRemoteOutcome.Retryable(401), repository.fetchDisplayModeRequest("venue-1"))
    }

    @Test
    fun `hz D7 la sesion invalida lleva el sello de la peticion que recibio el 401`() = runTest {
        // Como en la app: `AuthInterceptor` le pone a cada petición el sello (generación) de la sesión con que salió.
        val conSello = OkHttpClient.Builder()
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().conSello(7L).build()) }
            .build()
        server.enqueue(MockResponse().setResponseCode(401).setBody("{\"message\":\"Sesión cerrada.\"}"))

        assertEquals(
            DisplayModeRemoteOutcome.SessionInvalid(generacion = 7L),
            repositoryWith(conSello).fetchDisplayModeRequest("venue-1"),
        )
    }

    @Test
    fun `stable 409 and 422 preserve bounded server error details`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("{\"code\":\"REQUEST_CONFLICT\",\"message\":\"Request changed\"}"),
        )
        val oversizedCode = "C".repeat(400)
        val oversizedMessage = "M".repeat(2_000)
        server.enqueue(
            MockResponse().setResponseCode(422)
                .setBody("{\"error\":{\"code\":\"$oversizedCode\",\"message\":\"$oversizedMessage\"}}"),
        )

        assertEquals(
            DisplayModeRemoteOutcome.Rejected(
                status = 409,
                code = "REQUEST_CONFLICT",
                message = "Request changed",
            ),
            repository.fetchDisplayModeRequest("venue-1"),
        )
        val bounded = repository.fetchDisplayModeRequest("venue-1")
        assertTrue(bounded is DisplayModeRemoteOutcome.Rejected)
        bounded as DisplayModeRemoteOutcome.Rejected
        assertEquals(422, bounded.status)
        assertTrue(bounded.code!!.length <= 128)
        assertTrue(bounded.message!!.length <= 512)
        assertTrue(oversizedCode.startsWith(bounded.code!!))
        assertTrue(oversizedMessage.startsWith(bounded.message!!))
    }

    @Test
    fun `400 403 and 404 are stable Rejected outcomes`() = runTest {
        listOf(400, 403, 404).forEach { status ->
            server.enqueue(MockResponse().setResponseCode(status).setBody("{}"))
            assertEquals(
                DisplayModeRemoteOutcome.Rejected(status, null, null),
                repository.reportCapabilities(
                    "venue-1",
                    DisplayCapabilitySnapshot(present = false, invertible = false),
                ),
            )
        }
    }

    @Test
    fun `408 429 5xx and unexpected status are Retryable`() = runTest {
        listOf(408, 429, 500, 503, 302).forEach { status ->
            server.enqueue(MockResponse().setResponseCode(status).setBody("{}"))
            // OkHttp retries a first 408 once by design. The second response is
            // the status that reaches the repository for classification.
            if (status == 408) {
                server.enqueue(MockResponse().setResponseCode(status).setBody("{}"))
            }
            assertEquals(
                DisplayModeRemoteOutcome.Retryable(status),
                repository.reportCapabilities(
                    "venue-1",
                    DisplayCapabilitySnapshot(present = false, invertible = false),
                ),
            )
        }
    }

    @Test
    fun `IO and decode failures are Retryable without exception escape`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val ioResult = repository.fetchDisplayModeRequest("venue-1")
        assertTrue(ioResult is DisplayModeRemoteOutcome.Retryable)
        assertNull((ioResult as DisplayModeRemoteOutcome.Retryable).status)

        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        assertEquals(
            DisplayModeRemoteOutcome.Retryable(200),
            repository.fetchDisplayModeRequest("venue-1"),
        )
    }

    @Test
    fun `poll requires bounded nonblank ids and both valid ISO instants`() = runTest {
        val overLimit = "x".repeat(129)
        val invalidBodies = listOf(
            // requestedAt is part of the exact server request contract.
            """{"data":{"terminalId":"terminal-1","request":{"requestId":"request-1","desiredInverted":true,"expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"request":null}}""",
            """{"data":{"terminalId":"terminal-1","request":{"desiredInverted":true,"requestedAt":"2026-08-29T17:00:00Z","expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"terminalId":" ","request":null}}""",
            """{"data":{"terminalId":"$overLimit","request":null}}""",
            """{"data":{"terminalId":"terminal-1","request":{"requestId":" ","desiredInverted":true,"requestedAt":"2026-08-29T17:00:00Z","expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"terminalId":"terminal-1","request":{"requestId":"$overLimit","desiredInverted":true,"requestedAt":"2026-08-29T17:00:00Z","expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"terminalId":"terminal-1","request":{"requestId":"request-1","desiredInverted":true,"requestedAt":" ","expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"terminalId":"terminal-1","request":{"requestId":"request-1","desiredInverted":true,"requestedAt":"not-an-instant","expiresAt":"2026-08-29T17:05:00Z"}}}""",
            """{"data":{"terminalId":"terminal-1","request":{"requestId":"request-1","desiredInverted":true,"requestedAt":"2026-08-29T17:00:00Z","expiresAt":"tomorrow"}}}""",
        )

        invalidBodies.forEach { body ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            assertEquals(
                DisplayModeRemoteOutcome.Retryable(200),
                repository.fetchDisplayModeRequest("venue-1"),
            )
        }
    }

    @Test
    fun `oversized response is bounded closed and Retryable before decode`() = runTest {
        val body = TrackingResponseBody("x".repeat(100_000))
        val suppliedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()
        val subject = DisplayModeRemoteRepository(suppliedClient) {
            "https://unused.example/api/v1"
        }

        assertEquals(
            DisplayModeRemoteOutcome.Retryable(200),
            subject.fetchDisplayModeRequest("venue-1"),
        )
        assertTrue(body.closed.get())
        // The repository retains only 64 KiB + one sentinel byte. Okio's
        // BufferedSource may prefetch the remainder of that 8 KiB segment,
        // but it still never consumes the full 100 KiB response.
        assertTrue(body.bytesRead.get() <= 73_728L)
    }

    @Test
    fun `response body is closed for successful calls`() = runTest {
        val body = TrackingResponseBody("{}")
        val suppliedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()
        val subject = DisplayModeRemoteRepository(suppliedClient) {
            "https://unused.example/api/v1"
        }

        assertEquals(
            DisplayModeRemoteOutcome.Success(Unit),
            subject.reportCapabilities(
                "venue-1",
                DisplayCapabilitySnapshot(present = true, invertible = true),
            ),
        )
        assertTrue(body.closed.get())
    }

    @Test
    fun `cancelling coroutine cancels in-flight OkHttp Call and preserves cancellation`() = runTest {
        val callCancelled = AtomicBoolean(false)
        val suppliedClient = OkHttpClient.Builder()
            .eventListener(
                object : EventListener() {
                    override fun canceled(call: Call) {
                        callCancelled.set(true)
                    }
                },
            )
            .build()
        val subject = repositoryWith(suppliedClient)
        server.enqueue(
            MockResponse()
                .setBody("{\"data\":{\"terminalId\":\"terminal-a\",\"request\":null}}")
                .setHeadersDelay(1, TimeUnit.SECONDS),
        )

        val deferred = async { subject.fetchDisplayModeRequest("venue-1") }
        runCurrent()
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS) != null)

        deferred.cancel(CancellationException("stop"))
        runCurrent()
        assertTrue("OkHttp Call.cancel() was not invoked", callCancelled.get())

        var observed: CancellationException? = null
        try {
            deferred.await()
        } catch (error: CancellationException) {
            observed = error
        }
        assertTrue(observed is CancellationException)
        assertEquals("stop", observed?.message)
    }

    // ── El sobre del poll (F2, Task 1.2): huellas, capacidad y «repórtame» viajan aunque no haya solicitud ──

    @Test
    fun `sin solicitud conserva huellas capacidad y requested`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"request\":null," +
                    "\"fingerprints\":{\"customerDisplay\":\"$HUELLA_A\",\"settings\":\"$HUELLA_B\"," +
                    "\"promotions\":\"$HUELLA_C\"}," +
                    "\"capabilities\":{\"customerDisplayDesign\":2}," +
                    "\"capabilityReport\":{\"requested\":true}}}",
            ),
        )

        assertEquals(
            DisplayModeRemoteOutcome.NoRequest(
                "t1",
                PollSignals(PollFingerprints(HUELLA_A, HUELLA_B), designCapability = 2, capabilityReportRequested = true),
            ),
            repository.fetchDisplayModeRequest("venue-1"),
        )
    }

    @Test
    fun `huella omitida queda null y no inventa nada`() = runTest {
        server.enqueue(
            MockResponse().setBody("{\"data\":{\"terminalId\":\"t1\",\"request\":null,\"fingerprints\":{}}}"),
        )

        val result = repository.fetchDisplayModeRequest("venue-1") as DisplayModeRemoteOutcome.NoRequest

        assertNull(result.signals.fingerprints.customerDisplay)
        assertNull(result.signals.fingerprints.settings)
    }

    @Test
    fun `huella que no es de 32 hex cuenta como omitida`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"request\":null," +
                    "\"fingerprints\":{\"customerDisplay\":\"${HUELLA_A.uppercase()}\",\"settings\":\"abc\"}}}",
            ),
        )

        val result = repository.fetchDisplayModeRequest("venue-1") as DisplayModeRemoteOutcome.NoRequest

        assertEquals(PollFingerprints(), result.signals.fingerprints)
    }

    @Test
    fun `servidor viejo sin sobre`() = runTest {
        server.enqueue(MockResponse().setBody("{\"data\":{\"terminalId\":\"t1\",\"request\":null}}"))

        assertEquals(
            DisplayModeRemoteOutcome.NoRequest("t1", PollSignals()),
            repository.fetchDisplayModeRequest("venue-1"),
        )
    }

    @Test
    fun `bloque de huellas roto no tumba la solicitud`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"fingerprints\":\"basura\"," +
                    "\"capabilities\":[1],\"capabilityReport\":{\"requested\":\"si\"}," +
                    "\"request\":{\"requestId\":\"r1\",\"desiredInverted\":true," +
                    "\"requestedAt\":\"2026-08-29T17:00:00Z\",\"expiresAt\":\"2026-08-29T17:05:00Z\"}}}",
            ),
        )

        val result = repository.fetchDisplayModeRequest("venue-1")

        assertTrue(result is DisplayModeRemoteOutcome.Success)
        val binding = (result as DisplayModeRemoteOutcome.Success).data
        assertEquals("r1", binding.request.requestId)
        assertTrue(binding.request.desiredInverted)
        assertEquals(PollSignals(), binding.signals)
    }

    @Test
    fun `con solicitud el sobre tambien llega`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"fingerprints\":{\"settings\":\"$HUELLA_B\"}," +
                    "\"capabilities\":{\"customerDisplayDesign\":1},\"capabilityReport\":{\"requested\":false}," +
                    "\"request\":{\"requestId\":\"r1\",\"desiredInverted\":false," +
                    "\"requestedAt\":\"2026-08-29T17:00:00Z\",\"expiresAt\":\"2026-08-29T17:05:00Z\"}}}",
            ),
        )

        val binding = (repository.fetchDisplayModeRequest("venue-1") as DisplayModeRemoteOutcome.Success).data

        assertEquals(PollSignals(PollFingerprints(settings = HUELLA_B), designCapability = 1), binding.signals)
    }

    @Test
    fun `capacidad de diseno cero o negativa cuenta como no anunciada`() = runTest {
        for (capacidad in listOf(0, -1)) {
            server.enqueue(
                MockResponse().setBody(
                    "{\"data\":{\"terminalId\":\"t1\",\"capabilities\":{\"customerDisplayDesign\":$capacidad}," +
                        "\"request\":{\"requestId\":\"r1\",\"desiredInverted\":false," +
                        "\"requestedAt\":\"2026-08-29T17:00:00Z\",\"expiresAt\":\"2026-08-29T17:05:00Z\"}}}",
                ),
            )

            val binding = (repository.fetchDisplayModeRequest("venue-1") as DisplayModeRemoteOutcome.Success).data

            assertNull(binding.signals.designCapability)
        }
    }

    // ── Reporte de capacidades v1 (F2, Task 1.3): versión de diseño e instalación, sólo cuando se mandan ──

    @Test
    fun `sin diseno el cuerpo es el de hoy`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        repository.reportCapabilities("venue-1", DisplayCapabilitySnapshot(present = true, invertible = false))

        assertEquals(
            "{\"customerDisplay\":{\"present\":true,\"invertible\":false},\"displayModeProtocolVersion\":1}",
            server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8(),
        )
    }

    @Test
    fun `con diseno manda version e instalacion`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val result = repository.reportCapabilities(
            venueId = "venue-1",
            snapshot = DisplayCapabilitySnapshot(present = true, invertible = true),
            design = DesignReport(designVersion = 1, installationId = INSTALACION),
        )

        assertEquals(DisplayModeRemoteOutcome.Success(Unit), result)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/mobile/venues/venue-1/device-capabilities", request.path)
        assertEquals(
            "{\"customerDisplay\":{\"present\":true,\"invertible\":true},\"displayModeProtocolVersion\":1," +
                "\"customerDisplayDesignVersion\":1,\"installationId\":\"$INSTALACION\"}",
            request.body.readUtf8(),
        )
    }

    @Test
    fun `409 de carrera es reintentable`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("{\"code\":\"CUSTOMER_DISPLAY_INSTALLATION_RACE\",\"message\":\"Otra instalación\"}"),
        )

        assertEquals(
            DisplayModeRemoteOutcome.Retryable(409),
            repository.reportCapabilities(
                "venue-1",
                DisplayCapabilitySnapshot(present = true, invertible = false),
                DesignReport(1, INSTALACION),
            ),
        )
    }

    @Test
    fun `503 es reintentable`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))

        assertEquals(
            DisplayModeRemoteOutcome.Retryable(503),
            repository.reportCapabilities(
                "venue-1",
                DisplayCapabilitySnapshot(present = true, invertible = false),
                DesignReport(1, INSTALACION),
            ),
        )
    }

    @Test
    fun `400 sigue siendo Rejected`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("{\"code\":\"VALIDATION_ERROR\",\"message\":\"La versión de diseño y la instalación van juntas\"}"),
        )

        assertEquals(
            DisplayModeRemoteOutcome.Rejected(400, "VALIDATION_ERROR", "La versión de diseño y la instalación van juntas"),
            repository.reportCapabilities(
                "venue-1",
                DisplayCapabilitySnapshot(present = true, invertible = false),
                DesignReport(1, INSTALACION),
            ),
        )
    }

    @Test
    fun `otro 409 del reporte sigue siendo Rejected`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("{\"code\":\"OTRA_COSA\"}"))

        assertEquals(
            DisplayModeRemoteOutcome.Rejected(409, "OTRA_COSA", null),
            repository.reportCapabilities("venue-1", DisplayCapabilitySnapshot(present = true, invertible = false)),
        )
    }

    // ── La ficha del aparato (F2, Task 1.4): GET /customer-display ──

    @Test
    fun `200 trae la ficha y los origenes`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"imageOrigins\":[\"https://storage.googleapis.com\"]," +
                    "\"ficha\":{\"schemaVersion\":1,\"fingerprint\":\"$HUELLA_A\",\"theme\":\"DARK\"," +
                    "\"accent\":{\"custom\":true,\"color\":\"#1A7F5A\",\"on\":\"#FFFFFF\"},\"logo\":null," +
                    "\"welcomeText\":\"Hola\",\"thanksText\":null,\"slides\":[],\"slideSeconds\":6," +
                    "\"promotionCards\":{\"enabled\":false},\"poweredBy\":true}}}",
            ),
        )

        val result = repository.fetchCustomerDisplay("venue /café")

        assertEquals(
            DisplayModeRemoteOutcome.Success(
                CustomerDisplayPayload(
                    terminalId = "t1",
                    ficha = FichaDto(
                        schemaVersion = 1,
                        fingerprint = HUELLA_A,
                        theme = "DARK",
                        accent = AccentDto(custom = true, color = "#1A7F5A", on = "#FFFFFF"),
                        welcomeText = "Hola",
                    ),
                    imageOrigins = listOf("https://storage.googleapis.com"),
                ),
            ),
            result,
        )
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/api/v1/mobile/venues/venue%20%2Fcaf%C3%A9/customer-display", request.path)
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `ficha con otra forma y schema 2 llega con su esquema y su huella`() = runTest {
        // Un esquema futuro puede cambiar el TIPO de un campo (aquí `theme` deja de ser texto): decodificarla directo en
        // FichaDto tumbaba el 2xx a Retryable para siempre y el sync nunca podía acusar `unsupportedSchema`.
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"terminalId\":\"t1\",\"imageOrigins\":[\"https://storage.googleapis.com\"]," +
                    "\"ficha\":{\"schemaVersion\":2,\"fingerprint\":\"$HUELLA_A\",\"theme\":{\"mode\":\"DARK\"}," +
                    "\"welcomeText\":[\"Hola\"]}}}",
            ),
        )

        assertEquals(
            DisplayModeRemoteOutcome.Success(
                CustomerDisplayPayload(
                    terminalId = "t1",
                    ficha = FichaDto(schemaVersion = 2, fingerprint = HUELLA_A),
                    imageOrigins = listOf("https://storage.googleapis.com"),
                ),
            ),
            repository.fetchCustomerDisplay("venue-1"),
        )
    }

    @Test
    fun `404 DEVICE_NOT_FOUND llega como Rejected 404`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(404)
                .setBody("{\"code\":\"DEVICE_NOT_FOUND\",\"message\":\"Dispositivo POS Android no encontrado.\"}"),
        )

        assertEquals(
            DisplayModeRemoteOutcome.Rejected(404, "DEVICE_NOT_FOUND", "Dispositivo POS Android no encontrado."),
            repository.fetchCustomerDisplay("venue-1"),
        )
    }

    @Test
    fun `500 de la ficha es reintentable`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))

        assertEquals(DisplayModeRemoteOutcome.Retryable(500), repository.fetchCustomerDisplay("venue-1"))
    }

    // ── El acuse de la pantalla del cliente (F2, Task 1.5): PUT /customer-display/ack ──

    private fun acuse() = CustomerDisplayAckBody(
        installationId = INSTALACION,
        fingerprint = HUELLA_A,
        seq = 7,
        storedAt = "2026-10-18T12:00:00.000Z",
        shownAt = null,
        surface = null,
        imagesReady = 0,
        imagesPending = 1,
        imagesFailed = 0,
        unsupportedSchema = false,
    )

    @Test
    fun `manda el cuerpo exacto con nulls`() = runTest {
        server.enqueue(MockResponse().setBody("{\"data\":{\"accepted\":true,\"current\":true}}"))

        val result = repository.acknowledgeCustomerDisplay("venue /café", acuse())

        assertEquals(DisplayModeRemoteOutcome.Success(CustomerDisplayAckResponse(accepted = true, current = true)), result)
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/mobile/venues/venue%20%2Fcaf%C3%A9/customer-display/ack", request.path)
        assertEquals(
            "{\"installationId\":\"$INSTALACION\",\"fingerprint\":\"$HUELLA_A\",\"seq\":7," +
                "\"storedAt\":\"2026-10-18T12:00:00.000Z\",\"shownAt\":null,\"surface\":null," +
                "\"imagesReady\":0,\"imagesPending\":1,\"imagesFailed\":0,\"unsupportedSchema\":false}",
            request.body.readUtf8(),
        )
        assertEquals("1", request.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `decodifica acuse guardado pero no vigente y acuse rechazado`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                "{\"data\":{\"accepted\":true,\"current\":false,\"currentFingerprint\":\"$HUELLA_B\"}}",
            ),
        )
        server.enqueue(MockResponse().setBody("{\"data\":{\"accepted\":false,\"reason\":\"STALE_SEQ\"}}"))

        assertEquals(
            DisplayModeRemoteOutcome.Success(
                CustomerDisplayAckResponse(accepted = true, current = false, currentFingerprint = HUELLA_B),
            ),
            repository.acknowledgeCustomerDisplay("venue-1", acuse()),
        )
        assertEquals(
            DisplayModeRemoteOutcome.Success(CustomerDisplayAckResponse(accepted = false, reason = "STALE_SEQ")),
            repository.acknowledgeCustomerDisplay("venue-1", acuse()),
        )
    }

    @Test
    fun `503 ACK_BUSY es reintentable`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(503).setBody("{\"code\":\"CUSTOMER_DISPLAY_ACK_BUSY\"}"),
        )

        assertEquals(DisplayModeRemoteOutcome.Retryable(503), repository.acknowledgeCustomerDisplay("venue-1", acuse()))
    }

    @Test
    fun `404 del acuse es Rejected 404`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("{\"code\":\"DEVICE_NOT_FOUND\"}"))

        assertEquals(
            DisplayModeRemoteOutcome.Rejected(404, "DEVICE_NOT_FOUND", null),
            repository.acknowledgeCustomerDisplay("venue-1", acuse()),
        )
    }

    // ── El POS de Windows reporta cómo dibuja (hz:a5fa2439:D1): una cabecera más, SÓLO en el sondeo ──

    /** Lo que arma el repositorio, antes de las cabeceras de transporte que agrega OkHttp. */
    private fun repositorioQueAnota(armadas: MutableList<okhttp3.Request>) = repositoryWith(
        OkHttpClient.Builder().addInterceptor { chain -> armadas += chain.request(); chain.proceed(chain.request()) }.build(),
    )

    private val sondeoConSobre =
        "{\"data\":{\"terminalId\":\"t1\",\"request\":null,\"fingerprints\":{\"customerDisplay\":\"$HUELLA_A\"}," +
            "\"capabilities\":{\"customerDisplayDesign\":2},\"capabilityReport\":{\"requested\":true}}}"
    private val sondeoDecodificado = DisplayModeRemoteOutcome.NoRequest(
        "t1",
        PollSignals(PollFingerprints(customerDisplay = HUELLA_A), designCapability = 2, capabilityReportRequested = true),
    )

    @Test
    fun `con resumen del equipo el sondeo lo lleva y ninguna otra peticion del repositorio`() = runTest {
        val armadas = CopyOnWriteArrayList<okhttp3.Request>()
        val subject = repositorioQueAnota(armadas)
        ResumenDelEquipo.cabecera = RESUMEN
        server.enqueue(MockResponse().setBody(sondeoConSobre))
        repeat(4) { server.enqueue(MockResponse().setBody("{}")) }

        assertEquals(sondeoDecodificado, subject.fetchDisplayModeRequest("venue-1"))
        subject.reportCapabilities("venue-1", DisplayCapabilitySnapshot(present = false, invertible = false))
        subject.fetchCustomerDisplay("venue-1")
        subject.acknowledgeCustomerDisplay("venue-1", acuse())
        subject.acknowledgeDisplayMode("venue-1", "t1", "r1", false, DisplayModeAcknowledgement.Applied)

        assertEquals(
            listOf(ForbiddenInterceptor.BACKGROUND_HEADER to "1", "x-device-diagnostics" to RESUMEN),
            armadas[0].headers.toList(),
        )
        assertEquals(listOf(RESUMEN), server.takeRequest(1, TimeUnit.SECONDS)!!.headers.values("x-device-diagnostics"))
        assertEquals(5, armadas.size)
        armadas.drop(1).forEach { assertNull(it.url.toString(), it.header("x-device-diagnostics")) }
        repeat(4) { assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-device-diagnostics")) }
    }

    @Test
    fun `sin resumen del equipo el sondeo se arma como hoy`() = runTest {
        val armadas = CopyOnWriteArrayList<okhttp3.Request>()
        server.enqueue(MockResponse().setBody(sondeoConSobre))

        assertEquals(sondeoDecodificado, repositorioQueAnota(armadas).fetchDisplayModeRequest("venue /café"))

        val armada = armadas.single()
        assertEquals("GET", armada.method)
        assertEquals("/api/v1/mobile/venues/venue%20%2Fcaf%C3%A9/display-mode-request", armada.url.encodedPath)
        assertEquals(listOf(ForbiddenInterceptor.BACKGROUND_HEADER to "1"), armada.headers.toList())
        assertNull(armada.body)
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-device-diagnostics"))
    }

    @Test
    fun `un resumen que OkHttp no acepta no altera el sondeo`() = runTest {
        val armadas = CopyOnWriteArrayList<okhttp3.Request>()
        ResumenDelEquipo.cabecera = "v=1\nproc=malo"
        server.enqueue(MockResponse().setBody(sondeoConSobre))

        assertEquals(sondeoDecodificado, repositorioQueAnota(armadas).fetchDisplayModeRequest("venue-1"))
        assertEquals(listOf(ForbiddenInterceptor.BACKGROUND_HEADER to "1"), armadas.single().headers.toList())
    }

    private fun repositoryWith(client: OkHttpClient): DisplayModeRemoteRepository =
        DisplayModeRemoteRepository(client) {
            server.url("/api/v1").toString().removeSuffix("/")
        }

    private class TrackingResponseBody(payload: String) : ResponseBody() {
        val closed = AtomicBoolean(false)
        val bytesRead = AtomicLong(0L)
        private val trackedSource = object : ForwardingSource(Buffer().writeUtf8(payload)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                if (read > 0) bytesRead.addAndGet(read)
                return read
            }

            override fun close() {
                closed.set(true)
                super.close()
            }
        }.buffer()

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1L

        override fun source(): BufferedSource = trackedSource
    }

    private companion object {
        const val HUELLA_A = "0123456789abcdef0123456789abcdef"
        const val HUELLA_B = "fedcba9876543210fedcba9876543210"
        const val HUELLA_C = "00000000000000000000000000000000"
        const val INSTALACION = "3f2a9c1e-7b4d-4e8a-9f10-2c3d4e5f6a7b"
        const val RESUMEN = "v=1;proc=0a1b2c3d;rev=1;api=OPENGL;paint=6200;light=0;perf=INSUFFICIENT;set=AUTO;forced=0;fail=0;hand=0"
    }
}
