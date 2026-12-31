package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ContextoDelGerente
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.ReservationFilters
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UndoCheckInRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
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
import java.io.File

class ReservationApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ReservationApi
    private val secureStorage: SecureStorage = mockk(relaxed = true)

    @Before fun setup() {
        server = MockWebServer().apply { start() }
        every { secureStorage.venueId } returns "v1"
        val baseUrl = server.url("/api/v1").toString().removeSuffix("/")
        api = ReservationApi(secureStorage, OkHttpClient(), { baseUrl })
    }

    @After fun tearDown() { server.shutdown() }

    @Test
    fun `list builds correct URL with filters`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data": [], "pagination": {"page":1,"pageSize":50,"total":0,"totalPages":0}}"""))

        val result = api.list(ReservationFilters(page = 2, pageSize = 25, statuses = listOf(ReservationStatus.CONFIRMED), dateFrom = "2026-04-29"))

        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        val url = req.path!!
        assertTrue(url.contains("/dashboard/venues/v1/reservations"))
        assertTrue(url.contains("page=2"))
        assertTrue(url.contains("pageSize=25"))
        assertTrue(url.contains("status=CONFIRMED"))
        assertTrue(url.contains("dateFrom=2026-04-29"))
    }

    /** hz:d3f49dab:D1 */
    @Test
    fun `activar reservas guarda sólo el Calendario en los ajustes de la sucursal`() = runTest {
        server.enqueue(MockResponse().setBody("{}"))
        assertTrue(api.ponerCalendarioEnLasCajas().isSuccess)
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/api/v1/dashboard/venues/v1/reservations/settings", req.path)
        assertEquals("""{"calendarInPos":true}""", req.body.readUtf8())
    }

    @Test
    fun `confirm posts to confirm subroute`() = runTest {
        server.enqueue(MockResponse().setBody(File("src/test/resources/fixtures/reservation_single.json").readText()))
        val result = api.confirm("res-1")
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.path!!.endsWith("/reservations/res-1/confirm"))
    }

    @Test
    fun `cancel sends DELETE with body`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        val result = api.cancel("res-1", CancelReservationRequest(reason = "Cliente no llegó"))
        assertTrue(result.isSuccess)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertTrue(req.path!!.endsWith("/reservations/res-1"))
        assertTrue(req.body.readUtf8().contains("Cliente no llegó"))
    }

    @Test
    fun `reschedule posts isoDate body`() = runTest {
        server.enqueue(MockResponse().setBody(File("src/test/resources/fixtures/reservation_single.json").readText()))
        val result = api.reschedule(
            "res-1",
            RescheduleRequest(
                startsAt = "2026-04-30T15:00:00.000Z",
                endsAt = "2026-04-30T16:00:00.000Z",
                allowOverCapacity = true,
            ),
        )
        assertTrue(result.isSuccess)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("2026-04-30T15:00"))
        assertTrue(body.contains("\"allowOverCapacity\":true"))
    }

    @Test
    fun `non-2xx surfaces failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"Forbidden"}"""))
        val result = api.get("res-1")
        assertTrue(result.isFailure)
    }

    @Test
    fun `availability preserves full slots and sends staff aware contract`() = runTest {
        server.enqueue(MockResponse().setBody("""
            {"date":"2026-07-22","slots":[
              {"startsAt":"2026-07-22T15:00:00.000Z","endsAt":"2026-07-22T16:00:00.000Z","available":true,"availableStaff":[{"id":"staff-1","firstName":"Ana"}]},
              {"startsAt":"2026-07-22T16:00:00.000Z","endsAt":"2026-07-22T17:00:00.000Z","available":false,"reason":"FULL"}
            ]}
        """.trimIndent()))

        val result = api.availability(
            date = "2026-07-22",
            durationMin = 60,
            productId = "product-1",
            staffId = "staff-1",
            includeFull = true,
            windowSemantics = "base",
        ).getOrThrow()

        assertEquals(2, result.size)
        assertTrue(result[0].available)
        assertEquals(listOf("staff-1"), result[0].availableStaff?.map { it.id })
        assertFalse(result[1].available)
        assertEquals("FULL", result[1].reason)
        val path = server.takeRequest().path.orEmpty()
        assertTrue(path.contains("productId=product-1"))
        assertTrue(path.contains("productIds=product-1"))
        assertTrue(path.contains("staffId=staff-1"))
        assertTrue(path.contains("includeFull=true"))
        assertTrue(path.contains("windowSemantics=base"))
    }

    // hz:dfe25992:D27
    @Test
    fun `las mesas se preguntan por el rato exacto, y al editar por la reserva`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody("""{"tableIds":["m1"]}""")) }
        assertEquals(listOf("m1"), api.reservedTables("2027-01-01T02:07:00Z", 90, "p1", null).getOrThrow().tableIds)
        api.reservedTables("2027-01-01T02:07:00Z", null, null, null).getOrThrow()
        api.reservedTables("2027-01-01T02:07:00Z", 60, "p1", "r1").getOrThrow()
        assertEquals(
            listOf("startsAt=2027-01-01T02:07:00Z&duration=90&productId=p1", "startsAt=2027-01-01T02:07:00Z", "reservationId=r1"),
            List(3) { server.takeRequest().path!!.substringAfter("/reservations/reserved-tables?") },
        )
    }

    @Test
    fun `al editar viaja sólo lo que cambió, y «Sin mesa» le llega al servidor`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(500)) }
        val r = com.avoqado.pos.reservations.data.model.UpdateReservationRequest(partySize = 2)
        api.update("r1", r)
        api.update("r1", r.copy(tableId = kotlinx.serialization.json.JsonNull))
        api.update("r1", r.copy(tableId = kotlinx.serialization.json.JsonPrimitive("m1")))
        assertEquals(
            listOf("""{"partySize":2}""", """{"partySize":2,"tableId":null}""", """{"partySize":2,"tableId":"m1"}"""),
            List(3) { server.takeRequest().body.readUtf8() },
        )
    }

    @Test
    fun `settings and product staff decode opt in contract`() = runTest {
        server.enqueue(MockResponse().setBody("""{"scheduling":{"capacityMode":"per_staff"},"publicBooking":{"showStaffPicker":false}}"""))
        server.enqueue(MockResponse().setBody("""{"productId":"product-1","staffVenueIds":["sv-1"],"staff":[{"staffVenueId":"sv-1","staffId":"staff-1"}],"explicit":true}"""))

        val settings = api.settings().getOrThrow()
        val mapping = api.productStaff("product-1").getOrThrow()

        assertTrue(settings.isStaffAware)
        assertEquals(listOf("staff-1"), mapping.staff.map { it.staffId })
    }

    // MARK: - Lo que corre solo no interrumpe a nadie
    //
    // El calendario se recarga en el arranque de la pantalla y cada 30 s, y el
    // retrier reproduce solo las acciones encoladas. Esas peticiones no las pidió
    // nadie: su 403 se cuenta en línea (o en la cuarentena), nunca como un modal
    // encima de la pantalla en la que esté el mesero.

    @Test
    fun `una carga automatica del calendario viaja marcada como tarea de fondo`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))

        api.calendar("2026-08-16", "2026-08-16", background = true)

        assertEquals(
            "1",
            server.takeRequest()
                .getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER),
        )
    }

    @Test
    fun `una accion del usuario NO va marcada — ese 403 si tiene que verse`() = runTest {
        server.enqueue(MockResponse().setBody(File("src/test/resources/fixtures/reservation_single.json").readText()))

        api.confirm("res-1")

        assertNull(
            server.takeRequest()
                .getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER),
        )
    }

    // MARK: - D4 · «Sí llegó» (deshacer un «No se presentó»)

    private val reserva get() = File("src/test/resources/fixtures/reservation_single.json").readText()

    @Test
    fun `vista previa de Si llego - GET a no-show undo con montos y paquete, aunque el dinero venga como texto`() = runTest {
        server.enqueue(MockResponse().setBody("""{"plan":{"creditToReconsume":1,"clearFee":true,"restoreDeposit":true,"pending":["FEE_CAPTURED"],"feeAmount":"50","depositAmount":100,"packName":"5 clases de yoga"}}"""))

        val plan = api.previewUndoNoShow("res-1").getOrThrow()

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertTrue(req.path!!.endsWith("/dashboard/venues/v1/reservations/res-1/no-show/undo"))
        assertEquals(1, plan.creditToReconsume)
        assertTrue(plan.clearFee && plan.restoreDeposit)
        assertEquals(listOf("FEE_CAPTURED"), plan.pending)
        assertEquals(50.0, plan.feeAmount!!, 0.0)
        assertEquals(100.0, plan.depositAmount!!, 0.0)
        assertEquals("5 clases de yoga", plan.packName)
    }

    @Test
    fun `vista previa sin los montos nuevos - se decodifica con nulos`() = runTest {
        server.enqueue(MockResponse().setBody("""{"plan":{"creditToReconsume":0,"clearFee":false,"restoreDeposit":false,"pending":["CLASS_UNPAID"]}}"""))

        val plan = api.previewUndoNoShow("res-1").getOrThrow()

        assertNull(plan.feeAmount)
        assertNull(plan.depositAmount)
        assertNull(plan.packName)
        assertEquals(listOf("CLASS_UNPAID"), plan.pending)
    }

    @Test
    fun `Si llego - POST a no-show undo con el motivo y lee resultado, reserva y correccion`() = runTest {
        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$reserva,"plan":{"creditToReconsume":0,"clearFee":false,"restoreDeposit":false,"pending":["CREDIT_NOT_RECONSUMED"]},"correction":{"id":"c1","pending":["CREDIT_NOT_RECONSUMED"],"resolvedAt":null}}"""))

        val r = api.undoNoShow("res-1", reason = "Sí vino").getOrThrow()

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.path!!.endsWith("/reservations/res-1/no-show/undo"))
        assertEquals("""{"reason":"Sí vino"}""", req.body.readUtf8())
        assertEquals("UNDONE", r.outcome)
        assertFalse(r.alreadyUndone)
        assertEquals("res_01H8K2X9P", r.reservation.id)
        assertEquals("c1", r.correction.id)
        assertEquals(listOf("CREDIT_NOT_RECONSUMED"), r.correction.pending)
        assertNull("un SERVIDOR anterior no lo manda", r.orderError)

        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$reserva,"correction":{"id":"c1"},"orderError":"ORDER_CREATION_FAILED"}"""))
        assertEquals("ORDER_CREATION_FAILED", api.undoNoShow("res-1").getOrThrow().orderError)
    }

    @Test
    fun `Marcar resuelto - POST a no-show undo resolve con la nota`() = runTest {
        server.enqueue(MockResponse().setBody("""{"resolvedAt":"2026-10-28T16:00:00.000Z"}"""))

        val resolvedAt = api.resolveNoShowCorrection("res-1", note = "Cobrada en caja").getOrThrow()

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.path!!.endsWith("/reservations/res-1/no-show/undo/resolve"))
        assertEquals("""{"note":"Cobrada en caja"}""", req.body.readUtf8())
        assertEquals("2026-10-28T16:00:00.000Z", resolvedAt)
    }

    @Test
    fun `Marcar resuelto de un aviso de otra sucursal va a ESA sucursal, no a la de la sesion`() = runTest {
        server.enqueue(MockResponse().setBody("""{"resolvedAt":"2026-10-28T16:00:00.000Z"}"""))

        api.resolveNoShowCorrection("res-1", venueId = "vA").getOrThrow()

        assertTrue(server.takeRequest().path!!.endsWith("/dashboard/venues/vA/reservations/res-1/no-show/undo/resolve"))
    }

    @Test
    fun `el detalle lee una reserva de CLASE - lo que abre Ver reserva de la campanita`() = runTest {
        // La forma de `RESERVATION_INCLUDE` del SERVIDOR: la sesión trae su clase, su cupo y su instructor.
        val deClase = reserva
            .replace("\"classSessionId\": null", "\"classSessionId\": \"cs1\"")
            .replace(
                "\"classSession\": null",
                """"classSession": {"id":"cs1","capacity":12,"assignedStaff":{"id":"stf_9","firstName":"Sofía","lastName":"R"},"product":{"id":"p9","name":"Yoga"}}""",
            )
        server.enqueue(MockResponse().setBody(deClase))

        val r = api.get("res-1").getOrThrow()

        assertEquals("cs1", r.classSession?.id)
        assertEquals("Sofía", r.classSession?.assignedStaff?.firstName)
        assertEquals(12, r.classSession?.capacity)
    }

    @Test
    fun `Si llego de un aviso de otra sucursal - vista previa, POST y relectura van a ESA sucursal`() = runTest {
        server.enqueue(MockResponse().setBody("""{"plan":{"creditToReconsume":0,"clearFee":false,"restoreDeposit":false,"pending":[]}}"""))
        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$reserva,"plan":{"creditToReconsume":0,"clearFee":false,"restoreDeposit":false,"pending":[]},"correction":{"id":"c1","pending":[],"resolvedAt":null}}"""))
        server.enqueue(MockResponse().setBody(reserva))

        api.previewUndoNoShow("res-1", venueId = "vA").getOrThrow()
        api.undoNoShow("res-1", venueId = "vA").getOrThrow()
        api.get("res-1", venueId = "vA").getOrThrow()

        assertTrue(server.takeRequest().path!!.endsWith("/dashboard/venues/vA/reservations/res-1/no-show/undo"))
        assertTrue(server.takeRequest().path!!.endsWith("/dashboard/venues/vA/reservations/res-1/no-show/undo"))
        assertTrue(server.takeRequest().path!!.endsWith("/dashboard/venues/vA/reservations/res-1"))
    }

    @Test
    fun `reserva de un pase - el 409 conserva su codigo`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Esta reserva vino de un pase (TotalPass/Wellhub); corrígela desde su app","code":"NO_SHOW_UNDO_PASS_BOOKING"}"""))

        val error = api.previewUndoNoShow("res-1").exceptionOrNull() as ReservationApiException

        assertEquals("NO_SHOW_UNDO_PASS_BOOKING", error.code)
    }

    @Test
    fun `el detalle trae la correccion con quien la hizo - y una reserva vieja sin ella sigue leyendose`() = runTest {
        val conCorreccion = reserva.trimEnd().removeSuffix("}") +
            ""","noShowCorrection":{"pending":["CLASS_UNPAID"],"resolvedAt":null,"source":"KIOSK","createdAt":"2026-10-28T15:40:00.000Z","actorName":null}}"""
        server.enqueue(MockResponse().setBody(conCorreccion))
        server.enqueue(MockResponse().setBody(reserva))

        val c = api.get("res-1").getOrThrow().noShowCorrection!!
        assertTrue(c.isOpen)
        assertEquals("KIOSK", c.source)
        assertNull(c.actorName)
        assertNull(api.get("res-1").getOrThrow().noShowCorrection)
    }

    @Test
    fun `structured business error keeps status code and details`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Confirma sobrecupo","code":"OVER_CAPACITY_CONFIRMATION_REQUIRED","details":{"preview":"2 de 1"}}"""))

        val error = api.get("res-1").exceptionOrNull() as ReservationApiException

        assertEquals(409, error.status)
        assertEquals("OVER_CAPACITY_CONFIRMATION_REQUIRED", error.code)
        assertEquals("2 de 1", error.preview)
    }

    /** Tal como lo contesta el SERVIDOR (visto el 27-dic-2026 en uno de prueba). */
    @Test
    fun `c4dc D3 - el 409 de duración cambiada trae cuánto dura hoy`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"message":"La duración del servicio cambió. Selecciona el horario nuevamente.","code":"APPOINTMENT_WINDOW_CHANGED","details":{"expectedBaseDurationMin":90,"expectedBaseEndsAt":"2026-12-29T19:30:00.000Z"},"errorName":"Error"}""",
            ),
        )

        assertEquals(90, (api.get("res-1").exceptionOrNull() as ReservationApiException).duracionCorrecta)
    }

    @Test
    fun `D9 - el 409 de cita duplicada trae la cita que ya existe`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"message":"Puede que esta cita ya exista.","code":"POSSIBLE_DUPLICATE_RESERVATION","details":{"existing":{"id":"r-antes","confirmationCode":"RES-AB12","startsAt":"2026-12-09T17:30:00.000Z","nombre":null}}}""",
            ),
        )

        val error = api.get("res-1").exceptionOrNull() as ReservationApiException

        assertEquals("POSSIBLE_DUPLICATE_RESERVATION", error.code)
        assertEquals(CitaQueYaExiste("r-antes", "RES-AB12", "2026-12-09T17:30:00.000Z", null), error.existing)
    }
    // MARK: - hz:ea4f509b:D6 · dirección B: cada toque lleva su llave; escrituras y relectura con plazo propio

    private val una get() = File("src/test/resources/fixtures/reservation_single.json").readText()

    @Test
    fun `cada escritura lleva su llave en Idempotency-Key y sin llave no la lleva`() = runTest {
        repeat(9) { server.enqueue(MockResponse().setBody(una)) }

        api.confirm("res-1", "k-confirm")
        api.checkIn("res-1", "k-in")
        api.complete("res-1", "k-fin")
        api.noShow("res-1", "k-falta")
        api.cancel("res-1", CancelReservationRequest(reason = "x"), "k-cancel")
        api.reschedule("res-1", RescheduleRequest(startsAt = "2026-04-29T10:00:00Z", endsAt = "2026-04-29T11:00:00Z"), "k-mover")
        api.update("res-1", com.avoqado.pos.reservations.data.model.UpdateReservationRequest(), "k-editar")
        api.create(
            com.avoqado.pos.reservations.data.model.CreateReservationRequest(
                partySize = 1, startsAt = "2026-04-29T10:00:00Z", endsAt = "2026-04-29T11:00:00Z", duration = 60,
            ),
            "k-alta",
        )
        api.confirm("res-1")

        val llaves = (1..9).map { server.takeRequest().getHeader("Idempotency-Key") }
        assertEquals(listOf("k-confirm", "k-in", "k-fin", "k-falta", "k-cancel", "k-mover", "k-editar", "k-alta", null), llaves)
    }

    /**
     * Codex A1 #5 y A2 #9: la marca de `RendirseRapido` y la bandera compartida de «sin conexión» son de mesas y del cobro. Una
     * escritura de reservas que vence (o su relectura) no las toca: lo que ve la cajera en POS SOLO no cambia por una reserva lenta.
     */
    @Test
    fun `una escritura o relectura de reservas que falla no baja la bandera compartida de sin conexion`() = runTest {
        val monitor = mockk<com.avoqado.pos.core.util.ConnectivityMonitor>(relaxed = true)
        val base = OkHttpClient.Builder().addInterceptor(com.avoqado.pos.core.data.network.ConnectivityInterceptor(monitor)).build()
        val conMonitor = ReservationApi(secureStorage, base, { server.url("/api/v1").toString().removeSuffix("/") })
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }

        conMonitor.checkIn("res-1", "k")
        conMonitor.releer("res-1")
        io.mockk.verify(exactly = 0) { monitor.reportServerError() }

        conMonitor.get("res-1") // abrir la reserva sigue como siempre
        io.mockk.verify(exactly = 1) { monitor.reportServerError() }
        val pedidas = (1..3).map { server.takeRequest() }
        assertTrue(pedidas.all { it.getHeader(com.avoqado.pos.core.data.network.RendirseRapido.HEADER) == null })
    }

    /** Cada intento de escritura: 5 s para conectar y 10 s en total; la relectura, 5 s en total (Codex A2 #8). */
    @Test
    fun `cada escritura y su relectura llevan su propio plazo total`() = runTest {
        val plazos = mutableListOf<Pair<Int, Long>>()
        val base = OkHttpClient.Builder()
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor { chain ->
                plazos += chain.connectTimeoutMillis() to chain.call().timeout().timeoutNanos() / 1_000_000
                chain.proceed(chain.request())
            }
            .build()
        val conPlazos = ReservationApi(secureStorage, base, { server.url("/api/v1").toString().removeSuffix("/") })
        repeat(3) { server.enqueue(MockResponse().setBody(una)) }

        conPlazos.checkIn("res-1", "k")
        conPlazos.releer("res-1")
        conPlazos.get("res-1")

        assertEquals(5_000 to 10_000L, plazos[0])
        assertEquals(5_000 to 5_000L, plazos[1])
        assertEquals("abrir la reserva sigue con el plazo general", 0L, plazos[2].second)
    }

    @Test
    fun `los avisos de la llave del SERVIDOR traen su codigo`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"IDEMPOTENCY_IN_FLIGHT","message":"Otra solicitud con la misma llave está en proceso."}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY","message":"La llave de idempotencia se usó previamente con un cuerpo diferente."}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"Bad Request","message":"Datos inválidos"}"""))

        assertEquals("IDEMPOTENCY_IN_FLIGHT", (api.confirm("res-1", "k").exceptionOrNull() as ReservationApiException).code)
        assertEquals("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", (api.confirm("res-1", "k").exceptionOrNull() as ReservationApiException).code)
        assertNull("otro «error» no se vuelve código", (api.confirm("res-1", "k").exceptionOrNull() as ReservationApiException).code)
    }

    @Test
    fun `la llegada trae outcome, y sin el sigue leyendose`() = runTest {
        server.enqueue(MockResponse().setBody(una.trimEnd().removeSuffix("}") + ""","orderId":"o1","orderCreated":true,"outcome":"already"}"""))
        server.enqueue(MockResponse().setBody(una))

        assertEquals("already", api.checkIn("res-1", "k").getOrThrow().outcome)
        assertNull(api.checkIn("res-1", "k2").getOrThrow().outcome)
    }

    // MARK: - hz:nube0000:na59c6c6 · «Deshacer llegada»

    /** Sin llave (Codex r1 #1): con ella el SERVIDOR repetiría «deshecha» aunque la clienta ya hubiera vuelto a llegar. La hora de la llegada basta. */
    @Test
    fun `deshacer llegada - POST a check-in undo sin llave y con la llegada que ensena la pantalla, y trae la cuenta cancelada`() = runTest {
        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$una,"cancelledOrder":{"id":"o1","orderNumber":"RES-12345678"}}"""))

        val r = api.undoCheckIn("res-1", UndoCheckInRequest("2026-04-29T16:02:00.000Z"), "").getOrThrow()

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.path!!.endsWith("/dashboard/venues/v1/reservations/res-1/check-in/undo"))
        assertNull(req.getHeader("Idempotency-Key"))
        assertEquals("""{"expectedCheckedInAt":"2026-04-29T16:02:00.000Z"}""", req.body.readUtf8())
        assertEquals("applied", r.outcome)
        assertEquals("RES-12345678", r.cuentaCancelada)
        assertEquals(ReservationStatus.CONFIRMED, r.status)
    }

    @Test
    fun `deshacer llegada - ya estaba deshecha, y sin cuenta que cancelar`() = runTest {
        server.enqueue(MockResponse().setBody("""{"outcome":"ALREADY_UNDONE","reservation":$una,"cancelledOrder":null}"""))
        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$una,"cancelledOrder":null}"""))

        assertEquals("already", api.undoCheckIn("res-1", UndoCheckInRequest(null), "").getOrThrow().outcome)
        val sinCuenta = api.undoCheckIn("res-1", UndoCheckInRequest(null), "").getOrThrow()
        assertEquals("applied", sinCuenta.outcome)
        assertNull(sinCuenta.cuentaCancelada)
    }

    /** El PIN del gerente se pide DENTRO de esta llamada (403 `overridable`): un tope total la cortaría a los 10 s, con el gerente en camino. */
    @Test
    fun `deshacer llegada no lleva tope total y dice de quien es - el gerente puede tardar en poner su PIN`() = runTest {
        val plazos = mutableListOf<Triple<Int, Int, Long>>()
        var loQueLee: String? = null
        val base = OkHttpClient.Builder()
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor { chain ->
                plazos += Triple(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.call().timeout().timeoutNanos() / 1_000_000)
                loQueLee = chain.request().tag(ContextoDelGerente::class.java)?.texto
                chain.proceed(chain.request())
            }
            .build()
        val conPlazos = ReservationApi(secureStorage, base, { server.url("/api/v1").toString().removeSuffix("/") })
        server.enqueue(MockResponse().setBody("""{"outcome":"UNDONE","reservation":$una,"cancelledOrder":null}"""))

        conPlazos.undoCheckIn("res-1", UndoCheckInRequest(null), "Para deshacer la llegada de Ana")

        assertEquals("Para deshacer la llegada de Ana", loQueLee)
        assertEquals("5 s para conectar, 10 s sin un byte y sin tope de la llamada entera", listOf(Triple(5_000, 10_000, 0L)), plazos)
    }

    @Test
    fun `la reserva dice como se marco la llegada, y un valor nuevo no rompe la lectura`() = runTest {
        server.enqueue(MockResponse().setBody(una.trimEnd().removeSuffix("}") + ""","checkInMethod":"PASS"}"""))
        server.enqueue(MockResponse().setBody(una.trimEnd().removeSuffix("}") + ""","checkInMethod":"ALGO_NUEVO"}"""))
        server.enqueue(MockResponse().setBody(una))

        assertEquals(listOf("PASS", "ALGO_NUEVO", null), (1..3).map { api.get("res-1").getOrThrow().checkInMethod })
    }

    @Test
    fun `abrir la reserva no lleva la marca - su carga sigue como siempre`() = runTest {
        server.enqueue(MockResponse().setBody(una))

        api.get("res-1")

        assertNull(server.takeRequest().getHeader(com.avoqado.pos.core.data.network.RendirseRapido.HEADER))
    }

    @Test
    fun `el nombre de un cliente registrado se lee de su ficha`() = runTest {
        server.enqueue(MockResponse().setBody("""{"id":"c1","firstName":"Ana","lastName":"López","phone":"5512345678"}"""))

        assertEquals("Ana López", api.cliente("c1").getOrThrow().fullName)
        assertTrue(server.takeRequest().path!!.endsWith("/dashboard/venues/v1/customers/c1"))
    }

    /** hz:d4b40380:D7: el «no» de `checkPermission` dice qué permiso falta y si el negocio usa el PIN de gerente. */
    @Test
    fun `el calendario sin permiso dice cual falta y si hay PIN de gerente`() = runTest {
        val no = """"error":"Forbidden","message":"Permission 'reservations:read' required","required":"reservations:read","userRole":"CASHIER""""
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{$no,"overridable":true}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{$no}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("<html>Forbidden</html>"))

        val (conPin, sinPin, intermediario) = (1..3).map {
            api.calendar("2026-12-24", "2026-12-24").exceptionOrNull() as ReservationApiException
        }

        assertEquals("reservations:read" to true, conPin.required to conPin.overridable)
        assertEquals("reservations:read" to false, sinPin.required to sinPin.overridable)
        assertEquals(null to false, intermediario.required to intermediario.overridable)
    }

    // MARK: - hz:0e9fdf20:D1 · «¿Qué pasó en la caja?»

    @Test
    fun `P1 solo la pregunta del anticipo manda answersDepositQuestion - la barra sigue con su cuerpo vacio`() = runTest {
        val plana = File("src/test/resources/fixtures/reservation_single.json").readText()
        val envuelta = """{"reservation":$plana}"""
        listOf(plana, plana, plana, plana, envuelta, envuelta).forEach { server.enqueue(MockResponse().setBody(it)) }

        val leidas = listOf(
            api.checkIn("r1", "k"), api.noShow("r1", "k"),
            api.checkIn("r1", "k", contestaElAnticipo = true), api.noShow("r1", "k", contestaElAnticipo = true),
            api.depositSettled("r1", "k"), api.depositRefund("r1", "k"),
        )

        assertTrue("$leidas", leidas.all { it.isSuccess })
        val contesta = """{"answersDepositQuestion":true}"""
        val salieron = List(6) { server.takeRequest() }
        assertEquals(
            listOf(
                "/check-in" to "", "/no-show" to "", "/check-in" to contesta, "/no-show" to contesta,
                "/deposit-request/settled" to "", "/deposit-request/refund" to contesta,
            ),
            salieron.map { it.path!!.substringAfter("/dashboard/venues/v1/reservations/r1") to it.body.readUtf8() },
        )
        assertTrue(salieron.all { it.method == "POST" && it.getHeader("Idempotency-Key") == "k" })
    }

    /** Un 200 sin la reserva no es ni un sí ni un no: el repositorio lo dice como «no sabemos si se guardó». */
    @Test
    fun `una respuesta del anticipo sin la reserva cuenta como ilegible, no como listo`() = runTest {
        server.enqueue(MockResponse().setBody("{}"))
        assertTrue(api.depositRefund("r1", "k").exceptionOrNull() is kotlinx.serialization.SerializationException)
    }

    // MARK: - hz:0e9fdf20:D23 · «Pedir anticipo»

    @Test
    fun `D23 pedir, mandar y quitar van a su ruta, con su cuerpo y su llave`() = runTest {
        val pedida = una.trimEnd().removeSuffix("}") + """, "depositAmount": "100.5", "depositPayUrl": "https://x/liga", "depositLinkSentAt": null,
            "depositPayable": {"ok": false, "motivo": "UNO_NUEVO"}, "depositRequestable": {"offered": true, "ok": false, "motivo": "Ya se pidió", "code": "X", "min": null, "max": null}}"""
        server.enqueue(MockResponse().setBody("""{"reservation":$pedida,"payUrl":"https://x/liga","whatsapp":"FAILED"}"""))
        server.enqueue(MockResponse().setBody("""{"whatsapp":"SENT","reservation":null}"""))
        server.enqueue(MockResponse().setBody("""{"reservation":$una}"""))

        val pidio = api.requestDeposit("r1", "100.5", true, "k").getOrThrow()
        assertEquals("FAILED", pidio.whatsapp)
        assertEquals("https://x/liga", pidio.reservation.depositPayUrl)
        assertEquals("Ya se pidió", pidio.reservation.depositRequestable?.motivo)
        assertEquals("UNO_NUEVO", pidio.reservation.depositPayable?.motivo)
        val visto = "2026-04-28T16:01:00.000Z"
        assertEquals("si no se pudo releer, el mensaje ya salió", ReservationApi.LigaMandada("SENT"), api.sendDepositLink("r1", "k", visto).getOrThrow())
        assertTrue(api.removeDepositRequest("r1", "k", visto).isSuccess)

        val salieron = List(3) { server.takeRequest() }
        assertEquals(
            listOf(
                Triple("POST", "/deposit-request", """{"amount":100.5,"sendWhatsApp":true}"""), Triple("POST", "/deposit-request/send", """{"expectedRequestedAt":"$visto"}"""),
                Triple("DELETE", "/deposit-request", """{"expectedRequestedAt":"$visto"}"""),
            ),
            salieron.map { Triple(it.method, it.path!!.substringAfter("/dashboard/venues/v1/reservations/r1"), it.body.readUtf8()) },
        )
        assertTrue(salieron.all { it.getHeader("Idempotency-Key") == "k" })
    }

    @Test
    fun `D24 Revisar pregunta por ese toque y trae su movimiento, o el no del SERVIDOR`() = runTest {
        server.enqueue(MockResponse().setBody("""{"reservation":$una,"cashEvent":{"id":"e1"}}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"No quedó registrada: no le entregues nada.","code":"DEPOSIT_ATTEMPT_DISCARDED"}"""))
        assertEquals("e1", api.comoQuedoEnLaCaja("r1", recibio = true, intento = "k1").getOrThrow().movimientoDeCaja?.get("id")?.jsonPrimitive?.content)
        val no = api.comoQuedoEnLaCaja("r1", recibio = false, intento = "k2").exceptionOrNull() as ReservationApiException
        assertEquals(ReservationRepository.INTENTO_DESCARTADO to "No quedó registrada: no le entregues nada.", no.code to no.message)
        assertEquals(
            listOf("""{"movement":"RECEIVED","attemptKey":"k1"}""", """{"movement":"PAID_BACK","attemptKey":"k2"}"""),
            List(2) { server.takeRequest() }.map {
                assertEquals("POST /deposit-request/attempt-outcome", "${it.method} ${it.path!!.substringAfter("/dashboard/venues/v1/reservations/r1")}")
                it.body.readUtf8()
            },
        )
    }

    @Test
    fun `D24 recibir y devolver en la caja van a su ruta, y traen lo que entro o salio de la caja`() = runTest {
        val dejada = una.trimEnd().removeSuffix("}") + """, "depositAmount": "300", "depositPaidWith": "CASH",
            "depositCollectable": {"offered": true, "ok": false, "motivo": "Ya dejó su anticipo", "code": "X", "max": null},
            "depositAtRegister": {"paidWith": "CASH", "receivedBy": "Lupita Gómez", "receivedAt": "2026-04-28T16:01:00.000Z", "canPayBack": true, "returnedBy": null, "returnedAt": null}}"""
        server.enqueue(MockResponse().setBody("""{"reservation":$dejada,"cashEvent":{"id":"e1","sessionId":"srv-1","type":"PAY_IN","amount":300}}"""))
        server.enqueue(MockResponse().setBody("""{"reservation":$una,"cashEvent":null}"""))
        val visto = "2026-04-28T16:01:00.000Z"

        val recibio = api.receiveDeposit("r1", "300.5", ReservationApi.EnLaCaja("CASH", "srv-1"), pedidoEl = null, "k").getOrThrow()
        assertEquals("Lupita Gómez", recibio.depositAtRegister?.receivedBy)
        assertEquals("e1", recibio.movimientoDeCaja?.get("id")?.jsonPrimitive?.content)
        assertNull(api.payBackDeposit("r1", ReservationApi.EnLaCaja("TRANSFER"), contestaElAnticipo = true, contexto = "Para devolverle", "k").getOrThrow().movimientoDeCaja)
        server.enqueue(MockResponse().setBody("""{"reservation":$dejada,"cashEvent":null}"""))
        assertTrue(api.receiveDeposit("r1", "300", ReservationApi.EnLaCaja("TRANSFER"), visto, "k").isSuccess)

        val salieron = List(3) { server.takeRequest() }
        assertEquals(
            listOf(
                "/received" to """{"paidWith":"CASH","cashSessionId":"srv-1","amount":300.5,"expectedRequestedAt":null}""",
                "/pay-back" to """{"paidWith":"TRANSFER","answersDepositQuestion":true}""",
                "/received" to """{"paidWith":"TRANSFER","amount":300,"expectedRequestedAt":"$visto"}""",
            ),
            salieron.map { it.path!!.substringAfter("/dashboard/venues/v1/reservations/r1/deposit-request") to it.body.readUtf8() },
        )
        assertTrue(salieron.all { it.method == "POST" && it.getHeader("Idempotency-Key") == "k" })
    }

    /** El SERVIDOR espera 10 s a WhatsApp y 15 s a Stripe: con el tope de las demás, la caja diría «no sabemos» de algo que sí salió. */
    @Test
    fun `D23 aguanta mas que el SERVIDOR`() {
        assertTrue(ReservationRepository.PLAZO_DEL_ANTICIPO_MS >= 20_000)
    }

    // MARK: - hz:0e9fdf20:D4 · «¿Qué hacemos con sus $300.00?»

    @Test
    fun `P1 cada respuesta sobre el deposito va a su ruta, con su cuerpo y su llave`() = runTest {
        val envuelta = """{"reservation":$una}"""
        listOf(una, una, una, envuelta, envuelta, envuelta).forEach { server.enqueue(MockResponse().setBody(it)) }

        val leidas = listOf(
            api.noShow("r1", "k", deposit = "KEEP"), api.noShow("r1", "k", contestaElAnticipo = true, deposit = "REFUND"),
            api.noShow("r1", "k", deposit = "REFUND"),
            api.depositRefund("r1", "k", contestaElAnticipo = false), api.depositKeep("r1", "k"), api.depositSettled("r1", "k"),
        )

        assertTrue("$leidas", leidas.all { it.isSuccess })
        val salieron = List(6) { server.takeRequest() }
        assertEquals(
            listOf(
                "/no-show" to """{"deposit":"KEEP"}""", "/no-show" to """{"answersDepositQuestion":true,"deposit":"REFUND"}""",
                "/no-show" to """{"deposit":"REFUND"}""",
                "/deposit-request/refund" to "", "/deposit-request/keep" to "", "/deposit-request/settled" to "",
            ),
            salieron.map { it.path!!.substringAfter("/dashboard/venues/v1/reservations/r1") to it.body.readUtf8() },
        )
        assertTrue(salieron.all { it.method == "POST" && it.getHeader("Idempotency-Key") == "k" })
    }

    @Test
    fun `P1 cancelar manda la respuesta solo si la hay, y trae la reserva como quedo`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody(una.replace("\"CONFIRMED\"", "\"CANCELLED\""))) }

        api.cancel("r1", CancelReservationRequest(), "k")
        api.cancel("r1", CancelReservationRequest(reason = "x"), "k")
        val r = api.cancel("r1", CancelReservationRequest(reason = "x", deposit = "KEEP"), "k").getOrThrow()

        assertEquals(listOf("{}", """{"reason":"x"}""", """{"reason":"x","deposit":"KEEP"}"""), List(3) { server.takeRequest().body.readUtf8() })
        assertEquals(ReservationStatus.CANCELLED, r?.status)
    }

    /** El SERVIDOR la compara con la de ahora antes de tocar su dinero: pudieron reagendarla. */
    @Test
    fun `P1 la hora que se vio viaja con la decision, al cancelar y al marcar No se presento`() = runTest {
        repeat(2) { server.enqueue(MockResponse().setBody(una)) }
        val hora = "2026-04-29T16:00:00.000Z"
        api.cancel("r1", CancelReservationRequest(deposit = "KEEP", expectedStartsAt = hora), "k")
        api.noShow("r1", "k", deposit = "KEEP", expectedStartsAt = hora)
        repeat(2) { assertEquals("""{"deposit":"KEEP","expectedStartsAt":"$hora"}""", server.takeRequest().body.readUtf8()) }

        // Quien no puede decidir su dinero manda sólo la hora que vio.
        server.enqueue(MockResponse().setBody(una))
        api.noShow("r1", "k", expectedStartsAt = hora)
        assertEquals("""{"expectedStartsAt":"$hora"}""", server.takeRequest().body.readUtf8())
    }

    /** La cancelación quedó: que no se pueda leer cómo no la vuelve «no sabemos si se guardó». */
    @Test
    fun `P1 cancelar con 204 o con un cuerpo que no se lee es un exito`() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("<html>"))
        repeat(3) {
            val r = api.cancel("r1", CancelReservationRequest(deposit = "REFUND"), "k")
            assertTrue("$r", r.isSuccess)
            assertNull(r.getOrThrow())
        }
    }

    /** Sin esto, la cita cancelada o que no vino no llega al Calendario aunque la persona la prenda; siempre, pesa el doble. */
    @Test
    fun `el Calendario pide todos los estados solo cuando se van a ver`() = runTest {
        repeat(2) { server.enqueue(MockResponse().setBody("[]")) }
        api.calendar("2026-04-29", "2026-04-29")
        assertNull(server.takeRequest().requestUrl?.queryParameter("allStatuses"))
        api.calendar("2026-04-29", "2026-04-29", todosLosEstados = true)
        assertEquals("1", server.takeRequest().requestUrl?.queryParameter("allStatuses"))
    }

    @Test
    fun `depositDecision y depositRefundable se leen, con valores nuevos y sin ellos`() = runTest {
        val extra = """"depositRefundable":true,"depositDecision":{"amount":"300","options":["REFUND","UNO_NUEVO"],"onCancel":"ASK",
            "cancelOptions":["KEEP"],"noShowOptions":[],"otroCampo":1}"""
        server.enqueue(MockResponse().setBody(una.trimEnd().removeSuffix("}") + ",$extra}"))
        server.enqueue(MockResponse().setBody(una.trimEnd().removeSuffix("}") + ""","depositDecision":null}"""))
        server.enqueue(MockResponse().setBody(una))

        val nueva = api.get("r1").getOrThrow()
        assertEquals(DecisionDelDeposito("300", listOf("REFUND", "UNO_NUEVO"), "ASK", listOf("KEEP")), nueva.depositDecision)
        assertTrue(nueva.depositRefundable)
        repeat(2) {
            val r = api.get("r1").getOrThrow()
            assertNull(r.depositDecision)
            assertFalse(r.depositRefundable)
        }
    }
}
