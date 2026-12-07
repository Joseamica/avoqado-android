package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import org.junit.Assert.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * hz:ea4f509b:D6 · Un «no» de negocio del SERVIDOR no se arregla reintentando: va a «Operaciones por revisar» AL PRIMER
 * intento, con su texto. Sin red (o un corte) espera a la red. Lo pasajero (5xx, 408, 429, 401…) no gasta intentos: espera
 * 30 s, 1, 2 y 5 min, y si lleva más de 24 h sin entrar va a revisión con su motivo (Codex r6, A).
 */
class ReservationActionsRetrierRechazoTest {

    private val dao: PendingReservationActionDao = mockk(relaxed = true)
    private val api: ReservationApi = mockk()
    private val connectivity: ConnectivityMonitor = mockk()
    private val retrier = ReservationActionsRetrier(dao, api, connectivity, mockk(relaxed = true), mockk(), mockk())

    init {
        every { connectivity.isConnected } returns MutableStateFlow(false)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
    }

    private val updatePayload = """{"partySize":3,"internalNotes":"FULLTEST nota"}"""
    private val lockedText = "Esta reserva se pagó con 2 créditos de un paquete: no se le puede cambiar el número de personas."

    @Test
    fun `P1 editar rechazado por paquete va a revision al primer intento con el texto del servidor`() = runTest {
        coEvery { dao.all() } returns listOf(row(1, ReservationAction.UPDATE, updatePayload))
        coEvery { api.update("r1", any(), background = true) } returns
            Result.failure(ReservationApiException(400, lockedText, "CREDIT_PACK_PARTY_SIZE_LOCKED"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(1L, ReservationRepository.MAX_ATTEMPTS, lockedText) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.delete(any()) }
    }

    @Test
    fun `P1 las ocho acciones del personal van a revision al primer rechazo de negocio`() = runTest {
        val rows = ReservationAction.entries.mapIndexed { i, a -> row(100L + i, a, payloadFor(a)) }
        coEvery { dao.all() } returns rows
        val no = Result.failure<Nothing>(ReservationApiException(409, "No se puede"))
        coEvery { api.confirm(any(), background = true) } returns no
        coEvery { api.checkIn(any(), background = true) } returns no
        coEvery { api.complete(any(), background = true) } returns no
        coEvery { api.noShow(any(), background = true) } returns no
        coEvery { api.cancel(any(), any(), background = true) } returns no
        coEvery { api.reschedule(any(), any(), background = true) } returns no
        coEvery { api.create(any(), background = true) } returns no
        coEvery { api.update(any(), any(), background = true) } returns no

        retrier.drain()

        rows.forEach { coVerify(exactly = 1) { dao.quarantine(it.rowId, ReservationRepository.MAX_ATTEMPTS, "No se puede") } }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 400 403 404 409 y 422 son rechazos definitivos`() = runTest {
        val codes = listOf(400, 403, 404, 409, 422)
        coEvery { dao.all() } returns codes.mapIndexed { i, _ -> row(200L + i, ReservationAction.CONFIRM) }
        codes.forEachIndexed { i, code ->
            coEvery { api.confirm("r${200 + i}", background = true) } returns Result.failure(ReservationApiException(code, "motivo $code"))
        }

        retrier.drain()

        codes.forEachIndexed { i, code ->
            coVerify(exactly = 1) { dao.quarantine(200L + i, ReservationRepository.MAX_ATTEMPTS, "motivo $code") }
        }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 editar rechazado por anticipo pendiente tambien va a revision al primer intento`() = runTest {
        val anticipo = "Esta cita tiene un anticipo en línea pendiente de pago: no se le pueden cambiar los servicios ni el número de personas."
        coEvery { dao.all() } returns listOf(row(1, ReservationAction.UPDATE, updatePayload))
        coEvery { api.update("r1", any(), background = true) } returns
            Result.failure(ReservationApiException(400, anticipo, "DEPOSIT_PENDING_EDIT_LOCKED"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(1L, ReservationRepository.MAX_ATTEMPTS, anticipo) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 un 409 VERSION_CONFLICT es pasajero, no gasta intento y no va a revision`() = runTest {
        coEvery { dao.all() } returns listOf(row(1, ReservationAction.UPDATE, updatePayload))
        coEvery { api.update("r1", any(), background = true) } returns
            Result.failure(ReservationApiException(409, "Otro aparato cambió la reserva", "VERSION_CONFLICT"))

        retrier.drain()

        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P1 las carreras de escritura del SERVIDOR sin codigo son pasajeras y no van a revision`() = runTest {
        // Codex r1 #1: dos escrituras a la vez sobre la misma reserva. El SERVIDOR las manda sin código: 409 cuando agota sus
        // reintentos serializables y 400 cuando su CAS no encontró la versión que leyó. Esperar sí lo arregla.
        val carreras = listOf(
            ReservationApiException(409, "Conflicto de concurrencia persistente, por favor intente de nuevo"),
            ReservationApiException(400, "La reservacion ya fue modificada por otro proceso. Recarga e intenta de nuevo."),
        )
        coEvery { dao.all() } returns carreras.mapIndexed { i, _ -> row(500L + i, ReservationAction.UPDATE, updatePayload) }
        carreras.forEachIndexed { i, e -> coEvery { api.update("r${500 + i}", any(), background = true) } returns Result.failure(e) }

        retrier.drain()

        coVerify(exactly = 2) { api.update(any(), any(), background = true) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P1 la sesion que no se renueva porque el SERVIDOR tropezo es pasajera y a las 24 h va a revision`() = runTest {
        // Codex r1 #6: un 5xx al renovar la sesión es el SERVIDOR, como cualquier 5xx: no se queda para siempre (r6: tope de 24 h).
        retrier.ahora = { 25 * 60 * 60_000L }
        val tropiezo = SesionSinRenovar("servidor:503")
        coEvery { dao.all() } returns listOf(row(600, ReservationAction.UPDATE, updatePayload, creada = 0))
        coEvery { api.update("r600", any(), background = true) } returns Result.failure(tropiezo)

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(600L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.pasajeroMasDe24h(tropiezo.message)) }
    }

    @Test
    fun `P1 la llegada que choca con un cambio de clase a la vez es pasajera, una cancelada no`() = runTest {
        // Codex r2 #3: el mismo código RESERVATION_NOT_CHECKINABLE sale para una carrera (pasajera) y para una reserva cancelada.
        val carrera = ReservationApiException(409, "La reservacion cambio mientras se registraba la llegada", "RESERVATION_NOT_CHECKINABLE")
        val cancelada = ReservationApiException(409, "La reservación está cancelada", "RESERVATION_NOT_CHECKINABLE")
        coEvery { dao.all() } returns listOf(row(700, ReservationAction.CHECK_IN), row(701, ReservationAction.CHECK_IN))
        coEvery { api.checkIn("r700", background = true) } returns Result.failure(carrera)
        coEvery { api.checkIn("r701", background = true) } returns Result.failure(cancelada)

        retrier.drain()

        coVerify(exactly = 0) { dao.quarantine(700L, any(), any()) }
        coVerify(exactly = 1) { dao.quarantine(701L, ReservationRepository.MAX_ATTEMPTS, cancelada.message) }
    }

    @Test
    fun `P1 una accion que se queda pendiente frena las siguientes de su misma reserva y no las de otras`() = runTest {
        // Codex r2 #5: la nota guardada sin red se corta, la llegada de la MISMA reserva entra y luego el SERVIDOR rechaza la nota
        // porque la llegada ya cerró la edición. El orden por reserva se respeta; las demás reservas siguen.
        coEvery { dao.all() } returns listOf(
            row(800, ReservationAction.UPDATE, updatePayload, reservationId = "rA"),
            row(801, ReservationAction.CHECK_IN, reservationId = "rA"),
            row(802, ReservationAction.CONFIRM, reservationId = "rB"),
            row(803, ReservationAction.UPDATE, updatePayload, reservationId = "rC"),
            row(804, ReservationAction.CONFIRM, reservationId = "rC"),
        )
        coEvery { api.update("rA", any(), background = true) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.confirm("rB", background = true) } returns Result.success(stub("rB"))
        coEvery { api.update("rC", any(), background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        retrier.drain()

        coVerify(exactly = 0) { api.checkIn("rA", background = true) }
        coVerify(exactly = 0) { api.confirm("rC", background = true) }
        coVerify(exactly = 1) { dao.delete(802L) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P2 las altas sin red no se frenan entre si`() = runTest {
        // Todas las altas comparten el id local PENDING_NEW: son reservas distintas.
        val alta = payloadFor(ReservationAction.CREATE)
        coEvery { dao.all() } returns listOf(
            row(900, ReservationAction.CREATE, alta, reservationId = "PENDING_NEW"),
            row(901, ReservationAction.CREATE, alta, reservationId = "PENDING_NEW"),
        )
        coEvery { api.create(any(), background = true) } returnsMany listOf(
            Result.failure<Reservation>(ReservationApiException(503, "HTTP 503")), Result.success(stub("nueva")),
        )

        retrier.drain()

        coVerify(exactly = 2) { api.create(any(), background = true) }
        coVerify(exactly = 1) { dao.delete(901L) }
    }

    @Test
    fun `P1 sin red o corte a media peticion no gasta intento ni va a revision`() = runTest {
        val errores = listOf(IOException("Unable to resolve host"), SocketTimeoutException("timeout"), SesionSinRenovar("red:UnknownHost"))
        coEvery { dao.all() } returns errores.mapIndexed { i, _ -> row(300L + i, ReservationAction.UPDATE, updatePayload) }
        errores.forEachIndexed { i, e -> coEvery { api.update("r${300 + i}", any(), background = true) } returns Result.failure(e) }

        retrier.drain()

        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
        coVerify(exactly = 0) { dao.delete(any()) }
    }

    @Test
    fun `P1 5xx 408 429 y 401 son pasajeros, no gastan intento y no van a revision`() = runTest {
        val codes = listOf(500, 502, 503, 408, 429, 401)
        coEvery { dao.all() } returns codes.mapIndexed { i, _ -> row(400L + i, ReservationAction.UPDATE, updatePayload) }
        codes.forEachIndexed { i, code ->
            coEvery { api.update("r${400 + i}", any(), background = true) } returns Result.failure(ReservationApiException(code, "HTTP $code"))
        }

        retrier.drain()

        coVerify(exactly = codes.size) { api.update(any(), any(), background = true) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P2 una fila rechazada no frena a las de atras`() = runTest {
        coEvery { dao.all() } returns listOf(row(1, ReservationAction.UPDATE, updatePayload), row(2, ReservationAction.CONFIRM))
        coEvery { api.update("r1", any(), background = true) } returns Result.failure(ReservationApiException(400, lockedText))
        coEvery { api.confirm("r2", background = true) } returns Result.success(stub("r2"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(1L, ReservationRepository.MAX_ATTEMPTS, lockedText) }
        coVerify(exactly = 1) { dao.delete(2L) }
    }

    @Test
    fun `P1 una fila que no se puede leer va a revision y no frena la cola`() = runTest {
        // Codex r3 #1: un alta guardada por una version vieja, sin `duration` (hoy obligatorio), tronaba al leerse antes de
        // gastar intento: nunca salia, no se veia en revision y frenaba las filas de atras y la salida de la sesion.
        coEvery { dao.all() } returns listOf(
            row(950, ReservationAction.CREATE, """{"partySize":1,"startsAt":"2026-12-07T16:00:00.000Z","endsAt":"2026-12-07T17:00:00.000Z"}"""),
            row(951, ReservationAction.CONFIRM, reservationId = "rB"),
        )
        coEvery { api.confirm("rB", background = true) } returns Result.success(stub("rB"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(950L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.NO_SE_PUDO_LEER) }
        coVerify(exactly = 0) { api.create(any(), background = true) }
        coVerify(exactly = 1) { dao.delete(951L) }
    }

    @Test
    fun `P2 la que pasa a revision por las 24 h no frena lo de atras de su reserva`() = runTest {
        // Codex r3 #3: la que ya va a revisión no frena; la llegada de atrás sale en la misma vuelta.
        retrier.ahora = { 25 * 60 * 60_000L }
        coEvery { dao.all() } returns listOf(
            row(960, ReservationAction.UPDATE, updatePayload, reservationId = "rD", creada = 0),
            row(961, ReservationAction.CHECK_IN, reservationId = "rD", creada = 25 * 60 * 60_000L),
        )
        coEvery { api.update("rD", any(), background = true) } returns Result.failure(ReservationApiException(429, "HTTP 429"))
        coEvery { api.checkIn("rD", background = true) } returns Result.success(stub("rD"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(960L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.pasajeroMasDe24h("HTTP 429")) }
        coVerify(exactly = 1) { api.checkIn("rD", background = true) }
    }

    // MARK: - Founder, 7-dic: «Editar/crear con internet» y P («Subir primero y luego salir»)

    @Test
    fun `P1 un alta guardada por una version anterior se sigue subiendo`() = runTest {
        // Crear y editar ya no se guardan sin red, pero lo que una versión anterior dejó en la cola no se pierde.
        coEvery { dao.all() } returns listOf(row(969, ReservationAction.CREATE, payloadFor(ReservationAction.CREATE), reservationId = ReservationRepository.PENDING_NEW))
        coEvery { api.create(any(), background = true) } returns Result.success(stub("rNueva"))

        retrier.drain()

        coVerify(exactly = 1) { api.create(match { it.duration == 60 && it.partySize == 1 }, background = true) }
        coVerify(exactly = 1) { dao.delete(969L) }
    }

    @Test
    fun `P1 una edicion guardada por una version anterior sale con lo que guardo`() = runTest {
        val vieja = """{"customerId":"cust-1","partySize":2,"productId":"prod-1","internalNotes":"VIP"}"""
        coEvery { dao.all() } returns listOf(row(971, ReservationAction.UPDATE, vieja, reservationId = "rF"))
        val enviado = slot<UpdateReservationRequest>()
        coEvery { api.update("rF", capture(enviado), background = true) } returns Result.success(stub("rF"))

        retrier.drain()

        assertEquals(UpdateReservationRequest(customerId = "cust-1", partySize = 2, productId = "prod-1", internalNotes = "VIP"), enviado.captured)
        coVerify(exactly = 1) { dao.delete(971L) }
    }

    @Test
    fun `P2 una edicion guardada que no se puede leer va a revision`() = runTest {
        coEvery { dao.all() } returns listOf(row(972, ReservationAction.UPDATE, "[1]", reservationId = "rG"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(972L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.NO_SE_PUDO_LEER) }
        coVerify(exactly = 0) { api.update(any(), any(), any()) }
    }

    @Test
    fun `P1 subir antes de salir manda la cola y dice que subio`() = runTest {
        coEvery { dao.all() } returns listOf(row(980, ReservationAction.CHECK_IN, reservationId = "rH"))
        coEvery { api.checkIn("rH", background = true) } returns Result.success(stub("rH"))

        assertEquals(ReservationActionsRetrier.Salida.TERMINO, retrier.subirAntesDeSalir())
        coVerify(exactly = 1) { dao.delete(980L) }
    }

    @Test
    fun `P1 subir antes de salir sin red lo dice`() = runTest {
        coEvery { dao.all() } returns listOf(row(981, ReservationAction.CHECK_IN, reservationId = "rI"))
        coEvery { api.checkIn("rI", background = true) } returns Result.failure(SocketTimeoutException("timeout"))

        assertEquals(ReservationActionsRetrier.Salida.SIN_RED, retrier.subirAntesDeSalir())
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 si el plazo se acaba con la peticion en camino dice que todavia se esta subiendo`() = runTest {
        // Codex r4 #8: a los 8 s decía «Sin conexión» aunque la petición seguía en camino y podía entrar.
        coEvery { dao.all() } returns listOf(row(982, ReservationAction.CHECK_IN, reservationId = "rJ"))
        coEvery { api.checkIn("rJ", background = true) } coAnswers { kotlinx.coroutines.delay(60_000); Result.success(stub("rJ")) }

        assertEquals(ReservationActionsRetrier.Salida.SUBIENDO, retrier.subirAntesDeSalir(plazoMs = 8_000))
        coVerify(exactly = 0) { dao.delete(any()) }
    }

    @Test
    fun `P1 cuando vuelve solo el SERVIDOR con el WiFi arriba la cola se manda sola`() = runTest {
        // Tarjeta hz:nube0000:naad377e (r3 #2, r4 #4): la red del aparato nunca «volvía». Como la cola de mesas, se escucha
        // también al SERVIDOR (lo apaga la petición que falla y lo prende el ping de salud).
        val servidor = MutableStateFlow(false)
        val red: ConnectivityMonitor = mockk {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns servidor
            every { isOnline() } answers { servidor.value }
        }
        val conRed = ReservationActionsRetrier(dao, api, red, mockk(relaxed = true), mockk(), mockk())
        coEvery { dao.all() } returns listOf(row(990, ReservationAction.CHECK_IN, reservationId = "rK"))
        coEvery { api.checkIn("rK", background = true) } returns Result.success(stub("rK"))

        conRed.start(backgroundScope)
        runCurrent()
        coVerify(exactly = 0) { api.checkIn(any(), any()) }

        servidor.value = true
        runCurrent()
        coVerify(exactly = 1) { api.checkIn("rK", background = true) }
        coVerify(exactly = 1) { dao.delete(990L) }
    }

    // MARK: - Codex r5 (founder, 7-dic: «Arreglar los raros»)

    @Test
    fun `P1 r5-5 si el SERVIDOR cae y vuelve mientras la cola sube, al terminar la vuelta se vuelve a subir`() = runTest {
        val servidor = MutableStateFlow(true)
        val red: ConnectivityMonitor = mockk {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns servidor
            every { isOnline() } answers { servidor.value }
        }
        val conRed = ReservationActionsRetrier(dao, api, red, mockk(relaxed = true), mockk(), mockk())
        coEvery { dao.all() } returns listOf(
            row(1001, ReservationAction.CHECK_IN, reservationId = "rA"),
            row(1002, ReservationAction.CHECK_IN, reservationId = "rB"),
        )
        coEvery { api.checkIn("rA", background = true) } returns Result.failure(SocketTimeoutException("timeout"))
        val enCamino = kotlinx.coroutines.CompletableDeferred<Result<Reservation>>()
        coEvery { api.checkIn("rB", background = true) } coAnswers { enCamino.await() }

        conRed.start(backgroundScope)
        runCurrent()
        coVerify(exactly = 1) { api.checkIn("rA", background = true) }

        // Con la de B en camino, el SERVIDOR cae y vuelve.
        servidor.value = false
        runCurrent()
        servidor.value = true
        runCurrent()
        enCamino.complete(Result.success(stub("rB")))
        runCurrent()

        coVerify(exactly = 2) { api.checkIn("rA", background = true) }
    }

    @Test
    fun `P1 r5-6 un 503 de la ruta con el ping bueno no encadena reintentos y una vuelta de verdad si reintenta`() = runTest {
        val servidor = MutableStateFlow(true)
        val red: ConnectivityMonitor = mockk {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns servidor
            every { isOnline() } answers { servidor.value }
        }
        val conRed = ReservationActionsRetrier(dao, api, red, mockk(relaxed = true), mockk(), mockk())
        var reloj = 1_000_000L
        conRed.monotono = { reloj }
        coEvery { dao.all() } returns listOf(row(1010, ReservationAction.CANCEL, reservationId = "rC"))
        coEvery { api.cancel("rC", any(), background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        conRed.start(backgroundScope)
        runCurrent()
        coVerify(exactly = 1) { api.cancel("rC", any(), background = true) }

        // El 503 apagó la bandera y el ping de 10 s la volvió a prender: no es que la ruta haya vuelto.
        reloj += 10_000
        servidor.value = false
        runCurrent()
        servidor.value = true
        runCurrent()
        coVerify(exactly = 1) { api.cancel("rC", any(), background = true) }

        // Pasada la espera, una vuelta del SERVIDOR sí lo vuelve a intentar.
        reloj += ReservationActionsRetrier.ESPERAS_MS.first()
        servidor.value = false
        runCurrent()
        servidor.value = true
        runCurrent()
        coVerify(exactly = 2) { api.cancel("rC", any(), background = true) }
    }

    @Test
    fun `P1 r5-12 un 429 de una llegada del kiosco al salir no dice sin conexion`() = runTest {
        val kiosco: com.avoqado.pos.kiosk.data.KioskCheckInApi = mockk()
        val storage: com.avoqado.pos.core.data.local.SecureStorage = mockk { every { venueId } returns "v1" }
        val r = ReservationActionsRetrier(dao, api, connectivity, mockk(relaxed = true), kiosco, storage)
        coEvery { dao.all() } returns listOf(telefono(1020))
        coEvery { kiosco.checkIn(any(), any(), any(), any()) } returns
            Result.failure(com.avoqado.pos.kiosk.data.KioskCheckInApi.TooManyAttempts())

        assertEquals(ReservationActionsRetrier.Salida.TERMINO, r.subirAntesDeSalir())
    }

    @Test
    fun `P2 r5-12 sin red una llegada del kiosco al salir si dice sin conexion`() = runTest {
        val kiosco: com.avoqado.pos.kiosk.data.KioskCheckInApi = mockk()
        val storage: com.avoqado.pos.core.data.local.SecureStorage = mockk { every { venueId } returns "v1" }
        val r = ReservationActionsRetrier(dao, api, connectivity, mockk(relaxed = true), kiosco, storage)
        coEvery { dao.all() } returns listOf(telefono(1021))
        coEvery { kiosco.checkIn(any(), any(), any(), any()) } returns Result.failure(IOException("Unable to resolve host"))

        assertEquals(ReservationActionsRetrier.Salida.SIN_RED, r.subirAntesDeSalir())
    }

    // MARK: - Founder, 7-dic: «que los huecos sean sólo extremadamente raros» (r5 #7, #8, #10 y #11)

    @Test
    fun `P1 r5-7 un alta vieja que pudo haber llegado va a revision y no se repite sola`() = runTest {
        // Un alta no lleva llave en el SERVIDOR: si se cortó a media petición o contestó el intermediario (502/504), repetirla
        // podía crear otro folio. Lo que nunca salió (no resolvió el nombre, no conectó) sí se queda para la siguiente vuelta.
        val alta = payloadFor(ReservationAction.CREATE)
        val nuevo = ReservationRepository.PENDING_NEW
        coEvery { dao.all() } returns listOf(
            row(1030, ReservationAction.CREATE, alta, reservationId = nuevo),
            row(1031, ReservationAction.CREATE, alta, reservationId = nuevo),
            row(1032, ReservationAction.CREATE, alta, reservationId = nuevo),
            row(1033, ReservationAction.CREATE, alta, reservationId = nuevo),
            row(1034, ReservationAction.CREATE, alta, reservationId = nuevo),
            row(1035, ReservationAction.CREATE, alta, reservationId = nuevo),
        )
        val conectoAntes = java.net.ConnectException("Failed to connect").apply { addSuppressed(java.net.SocketException("Connection reset")) }
        coEvery { api.create(any(), background = true) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.failure(ReservationApiException(504, "HTTP 504")),
            Result.failure(ReservationApiException(502, "HTTP 502")),
            Result.failure(conectoAntes),
            Result.failure(java.net.UnknownHostException("Unable to resolve host")),
            Result.failure(java.net.ConnectException("Failed to connect")),
        )

        retrier.drain()

        listOf(1030L, 1031L, 1032L, 1033L).forEach {
            coVerify(exactly = 1) { dao.quarantine(it, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.ALTA_SIN_CONFIRMAR) }
        }
        coVerify(exactly = 0) { dao.quarantine(1034L, any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(1035L, any(), any()) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 r5-8 un 403 en HTML de un intermediario es pasajero y no va a revision, el nuestro si`() = runTest {
        coEvery { dao.all() } returns listOf(row(1036, ReservationAction.CHECK_IN), row(1037, ReservationAction.CHECK_IN))
        coEvery { api.checkIn("r1036", background = true) } returns
            Result.failure(reservationApiException(403, "<html><body><h1>403 Forbidden</h1></body></html>"))
        coEvery { api.checkIn("r1037", background = true) } returns
            Result.failure(reservationApiException(403, """{"error":"Forbidden","message":"No tienes permiso para esta acción"}"""))

        retrier.drain()

        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(1036L, any(), any()) }
        coVerify(exactly = 1) { dao.quarantine(1037L, ReservationRepository.MAX_ATTEMPTS, "No tienes permiso para esta acción") }
    }

    @Test
    fun `P1 r5-10 con red la llegada espera a que suba la edicion guardada antes de su misma reserva`() = runTest {
        // Antes el toque con red iba directo: la llegada entraba primero y el SERVIDOR rechazaba luego la nota (CHECKED_IN).
        val filas = mutableListOf(row(1038, ReservationAction.UPDATE, updatePayload, reservationId = "rL"), row(1039, ReservationAction.CONFIRM, reservationId = "rM"))
        coEvery { dao.all() } answers { filas.toList() }
        coEvery { dao.delete(any()) } answers { val id = firstArg<Long>(); filas.removeAll { it.rowId == id }; Unit }
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        val orden = mutableListOf<String>()
        coEvery { api.update("rL", any(), background = true) } answers { orden += "nota"; Result.success(stub("rL")) }
        coEvery { api.checkIn("rL") } answers { orden += "llegada"; Result.success(stub("rL")) }

        val r = repo.runAction("rL", ReservationAction.CHECK_IN)

        assertEquals(true, r.isSuccess)
        assertEquals(listOf("nota", "llegada"), orden)
        coVerify(exactly = 0) { api.confirm("rM", background = true) } // sólo lo de ESA reserva: la otra no hace esperar
    }

    @Test
    fun `P1 r5-10 si la edicion de su reserva no sube, la llegada con red no se adelanta`() = runTest {
        val filas = listOf(row(1041, ReservationAction.UPDATE, updatePayload, reservationId = "rN"))
        coEvery { dao.all() } returns filas
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        coEvery { api.update("rN", any(), background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        val r = repo.runAction("rN", ReservationAction.CHECK_IN)

        assertEquals(ReservationRepository.CAMBIO_ANTERIOR_POR_SUBIR, r.exceptionOrNull()?.message)
        coVerify(exactly = 0) { api.checkIn(any()) }
    }

    @Test
    fun `P1 r5-11 mientras sigue la subida de la salida el relevo espera y otro toque no lanza otra vuelta`() = runTest {
        // A los 8 s la pantalla deja de esperar, pero la subida sigue con la sesión de quien salía: nadie entra con su PIN hasta
        // que acabe, y «Reintentar» o «Cerrar sesión» otra vez esperan ESA vuelta, no forman otra detrás.
        val filas = mutableListOf(row(1042, ReservationAction.CHECK_IN, reservationId = "rO"))
        coEvery { dao.all() } answers { filas.toList() }
        coEvery { dao.delete(any()) } answers { val id = firstArg<Long>(); filas.removeAll { it.rowId == id }; Unit }
        val suelta = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { api.checkIn("rO", background = true) } coAnswers { suelta.await(); Result.success(stub("rO")) }

        assertEquals(ReservationActionsRetrier.Salida.SUBIENDO, retrier.subirAntesDeSalir(plazoMs = 8_000))
        assertEquals(1, retrier.frenoDelRelevo())
        assertEquals(ReservationActionsRetrier.Salida.SUBIENDO, retrier.subirAntesDeSalir(plazoMs = 8_000))
        suelta.complete(Unit)
        runCurrent()

        assertEquals(0, retrier.frenoDelRelevo())
        coVerify(exactly = 1) { api.checkIn("rO", background = true) }
    }

    // MARK: - Codex r6 (coordinadora, 7-dic: A + B + D, y reclasificar #7-#9)

    @Test
    fun `P1 r6-A un 5xx 408 429 401 o una respuesta ilegible no gasta intento ni va a revision`() = runTest {
        val errores = listOf(500, 502, 503, 408, 429, 401).map { ReservationApiException(it, "HTTP $it") } +
            ReservationApiException(403, "<html>403</html>", propia = false) + SesionSinRenovar("servidor:503")
        coEvery { dao.all() } returns errores.mapIndexed { i, _ -> row(1100L + i, ReservationAction.CONFIRM) }
        errores.forEachIndexed { i, e -> coEvery { api.confirm("r${1100 + i}", background = true) } returns Result.failure(e) }

        retrier.drain()

        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P1 r6-1 una fila con 503 despierta sola a los 30 s, 1, 2 y 5 min aunque el SERVIDOR vuelva antes`() = runTest {
        val servidor = MutableStateFlow(true)
        val red: ConnectivityMonitor = mockk {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns servidor
            every { isOnline() } answers { servidor.value }
        }
        val conRed = ReservationActionsRetrier(dao, api, red, mockk(relaxed = true), mockk(), mockk())
        conRed.monotono = { testScheduler.currentTime }
        coEvery { dao.all() } returns listOf(row(1110, ReservationAction.CANCEL, reservationId = "rC"))
        coEvery { api.cancel("rC", any(), background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        conRed.start(backgroundScope)
        runCurrent()
        coVerify(exactly = 1) { api.cancel("rC", any(), background = true) }

        // El 503 apagó la bandera y el ping la prendió a los 10 s: no es que la ruta haya vuelto, no se manda.
        advanceTimeBy(10_000)
        servidor.value = false
        runCurrent()
        servidor.value = true
        runCurrent()
        coVerify(exactly = 1) { api.cancel("rC", any(), background = true) }

        // Nada más cambia: el reloj de la fila la despierta a los 30 s, luego a 1, 2 y 5 min, y se queda en 5 min.
        val esperas = listOf(20_000L, 60_000L, 120_000L, 300_000L, 300_000L)
        esperas.forEachIndexed { i, ms ->
            advanceTimeBy(ms - 1)
            runCurrent()
            coVerify(exactly = i + 1) { api.cancel("rC", any(), background = true) }
            advanceTimeBy(1)
            runCurrent()
            coVerify(exactly = i + 2) { api.cancel("rC", any(), background = true) }
        }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P1 r6-A pasadas 24 h desde que se guardo, una respuesta pasajera la manda a revision con su motivo`() = runTest {
        retrier.ahora = { 30 * 60 * 60_000L }
        coEvery { dao.all() } returns listOf(
            row(1120, ReservationAction.CONFIRM, creada = 30 * 60 * 60_000L - 25 * 60 * 60_000L),
            row(1121, ReservationAction.CONFIRM, creada = 30 * 60 * 60_000L - 23 * 60 * 60_000L),
        )
        coEvery { api.confirm(any(), background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(1120L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.pasajeroMasDe24h("HTTP 503")) }
        coVerify(exactly = 0) { dao.quarantine(1121L, any(), any()) }
    }

    @Test
    fun `P1 r6-2 un 429 de una llegada por nombre frena las demas llegadas de esa vuelta`() = runTest {
        val kiosco: com.avoqado.pos.kiosk.data.KioskCheckInApi = mockk()
        val storage: com.avoqado.pos.core.data.local.SecureStorage = mockk { every { venueId } returns "v1" }
        val r = ReservationActionsRetrier(dao, api, connectivity, mockk(relaxed = true), kiosco, storage)
        coEvery { dao.all() } returns listOf(porNombre(1130, "rA"), porNombre(1131, "rB"))
        coEvery { kiosco.checkInReservation(any(), any(), any(), any()) } returns
            Result.failure(com.avoqado.pos.kiosk.data.KioskCheckInApi.Rejected(429, "Demasiadas solicitudes"))

        r.drain()

        coVerify(exactly = 1) { kiosco.checkInReservation(any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.incrementAttempt(any(), any()) }
    }

    @Test
    fun `P1 r6-2 una llegada por telefono con 503 respeta la espera cuando la despierta la red`() = runTest {
        val servidor = MutableStateFlow(true)
        val red: ConnectivityMonitor = mockk {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns servidor
            every { isOnline() } answers { servidor.value }
        }
        val kiosco: com.avoqado.pos.kiosk.data.KioskCheckInApi = mockk()
        val storage: com.avoqado.pos.core.data.local.SecureStorage = mockk { every { venueId } returns "v1" }
        val r = ReservationActionsRetrier(dao, api, red, mockk(relaxed = true), kiosco, storage)
        r.monotono = { testScheduler.currentTime }
        coEvery { dao.all() } returns listOf(telefono(1132))
        coEvery { kiosco.checkIn(any(), any(), any(), any()) } returns
            Result.failure(com.avoqado.pos.kiosk.data.KioskCheckInApi.Rejected(503, "caído"))

        r.start(backgroundScope)
        runCurrent()
        advanceTimeBy(10_000)
        servidor.value = false
        runCurrent()
        servidor.value = true
        runCurrent()

        coVerify(exactly = 1) { kiosco.checkIn(any(), any(), any(), any()) }
    }

    @Test
    fun `P1 r6-3 un 503 al renovar la sesion de una llegada al salir no dice sin conexion`() = runTest {
        val kiosco: com.avoqado.pos.kiosk.data.KioskCheckInApi = mockk()
        val storage: com.avoqado.pos.core.data.local.SecureStorage = mockk { every { venueId } returns "v1" }
        val r = ReservationActionsRetrier(dao, api, connectivity, mockk(relaxed = true), kiosco, storage)
        coEvery { dao.all() } returns listOf(telefono(1133), porNombre(1134, "rZ"))
        coEvery { kiosco.checkIn(any(), any(), any(), any()) } returns Result.failure(SesionSinRenovar("servidor:503"))
        coEvery { kiosco.checkInReservation(any(), any(), any(), any()) } returns Result.failure(SesionSinRenovar("servidor:503"))

        assertEquals(ReservationActionsRetrier.Salida.TERMINO, r.subirAntesDeSalir())
    }

    @Test
    fun `P1 r6-4 con cambios del personal por subir solo entra quien los hizo, aunque no haya subida de salida`() = runTest {
        coEvery { dao.all() } returns listOf(
            row(1140, ReservationAction.CHECK_IN, reservationId = "rP"),
            row(1141, ReservationAction.CONFIRM, reservationId = "rQ", attempts = ReservationRepository.MAX_ATTEMPTS),
        )

        assertEquals(1, retrier.frenoDelRelevo())
    }

    @Test
    fun `P1 r6-5 con red, una accion no espera la tanda entera de otra vuelta`() = runTest {
        // Otra vuelta trae el candado con una petición que no acaba; la acción de la recepción no se queda con el botón ocupado.
        val filas = listOf(row(1150, ReservationAction.CHECK_IN, reservationId = "rOtra"), row(1151, ReservationAction.CONFIRM, reservationId = "rS"))
        coEvery { dao.all() } returns filas
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        val r = ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        coEvery { api.checkIn("rOtra", background = true) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        r.start(backgroundScope)
        backgroundScope.launch { r.drain() }
        runCurrent()

        val resultado = async { repo.runAction("rS", ReservationAction.CONFIRM) }
        advanceTimeBy(ReservationActionsRetrier.PLAZO_AL_SALIR_MS + 1)
        runCurrent()

        assertEquals(true, resultado.isCompleted)
        assertEquals(ReservationRepository.CAMBIO_ANTERIOR_POR_SUBIR, resultado.await().exceptionOrNull()?.message)
    }

    @Test
    fun `P1 r6-6 volver a tocar Confirmar mientras sale la confirmacion guardada termina en exito`() = runTest {
        val filas = mutableListOf(row(1160, ReservationAction.CONFIRM, reservationId = "rT"))
        coEvery { dao.all() } answers { filas.toList() }
        coEvery { dao.delete(any()) } answers { val id = firstArg<Long>(); filas.removeAll { it.rowId == id }; Unit }
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        coEvery { api.confirm("rT", background = true) } returns Result.success(stub("rT"))
        coEvery { api.confirm("rT") } returns Result.failure(
            reservationApiException(400, """{"message":"No se puede cambiar de CONFIRMED a CONFIRMED. Transiciones validas: CHECKED_IN, CANCELLED, NO_SHOW"}"""),
        )

        val r = repo.runAction("rT", ReservationAction.CONFIRM)

        assertEquals(true, r.isSuccess)
    }

    @Test
    fun `P1 r6-6 una accion guardada que el SERVIDOR ya tenia hecha se borra y no va a revision`() = runTest {
        coEvery { dao.all() } returns listOf(row(1161, ReservationAction.COMPLETE, reservationId = "rU"))
        coEvery { api.complete("rU", background = true) } returns Result.failure(
            reservationApiException(400, """{"message":"No se puede cambiar de COMPLETED a COMPLETED. Transiciones validas: ninguna"}"""),
        )

        retrier.drain()

        coVerify(exactly = 1) { dao.delete(1161L) }
        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
    }

    @Test
    fun `P1 r6-7 Guardar de Editar sube antes lo guardado de su reserva y no se adelanta`() = runTest {
        val filas = mutableListOf(row(1170, ReservationAction.CANCEL, reservationId = "rV"))
        coEvery { dao.all() } answers { filas.toList() }
        coEvery { dao.delete(any()) } answers { val id = firstArg<Long>(); filas.removeAll { it.rowId == id }; Unit }
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        val orden = mutableListOf<String>()
        coEvery { api.cancel("rV", any(), background = true) } answers { orden += "cancelar"; Result.success(Unit) }
        coEvery { api.update("rV", any()) } answers { orden += "editar"; Result.success(stub("rV")) }

        repo.updateReservation("rV", UpdateReservationRequest(internalNotes = "nueva"))

        assertEquals(listOf("cancelar", "editar"), orden)
    }

    @Test
    fun `P1 r6-7 si lo guardado de su reserva no sube, Guardar no se adelanta`() = runTest {
        coEvery { dao.all() } returns listOf(row(1171, ReservationAction.CONFIRM, reservationId = "rW"))
        val enLinea: ConnectivityMonitor = mockk { every { isOnline() } returns true }
        val repo = ReservationRepository(api, dao, enLinea)
        ReservationActionsRetrier(dao, api, connectivity, repo, mockk(), mockk())
        coEvery { api.confirm("rW", background = true) } returns Result.failure(ReservationApiException(503, "HTTP 503"))

        val r = repo.updateReservation("rW", UpdateReservationRequest(internalNotes = "nueva"))

        assertEquals(ReservationRepository.CAMBIO_ANTERIOR_POR_SUBIR, r.exceptionOrNull()?.message)
        coVerify(exactly = 0) { api.update(any(), any()) }
    }

    @Test
    fun `P1 r6-8 un alta guardada cuyo 201 no se puede leer va a revision sin confirmar`() = runTest {
        coEvery { dao.all() } returns listOf(row(1180, ReservationAction.CREATE, payloadFor(ReservationAction.CREATE), reservationId = ReservationRepository.PENDING_NEW))
        coEvery { api.create(any(), background = true) } returns Result.failure(kotlinx.serialization.SerializationException("Field 'id' is required"))

        retrier.drain()

        coVerify(exactly = 1) { dao.quarantine(1180L, ReservationRepository.MAX_ATTEMPTS, ReservationActionsRetrier.ALTA_SIN_CONFIRMAR) }
    }

    @Test
    fun `P1 r6-9 una falla de certificado antes de mandar un alta guardada no va a revision`() = runTest {
        coEvery { dao.all() } returns listOf(row(1190, ReservationAction.CREATE, payloadFor(ReservationAction.CREATE), reservationId = ReservationRepository.PENDING_NEW))
        coEvery { api.create(any(), background = true) } returns Result.failure(javax.net.ssl.SSLHandshakeException("Trust anchor not found"))

        retrier.drain()

        coVerify(exactly = 0) { dao.quarantine(any(), any(), any()) }
        assertEquals(true, nuncaSalio(javax.net.ssl.SSLHandshakeException("x")))
        assertEquals(true, nuncaSalio(javax.net.ssl.SSLPeerUnverifiedException("x")))
    }

    @Test
    fun `P2 r6 sin red la cola no guarda altas ni ediciones aunque alguien las pida`() = runTest {
        val sinRed: ConnectivityMonitor = mockk { every { isOnline() } returns false }
        val repo = ReservationRepository(api, dao, sinRed)

        listOf(ReservationAction.CREATE, ReservationAction.UPDATE, ReservationAction.RESCHEDULE).forEach {
            assertEquals(true, repo.runAction("rX", it).exceptionOrNull() is ReservationRepository.OfflineRequiredException)
        }
        coVerify(exactly = 0) { dao.enqueue(any()) }
    }

    private fun porNombre(id: Long, reservationId: String) = PendingReservationActionEntity(
        rowId = id,
        reservationId = reservationId,
        action = com.avoqado.pos.kiosk.data.KioskTap.ACTION,
        payloadJson = com.avoqado.pos.kiosk.data.KioskTap.payload("v1", "2026-12-07T19:20:00.000Z", 900_000),
    )

    private fun telefono(id: Long) = PendingReservationActionEntity(
        rowId = id,
        reservationId = "kiosco",
        action = com.avoqado.pos.kiosk.data.KioskPhone.ACTION,
        payloadJson = com.avoqado.pos.kiosk.data.KioskPhone.payload(
            com.avoqado.pos.kiosk.data.KioskPhone.Saved("v1", "+525512345678", "2026-12-07T18:00:00Z", "op-12345678"),
        ),
    )

    private fun row(
        id: Long,
        action: ReservationAction,
        payload: String? = null,
        reservationId: String = "r$id",
        attempts: Int = 0,
        creada: Long = System.currentTimeMillis(),
    ) = PendingReservationActionEntity(
        rowId = id, reservationId = reservationId, action = action.name, payloadJson = payload, attemptCount = attempts, createdAt = creada,
    )

    private fun payloadFor(a: ReservationAction): String? = when (a) {
        ReservationAction.RESCHEDULE -> """{"startsAt":"2026-12-07T16:00:00.000Z","endsAt":"2026-12-07T17:00:00.000Z"}"""
        ReservationAction.CREATE -> """{"partySize":1,"startsAt":"2026-12-07T16:00:00.000Z","endsAt":"2026-12-07T17:00:00.000Z","duration":60}"""
        ReservationAction.UPDATE -> updatePayload
        else -> null
    }

    private fun stub(id: String) = Reservation(
        id = id, venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T10:00:00.000Z", endsAt = "2026-04-29T11:00:00.000Z",
        duration = 60, createdAt = "2026-04-29T00:00:00.000Z", updatedAt = "2026-04-29T00:00:00.000Z",
    )
}
