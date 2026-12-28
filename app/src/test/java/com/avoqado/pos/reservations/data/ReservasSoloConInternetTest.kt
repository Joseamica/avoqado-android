package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.UndoCheckInRequest
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * hz:ea4f509b:D6 · dirección B simplificada de la coordinadora (7-dic), dentro de la «A» del founder (las reservas necesitan
 * internet, como Square): nada se reenvía solo, la pantalla no deduce y el SERVIDOR decide.
 *
 * Cada toque lleva su llave (`Idempotency-Key`), guardada ANTES de mandar, y se manda UNA vez con su tope. Si la respuesta es dudosa
 * (se cortó, tiempo agotado, 5xx de un intermediario): «no sabemos si se guardó», con la reserva releída y sin deducir nada. Si la
 * persona vuelve a tocarlo, va con la MISMA llave: el SERVIDOR lo aplica una sola vez y repite la primera respuesta.
 */
class ReservasSoloConInternetTest {

    private val api: ReservationApi = mockk()
    // Estricto: nada escribe en la cola vieja; sólo se lee su cuenta al crear el repositorio.
    private val dao: PendingReservationActionDao = mockk { every { pendingCount() } returns kotlinx.coroutines.flow.flowOf(0) }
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
    fun `la sesion que no se renovo conserva su propio aviso`() = runTest {
        conRed()
        val sesion = SesionSinRenovar("servidor:503")
        coEvery { api.checkIn("r1", any()) } returns Result.failure(sesion)

        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertSame(sesion, r.exceptionOrNull())
        coVerify(exactly = 1) { api.checkIn("r1", any()) }
        coVerify(exactly = 0) { api.releer(any()) }
    }

    // MARK: - Respuesta dudosa: un solo intento, y la pantalla no deduce

