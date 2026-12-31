package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * na15bdb8 (tarjeta de la nube, 16-nov, SAMSUNG): «Reagendar reserva» abierta sin red enseñaba en rojo
 * «Failed to connect to /192.168.100.70:3020», el texto crudo del sistema, en inglés. La hoja vive en su propia ruta con
 * su propio ViewModel, que vuelve a pedir la reserva al abrirse.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReagendarSinRedTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun s() { Dispatchers.setMain(dispatcher) }
    @After fun t() { Dispatchers.resetMain() }

    private val yaLaMovieron = MutableSharedFlow<Pair<String, ReservationRepository.YaLaMovieronException>>()

    private fun vm(repo: ReservationRepository) = run {
        io.mockk.every { repo.tomarAviso(any()) } returns null
        io.mockk.every { repo.avisosDeHojas } returns MutableSharedFlow()
        io.mockk.every { repo.yaLaMovieron } returns yaLaMovieron
        io.mockk.every { repo.enLaCaja } returns com.avoqado.pos.reservations.data.ToquesEnLaCaja(guardado = null) { true }
    }.let { ReservationDetailViewModel(
        repository = repo,
        capabilityProvider = { ReservationsCapability(true, true, true, true) },
        secureStorage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns "v"
            every { it.venueTimezone } returns "America/Mexico_City"
        },
        printConfigRepository = mockk(relaxed = true),
        comandaPrinter = mockk(relaxed = true),
        productsRepository = mockk(relaxed = true),
        savedStateHandle = SavedStateHandle(mapOf("reservationId" to "r1")),
        connectivity = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns MutableStateFlow(false)
            every { it.isServerReachable } returns MutableStateFlow(false)
            every { it.isFullyConnected } returns false
        },
        modo = mockk(),
        caja = mockk(),
        equipo = mockk(relaxed = true),
    ) }

    @Test
    fun `sin red al abrir la hoja el aviso va en espanol y nunca el texto crudo del sistema`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns
            Result.failure(java.net.ConnectException("Failed to connect to /192.168.100.70:3020"))

        val v = vm(repo)
        advanceUntilIdle()

        val error = v.state.value.error.orEmpty()
        assertFalse("texto crudo en pantalla: $error", error.contains("Failed to connect"))
        assertEquals(true, error.startsWith("Sin conexión"))
        assertEquals("sin red no es una falla: va neutro", true, v.state.value.errorSinRed)
    }

    private fun cita() = com.avoqado.pos.reservations.data.model.Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = com.avoqado.pos.reservations.data.model.ReservationStatus.CONFIRMED,
        channel = com.avoqado.pos.reservations.data.model.ReservationChannel.DASHBOARD,
        startsAt = "2026-11-20T16:00:00.000Z", endsAt = "2026-11-20T17:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "...",
    )

    private val reagendar = ReservationRepository.ActionPayload.Reschedule(
        startsAt = "2026-11-21T16:00:00Z",
        endsAt = "2026-11-21T17:00:00Z",
    )

    @Test
    fun `D6 B - sin respuesta y sin relectura - no sabemos si se guardo, en gris`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals("Sin conexión: no sabemos si se guardó. Revisa cómo quedó.", v.state.value.error)
        assertEquals(true, v.state.value.errorSinRed)
        assertEquals(null, v.state.value.pendingAction)
    }

    @Test
    fun `D6 A - sin red no se guarda nada y el aviso dice que hace falta internet, en gris`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(
                ReservationRepository.OfflineRequiredException(
                    ReservationRepository.mensajeSinRed(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE),
                ),
            )

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals("Sin conexión: para reagendar necesitas internet. Inténtalo cuando regrese.", v.state.value.error)
        assertEquals(true, v.state.value.errorSinRed)
        assertEquals(cita(), v.state.value.reservation)
        assertEquals(null, v.state.value.justCompletedAction)
    }

    @Test
    fun `un rechazo del servidor sigue en rojo con su texto`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(com.avoqado.pos.reservations.data.ReservationApiException(409, "Ese horario ya está ocupado"))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals("Ese horario ya está ocupado", v.state.value.error)
        assertEquals(false, v.state.value.errorSinRed)
    }

    @Test
    fun `D6 B - sigue sin respuesta - no sabemos si se guardo, con la reserva releida`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        val ahora = cita().copy(status = com.avoqado.pos.reservations.data.model.ReservationStatus.CHECKED_IN)
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO, ahora))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, v.state.value.error)
        assertEquals(true, v.state.value.errorSinRed)
        assertEquals("enseña la reserva releída, no la de antes", ahora, v.state.value.reservation)
    }

    /** hz:4088e050:D6. */
    @Test
    fun `ya la habian movido - lo dice en gris, ensena la de hoy y avisa a la hoja`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        val hoy = cita().copy(startsAt = "2026-11-20T16:15:00.000Z", endsAt = "2026-11-20T17:15:00.000Z", updatedAt = "2026-11-19T00:00:00.000Z")
        val texto = "Ya la habían movido: ahora es vie 20 de nov, 10:15 a 11:15."
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(ReservationRepository.YaLaMovieronException(texto, horarioDeHoy = com.avoqado.pos.reservations.data.HorarioDeHoy(hoy.startsAt, hoy.endsAt, hoy.updatedAt)))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals(texto, v.state.value.error)
        assertEquals(listOf(true, true), listOf(v.state.value.errorSinRed, v.state.value.yaLaMovieron))
        assertEquals(hoy, v.state.value.reservation)

        // El siguiente intento empieza de cero: si vuelve a pasar, la hoja se entera otra vez.
        coEvery { repo.runAction("r1", any(), any()) } returns Result.success(hoy)
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()
        assertEquals(false, v.state.value.yaLaMovieron)
    }

    /** Codex r4 #7: la hoja ya enseñaba las 10:15 y, sin poder releer, la ficha de atrás seguía en las 10:00. */
    @Test
    fun `la ficha de atras tambien ensena el horario de hoy, sin aviso y sin volver a pedirla`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returnsMany listOf(Result.success(cita()), Result.failure(java.net.ConnectException("sin red")))
        val v = vm(repo)
        advanceUntilIdle()
        val de = { hora: String -> ReservationRepository.YaLaMovieronException("Ya la habían movido", horarioDeHoy = com.avoqado.pos.reservations.data.HorarioDeHoy("2026-11-20T$hora:15:00.000Z", "2026-11-20T$hora:45:00.000Z", "2026-11-19T00:00:00.000Z")) }

        yaLaMovieron.emit("otra" to de("20"))
        yaLaMovieron.emit("r1" to de("16"))
        advanceUntilIdle()

        assertEquals("2026-11-20T16:15:00.000Z", v.state.value.reservation?.startsAt)
        assertEquals(null, v.state.value.error)
    }

    @Test
    fun `la sesion que no se renovo conserva su propio texto`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(com.avoqado.pos.core.data.network.SesionSinRenovar("servidor:503"))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals("Sin conexión: no se pudo renovar la sesión.", v.state.value.error)
        assertEquals("el servidor contestó mal: no es falta de red", false, v.state.value.errorSinRed)
    }
}
