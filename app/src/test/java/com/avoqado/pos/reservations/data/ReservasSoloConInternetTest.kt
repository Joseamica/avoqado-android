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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * hz:ea4f509b:D6 · dirección B de la coordinadora (7-dic), dentro de la «A» del founder (las reservas necesitan internet, como Square).
 *
 * Cada toque lleva su llave (`Idempotency-Key`), guardada ANTES de mandar. Si la respuesta es dudosa (se cortó, tiempo agotado, 5xx
 * de un intermediario), se reenvía sola con la MISMA llave y el mismo cuerpo durante ≈20 s: el SERVIDOR lo aplica una sola vez y
 * repite la primera respuesta. Si sigue sin respuesta: «no sabemos si se guardó», con la reserva releída y sin deducir nada.
 */
class ReservasSoloConInternetTest {

    private val api: ReservationApi = mockk()
    // Estricto: nada escribe en la cola vieja; sólo se lee su cuenta al crear el repositorio.
    private val dao: PendingReservationActionDao = mockk { every { pendingCount() } returns kotlinx.coroutines.flow.flowOf(0) }
    private val connectivity: ConnectivityMonitor = mockk()
    private val repo = ReservationRepository(api, dao, connectivity)

    private fun conRed(si: Boolean = true) = every { connectivity.isOnline() } returns si

    /** El reloj de los reintentos es el de la prueba (los `delay` no esperan de verdad). */
    private fun TestScope.relojVirtual() { repo.reloj = { testScheduler.currentTime } }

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

        val crear = repo.createReservation(mockk<CreateReservationRequest>(), "k-alta")
        val editar = repo.updateReservation("r1", UpdateReservationRequest(), "k-edit")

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
    fun `si la peticion seguro no salio es sin red, no se reenvia ni se relee`() = runTest {
        conRed()
        coEvery { api.confirm("r1", any()) } returns Result.failure(ConnectException("Failed to connect"))

        val r = repo.runAction("r1", ReservationAction.CONFIRM)

        assertTrue(r.exceptionOrNull() is ReservationRepository.OfflineRequiredException)
        coVerify(exactly = 1) { api.confirm("r1", any()) }
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `la sesion que no se renovo conserva su propio aviso y no se reenvia`() = runTest {
        conRed()
        val sesion = SesionSinRenovar("servidor:503")
        coEvery { api.checkIn("r1", any()) } returns Result.failure(sesion)

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertSame(sesion, r.exceptionOrNull())
        coVerify(exactly = 1) { api.checkIn("r1", any()) }
        coVerify(exactly = 0) { api.releer(any()) }
    }

    // MARK: - Respuesta dudosa: se reenvía con la MISMA llave

    @Test
    fun `respuesta perdida - se reenvia sola con la misma llave y el segundo intento trae la respuesta`() = runTest {
        conRed(); relojVirtual()
        val llaves = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(llaves)) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied")),
        )

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertEquals(ReservationStatus.CHECKED_IN, r.getOrNull()?.status)
        assertEquals(2, llaves.size)
        assertTrue("la llave va desde el primer intento", llaves[0]!!.isNotBlank())
        assertEquals("el reenvío lleva la misma llave", llaves[0], llaves[1])
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `llegada que el SERVIDOR dice already - Ya estaba asi, con la reserva, y no es un exito que imprima`() = runTest {
        conRed()
        coEvery { api.checkIn("r1", any()) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "already"))

        val e = repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull() as ReservationRepository.AlreadyDoneException

