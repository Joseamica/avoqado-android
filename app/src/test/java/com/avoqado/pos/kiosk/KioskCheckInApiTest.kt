package com.avoqado.pos.kiosk

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.data.KioskCheckInApi.CodeRequest
import com.avoqado.pos.kiosk.data.PackCheckout
import com.avoqado.pos.kiosk.data.PackCheckoutStatus
import com.avoqado.pos.kiosk.domain.CoachResultado
import com.avoqado.pos.kiosk.domain.KioskPurchase
import com.avoqado.pos.kiosk.domain.KioskPurchaseItem
import com.avoqado.pos.kiosk.data.PackStatus
import com.avoqado.pos.kiosk.domain.KioskPerson
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * La compra de paquete del kiosco contra un servidor HTTP de verdad (D3 del pizarrón).
 *
 * 🔴 Antes el kiosco mandaba sólo `packId` y el servidor contestaba `url: null` siempre; y
 * sin contacto en la sesión, Stripe habría cobrado sin que se entregaran las clases.
 */
class KioskCheckInApiTest {

    private val server = MockWebServer().apply { start() }

    @After
    fun tearDown() = server.shutdown()

    private fun api(): KioskCheckInApi {
        val storage = mockk<SecureStorage> { every { venueId } returns "v1" }
        return KioskCheckInApi(storage, OkHttpClient()) { server.url("/api/v1").toString().trimEnd('/') }
    }

    @Test
    fun `packCheckout manda packId y telefono y lee url, sessionId y expiresAt`() = runTest {
        server.enqueue(MockResponse().setBody("""{"url":"https://pay/x","sessionId":"cs_1","expiresAt":"2026-10-28T18:00:00.000Z"}"""))

        assertEquals(
            PackCheckout("https://pay/x", "cs_1", "2026-10-28T18:00:00.000Z"),
            api().packCheckout("p1", "+525512345678", 49900, 30).getOrThrow(),
        )
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/v1/kiosk/pack-checkout", req.path)
        assertEquals(
            """{"packId":"p1","phone":"+525512345678","shown":{"priceCents":49900,"validityDays":30}}""",
            req.body.readUtf8(),
        )
    }

    /** hz:79185340:D6: el kiosco manda lo que enseñó, también si el paquete cuenta desde la primera clase. */
    @Test
    fun `packCheckout manda startsOnFirstClass dentro de shown sólo si el SERVIDOR lo mando`() = runTest {
        server.enqueue(MockResponse().setBody("""{"url":"https://pay/x","sessionId":"cs_1"}"""))
        server.enqueue(MockResponse().setBody("""{"url":"https://pay/x","sessionId":"cs_2"}"""))
        server.enqueue(MockResponse().setBody("""{"url":"https://pay/x","sessionId":"cs_3"}"""))

        api().packCheckout("p1", "+525512345678", 49900, 30, true).getOrThrow()
        assertEquals(
            """{"packId":"p1","phone":"+525512345678","shown":{"priceCents":49900,"validityDays":30,"startsOnFirstClass":true}}""",
            server.takeRequest().body.readUtf8(),
        )
        api().packCheckout("p1", "+525512345678", 49900, 30, false).getOrThrow()
        assertEquals(
            """{"packId":"p1","phone":"+525512345678","shown":{"priceCents":49900,"validityDays":30,"startsOnFirstClass":false}}""",
            server.takeRequest().body.readUtf8(),
        )
        // SERVIDOR viejo (null): el cuerpo de siempre, byte por byte.
        api().packCheckout("p1", "+525512345678", 49900, 30, null).getOrThrow()
        assertEquals(
            """{"packId":"p1","phone":"+525512345678","shown":{"priceCents":49900,"validityDays":30}}""",
            server.takeRequest().body.readUtf8(),
        )
    }

