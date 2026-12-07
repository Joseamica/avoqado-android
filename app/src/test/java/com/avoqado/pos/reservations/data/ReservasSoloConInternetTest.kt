package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * hz:ea4f509b:D6 · dirección A del founder (7-dic, como Square): los cambios de una reserva sólo con internet.
 *
 * Sin red no se manda ni se guarda nada. Con red y una respuesta dudosa (se cortó, tiempo agotado, SERVIDOR colgado), se vuelve
 * a leer la reserva: si el cambio entró es éxito, si no «No se guardó», y si tampoco se puede leer «no sabemos si se guardó».
 */
class ReservasSoloConInternetTest {

    private val api: ReservationApi = mockk()
    private val dao: PendingReservationActionDao = mockk() // estricto: nada escribe en la cola vieja
    private val connectivity: ConnectivityMonitor = mockk()
    private val repo = ReservationRepository(api, dao, connectivity)

    private fun conRed(si: Boolean = true) = every { connectivity.isOnline() } returns si

    // MARK: - Sin red (se sabe antes de mandar)

    @Test
    fun `sin red no se manda ni se guarda nada y el aviso dice para que hace falta internet`() = runTest {
        conRed(false)

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        val e = r.exceptionOrNull()
        assertTrue("debe ser el aviso de sólo con internet: $e", e is ReservationRepository.OfflineRequiredException)
        assertEquals("Sin conexión: para marcar la llegada necesitas internet. Inténtalo cuando regrese.", e!!.message)
        coVerify(exactly = 0) { api.checkIn(any(), any()) }
    }

    @Test
    fun `cada accion tiene su propio aviso sin red y ninguno promete mandarlo despues`() {
        val textos = ReservationAction.entries.map { ReservationRepository.mensajeSinRed(it) }
        assertEquals(textos.size, textos.toSet().size)
        assertTrue(textos.all { it.startsWith("Sin conexión: para ") && it.endsWith("necesitas internet. Inténtalo cuando regrese.") })
        assertTrue(textos.none { it.contains("al volver") })
    }

    @Test
    fun `crear y editar sin red tampoco se guardan`() = runTest {
        conRed(false)

        val crear = repo.createReservation(mockk<CreateReservationRequest>())
        val editar = repo.updateReservation("r1", UpdateReservationRequest())

        assertEquals(
            "Sin conexión: para crear una reserva necesitas internet. Inténtalo cuando regrese.",
            (crear.exceptionOrNull() as ReservationRepository.OfflineRequiredException).message,
        )
        assertEquals(
            "Sin conexión: para editar necesitas internet. Inténtalo cuando regrese.",
            (editar.exceptionOrNull() as ReservationRepository.OfflineRequiredException).message,
        )
    }