    @Test
    fun `respuesta perdida - un solo intento, no sabemos si se guardo, con la reserva releida y sin deducir nada`() = runTest {
        conRed()
        coEvery { api.complete("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.COMPLETED))

        val e = repo.runAction("r1", ReservationAction.COMPLETE).exceptionOrNull() as ReservationRepository.UnknownOutcomeException

        assertEquals("Sin conexión: no sabemos si se guardó. Revisa la reserva.", e.message)
        // Aunque la relectura diga COMPLETED, no se vuelve éxito: puede haberla completado otra persona.
        assertEquals(ReservationStatus.COMPLETED, e.current?.status)
        coVerify(exactly = 1) { api.complete("r1", any()) }
    }

    @Test
    fun `llegada sin saber si se guardo - el aviso dice que hacer si la comanda no salio`() = runTest {
        conRed()
        coEvery { api.checkIn("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))

        val e = repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull() as ReservationRepository.UnknownOutcomeException

        assertEquals(
            "Sin conexión: no sabemos si se guardó. Revisa la reserva. " +
                "Si ya dice «Llegó», puede que su comanda no haya salido: confírmalo con quien la atiende.",
            e.message,
        )
        coVerify(exactly = 1) { api.checkIn("r1", any()) }
    }

    @Test
    fun `un 503 del intermediario, un 2xx ilegible y otro intento en vuelo - no sabemos, sin reenviar`() = runTest {
        conRed()
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        for (dudosa in listOf(
            ReservationApiException(503, "Service Unavailable"),
            kotlinx.serialization.SerializationException("bad json"),
            ReservationApiException(409, "En proceso", code = "IDEMPOTENCY_IN_FLIGHT"),
        )) {
            coEvery { api.cancel("r1", any(), any()) } returns Result.failure(dudosa)
            val e = repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("x")).exceptionOrNull()
            assertTrue("$dudosa: $e", e is ReservationRepository.UnknownOutcomeException)
        }
        coVerify(exactly = 3) { api.cancel("r1", any(), any()) }
    }

    @Test
    fun `Codex A3 7 - una escritura que no contesta (renovando la sesion) se corta a su tope`() = runTest {
        conRed()
        coEvery { api.checkIn("r1", any()) } coAnswers { awaitCancellation() }
        coEvery { api.releer("r1") } coAnswers { awaitCancellation() }

        val e = repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull()

        assertTrue("$e", e is ReservationRepository.UnknownOutcomeException)
        assertEquals(null, (e as ReservationRepository.UnknownOutcomeException).current)
        assertTrue("10 s de la escritura + 5 s de la relectura", testScheduler.currentTime <= 15_000)
    }

    /** El tope de la petición no alcanza a la renovación de la sesión, que trae el suyo. */
    @Test
    fun `una relectura que no contesta (renovando la sesion) se corta a los 5 s`() = runTest {
        coEvery { api.releer("r1") } coAnswers { awaitCancellation() }

        assertTrue(repo.releer("r1").exceptionOrNull() is SocketTimeoutException)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun `Codex A3 8 - no saber si se guardo no manda a recargar las pantallas (la caja no ve sin conexion)`() = runTest {
        conRed()
        coEvery { api.confirm("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))
        val cambios = mutableListOf<Unit>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.changes.collect { cambios += it } }

        repo.runAction("r1", ReservationAction.CONFIRM)
        advanceUntilIdle()
        oye.cancel()

        assertTrue(cambios.isEmpty())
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
    fun `otra accion que el SERVIDOR dice already - Ya estaba asi`() = runTest {
        conRed()
        coEvery { api.confirm("r1", any()) } returns Result.success(reserva(ReservationStatus.CONFIRMED, outcome = "already"))

        val e = repo.runAction("r1", ReservationAction.CONFIRM).exceptionOrNull() as ReservationRepository.AlreadyDoneException

        assertEquals("Ya estaba así: no se cambió nada.", e.message)
    }

    @Test
    fun `llegada aplicada, o de un SERVIDOR sin outcome, es exito`() = runTest {
        conRed()
        coEvery { api.checkIn("r1", any()) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied"))
        coEvery { api.checkIn("r2", any()) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = null))

        assertEquals("applied", repo.runAction("r1", ReservationAction.CHECK_IN).getOrNull()?.outcome)
        assertTrue(repo.runAction("r2", ReservationAction.CHECK_IN).isSuccess)
    }

    @Test
    fun `sin respuesta y la relectura tampoco contesta - el aviso sale a tiempo, sin reserva`() = runTest {
        conRed()
        coEvery { api.noShow("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } coAnswers { awaitCancellation() }

        val e = repo.runAction("r1", ReservationAction.NO_SHOW).exceptionOrNull() as ReservationRepository.UnknownOutcomeException

        assertEquals(null, e.current)
        assertTrue("la relectura tiene su propio tope", testScheduler.currentTime <= 5_000)
    }

    @Test
    fun `volver a tocarlo tras no saber lleva la misma llave - el SERVIDOR repite la primera respuesta y esa si imprime`() = runTest {
        conRed()
        val llaves = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        repo.runAction("r1", ReservationAction.CHECK_IN)

        coEvery { api.checkIn("r1", captureNullable(llaves)) } returns Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied"))
        val r = repo.runAction("r1", ReservationAction.CHECK_IN)

        assertEquals("la primera respuesta se perdió: ésta es la que imprime", "applied", r.getOrNull()?.outcome)
        assertEquals(1, llaves.toSet().size)
    }

    @Test
    fun `Codex A3 2 - dos toques con la misma llave contestan applied los dos - solo uno imprime`() = runTest {
        conRed()
        val suelta = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { api.checkIn("r1", any()) } coAnswers { suelta.await(); Result.success(reserva(ReservationStatus.CHECKED_IN, outcome = "applied")) }

        val a = async { repo.runAction("r1", ReservationAction.CHECK_IN) }
        val b = async { repo.runAction("r1", ReservationAction.CHECK_IN) }
        runCurrent() // los dos esperan su respuesta (sin pasar el tope de 10 s)
        suelta.complete(Unit)

        val salidas = listOf(a.await(), b.await()).map { it.getOrNull()?.outcome }
        assertEquals(listOf("applied", ReservationRepository.REPETIDA), salidas.sortedBy { it })
    }

    @Test
    fun `un no definitivo del SERVIDOR se dice tal cual y el siguiente toque es otra llave`() = runTest {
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
    fun `Codex A3 5 - un 401, 403 o 429 es una respuesta real y se dice tal cual, sin releer`() = runTest {
        conRed()
        for (status in listOf(401, 403, 429)) {
            val no = ReservationApiException(status, "No")
            coEvery { api.noShow("r1", any()) } returns Result.failure(no)
            assertSame(no, repo.runAction("r1", ReservationAction.NO_SHOW).exceptionOrNull())
        }
        coVerify(exactly = 3) { api.noShow("r1", any()) }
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
    fun `cancelar con otro motivo es otro toque - otra llave`() = runTest {
        conRed()
        val llaves = mutableListOf<String?>()
        coEvery { api.cancel("r1", any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))

        repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("se enfermó"))
        val primera = llaves.last()
        repo.runAction("r1", ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel("viaje"))

        assertNotEquals(primera, llaves.last())
    }

    @Test
    fun `cerrar la pantalla no corta el envio - termina y su respuesta llega`() = runTest {
        conRed()
        coEvery { api.confirm("r1", any()) } coAnswers {
            kotlinx.coroutines.delay(3_000)
            Result.success(reserva(ReservationStatus.CONFIRMED))
        }
        val cambios = mutableListOf<Unit>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.changes.collect { cambios += it } }

        val pantalla = launch { repo.runAction("r1", ReservationAction.CONFIRM) }
        advanceTimeBy(500)
        pantalla.cancel()
        advanceUntilIdle()
        oye.cancel()

        coVerify(exactly = 1) { api.confirm("r1", any()) }
        assertTrue("terminó y avisó a las pantallas", cambios.isNotEmpty())
    }

    // MARK: - hz:nube0000:na59c6c6 · «Deshacer llegada»

    private fun deshacer(llegada: String) = ReservationRepository.ActionPayload.UndoCheckIn(llegada, "Ana López (RES-ANA)")

    @Test
    fun `deshacer llegada sin red no se manda y dice para que hace falta internet`() = runTest {
        conRed(false)

        val e = repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).exceptionOrNull()

        assertTrue(e is ReservationRepository.OfflineRequiredException)
        assertEquals("Sin conexión: para deshacer la llegada necesitas internet. Inténtalo cuando regrese.", e!!.message)
        coVerify(exactly = 0) { api.undoCheckIn(any(), any(), any()) }
    }

    @Test
    fun `deshacer llegada espera al gerente - su PIN tarda mas que el tope de una escritura`() = runTest {
        conRed()
        coEvery { api.undoCheckIn("r1", any(), any()) } coAnswers {
            kotlinx.coroutines.delay(110_000) // la ventana del PIN dura hasta 2 min
            Result.success(reserva(ReservationStatus.CONFIRMED, outcome = "applied"))
        }

        assertTrue(repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).isSuccess)
    }

    @Test
    fun `deshacer llegada que nunca contesta tambien tiene su tope`() = runTest {
        conRed()
        coEvery { api.undoCheckIn("r1", any(), any()) } coAnswers { awaitCancellation() }
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CHECKED_IN).copy(checkedInAt = "T1"))

        val e = repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).exceptionOrNull()

        assertEquals("Sin conexión: no sabemos si se guardó. Revisa la reserva.", (e as ReservationRepository.UnknownOutcomeException).message)
        assertEquals(ReservationStatus.CHECKED_IN, e.current?.status)
    }

    private fun llegada(hora: String) = reserva(ReservationStatus.CHECKED_IN).copy(checkedInAt = hora)

    /** Codex r2 #1: con «no sabemos si se guardó», el gerente la vuelve a deshacer y borra la llegada verdadera. */
    @Test
    fun `P1 se pierde la respuesta y al releer ya hay otra llegada - dice que es otra, y si es la misma no lo inventa`() = runTest {
        conRed()
        coEvery { api.undoCheckIn("r1", any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))
        suspend fun alReleer(r: Reservation): Throwable? {
            coEvery { api.releer("r1") } returns Result.success(r)
            return repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).exceptionOrNull()
        }

        val otra = alReleer(llegada("T2")) as ReservationRepository.AvisoConReserva
        assertEquals("Esa llegada ya se deshizo. La de ahora es otra, más nueva: revísala.", otra.message)
        assertEquals("T2", otra.current?.checkedInAt)

        assertTrue("sigue siendo la misma", alReleer(llegada("T1")) is ReservationRepository.UnknownOutcomeException)
        assertTrue("sí se deshizo", alReleer(reserva(ReservationStatus.CONFIRMED)) is ReservationRepository.UnknownOutcomeException)
        assertTrue("se completó", alReleer(llegada("T2").copy(status = ReservationStatus.COMPLETED)) is ReservationRepository.UnknownOutcomeException)
    }

    /** Otra tablet deshizo la llegada en duda: el SERVIDOR lo dice y no marca otra; el toque siguiente ya es otra llegada. */
    @Test
    fun `P1 repetir una llegada que otra tablet deshizo lo dice, y el toque siguiente lleva otra llave`() = runTest {
        conRed()
        val llaves = mutableListOf<String?>()
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))
        coEvery { api.checkIn("r1", captureNullable(llaves)) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.failure(ReservationApiException(409, "Esa llegada ya se deshizo. Si ya llegó, márcala otra vez.", code = "CHECK_IN_ALREADY_UNDONE")),
            Result.success(llegada("T2").copy(outcome = "applied")),
        )

        repo.runAction("r1", ReservationAction.CHECK_IN)
        assertEquals("Esa llegada ya se deshizo. Si ya llegó, márcala otra vez.", repo.runAction("r1", ReservationAction.CHECK_IN).exceptionOrNull()?.message)
        assertEquals("applied", repo.runAction("r1", ReservationAction.CHECK_IN).getOrThrow()?.outcome)

        assertEquals(llaves[0], llaves[1])
        assertNotEquals(llaves[1], llaves[2])
    }