        assertEquals("Ya estaba así: no se cambió nada.", e.message)
        assertEquals(ReservationStatus.CHECKED_IN, e.current?.status)
    }

    @Test
    fun `llegada aplicada, o de un SERVIDOR sin outcome, es exito`() = runTest {
        conRed()
        coEvery { api.checkIn("r1", any()) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied"))
        coEvery { api.checkIn("r2", any()) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = null))

        assertTrue(repo.runAction("r1", ReservationAction.CHECK_IN).isSuccess)
        assertTrue(repo.runAction("r2", ReservationAction.CHECK_IN).isSuccess)
    }

    @Test
    fun `sigue sin respuesta - no sabemos si se guardo, con la reserva releida y sin deducir nada`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.complete("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.COMPLETED))

        val e = repo.runAction("r1", ReservationAction.COMPLETE).exceptionOrNull() as ReservationRepository.UnknownOutcomeException

        assertEquals(
            "Sin conexión: no sabemos si se guardó. Si hace falta, vuelve a tocarlo cuando regrese el internet: no se repite.",
            e.message,
        )
        // Aunque la relectura diga COMPLETED, no se vuelve éxito: puede haberla completado otra persona.
        assertEquals(ReservationStatus.COMPLETED, e.current?.status)
        assertTrue("se reenvió antes de rendirse", testScheduler.currentTime >= 1_000)
        assertTrue("dentro del plazo (≈20 s + la relectura)", testScheduler.currentTime <= 25_000)
    }

    @Test
    fun `sin respuesta y la relectura tampoco contesta - el aviso sale a tiempo, sin reserva`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.noShow("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } coAnswers { awaitCancellation() }

        val e = repo.runAction("r1", ReservationAction.NO_SHOW).exceptionOrNull() as ReservationRepository.UnknownOutcomeException

        assertEquals(null, e.current)
        assertTrue("la relectura tiene su propio tope", testScheduler.currentTime <= 25_000)
    }

    @Test
    fun `volver a tocarlo tras no saber lleva la misma llave - el SERVIDOR repite la primera respuesta`() = runTest {
        conRed(); relojVirtual()
        val llaves = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        repo.runAction("r1", ReservationAction.CHECK_IN)

        coEvery { api.checkIn("r1", captureNullable(llaves)) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied"))
        assertTrue(repo.runAction("r1", ReservationAction.CHECK_IN).isSuccess)

        assertEquals(1, llaves.toSet().size)
    }

    @Test
    fun `un no definitivo del SERVIDOR no se reenvia, se dice tal cual y el siguiente toque es otra llave`() = runTest {
        conRed()
        val no = ReservationApiException(422, "Requiere 60 minutos de anticipación")
        val llaves = mutableListOf<String?>()
        coEvery { api.confirm("r1", captureNullable(llaves)) } returns Result.failure(no)

        assertSame(no, repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull())
        repo.runAction("r1", ReservationAction.CONFIRM)

        assertEquals(2, llaves.size)
        assertNotEquals(llaves[0], llaves[1])
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `el SERVIDOR dice que ya estaba en ese estado - se dice tal cual, sin releer para deducir`() = runTest {
        conRed()
        val no = ReservationApiException(400, "No se puede cambiar de CHECKED_IN a CHECKED_IN")
        coEvery { api.checkIn("r1", any()) } returns Result.failure(no)

        assertSame(no, repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull())
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `un 503 del intermediario, un 2xx ilegible y otro intento en vuelo tambien se reenvian`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.cancel("r1", any(), any()) } returnsMany listOf(
            Result.failure(ReservationApiException(503, "Service Unavailable")),
            Result.failure(kotlinx.serialization.SerializationException("bad json")),
            Result.failure(ReservationApiException(409, "En proceso", code = "IDEMPOTENCY_IN_FLIGHT")),
            Result.success(Unit),
        )

        assertTrue(repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("x")).isSuccess)
        coVerify(exactly = 4) { api.cancel("r1", any(), any()) }
    }

    @Test
    fun `sin red en un reenvio despues de una respuesta dudosa - no sabemos, no es sin red`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.confirm("r1", any()) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.failure(ConnectException("Failed to connect")),
        )
        coEvery { api.releer("r1") } returns Result.failure(ConnectException("Failed to connect"))

        val e = repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull()

        assertTrue("el primero pudo llegar: $e", e is ReservationRepository.UnknownOutcomeException)
    }

    @Test
    fun `cancelar con otro motivo es otro toque - otra llave`() = runTest {
        conRed(); relojVirtual()
        val llaves = mutableListOf<String?>()
        coEvery { api.cancel("r1", any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))

        repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("se enfermó"))
        val primera = llaves.last()
        repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("viaje"))

        assertNotEquals(primera, llaves.last())
    }

    @Test
    fun `cerrar la pantalla no corta los reenvios - el cambio termina de mandarse`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.confirm("r1", any()) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.success(reserva(ReservationStatus.CONFIRMED)),
        )

        val pantalla = launch { repo.runAction("r1", ReservationAction.CONFIRM) }
        advanceTimeBy(500)
        pantalla.cancel()
        advanceUntilIdle()

        coVerify(exactly = 2) { api.confirm("r1", any()) }
    }

    // MARK: - Crear y editar: la llave es del formulario

    @Test
    fun `crear dudoso se reenvia con la llave del formulario y al final no sabemos si se creo`() = runTest {
        conRed(); relojVirtual()
        val llaves = mutableListOf<String?>()
        coEvery { api.create(any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        val cambios = mutableListOf<Unit>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.changes.collect { cambios += it } }

        val r = repo.createReservation(mockk(), "k-form")
        advanceUntilIdle()
        oye.cancel()

        assertEquals(
            "Sin conexión: no sabemos si se creó. Toca «Crear» otra vez cuando regrese el internet: no se duplica.",
            (r.exceptionOrNull() as ReservationRepository.UnknownOutcomeException).message,
        )
        assertTrue(llaves.size >= 2)
        assertTrue(llaves.all { it == "k-form" })
        assertTrue("la agenda vuelve a leer", cambios.isNotEmpty())
        coVerify(exactly = 0) { api.releer(any()) }
    }

    @Test
    fun `la llave del formulario ya se uso con otros datos - aviso, no un error`() = runTest {
        conRed()
        coEvery { api.create(any(), "k-form") } returns Result.failure(
            ReservationApiException(409, "La llave de idempotencia se usó previamente con un cuerpo diferente.", code = "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"),
        )

        val e = repo.createReservation(mockk(), "k-form").exceptionOrNull()

        assertTrue(e is ReservationRepository.LlaveYaUsadaException)
        assertEquals("Ya se había mandado con otros datos: revisa la agenda antes de crearla otra vez.", e!!.message)
    }

    @Test
    fun `editar dudoso dice que no sabemos si se guardo`() = runTest {
        conRed(); relojVirtual()
        coEvery { api.update("r1", any(), "k-edit") } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))

        val r = repo.updateReservation("r1", UpdateReservationRequest(), "k-edit")

        assertTrue(r.exceptionOrNull() is ReservationRepository.UnknownOutcomeException)
    }

    // MARK: - El aviso de una hoja que se cerró

    @Test
    fun `un aviso que dejo una hoja cerrada lo toma la ficha una sola vez`() = runTest {
        repo.dejarAviso("r1", ReservationRepository.Aviso("Sin conexión: no sabemos si se guardó.", sinRed = true))

        assertEquals("Sin conexión: no sabemos si se guardó.", repo.tomarAviso("r1")?.texto)
        assertEquals(null, repo.tomarAviso("r1"))
        assertEquals(null, repo.tomarAviso("r2"))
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

    private fun reserva(
        status: ReservationStatus,
        outcome: String? = null,
    ) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = status, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-11-20T16:00:00.000Z", endsAt = "2026-11-20T17:00:00.000Z",
        duration = 60, createdAt = "2026-11-01T00:00:00.000Z", updatedAt = "2026-11-01T00:00:00.000Z",
        outcome = outcome,
    )
}