    @Test
    fun `packCheckout sin url es falla, nunca un QR vacio`() = runTest {
        server.enqueue(MockResponse().setBody("""{"url":null,"sessionId":"cs_1"}"""))

        assertTrue(api().packCheckout("p1", "+525512345678", 49900, 30).isFailure)
    }

    @Test
    fun `packCheckout con error del servidor es falla`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"No podemos venderte este paquete aquí."}"""))

        assertTrue(api().packCheckout("p1", "+525512345678", 49900, 30).isFailure)
    }

    @Test
    fun `packCheckoutStatus lee PAID`() = runTest {
        server.enqueue(MockResponse().setBody("""{"status":"PAID"}"""))

        assertEquals(PackStatus.PAID, api().packCheckoutStatus("cs_1").getOrThrow().status)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/pack-checkout/cs_1/status", server.takeRequest().path)
    }

    @Test
    fun `packCheckoutStatus con un estado desconocido es falla, no un pago`() = runTest {
        server.enqueue(MockResponse().setBody("""{"status":"COMPLETE"}"""))

        assertTrue(api().packCheckoutStatus("cs_1").isFailure)
    }

    // MARK: - La lista y el check-in propios del kiosco (Modo Autoservicio 0.e)

    private val C = "2026-10-28T19:20:00.000Z"

    @Test
    fun `roster lee la clase, su gente y cuanto le queda, y null cuando no hay clase`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"roster":{"classTitle":"Yoga","startsAt":"2026-10-28T19:10:00.000Z","staffFirstName":"María",
                "people":[{"reservationId":"r1","displayName":"Ana R.","checkedIn":true,"spotLabel":"Tapete 4"}],"closesAt":"2026-10-28T19:20:00.000Z","closesInMs":1200000}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"roster":null}"""))

        val r = api().roster().getOrThrow()!!
        assertEquals(listOf(KioskPerson("r1", "Ana R.", true, "Tapete 4")), r.people)
        assertEquals(1_200_000L, r.closesInMs)
        assertEquals("2026-10-28T19:20:00.000Z", r.closesAt)
        assertEquals("Yoga", r.classTitle)
        assertEquals("María", r.staffFirstName)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/roster", server.takeRequest().path)
        assertNull(api().roster().getOrThrow())
    }

    @Test
    fun `checkInReservation va a la sucursal que le dicen, manda el cierre visto y msBeforeClose, y 422 es OutsideWindow`() = runTest {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"El check-in solo esta disponible desde 20 minutos antes","code":"CHECK_IN_OUTSIDE_WINDOW"}"""))

        assertTrue(api().checkInReservation("vA", "r1", C, 900_000).exceptionOrNull() is KioskCheckInApi.OutsideWindow)
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/vA/kiosk/reservations/r1/check-in", req.path)
        assertEquals("""{"closesAt":"2026-10-28T19:20:00.000Z","msBeforeClose":900000}""", req.body.readUtf8())
    }

    @Test
    fun `409 es Rejected con el texto del servidor, y red caida es IOException sin envolver`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"message":"Ana R. llegó a las 13:05 sin conexión…","code":"RESERVATION_NOT_CHECKINABLE"}"""),
        )
        val e = api().checkInReservation("v1", "r1", C, 1).exceptionOrNull() as KioskCheckInApi.Rejected
        assertEquals(409, e.status)
        assertEquals("Ana R. llegó a las 13:05 sin conexión…", e.message)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(api().checkInReservation("v1", "r1", C, 1).exceptionOrNull() is IOException)
    }

    @Test
    fun `la lista y el check-in usan el cliente de la app, con tope de 10 s por llamada`() = runTest {
        val storage = mockk<SecureStorage> { every { venueId } returns "v1" }
        val deLaApp = OkHttpClient.Builder()
            .addInterceptor { it.proceed(it.request().newBuilder().header("X-De-La-App", "1").build()) }
            .build()
        val api = KioskCheckInApi(storage, deLaApp) { server.url("/api/v1").toString().trimEnd('/') }
        server.enqueue(MockResponse().setBody("""{"roster":null}"""))

        api.roster()

        // Conserva lo del cliente inyectado (sesión, ForbiddenInterceptor, conexiones) y le pone un tope total.
        assertEquals("1", server.takeRequest().getHeader("X-De-La-App"))
        assertEquals(10_000, api.kioskClient.callTimeoutMillis)
        assertEquals(deLaApp.interceptors, api.kioskClient.interceptors)
        assertTrue(deLaApp.connectionPool === api.kioskClient.connectionPool)
    }

    @Test
    fun `la lista y el check-in van como tarea de fondo - un 403 no abre el dialogo del cajero`() = runTest {
        server.enqueue(MockResponse().setBody("""{"roster":null}"""))
        server.enqueue(MockResponse().setBody("""{}"""))

        api().roster()
        api().checkInReservation("v1", "r1", C, 1)

        assertEquals("1", server.takeRequest().getHeader("X-Avoqado-Background"))
        assertEquals("1", server.takeRequest().getHeader("X-Avoqado-Background"))
    }

    // MARK: - hz:d46b99a0 · lista con nombres + código de llegada

    private val cap = "x-kiosk-capabilities"

    private fun rosterJson(people: String, next: String?, sessionId: String = "cs1") =
        """{"roster":{"classTitle":"Yoga","startsAt":"2026-10-28T19:10:00.000Z","staffFirstName":null,"people":[$people],
        "closesAt":"$C","closesInMs":1200000,"classSessionId":"$sessionId","nextCursor":${next?.let { "\"$it\"" }}}}"""

    private fun personas(desde: Int, n: Int) = (desde until desde + n).joinToString(",") {
        """{"reservationId":"r$it","displayName":"P$it","checkedIn":false,"spotLabel":null,"partySize":1,"phoneHint":null,"emailHint":null}"""
    }

    @Test
    fun `las rutas de la app nueva mandan la capacidad y las dos viejas de la cola no`() = runTest {
        server.enqueue(MockResponse().setBody("""{"roster":null}"""))
        server.enqueue(MockResponse().setBody("""{"outcome":"ALREADY_CHECKED_IN"}"""))
        server.enqueue(MockResponse().setBody("""{"outcome":"CHECKED_IN","display":{"displayName":"Ana R."}}"""))
        server.enqueue(MockResponse().setBody("""{"packs":[]}"""))
        server.enqueue(MockResponse().setBody("""{"url":"https://pay/x","sessionId":"cs_1"}"""))
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{"reservationId":"r1","display":{}}"""))

        api().roster()
        api().requestCode("r1", "c1")
        api().confirmCode("r1", "07", "a-1", "c1")
        api().packs()
        api().packCheckout("p1", "+525512345678", 100, null)
        api().checkInReservation("v1", "r1", C, 1)
        api().checkIn("5512345678")

        repeat(5) { assertEquals("checkin-code-v1", server.takeRequest().getHeader(cap)) }
        assertNull(server.takeRequest().getHeader(cap))
        assertNull(server.takeRequest().getHeader(cap))
    }

    @Test
    fun `roster sigue el cursor con la clase de la primera pagina y junta las 401 personas`() = runTest {
        server.enqueue(MockResponse().setBody(rosterJson(personas(0, 200), "r199")))
        server.enqueue(MockResponse().setBody(rosterJson(personas(200, 200), "r399")))
        server.enqueue(MockResponse().setBody(rosterJson(personas(400, 1), null)))

        val r = api().roster().getOrThrow()!!

        assertEquals(401, r.people.size)
        assertEquals("r400", r.people.last().reservationId)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/roster", server.takeRequest().path)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/roster?classSessionId=cs1&cursor=r199", server.takeRequest().path)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/roster?classSessionId=cs1&cursor=r399", server.takeRequest().path)
    }

    @Test
    fun `roster con una pagina que falla falla entera`() = runTest {
        server.enqueue(MockResponse().setBody(rosterJson(personas(0, 2), "r1")))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"message":"x"}"""))

        assertTrue(api().roster().isFailure)
    }

    @Test
    fun `roster parsea partySize, phoneHint y emailHint`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                rosterJson(
                    """{"reservationId":"r1","displayName":"Ana R.","checkedIn":false,"spotLabel":null,"partySize":3,"phoneHint":"21","emailHint":"an•••@gmail.com"}""",
                    null,
                ),
            ),
        )

        val p = api().roster().getOrThrow()!!.people.single()
        assertEquals(KioskPerson("r1", "Ana R.", false, null, 3, "21", "an•••@gmail.com"), p)
    }

    @Test
    fun `packs lee validityDays`() = runTest {
        server.enqueue(MockResponse().setBody("""{"packs":[{"id":"p1","name":"10","price":499,"validityDays":30},{"id":"p2","name":"5","price":100,"validityDays":null}]}"""))

        val l = api().packs().getOrThrow()
        assertEquals(30, l[0].validityDays)
        assertNull(l[1].validityDays)
    }

    @Test
    fun `packs lee validityStartsOnFirstClass y sin el campo (SERVIDOR viejo) queda null`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"packs":[{"id":"p1","name":"10","price":499,"validityDays":30,"validityStartsOnFirstClass":true},
                {"id":"p2","name":"5","price":100,"validityDays":30,"validityStartsOnFirstClass":false},
                {"id":"p3","name":"3","price":50,"validityDays":30}]}""",
            ),
        )

        val l = api().packs().getOrThrow()
        assertEquals(true, l[0].startsOnFirstClass)
        assertEquals(false, l[1].startsOnFirstClass)
        assertNull(l[2].startsOnFirstClass)
    }

    /** hz:05efe1a4:D3: los tipos deciden «clase» o «cita»; un SERVIDOR viejo o un tipo raro nunca tumban la lista. */
    @Test
    fun `packs lee los tipos de lo que trae cada paquete, con y sin covers`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"packs":[{"id":"p1","items":[{"product":{"type":"APPOINTMENTS_SERVICE"}}]},
                {"id":"p2","items":[{"product":{"type":"CLASS"},"covers":[{"id":"a","type":"CLASS"},{"id":"b","type":"ALGO_NUEVO"}]}]},
                {"id":"p3","items":[{"product":{"name":"Yoga"}}]},{"id":"p4","items":null},{"id":"p5"}]}""",
            ),
        )

        val l = api().packs().getOrThrow()
        assertEquals(listOf(listOf("APPOINTMENTS_SERVICE"), listOf("CLASS", "ALGO_NUEVO"), null, null, null), l.map { it.productTypes })
    }

    @Test
    fun `requestCode manda la clase visible y parsea los tres desenlaces y el retryInSeconds del reusado`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"outcome":"SENT","phoneHint":"21","emailHint":null,"channels":{"whatsapp":true,"email":false},
                "attemptsLeft":3,"deliveriesLeft":2,"resendInMs":30000,"reused":true,"retryInSeconds":18}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"outcome":"NOT_SENT","reason":"SIN_CONTACTO"}"""))
        server.enqueue(MockResponse().setBody("""{"outcome":"ALREADY_CHECKED_IN"}"""))

        assertEquals(CodeRequest.Sent("21", null, true, false, 3, 2, 30_000L, true, 18), api().requestCode("r1", "c1").getOrThrow())
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/mobile/venues/v1/kiosk/reservations/r1/code", req.path)
        assertEquals("""{"classSessionId":"c1"}""", req.body.readUtf8())
        assertEquals(CodeRequest.NotSent("SIN_CONTACTO"), api().requestCode("r1", "c1").getOrThrow())
        assertEquals(CodeRequest.AlreadyCheckedIn, api().requestCode("r1", "c1").getOrThrow())
    }

    @Test
    fun `requestCode 429 es Rejected y red caida es IOException`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"message":"Demasiados intentos"}"""))
        val e = api().requestCode("r1", "c1").exceptionOrNull() as KioskCheckInApi.Rejected
        assertEquals(429, e.status)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(api().requestCode("r1", "c1").exceptionOrNull() is IOException)
    }

    @Test
    fun `confirmCode va a su ruta propia con attemptId, code y la clase visible, y mapea 200 nuevo y ya registrado`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"outcome":"CHECKED_IN","checkedInNow":true,"attemptsLeft":3,"display":{"displayName":"Ana R.","spotLabel":"Tapete 4"}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"outcome":"ALREADY_CHECKED_IN","checkedInNow":true,"attemptsLeft":2,"display":{"displayName":"Ana R.","spotLabel":null}}"""))

        assertEquals(KioskCheckInApi.CodeConfirmed(false, true, 3, "Ana R.", "Tapete 4"), api().confirmCode("r1", "07", "att-1", "c1").getOrThrow())
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/v1/kiosk/reservations/r1/code/confirm", req.path)
        assertEquals("""{"attemptId":"att-1","code":"07","classSessionId":"c1"}""", req.body.readUtf8())
        val ya = api().confirmCode("r1", "07", "att-1", "c1").getOrThrow()
        assertTrue(ya.alreadyCheckedIn)
        assertEquals(2, ya.attemptsLeft)
    }

    @Test
    fun `confirmCode mapea 422 wrong, 409 locked, 409 contacto y otros 409 a Rejected`() = runTest {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"x","code":"KIOSK_CODE_WRONG","details":{"attemptsLeft":2,"checkedInNow":false}}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"x","code":"KIOSK_CODE_LOCKED","details":{"attemptsLeft":0,"checkedInNow":false}}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"x","code":"KIOSK_CODE_CONTACT_CHANGED"}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"clase cancelada","code":"RESERVATION_NOT_CHECKINABLE"}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Primero pide tu código.","code":"KIOSK_CODE_NOT_SENT","details":{"attemptsLeft":3,"checkedInNow":false}}"""))

        val w = api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() as KioskCheckInApi.WrongCode
        assertEquals(2, w.attemptsLeft)
        assertFalse(w.checkedInNow)
        assertTrue(api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() is KioskCheckInApi.CodeLocked)
        assertTrue(api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() is KioskCheckInApi.ContactChanged)
        assertTrue(api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() is KioskCheckInApi.Rejected)
        val ns = api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() as KioskCheckInApi.Rejected
        assertEquals("KIOSK_CODE_NOT_SENT", ns.code)
        assertEquals(3, ns.attemptsLeft)
    }

    @Test
    fun `packCheckout 409 KIOSK_PACK_CHANGED es PackChanged y sin red es IOException`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"El paquete cambió. Revísalo antes de pagar.","code":"KIOSK_PACK_CHANGED"}"""))
        assertTrue(api().packCheckout("p1", "+525512345678", 49900, 30).exceptionOrNull() is KioskCheckInApi.PackChanged)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(api().packCheckout("p1", "+525512345678", 49900, null).exceptionOrNull() is IOException)
    }

    @Test
    fun `r4 3 - 409 KIOSK_CLASS_CHANGED al pedir y al confirmar es ClassChanged`() = runTest {
        val cambio = """{"message":"Tu clase cambió","code":"KIOSK_CLASS_CHANGED"}"""
        server.enqueue(MockResponse().setResponseCode(409).setBody(cambio))
        server.enqueue(MockResponse().setResponseCode(409).setBody(cambio))

        assertTrue(api().requestCode("r1", "c1").exceptionOrNull() is KioskCheckInApi.ClassChanged)
        assertTrue(api().confirmCode("r1", "07", "a", "c1").exceptionOrNull() is KioskCheckInApi.ClassChanged)
    }

    @Test
    fun `r6 7 - el registro compartido es el que el checador, el PIN, las tarjetas y el codigo quitan con esRegistroDeRed`() {
        val compartido = OkHttpClient.Builder().addInterceptor(com.avoqado.pos.core.di.registroDeRed(depuracion = true)).build()
        assertTrue(com.avoqado.pos.core.di.esRegistroDeRed(compartido.interceptors.single()))
        // El mismo quitado que TimeEntryRepository, TerminalPaymentService y GiftCardsRepository.
        val sinRegistro = compartido.newBuilder().apply { interceptors().removeAll { com.avoqado.pos.core.di.esRegistroDeRed(it) } }.build()
        assertTrue(sinRegistro.interceptors.isEmpty())
    }

    @Test
    fun `r6 7 - con el registro compartido, pedir y confirmar el codigo no se registran y las demas rutas si`() = runTest {
        val lineas = mutableListOf<String>()
        val cliente = OkHttpClient.Builder()
            .addInterceptor(com.avoqado.pos.core.di.registroDeRed(depuracion = true) { lineas += it })
            .build()
        val storage = mockk<SecureStorage> { every { venueId } returns "v1" }
        val conRegistro = KioskCheckInApi(storage, cliente) { server.url("/api/v1").toString().trimEnd('/') }
        server.enqueue(MockResponse().setBody("""{"outcome":"SENT","phoneHint":"21","channels":{"whatsapp":true},"attemptsLeft":3,"deliveriesLeft":2,"resendInMs":30000}"""))
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"x","code":"KIOSK_CODE_WRONG","details":{"attemptsLeft":2}}"""))
        server.enqueue(MockResponse().setBody("""{"packs":[]}"""))

        conRegistro.requestCode("r1", "clase-1")
        // El código lleva letras a propósito: el registro de /packs trae el puerto al azar del servidor de prueba y el tiempo
        // en ms, y un código de puros dígitos («93») chocaba con ellos de vez en cuando (hz:28af0659:D4).
        conRegistro.confirmCode("r1", "cod-93", "att-1", "clase-1")
        conRegistro.packs()

        assertEquals("""{"classSessionId":"clase-1"}""", server.takeRequest().body.readUtf8())
        assertEquals("""{"attemptId":"att-1","code":"cod-93","classSessionId":"clase-1"}""", server.takeRequest().body.readUtf8())
        val registro = lineas.joinToString("\n")
        // Ni el cuerpo de ida ni el de vuelta de las dos rutas (ni la ruta misma).
        listOf("/code", "clase-1", "att-1", "cod-93", "phoneHint", "KIOSK_CODE_WRONG").forEach { assertFalse(it, registro.contains(it)) }
        // Las demás rutas sí siguen con su cuerpo.
        assertTrue(registro, registro.contains("""{"packs":[]}"""))
    }

    // MARK: - Coach (contratos §1) y la compra confirmada (contratos §2)

    @Test
    fun `coachClock manda pin y actionId a su ruta y lee resultado, nombre y hora`() = runTest {
        server.enqueue(MockResponse().setBody("""{"result":"STALE_CLOSED","firstName":"Ana","at":"2026-11-30T12:02:00.000Z","staleStartedAt":"2026-11-29T12:00:00.000Z"}"""))

        val r = api().coachClock("123456", "act-1", 1L to "v1").getOrThrow()

        assertEquals(KioskCheckInApi.CoachClock(CoachResultado.STALE_CLOSED, "Ana", "2026-11-30T12:02:00.000Z", "2026-11-29T12:00:00.000Z"), r)
        val req = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/v1/kiosk/coach-clock", req.path)
        assertEquals("""{"pin":"123456","actionId":"act-1"}""", req.body.readUtf8())
        // Lo toca alguien en la pantalla de las alumnas: un 403 no abre el diálogo del cajero.
        assertEquals("1", req.getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `coachClock 422 es WrongPin en UNA peticion - nunca el camino del 401 que cierra la sesion`() = runTest {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"code":"PIN_INCORRECTO","message":"PIN incorrecto"}"""))

        assertTrue(api().coachClock("1111", "a", 1L to "v1").exceptionOrNull() is KioskCheckInApi.WrongPin)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `coachClock 429 lee retryAfterSeconds, 409 PHOTO_REQUIRED trae su mensaje y sin red es IOException`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"code":"DEMASIADOS_INTENTOS","retryAfterSeconds":120}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"PHOTO_REQUIRED","message":"Tu negocio pide foto al checar: hazlo en el mostrador"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"result":"OTRA_COSA","firstName":"Ana"}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        assertEquals(120, (api().coachClock("1111", "a", 1L to "v1").exceptionOrNull() as KioskCheckInApi.TooManyPins).retryAfterSeconds)
        val foto = api().coachClock("1111", "a", 1L to "v1").exceptionOrNull() as KioskCheckInApi.PhotoRequired
        assertEquals("Tu negocio pide foto al checar: hazlo en el mostrador", foto.message)
        assertFalse(api().coachClock("1111", "a", 1L to "v1").exceptionOrNull() is IOException)
        assertTrue(api().coachClock("1111", "a", 1L to "v1").exceptionOrNull() is IOException)
    }

    @Test
    fun `packCheckoutStatus lee purchase con PAID, y sin purchase o incompleto sigue siendo PAID`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"A1B2C3D4","packName":"Premium 20","items":[{"name":"Clase de yoga","qty":20,"unlimited":false},
                {"name":"Spinning","qty":null,"unlimited":true}],"amountPaidCents":590000,"currency":"MXN","expiresAt":null,
                "purchasedAt":"2026-11-30T18:02:00.000Z","venueName":"Estudio"}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"status":"PAID"}"""))
        server.enqueue(MockResponse().setBody("""{"status":"PAID","purchase":{"packName":"Sin folio","amountPaidCents":100}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN",
                "timeZone":"America/Tijuana","totalClasses":51,"unlimited":true}}""",
            ),
        )

        val conCompra = api().packCheckoutStatus("cs_1").getOrThrow()
        assertEquals(PackStatus.PAID, conCompra.status)
        assertEquals(
            KioskPurchase(
                ref = "A1B2C3D4",
                packName = "Premium 20",
                items = listOf(KioskPurchaseItem("Clase de yoga", 20, false), KioskPurchaseItem("Spinning", 0, true)),
                amountPaidCents = 590_000,
                currency = "MXN",
                expiresAt = null,
                purchasedAt = "2026-11-30T18:02:00.000Z",
                venueName = "Estudio",
            ),
            conCompra.purchase,
        )
        assertEquals(PackCheckoutStatus(PackStatus.PAID, null), api().packCheckoutStatus("cs_1").getOrThrow())
        assertEquals(PackCheckoutStatus(PackStatus.PAID, null), api().packCheckoutStatus("cs_1").getOrThrow())
        // Codex código r1 #14 #15: zona y total de clases, opcionales.
        val nueva = api().packCheckoutStatus("cs_1").getOrThrow().purchase!!
        assertEquals("America/Tijuana", nueva.timeZone)
        assertEquals(51, nueva.totalClasses)
        assertEquals(true, nueva.unlimited)
        assertEquals("Clases: Ilimitado", com.avoqado.pos.kiosk.domain.resumenDeClases(nueva))
        assertEquals(null, nueva.phone)
    }

    @Test
    fun `packCheckoutStatus lee daysFromFirstClass de una compra sin estrenar y sin el campo queda null`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN",
                "expiresAt":null,"daysFromFirstClass":30}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN",
                "expiresAt":null,"daysFromFirstClass":null}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN"}}""",
            ),
        )

        assertEquals(30, api().packCheckoutStatus("cs_1").getOrThrow().purchase!!.daysFromFirstClass)
        assertNull(api().packCheckoutStatus("cs_1").getOrThrow().purchase!!.daysFromFirstClass)
        assertNull(api().packCheckoutStatus("cs_1").getOrThrow().purchase!!.daysFromFirstClass)
    }

    /** hz:05efe1a4:D3: pantalla y papel cuentan «créditos» si algo no es clase; sin `productTypes` (SERVIDOR viejo), «clases». */
    @Test
    fun `packCheckoutStatus lee productTypes y el resumen usa su palabra`() = runTest {
        fun compra(extra: String) = server.enqueue(
            MockResponse().setBody("""{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN",$extra}}"""),
        )
        compra(""""totalClasses":5,"productTypes":["APPOINTMENTS_SERVICE"]""")
        compra(""""totalClasses":1,"productTypes":["CLASS",null]""")
        compra(""""totalClasses":51,"unlimited":true,"productTypes":["APPOINTMENTS_SERVICE"]""")
        compra(""""totalClasses":5,"productTypes":["CLASS"]""")
        compra(""""totalClasses":1""")

        val resumenes = List(5) { com.avoqado.pos.kiosk.domain.resumenDeClases(api().packCheckoutStatus("cs_1").getOrThrow().purchase!!) }
        assertEquals(listOf("5 créditos", "1 crédito", "Créditos: Ilimitado", "5 clases", "1 clase"), resumenes)
    }

    @Test
    fun `packCheckoutStatus nunca toma telefono ni correo de la respuesta, aunque vengan`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"status":"PAID","purchase":{"ref":"B","packName":"Todo","items":[],"amountPaidCents":100,"currency":"MXN",
                "phone":"+525512345678","email":"a***@example.com"}}""",
            ),
        )
        val c = api().packCheckoutStatus("cs_1").getOrThrow().purchase!!
        // Codex contacto r2 #3: el teléfono del papel lo pone el kiosco (el tecleado), no el SERVIDOR.
        assertEquals(null, c.phone)
        assertEquals("B", c.ref)
    }

    /**
     * Codex código r6 #35: COACH toca «Registrar» → el primer envío recibe 503 → la D3 comprueba que la sesión sigue igual →
     * GERENTE termina «Cambiar usuario» justo antes del reintento. La petición lleva la generación del toque y el interceptor
     * de siempre ([AuthInterceptor]) no la deja salir con la sesión de otra persona.
     */
    @Test
    fun `r6 35 - si Cambiar usuario termina justo antes del reintento, no sale con la sesion nueva`() = runTest {
        val storage = mockk<SecureStorage> {
            every { venueId } returns "v1"
            every { selloYAccess() } returns (2L to "token-del-gerente") // ya terminó «Cambiar usuario»
        }.conUnaSolaSesion()
        val conInterceptor = OkHttpClient.Builder().addInterceptor(com.avoqado.pos.core.data.network.AuthInterceptor(storage)).build()
        val api = KioskCheckInApi(storage, conInterceptor) { server.url("/api/v1").toString().trimEnd('/') }

        val e = api.coachClock("1234", "a", 1L to "v1").exceptionOrNull()

        assertTrue("salió con la sesión nueva: $e", e is com.avoqado.pos.core.data.network.SesionCambiada)
        assertEquals("ni un byte al SERVIDOR", 0, server.requestCount)
    }

    @Test
    fun `r1 5 - coachClock lee STALE_OPEN`() = runTest {
        server.enqueue(MockResponse().setBody("""{"result":"STALE_OPEN","firstName":"Ana","staleStartedAt":"2026-11-28T12:00:00.000Z"}"""))

        assertEquals(CoachResultado.STALE_OPEN, api().coachClock("1234", "a", 1L to "v1").getOrThrow().result)
    }
}