    @Test
    fun `si la peticion seguro no salio es sin red y no se relee`() = runTest {
        conRed()
        coEvery { api.confirm("r1") } returns Result.failure(ConnectException("Failed to connect"))

        val r = repo.runAction("r1", ReservationAction.CONFIRM)

        assertTrue(r.exceptionOrNull() is ReservationRepository.OfflineRequiredException)
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `la sesion que no se renovo conserva su propio aviso y no se relee`() = runTest {
        conRed()
        val sesion = SesionSinRenovar("servidor:503")
        coEvery { api.checkIn("r1") } returns Result.failure(sesion)

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertSame(sesion, r.exceptionOrNull())
        coVerify(exactly = 0) { api.releer(any()) }
    }

    // MARK: - Respuesta dudosa: se relee

    @Test
    fun `respuesta perdida y el cambio si entro - es exito con la reserva releida`() = runTest {
        conRed()
        coEvery { api.checkIn("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CHECKED_IN))

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertEquals(ReservationStatus.CHECKED_IN, r.getOrNull()?.status)
    }

    @Test
    fun `respuesta perdida y el cambio no entro - No se guardo con la reserva como esta`() = runTest {
        conRed()
        coEvery { api.noShow("r1") } returns Result.failure(java.net.SocketException("Connection reset"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))

        val r = repo.runAction("r1", ReservationAction.NO_SHOW)

        val e = r.exceptionOrNull() as ReservationRepository.NotSavedException
        assertEquals("No se guardó. Puedes intentarlo otra vez.", e.message)
        assertEquals(ReservationStatus.CONFIRMED, e.current.status)
    }

    @Test
    fun `respuesta perdida y tampoco se puede releer - no sabemos si se guardo`() = runTest {
        conRed()
        coEvery { api.complete("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))

        val r = repo.runAction("r1", ReservationAction.COMPLETE)

        val e = r.exceptionOrNull() as ReservationRepository.UnknownOutcomeException
        assertEquals("Sin conexión: no sabemos si se guardó. Revisa la reserva cuando regrese el internet.", e.message)
    }

    @Test
    fun `un 503 del intermediario tambien es dudoso y se relee`() = runTest {
        conRed()
        coEvery { api.cancel("r1", any()) } returns Result.failure(ReservationApiException(503, "Service Unavailable"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CANCELLED))

        val r = repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("x"))

        assertTrue(r.isSuccess)
    }

    @Test
    fun `una respuesta 2xx que no se pudo leer entro - se relee`() = runTest {
        conRed()
        coEvery { api.confirm("r1") } returns Result.failure(kotlinx.serialization.SerializationException("bad json"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))

        assertTrue(repo.runAction("r1", ReservationAction.CONFIRM).isSuccess)
    }

    @Test
    fun `el SERVIDOR dice que ya estaba en ese estado - se relee y es Ya estaba asi, no un exito que reimprima`() = runTest {
        conRed()
        coEvery { api.checkIn("r1") } returns
            Result.failure(ReservationApiException(400, "No se puede cambiar de CHECKED_IN a CHECKED_IN"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CHECKED_IN))

        val e = repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull() as ReservationRepository.AlreadyDoneException
        assertEquals("Ya estaba así: no se cambió nada.", e.message)
        assertEquals(ReservationStatus.CHECKED_IN, e.current.status)
    }

    @Test
    fun `un no del SERVIDOR que no quedo hecho conserva su texto`() = runTest {
        conRed()
        val no = ReservationApiException(409, "Ese horario ya está ocupado")
        coEvery { api.reschedule("r1", any()) } returns Result.failure(no)
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))

        val r = repo.runAction("r1", ReservationAction.RESCHEDULE, reagendar)

        assertSame(no, r.exceptionOrNull())
    }

    @Test
    fun `una regla del negocio (422) no se relee`() = runTest {
        conRed()
        val no = ReservationApiException(422, "Requiere 60 minutos de anticipación")
        coEvery { api.confirm("r1") } returns Result.failure(no)

        assertSame(no, repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull())
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `reagendar dudoso cuenta como hecho si la hora releida es la pedida aunque cambie el formato`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T16:00:00.000Z", endsAt = "2026-11-21T17:00:00.000Z"))

        assertTrue(repo.runAction("r1", ReservationAction.RESCHEDULE, reagendar).isSuccess)
    }

    // MARK: - Codex A1

    /** #3: «Confirmar» sí entró y otra persona marcó «Llegó» antes de releer: no se dice «No se guardó» (invitaría a repetir). */
    @Test
    fun `respuesta perdida y otra persona ya la movio a otro estado - dice que cambio, no que no se guardo`() = runTest {
        conRed()
        coEvery { api.confirm("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CHECKED_IN))

        val e = repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull() as ReservationRepository.ChangedMeanwhileException

        assertEquals("La reserva cambió mientras se guardaba. Revisa cómo quedó.", e.message)
        assertEquals(ReservationStatus.CHECKED_IN, e.current.status)
        assertTrue("es un aviso neutro", e is ReservationRepository.AvisoNeutro)
    }

    /** #4: mismo inicio, otro fin, y el SERVIDOR dice que choca: el rechazo se queda, no se vuelve «Ya estaba así». */
    @Test
    fun `reagendar con el mismo inicio y otro fin que choca - conserva el rechazo`() = runTest {
        conRed()
        val choque = ReservationApiException(409, "La mesa ya tiene otra reserva a esa hora")
        coEvery { api.reschedule("r1", any()) } returns Result.failure(choque)
        coEvery { api.releer("r1") } returns
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T16:00:00.000Z", endsAt = "2026-11-21T17:00:00.000Z"))

        val alargar = reagendar.copy(endsAt = "2026-11-21T17:30:00Z")

        assertSame(choque, repo.runAction("r1", ReservationAction.RESCHEDULE, alargar).exceptionOrNull())
    }

    /** #8: sin saber si se creó, la agenda vuelve a leer: ahí se ve si quedó antes de crearla otra vez. */
    @Test
    fun `crear dudoso le pide a la agenda que vuelva a leer`() = runTest {
        conRed()
        coEvery { api.create(any()) } returns Result.failure(SocketTimeoutException("timeout"))
        val cambios = mutableListOf<Unit>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.changes.collect { cambios += it } }

        repo.createReservation(mockk())
        advanceUntilIdle()
        oye.cancel()

        assertEquals(1, cambios.size)
    }

    @Test
    fun `crear dudoso no relee - dice que no sabemos si se creo`() = runTest {
        conRed()
        coEvery { api.create(any()) } returns Result.failure(SocketTimeoutException("timeout"))

        val r = repo.createReservation(mockk())

        assertEquals(
            "Sin conexión: no sabemos si se creó. Revisa la agenda antes de crearla otra vez.",
            (r.exceptionOrNull() as ReservationRepository.UnknownOutcomeException).message,
        )
    }

    @Test
    fun `editar dudoso dice que no sabemos si se guardo`() = runTest {
        conRed()
        coEvery { api.update("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))

        val r = repo.updateReservation("r1", UpdateReservationRequest())

        assertTrue(r.exceptionOrNull() is ReservationRepository.UnknownOutcomeException)
    }

    // MARK: - Filas que dejó una versión anterior: todas a «Operaciones por revisar»

    @Test
    fun `las filas de la version anterior van todas a revision, tambien las que nunca se intentaron`() = runTest {
        val vieja = PendingReservationActionEntity(rowId = 1, reservationId = "r1", action = "CHECK_IN")
        val rechazada = PendingReservationActionEntity(
            rowId = 2, reservationId = "r2", action = "CANCEL", attemptCount = ReservationRepository.MAX_ATTEMPTS, lastError = "No",
        )
        coEvery { dao.all() } returns listOf(vieja, rechazada)

        assertEquals(listOf(vieja, rechazada), repo.quarantinedActions())
    }

    @Test
    fun `una fila que nunca tuvo respuesta dice que se guardo en una version anterior`() {
        val vieja = PendingReservationActionEntity(rowId = 1, reservationId = "r1", action = "CHECK_IN", attemptCount = 2, lastError = "timeout")
        val rechazada = vieja.copy(attemptCount = ReservationRepository.MAX_ATTEMPTS, lastError = "Ya no se puede cancelar")

        assertEquals(
            "Se guardó sin internet en una versión anterior: revisa la reserva y repítelo si hace falta.",
            ReservationRepository.motivoDeRevision(vieja),
        )
        assertEquals("Ya no se puede cancelar", ReservationRepository.motivoDeRevision(rechazada))
    }

    private val reagendar = ReservationRepository.ActionPayload.Reschedule(
        startsAt = "2026-11-21T16:00:00Z",
        endsAt = "2026-11-21T17:00:00Z",
    )

    private fun reserva(
        status: ReservationStatus,
        startsAt: String = "2026-11-20T16:00:00.000Z",
        endsAt: String = "2026-11-20T17:00:00.000Z",
    ) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = status, channel = ReservationChannel.DASHBOARD,
        startsAt = startsAt, endsAt = endsAt,
        duration = 60, createdAt = "2026-11-01T00:00:00.000Z", updatedAt = "2026-11-01T00:00:00.000Z",
    )
}
