package com.avoqado.pos.timeclock

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TimeEntryRepositoryHttpTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `las cinco rutas envian el PIN sin escribirlo en el registro HTTP`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val pin = "81726394" // Ficticio, sólo para transporte local.
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val logger = HttpLoggingInterceptor { lines.add(it) }
            .apply { level = HttpLoggingInterceptor.Level.BODY }
        val client = OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(11, TimeUnit.SECONDS)
            .writeTimeout(13, TimeUnit.SECONDS)
            .addInterceptor(logger)
            .addInterceptor { chain ->
                assertEquals(7000, chain.connectTimeoutMillis())
                assertEquals(11000, chain.readTimeoutMillis())
                assertEquals(13000, chain.writeTimeoutMillis())
                val original = chain.request()
                // Reescribe antes de proceed: ninguna petición sale al backend real.
                chain.proceed(original.newBuilder()
                    .url(server.url(original.url.encodedPath))
                    .header("X-Test-Chain", "preserved")
                    .build())
            }
            .build()

        server.enqueue(MockResponse().setBody("{}"))
        client.newCall(Request.Builder().url(server.url("/control"))
            .post("""{"control":"registro-activo"}""".toRequestBody("application/json".toMediaType()))
            .build()).execute().use { assertTrue(it.isSuccessful) }
        assertTrue("control positivo: BODY registra cuerpos", lines.any { "registro-activo" in it })
        assertEquals("/control", server.takeRequest(2, TimeUnit.SECONDS)?.path)
        lines.clear()

        server.enqueue(MockResponse().setBody(
            """{"success":true,"staff":{"id":"staff-1","firstName":"Ana","lastName":"Prueba"},"currentEntry":null}""",
        ))
        repeat(4) { server.enqueue(MockResponse().setBody("""{"success":true}""")) }
        val repository = TimeEntryRepository(storage, client)
        assertTrue("identify funciona", repository.identifyStaff(pin).isSuccess)
        assertTrue("clock-in funciona", repository.clockIn(pin, "entrada").isSuccess)
        assertTrue("clock-out funciona", repository.clockOut(pin, "salida").isSuccess)
        assertTrue("break/start funciona", repository.startBreak(pin, "MEAL").isSuccess)
        assertTrue("break/end funciona", repository.endBreak(pin, "regreso").isSuccess)

        listOf("identify", "clock-in", "clock-out", "break/start", "break/end").forEach { action ->
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) { "falta $action" }
            assertEquals(URI(ApiConstants.BASE_URL).rawPath + "/mobile/venues/venue-1/time-clock/$action", request.path)
            assertEquals("POST", request.method)
            assertEquals("preserved", request.getHeader("X-Test-Chain"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertTrue("el PIN llega en $action", body["pin"]?.jsonPrimitive?.content == pin)
            val extras = when (action) {
                "clock-in" -> mapOf("note" to "entrada")
                "clock-out" -> mapOf("note" to "salida")
                "break/start" -> mapOf("breakType" to "MEAL")
                "break/end" -> mapOf("note" to "regreso")
                else -> emptyMap()
            }
            assertEquals(setOf("pin") + extras.keys, body.keys)
            extras.forEach { (key, value) -> assertEquals(value, body[key]?.jsonPrimitive?.content) }
        }
        assertEquals("control y cinco peticiones protegidas", 6, server.requestCount)
        assertTrue("el registro HTTP no contiene el PIN ni su clave", lines.none { pin in it || "\"pin\"" in it })
    }

    private val personaDelDedo = "csv0000000000000000000001"
    private val revisionDelDedo = "crv0000000000000000000001"

    private fun cliente(): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val original = chain.request()
        chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).build())
    }.build()

    /** Las cinco rutas del checador: con la pareja de la huella la mandan; sin ella, el cuerpo es el de hoy, byte a byte. */
    @Test
    fun `con paraStaffVenueId lo manda, sin él el cuerpo es el de hoy - las cinco del checador`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val pin = "81726394" // Ficticio, sólo para transporte local.
        val huella = HuellaDelPin(personaDelDedo, revisionDelDedo)
        val repository = TimeEntryRepository(storage, cliente())
        server.enqueue(MockResponse().setBody("""{"success":true,"staff":{"id":"staff-1","firstName":"Ana","lastName":"Prueba"},"currentEntry":null}"""))
        repeat(4) { server.enqueue(MockResponse().setBody("""{"success":true}""")) }
        repository.identifyStaff(pin, huella)
        repository.clockIn(pin, "entrada", huella)
        repository.clockOut(pin, "salida", huella)
        repository.startBreak(pin, "MEAL", huella)
        repository.endBreak(pin, "regreso", huella)
        val par = """"paraStaffVenueId":"$personaDelDedo","huellaRevision":"$revisionDelDedo""""
        val con = listOf(
            """{"pin":"$pin",$par}""",
            """{"pin":"$pin",$par,"note":"entrada"}""",
            """{"pin":"$pin",$par,"note":"salida"}""",
            """{"pin":"$pin",$par,"breakType":"MEAL"}""",
            """{"pin":"$pin",$par,"note":"regreso"}""",
        )
        con.forEach { assertEquals(it, server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()) }

        server.enqueue(MockResponse().setBody("""{"success":true,"staff":{"id":"staff-1","firstName":"Ana","lastName":"Prueba"},"currentEntry":null}"""))
        repeat(4) { server.enqueue(MockResponse().setBody("""{"success":true}""")) }
        repository.identifyStaff(pin)
        repository.clockIn(pin, "entrada")
        repository.clockOut(pin, "salida")
        repository.startBreak(pin, "MEAL")
        repository.endBreak(pin, "regreso")
        val sin = listOf(
            """{"pin":"$pin"}""",
            """{"pin":"$pin","note":"entrada"}""",
            """{"pin":"$pin","note":"salida"}""",
            """{"pin":"$pin","breakType":"MEAL"}""",
            """{"pin":"$pin","note":"regreso"}""",
        )
        sin.forEach { assertEquals(it, server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()) }
    }

    @Test
    fun `la entrada con foto también lleva la pareja de la huella y sin ella no`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val repository = TimeEntryRepository(storage, cliente())
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        repository.clockInConSelfie("81726394", null, byteArrayOf(1, 2), HuellaDelPin(personaDelDedo, revisionDelDedo))
        repository.clockInConSelfie("81726394", null, byteArrayOf(1, 2))
        val con = Json.parseToJsonElement(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        val sin = Json.parseToJsonElement(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals(setOf("pin", "paraStaffVenueId", "huellaRevision", "checkInPhoto"), con.keys)
        assertEquals(setOf("pin", "checkInPhoto"), sin.keys)
    }

    @Test
    fun `un 422 HUELLA_PIN_VIEJO trae su code y su mensaje - las cinco del checador`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val repository = TimeEntryRepository(storage, cliente())
        val rechazo = """{"success":false,"code":"HUELLA_PIN_VIEJO","message":"No pude usar tu huella: escribe tu PIN"}"""
        repeat(5) { server.enqueue(MockResponse().setResponseCode(422).setBody(rechazo)) }
        val huella = HuellaDelPin(personaDelDedo, revisionDelDedo)
        val fallas = listOf(
            repository.identifyStaff("81726394", huella).exceptionOrNull(),
            repository.clockIn("81726394", null, huella).exceptionOrNull(),
            repository.clockOut("81726394", null, huella).exceptionOrNull(),
            repository.startBreak("81726394", null, huella).exceptionOrNull(),
            repository.endBreak("81726394", null, huella).exceptionOrNull(),
        )
        fallas.forEach {
            val e = it as com.avoqado.pos.timeclock.data.ErrorDelServidor
            assertEquals("HUELLA_PIN_VIEJO", e.code)
            assertEquals("No pude usar tu huella: escribe tu PIN", e.message)
        }
    }

    @Test
    fun `un 401, 403 y 429 dejan el mensaje de hoy y sin code - checador`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val repository = TimeEntryRepository(storage, cliente())
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"PIN inválido"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Asistencia apagada"}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody(""))
        val a = repository.identifyStaff("81726394").exceptionOrNull() as com.avoqado.pos.timeclock.data.ErrorDelServidor
        val b = repository.clockIn("81726394").exceptionOrNull() as com.avoqado.pos.timeclock.data.ErrorDelServidor
        val c = repository.clockOut("81726394").exceptionOrNull() as com.avoqado.pos.timeclock.data.ErrorDelServidor
        assertEquals("PIN inválido" to null, a.message to a.code)
        assertEquals("Asistencia apagada" to null, b.message to b.code)
        assertEquals("Error en acción: clock-out" to null, c.message to c.code)
    }

    /** W2/W3 (hz:45c542ef:D1): la Salida manda el turno de la hoja; las horas netas y el id del turno vienen del SERVIDOR. */
    @Test
    fun `la salida manda timeEntryId y lee las horas netas, y identify da el id del turno y las horas del ultimo`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val repository = TimeEntryRepository(storage, cliente())
        server.enqueue(MockResponse().setBody("""{"success":true,"timeEntry":{"id":"te-1","totalHours":"5.25"}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"timeEntry":{"id":"te-1","totalHours":7.5}}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"TURNO_YA_CERRADO","message":"Ese turno ya se cerró."}"""))
        // W3': el SERVIDOR nuevo puede mandar la hora de cierre del turno pedido, arriba o en `details` (campo opcional).
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"TURNO_YA_CERRADO","message":"Ese turno ya se cerró.","clockOutTime":"2026-12-10T02:05:00.000Z"}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"TURNO_YA_CERRADO","message":"Ese turno ya se cerró.","details":{"clockOutTime":"2026-12-10T02:06:00.000Z"}}"""))
        server.enqueue(MockResponse().setBody(
            """{"success":true,"staff":{"id":"staff-1","firstName":"Ana","lastName":"Prueba"},"currentEntry":{"id":"te-2","status":"CLOCKED_IN","clockInTime":"2026-12-09T20:20:00.000Z"}}""",
        ))
        server.enqueue(MockResponse().setBody(
            """{"success":true,"staff":{"id":"staff-1","firstName":"Ana","lastName":"Prueba"},"currentEntry":null,""" +
                """"lastEntry":{"id":"te-1","clockInTime":"a","clockOutTime":"b","totalHours":"5.25","autoClockOut":false}}""",
        ))

        assertEquals(5.25, repository.clockOut("81726394", null, null, "te-1").getOrNull())
        assertEquals(7.5, repository.clockOut("81726394").getOrNull())
        val cerrado = repository.clockOut("81726394", null, null, "te-1").exceptionOrNull() as com.avoqado.pos.timeclock.data.ErrorDelServidor
        assertEquals(Triple("TURNO_YA_CERRADO", 409, "Ese turno ya se cerró."), Triple(cerrado.code, cerrado.status, cerrado.message))
        assertEquals(null, cerrado.clockOutTime)
        suspend fun conHora() = repository.clockOut("81726394", null, null, "te-1").exceptionOrNull() as com.avoqado.pos.timeclock.data.ErrorDelServidor
        assertEquals("2026-12-10T02:05:00.000Z", conHora().clockOutTime)
        assertEquals("2026-12-10T02:06:00.000Z", conHora().clockOutTime)
        assertEquals("te-2", repository.identifyStaff("81726394").getOrNull()?.entryId)
        val ultimo = repository.identifyStaff("81726394").getOrNull()?.lastEntry
        assertEquals("te-1" to "b", ultimo?.id to ultimo?.clockOutTime)

        assertEquals("""{"pin":"81726394","timeEntryId":"te-1"}""", server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("""{"pin":"81726394"}""", server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
    }

    @Test
    fun `sin respuesta del SERVIDOR es SinRespuesta y no un rechazo`() = runBlocking {
        val storage = mockk<SecureStorage>()
        every { storage.venueId } returns "venue-1"
        val repository = TimeEntryRepository(storage, cliente())
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue(repository.clockIn("81726394").exceptionOrNull() is com.avoqado.pos.timeclock.data.SinRespuesta)
    }
}
