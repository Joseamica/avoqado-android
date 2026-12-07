package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import com.avoqado.pos.reservations.domain.ReservationAction
import io.mockk.coVerify

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    @Before fun s() { Dispatchers.setMain(dispatcher) }
    @After fun t() { Dispatchers.resetMain() }

    private fun stub(id: String, status: ReservationStatus) = Reservation(
        id = id, venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = status, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T10:00:00.000Z", endsAt = "2026-04-29T11:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "..."
    )

    @Test
    fun `initial fetch covers selected day`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.pendingActionsCount(any()) } returns kotlinx.coroutines.flow.flowOf(0)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.venueId } returns "v"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns false
        coEvery { repo.fetchCalendar(any(), any(), any(), any()) } returns Result.success(listOf(stub("r1", ReservationStatus.CONFIRMED)))

        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        // v2.3.2 added classSessionRepository to the VM constructor; this test was never updated.
        val classRepo: ClassSessionRepository = mockk(relaxed = true)
        every { classRepo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        coEvery { classRepo.fetchList(any(), any(), any(), any()) } returns Result.success(emptyList())
        val vm = CalendarViewModel(repo, classRepo, storage, connectivity)
        advanceUntilIdle()

        assertEquals(1, vm.state.value.reservations.size)
        assertEquals(false, vm.state.value.isLoading)
    }

    @Test
    fun `setDate triggers re-fetch`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.pendingActionsCount(any()) } returns kotlinx.coroutines.flow.flowOf(0)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.venueId } returns "v"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns false
        coEvery { repo.fetchCalendar(any(), any(), any(), any()) } returnsMany listOf(
            Result.success(emptyList()),
            Result.success(listOf(stub("r1", ReservationStatus.PENDING))),
        )

        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        val classRepo: ClassSessionRepository = mockk(relaxed = true)
        every { classRepo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        coEvery { classRepo.fetchList(any(), any(), any(), any()) } returns Result.success(emptyList())
        val vm = CalendarViewModel(repo, classRepo, storage, connectivity)
        advanceUntilIdle()
        vm.setDate(LocalDate.now().plusDays(1))
        advanceUntilIdle()

        assertEquals(1, vm.state.value.reservations.size)
    }

    /** D26: reservas y clases de UNA carga viajan con la misma marca (UN PIN de gerente); la siguiente carga, con otra. */
    @Test
    fun `reservas y clases de una carga llevan la misma marca de rafaga y la siguiente carga otra`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.pendingActionsCount(any()) } returns kotlinx.coroutines.flow.flowOf(0)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.venueId } returns "v"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns false
        val marcasReservas = mutableListOf<String?>()
        val marcasClases = mutableListOf<String?>()
        coEvery { repo.fetchCalendar(any(), any(), any(), captureNullable(marcasReservas)) } returns Result.success(emptyList())
        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        val classRepo: ClassSessionRepository = mockk(relaxed = true)
        every { classRepo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        coEvery { classRepo.fetchList(any(), any(), any(), captureNullable(marcasClases)) } returns Result.success(emptyList())

        val vm = CalendarViewModel(repo, classRepo, storage, connectivity)
        advanceUntilIdle()
        vm.setDate(LocalDate.now().plusDays(1))
        advanceUntilIdle()

        assertEquals(2, marcasReservas.size)
        assertEquals(2, marcasClases.size)
        assertTrue(marcasReservas.all { !it.isNullOrBlank() })
        assertEquals("misma carga, misma marca", marcasReservas, marcasClases)
        assertNotEquals("otra carga, otra marca", marcasReservas[0], marcasReservas[1])
    }

    /**
     * D26 (Codex código r4): con el PIN de gerente abierto para una carga que pidió la persona, el tic automático de 30 s
     * no la cancela (si la cancelara, el teclado quedaría para una carga que ya nadie mostraría).
     */
    @Test
    fun `una recarga automatica no reemplaza la carga que pidio la persona`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.pendingActionsCount(any()) } returns kotlinx.coroutines.flow.flowOf(0)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.venueId } returns "v"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns false
        val gerente = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        var llamadas = 0
        coEvery { repo.fetchCalendar(any(), any(), any(), any()) } coAnswers {
            llamadas++
            if (llamadas == 2) gerente.await() else Result.success(emptyList())
        }
        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        val classRepo: ClassSessionRepository = mockk(relaxed = true)
        every { classRepo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        coEvery { classRepo.fetchList(any(), any(), any(), any()) } returns Result.success(emptyList())

        val vm = CalendarViewModel(repo, classRepo, storage, connectivity)
        advanceUntilIdle()
        vm.setDate(LocalDate.now().plusDays(1)) // la pide la persona: se queda esperando al gerente
        advanceUntilIdle()
        vm.refresh(showLoading = false, background = true) // el tic de 30 s
        advanceUntilIdle()
        assertEquals("el tic no lanzó otra carga", 2, llamadas)

        gerente.complete(Result.success(listOf(stub("r1", ReservationStatus.CONFIRMED))))
        advanceUntilIdle()
        assertEquals("la carga de la persona llegó y se ve", 1, vm.state.value.reservations.size)

        vm.refresh(showLoading = false, background = true) // ya terminó: el siguiente tic sí recarga
        advanceUntilIdle()
        assertEquals(3, llamadas)
    }

    @Test
    fun `drag reschedule over capacity retries only after operator consent`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.pendingActionsCount(any()) } returns kotlinx.coroutines.flow.flowOf(0)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchCalendar(any(), any(), any(), any()) } returns Result.success(emptyList())
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.venueId } returns "v"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns false
        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        val classRepo: ClassSessionRepository = mockk(relaxed = true)
        every { classRepo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        coEvery { classRepo.fetchList(any(), any(), any(), any()) } returns Result.success(emptyList())
        val starts = ZonedDateTime.of(2026, 4, 30, 15, 0, 0, 0, ZoneId.of("America/Mexico_City"))
        val ends = starts.plusHours(1)
        coEvery {
            repo.runAction("r1", ReservationAction.RESCHEDULE, match {
                it is ReservationRepository.ActionPayload.Reschedule && it.allowOverCapacity != true
            })
        } returns Result.failure(
            ReservationApiException(409, "El horario está lleno", "OVER_CAPACITY_CONFIRMATION_REQUIRED", "2 de 1"),
        )
        coEvery {
            repo.runAction("r1", ReservationAction.RESCHEDULE, match {
                it is ReservationRepository.ActionPayload.Reschedule && it.allowOverCapacity == true
            })
        } returns Result.success(stub("r1", ReservationStatus.CONFIRMED))

        val vm = CalendarViewModel(repo, classRepo, storage, connectivity)
        advanceUntilIdle()
        var finalSuccess: Boolean? = null
        vm.reschedule("r1", starts, ends, null, null) { success, _ -> finalSuccess = success }
        advanceUntilIdle()

        assertNotNull(vm.rescheduleOverCapacityConfirmation.value)
        assertNull(finalSuccess)

        vm.confirmRescheduleOverCapacity()
        advanceUntilIdle()

        assertEquals(true, finalSuccess)
        assertNull(vm.rescheduleOverCapacityConfirmation.value)
        coVerify(exactly = 1) {
            repo.runAction("r1", ReservationAction.RESCHEDULE, match {
                it is ReservationRepository.ActionPayload.Reschedule && it.allowOverCapacity == true
            })
        }
    }
}