    @Test
    fun `ya la habia deshecho otra persona - Ya estaba asi, con la reserva`() = runTest {
        conRed()
        coEvery { api.undoCheckIn("r1", any(), any()) } returns Result.success(reserva(ReservationStatus.CONFIRMED, outcome = "already"))

        val e = repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).exceptionOrNull() as ReservationRepository.AlreadyDoneException

        assertEquals(ReservationStatus.CONFIRMED, e.current?.status)
    }

    @Test
    fun `P1 llegada sin respuesta, se deshace y vuelve a llegar - la segunda llegada lleva otra llave`() = runTest {
        conRed()
        val llaves = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CHECKED_IN))
        repo.runAction("r1", ReservationAction.CHECK_IN)

        coEvery { api.undoCheckIn("r1", any(), any()) } returns Result.success(reserva(ReservationStatus.CONFIRMED, outcome = "applied"))
        assertTrue(repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).isSuccess)
        repo.runAction("r1", ReservationAction.CHECK_IN)

        assertEquals(2, llaves.size)
        assertNotEquals(llaves[0], llaves[1])
    }

    @Test
    fun `el SERVIDOR recibe la llegada que ensena la pantalla, y el gerente lee de quien es`() = runTest {
        conRed()
        coEvery {
            api.undoCheckIn("r1", UndoCheckInRequest("T1"), "Para deshacer la llegada de Ana López (RES-ANA) y cancelar su cuenta sin cobrar")
        } returns Result.success(reserva(ReservationStatus.CONFIRMED, outcome = "applied"))

        assertTrue(repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer("T1")).isSuccess)
    }

    // MARK: - Crear y editar: la llave es del formulario

    @Test
    fun `crear dudoso - un solo intento con la llave del formulario y no sabemos si se creo`() = runTest {
        conRed()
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
        assertEquals(listOf<String?>("k-form"), llaves)
        assertTrue("sin recargas por el cliente compartido (Codex A3 #8)", cambios.isEmpty())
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
    fun `editar dudoso dice que no sabemos si se guardo, y la lectura se la deja al formulario`() = runTest {
        conRed()
        coEvery { api.update("r1", any(), "k-edit") } returns Result.failure(SocketTimeoutException("timeout"))

        val r = repo.updateReservation("r1", UpdateReservationRequest(), "k-edit")

        assertTrue(r.exceptionOrNull() is ReservationRepository.UnknownOutcomeException)
        coVerify(exactly = 0) { api.releer(any()) }
    }

    // MARK: - El aviso de una hoja que se cerró

    @Test
    fun `un aviso que dejo una hoja cerrada lo toma la ficha una sola vez`() = runTest {
        repo.dejarAviso("r1", ReservationRepository.Aviso("Sin conexión: no sabemos si se guardó.", sinRed = true))

        assertEquals("Sin conexión: no sabemos si se guardó.", repo.tomarAviso("r1")?.texto)
        assertEquals(null, repo.tomarAviso("r1"))
        assertEquals(null, repo.tomarAviso("r2"))
    }

    @Test
    fun `Codex A4 6 - el aviso de una hoja cerrada no manda a recargar las pantallas, sólo avisa a la ficha`() = runTest {
        val cambios = mutableListOf<Unit>()
        val avisos = mutableListOf<String>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.changes.collect { cambios += it } }
        val oyeAvisos = launch(start = CoroutineStart.UNDISPATCHED) { repo.avisosDeHojas.collect { avisos += it } }

        repo.dejarAviso("r1", ReservationRepository.Aviso(ReservationRepository.SIN_SABER_SI_SE_GUARDO, sinRed = true))
        advanceUntilIdle()
        oye.cancel(); oyeAvisos.cancel()

        assertTrue("sin recargas por el cliente compartido", cambios.isEmpty())
        assertEquals(listOf("r1"), avisos)
    }

    // MARK: - Codex A4 #3: tras reagendar, no se celebra algo que contradiga la reserva releída

    private val mover = ReservationRepository.ActionPayload.Reschedule(
        startsAt = "2026-11-21T18:00:00Z",
        endsAt = "2026-11-21T19:00:00Z",
    )

    /** hz:4088e050:D6: otra persona la movió con la hoja abierta; el SERVIDOR no guardó nada. */
    @Test
    fun `reagendar manda el horario que se veia, y si ya no es ese trae la de hoy`() = runTest {
        conRed()
        val visto = mover.copy(expectedStartsAt = "2026-11-20T16:00:00.000Z", expectedEndsAt = "2026-11-20T17:00:00.000Z")
        val texto = "Ya la habían movido: ahora es vie 20 de nov, 10:15 a 11:15."
        coEvery { api.reschedule("r1", any(), any()) } returns
            Result.failure(ReservationApiException(409, texto, code = "APPOINTMENT_TIME_CHANGED", horarioDeHoy = deLas1015))

        val e = repo.runAction("r1", ReservationAction.RESCHEDULE, visto).exceptionOrNull()

        coVerify { api.reschedule("r1", match { it.expectedStartsAt == visto.expectedStartsAt && it.expectedEndsAt == visto.expectedEndsAt }, any()) }
        assertTrue("$e", e is ReservationRepository.YaLaMovieronException)
        assertEquals(texto, e!!.message)
        // Codex r1 #4: sin otra petición, que podía fallar y dejar la ficha con la hora vieja.
        coVerify(exactly = 0) { api.releer(any()) }
        val enPantalla = reserva(ReservationStatus.CONFIRMED)
        val deHoy = (e as ReservationRepository.YaLaMovieronException).comoEsta(enPantalla)
        assertEquals("2026-11-20T16:15:00.000Z" to "2026-11-20T17:45:00.000Z", deHoy?.startsAt to deHoy?.endsAt)
        assertEquals(90, deHoy?.duration) // la ficha la enseña
        assertEquals("de cuándo es: la ficha no lo pone sobre una lectura más nueva", deLas1015.updatedAt, deHoy?.updatedAt)
    }

    private val deLas1015 = HorarioDeHoy("2026-11-20T16:15:00.000Z", "2026-11-20T17:45:00.000Z", updatedAt = "2026-11-19T00:00:00.000Z")

    /** Codex r4 #7: la ficha de atrás lo enseña sin volver a pedirla. */
    @Test
    fun `si ya la movieron, lo oye quien tenga abierta esa reserva`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any(), any()) } returns
            Result.failure(ReservationApiException(409, "Ya la habían movido", code = "APPOINTMENT_TIME_CHANGED", horarioDeHoy = deLas1015))
        val oido = mutableListOf<Pair<String, ReservationRepository.YaLaMovieronException>>()
        val oye = launch(start = CoroutineStart.UNDISPATCHED) { repo.yaLaMovieron.collect { oido += it } }

        repo.runAction("r1", ReservationAction.RESCHEDULE, mover)
        advanceUntilIdle()
        oye.cancel()

        assertEquals("r1", oido.single().first)
        assertEquals(deLas1015.startsAt, oido.single().second.comoEsta(reserva(ReservationStatus.CONFIRMED))?.startsAt)
    }

    /**
     * Codex r4 #3: A la movió y perdió la respuesta, B la regresó y A YA LO VIO: moverla otra vez es otro cambio. Con la llave de antes, el
     * SERVIDOR contestaba el éxito viejo sin moverla. Repetir el mismo intento sí lleva la misma.
     */
    @Test
    fun `repetir la misma decision lleva su llave, y otra decision igual lleva otra`() = runTest {
        conRed()
        val llaves = mutableListOf<String>()
        coEvery { api.reschedule("r1", any(), any()) } answers {
            llaves += thirdArg<String>()
            Result.failure(SocketTimeoutException("timeout"))
        }
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        val visto = mover.copy(expectedStartsAt = "2026-11-20T16:00:00.000Z", intento = "i1")
        var ahora = 0L
        repo.reloj = { ahora }

        repo.runAction("r1", ReservationAction.RESCHEDULE, visto)
        ahora += 30 * 60_000L // la confirmación se quedó abierta: sigue siendo la misma decisión (Codex r5 #1)
        repo.runAction("r1", ReservationAction.RESCHEDULE, visto)
        repo.runAction("r1", ReservationAction.RESCHEDULE, visto.copy(intento = "i2"))

        assertEquals(llaves[0], llaves[1])
        org.junit.Assert.assertNotEquals(llaves[0], llaves[2])
    }

    /** Codex r3 #1: el siguiente toque puede ser de otra persona, y el cupo pudo cambiar: el SERVIDOR vuelve a preguntar si está lleno. */
    @Test
    fun `el Sobre-agendar de un toque no se hereda al siguiente`() = runTest {
        conRed()
        val mandados = mutableListOf<Boolean?>()
        coEvery { api.reschedule("r1", any(), any()) } answers {
            mandados += secondArg<com.avoqado.pos.reservations.data.model.RescheduleRequest>().allowOverCapacity
            Result.failure(SocketTimeoutException("timeout"))
        }
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))

        repo.runAction("r1", ReservationAction.RESCHEDULE, mover.copy(allowOverCapacity = true))
        repo.runAction("r1", ReservationAction.RESCHEDULE, mover)

        assertEquals(listOf(true, null), mandados)
    }

    @Test
    fun `Codex A4 3 - reagendar con exito pero la cita releida esta cancelada - lo dice, sin celebrar`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any(), any()) } returns Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z"))
        val cancelada = reserva(ReservationStatus.CANCELLED, startsAt = "2026-11-21T18:00:00.000Z")
        coEvery { api.releer("r1") } returns Result.success(cancelada)

        val e = repo.runAction("r1", ReservationAction.RESCHEDULE, mover).exceptionOrNull()

        assertTrue("un aviso en gris con la reserva releída: $e", e is ReservationRepository.AvisoConReserva)
        assertEquals("La reserva ya está cancelada.", e!!.message)
        assertSame(cancelada, (e as ReservationRepository.AvisoConReserva).current)
    }

    @Test
    fun `Codex A4 3 - reagendar con exito pero la releida no quedo en el nuevo horario - lo dice`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any(), any()) } returns Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z"))
        coEvery { api.releer("r1") } returns Result.success(reserva(ReservationStatus.CONFIRMED))

        val e = repo.runAction("r1", ReservationAction.RESCHEDULE, mover).exceptionOrNull()

        // Codex r1 #5: igual que el 409, cierra la confirmación, que todavía propone la hora de antes.
        assertTrue(e is ReservationRepository.YaLaMovieronException)
        assertEquals("La reserva no quedó en ese horario: así está ahora.", e!!.message)
    }

    @Test
    fun `Codex A4 3 - reagendar con exito y la releida en el nuevo horario - exito, y sin relectura no se inventa nada`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any(), any()) } returns
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z", endsAt = "2026-11-21T19:00:00.000Z"))
        coEvery { api.releer("r1") } returnsMany listOf(
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z", endsAt = "2026-11-21T19:00:00.000Z")),
            Result.failure(SocketTimeoutException("timeout")),
        )

        assertTrue(repo.runAction("r1", ReservationAction.RESCHEDULE, mover).isSuccess)
        assertTrue("sin poder releer, manda la respuesta del SERVIDOR", repo.runAction("r1", ReservationAction.RESCHEDULE, mover.copy(customMessage = "otra")).isSuccess)
    }

    @Test
    fun `Codex A5 6 - reagendar con exito pero la releida termina a otra hora - lo dice, sin celebrar`() = runTest {
        conRed()
        coEvery { api.reschedule("r1", any(), any()) } returns
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z", endsAt = "2026-11-21T19:00:00.000Z"))
        // Otra persona la dejó de 18:00 a 18:30 mientras se perdía la primera respuesta.
        coEvery { api.releer("r1") } returns
            Result.success(reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z", endsAt = "2026-11-21T18:30:00.000Z"))

        val e = repo.runAction("r1", ReservationAction.RESCHEDULE, mover).exceptionOrNull()

        assertTrue(e is ReservationRepository.AvisoConReserva)
        assertEquals("La reserva no quedó en ese horario: así está ahora.", e!!.message)
    }

    @Test
    fun `Codex A6 2 - cita de duracion fija - el SERVIDOR guarda otro fin y la releida es lo guardado - exito`() = runTest {
        conRed()
        // RECEPCIÓN pidió 18:00–19:00; la duración fija de 30 min la deja 18:00–18:30, y así contesta el SERVIDOR.
        val guardada = reserva(ReservationStatus.CONFIRMED, startsAt = "2026-11-21T18:00:00.000Z", endsAt = "2026-11-21T18:30:00.000Z")
        coEvery { api.reschedule("r1", any(), any()) } returns Result.success(guardada)
        coEvery { api.releer("r1") } returns Result.success(guardada.copy())

        val r = repo.runAction("r1", ReservationAction.RESCHEDULE, mover)

        assertTrue("lo que guardó el SERVIDOR es lo que hay: se celebra, sin aviso de otro horario: ${r.exceptionOrNull()}", r.isSuccess)
    }

    // MARK: - Codex A4 #2: el alta dudosa recuerda su llave por lo que se mandó

    @Test
    fun `Codex A4 2 - el mismo formulario capturado otra vez tras un alta dudosa repite su llave, un solo folio`() = runTest {
        conRed()
        var ahora = 0L
        repo.reloj = { ahora }
        val llaves = mutableListOf<String?>()
        val alta = CreateReservationRequest(guestName = "Ana", partySize = 1, startsAt = "2026-11-21T18:00:00Z", endsAt = "2026-11-21T19:00:00Z", duration = 60)
        coEvery { api.create(any(), captureNullable(llaves)) } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.success(reserva(ReservationStatus.CONFIRMED)),
            Result.success(reserva(ReservationStatus.CONFIRMED)),
            Result.failure(SocketTimeoutException("timeout")),
            Result.success(reserva(ReservationStatus.CONFIRMED)),
        )

        repo.createReservation(alta, "k-primer-formulario")
        // Cerró el formulario y lo capturó igual en otro: la misma llave (el SERVIDOR repite la primera respuesta).
        repo.createReservation(alta.copy(), "k-segundo-formulario")
        // Ya contestó: otra cita igual, después, es otra.
        repo.createReservation(alta, "k-tercer-formulario")
        // Pasados 10 min, el recuerdo de un alta dudosa ya no vale.
        repo.createReservation(alta, "k-cuarto-formulario")
        ahora += 10 * 60_000L
        repo.createReservation(alta, "k-quinto-formulario")

        assertEquals(
            listOf<String?>("k-primer-formulario", "k-primer-formulario", "k-tercer-formulario", "k-cuarto-formulario", "k-quinto-formulario"),
            llaves,
        )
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
        startsAt: String = "2026-11-20T16:00:00.000Z",
        endsAt: String = "2026-11-20T17:00:00.000Z",
    ) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = status, channel = ReservationChannel.DASHBOARD,
        startsAt = startsAt, endsAt = endsAt,
        duration = 60, createdAt = "2026-11-01T00:00:00.000Z", updatedAt = "2026-11-01T00:00:00.000Z",
        outcome = outcome,
    )
}
