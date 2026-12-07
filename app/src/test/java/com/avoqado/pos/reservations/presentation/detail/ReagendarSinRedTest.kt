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

    private fun vm(repo: ReservationRepository) = ReservationDetailViewModel(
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
    )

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
    fun `la red se corta a media peticion - se pide revisar la cita y no se dice error crudo`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(java.net.SocketException("Connection reset"))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals(ReservationDetailViewModel.TEXTO_SIN_CONFIRMAR, v.state.value.error)
        assertEquals(true, v.state.value.errorSinRed)
        assertEquals(null, v.state.value.queuedMessage)
    }

    @Test
    fun `P1 sin red reagendar no se guarda y dice en neutro que necesita internet`() = runTest(dispatcher) {
        // hz:ea4f509b:D6 (7-dic): reagendar va con internet, como editar. Antes se guardaba y salía después contra un horario
        // que ya pudo ocuparse.
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(ReservationRepository.OfflineRequiredException(ReservationRepository.SIN_RED_EDITAR_O_CREAR))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals(ReservationRepository.SIN_RED_EDITAR_O_CREAR, v.state.value.error)
        assertEquals("sin red no es una falla: va neutro", true, v.state.value.errorSinRed)
        assertEquals(null, v.state.value.queuedMessage)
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
    fun `una respuesta cortada a la mitad tambien pide revisar la cita`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns MutableSharedFlow()
        coEvery { repo.fetchOne("r1", any()) } returns Result.success(cita())
        coEvery { repo.runAction("r1", com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar) } returns
            Result.failure(java.net.ProtocolException("unexpected end of stream"))

        val v = vm(repo)
        advanceUntilIdle()
        v.runAction(com.avoqado.pos.reservations.domain.ReservationAction.RESCHEDULE, reagendar)
        advanceUntilIdle()

        assertEquals(ReservationDetailViewModel.TEXTO_SIN_CONFIRMAR, v.state.value.error)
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
