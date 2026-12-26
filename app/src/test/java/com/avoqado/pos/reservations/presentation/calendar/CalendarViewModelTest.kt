package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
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
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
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
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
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
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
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
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchCalendar(any(), any(), any(), any()) } returns Result.success(emptyList())
        val storage: SecureStorage = mockk()
        every { storage.venueTimezone } returns "America/Mexico_City"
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

    // MARK: - hz:d4b40380:D7: el calendario dice por qué está vacío

    private val lasReservas: ReservationRepository = mockk()
    private val lasClases: ClassSessionRepository = mockk()
    private val hayServidor = MutableStateFlow(true)
    private val cambios = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()

    private fun calendario(conClases: Boolean = true): CalendarViewModel {
        every { lasReservas.changes } returns cambios
        every { lasClases.changes } returns kotlinx.coroutines.flow.MutableSharedFlow()
        val storage: SecureStorage = mockk(relaxed = true)
        every { storage.venueTimezone } returns "America/Mexico_City"
        every { storage.calendarViewForCurrentVenue } returns null
        every { storage.showClassSessionsForCurrentVenue } returns conClases
        val connectivity: ConnectivityMonitor = mockk(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns hayServidor
        return CalendarViewModel(lasReservas, lasClases, storage, connectivity)
    }

    private fun contestan(reservas: Result<List<Reservation>>, clases: Result<List<ClassSession>> = Result.success(emptyList())) {
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } returns reservas
        coEvery { lasClases.fetchList(any(), any(), any(), any()) } returns clases
    }

    private fun sinPermiso(conPin: Boolean) =
        ReservationApiException(403, "Permission 'reservations:read' required", required = "reservations:read", overridable = conPin)

    /** Una cita de hoy a mediodía, en la zona del negocio (la cuadrícula la busca por día). */
    private fun citaDeHoy(id: String = "r1"): Reservation {
        val zona = ZoneId.of("America/Mexico_City")
        val inicio = com.avoqado.pos.core.util.VenueTimeZone.now(zona.id).toLocalDate().atTime(12, 0).atZone(zona).toInstant()
        return stub(id, ReservationStatus.CONFIRMED).copy(startsAt = inicio.toString(), endsAt = inicio.plusSeconds(3600).toString())
    }

    /** Lo que hace la pantalla mientras está a la vista. */
    private fun kotlinx.coroutines.test.TestScope.aLaVista(vm: CalendarViewModel) =
        backgroundScope.launch { vm.mantenerAlDia() }

    private fun clase(id: String): ClassSession = mockk { every { this@mockk.id } returns id }

    @Test
    fun `sin permiso lo dice, y ofrece el PIN del gerente solo si el negocio lo tiene`() = runTest(dispatcher) {
        contestan(Result.failure(sinPermiso(conPin = true)), Result.failure(IllegalStateException("No tienes permiso para esta acción")))
        val conPin = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_PERMISO_CON_PIN, conPin.state.value.sinLeer)
        assertFalse(conPin.state.value.isLoading)

        contestan(Result.failure(sinPermiso(conPin = false)))
        val sinPin = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_PERMISO, sinPin.state.value.sinLeer)
    }

    @Test
    fun `sin red y un tropiezo del servidor se dicen distinto, y otro 403 no culpa al puesto`() = runTest(dispatcher) {
        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        val sinRed = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, sinRed.state.value.sinLeer)

        contestan(Result.failure(ReservationApiException(500, "x")))
        val tropiezo = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SERVIDOR, tropiezo.state.value.sinLeer)

        contestan(Result.failure(ReservationApiException(403, "HTTP 403: <html>")))
        val intermediario = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SERVIDOR, intermediario.state.value.sinLeer)
    }

    @Test
    fun `un dia leido y sin citas se ve vacio, sin aviso`() = runTest(dispatcher) {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        advanceUntilIdle()
        assertNull(vm.state.value.sinLeer)
    }

    /** El gerente ya puso su PIN y ese día no hay citas: el tic de 30 s (otro 403) no vuelve a tapar lo que ya se leyó. */
    @Test
    fun `lo ya leido no se tapa ni se borra si falla la recarga automatica`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())), Result.success(listOf(clase("c1"))))
        val vm = calendario()
        advanceUntilIdle()

        contestan(Result.failure(sinPermiso(conPin = true)), Result.failure(IllegalStateException("HTTP 403")))
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertNull(vm.state.value.sinLeer)
        assertEquals(1, vm.state.value.reservations.size)
        assertEquals(1, vm.state.value.classSessions.size)
    }

    @Test
    fun `otro dia que no se pudo leer avisa, y al volver al dia leido el aviso se va`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())))
        val vm = calendario()
        advanceUntilIdle()
        val hoy = vm.state.value.selectedDate

        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.setDate(hoy.plusDays(1))
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)

        vm.setDate(hoy)
        advanceUntilIdle()
        assertNull("lo de hoy sigue leído", vm.state.value.sinLeer)
        assertEquals(1, vm.state.value.reservations.size)
    }

    /** De Semana a Día dentro de lo leído no hay nada que avisar; de Día a Semana sí: los otros seis días no se han leído. */
    @Test
    fun `un dia de la semana leida cuenta como leido, y la semana de un dia leido no`() = runTest(dispatcher) {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        vm.setView(CalendarView.WEEK)
        advanceUntilIdle()

        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.setView(CalendarView.DAY)
        advanceUntilIdle()
        assertNull(vm.state.value.sinLeer)

        contestan(Result.success(emptyList()))
        vm.refresh()
        advanceUntilIdle()
        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.setView(CalendarView.WEEK)
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)
    }

    /** Con la red lenta, quitar el aviso mientras se vuelve a pedir enseñaba otra vez la cuadrícula vacía cada 30 s. */
    @Test
    fun `el aviso no parpadea mientras se vuelve a pedir`() = runTest(dispatcher) {
        contestan(Result.failure(sinPermiso(conPin = true)))
        val vm = calendario()
        advanceUntilIdle()

        val enCamino = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } coAnswers { enCamino.await() }
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_PERMISO_CON_PIN, vm.state.value.sinLeer)

        enCamino.complete(Result.success(emptyList()))
        advanceUntilIdle()
        assertNull(vm.state.value.sinLeer)
    }

    @Test
    fun `con las citas leidas y las clases no, se ven las citas y se avisa que faltan las clases`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())), Result.failure(IllegalStateException("HTTP 500")))
        val vm = calendario()
        advanceUntilIdle()
        assertNull("hay citas que enseñar: el aviso no las tapa", vm.state.value.sinLeer)
        assertTrue(vm.state.value.faltanSoloClases)

        contestan(Result.success(emptyList()), Result.failure(IllegalStateException("HTTP 500")))
        val sinCitas = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SERVIDOR, sinCitas.state.value.sinLeer)
        assertFalse("sin nada que enseñar, el aviso va en lugar de la cuadrícula", sinCitas.state.value.faltanSoloClases)
    }

    /** Antes, un tropiezo de las clases en el tic de 30 s las borraba de la pantalla. */
    @Test
    fun `si en la recarga fallan solo las clases, las que ya se veian se quedan`() = runTest(dispatcher) {
        contestan(Result.success(emptyList()), Result.success(listOf(clase("c1"))))
        val vm = calendario()
        advanceUntilIdle()

        contestan(Result.success(listOf(citaDeHoy())), Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertNull(vm.state.value.sinLeer)
        assertEquals("la cita nueva sí entra", 1, vm.state.value.reservations.size)
        assertEquals("la clase no se borra", 1, vm.state.value.classSessions.size)
    }

    /** Las citas de otro día ya no están en memoria: ese día vuelve a contar como no leído. */
    @Test
    fun `si otro dia trae solo sus citas, el dia anterior ya no cuenta como leido`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())))
        val vm = calendario()
        advanceUntilIdle()
        val hoy = vm.state.value.selectedDate

        contestan(Result.success(emptyList()), Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.setDate(hoy.plusDays(1))
        advanceUntilIdle()
        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        vm.setDate(hoy)
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)
    }

    @Test
    fun `al volver la red con el aviso puesto, se pide solo`() = runTest(dispatcher) {
        hayServidor.value = false
        contestan(Result.failure(java.net.UnknownHostException("x")))
        val vm = calendario()
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)

        aLaVista(vm)
        runCurrent()
        contestan(Result.success(listOf(citaDeHoy())))
        hayServidor.value = true
        runCurrent()
        assertNull("sin esperar los 30 s", vm.state.value.sinLeer)
        assertEquals(1, vm.state.value.reservations.size)

        contestan(Result.success(emptyList()))
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals("y luego cada 30 s", 0, vm.state.value.reservations.size)
    }

    /** Con la red puesta y el SERVIDOR sin contestar, no se queda pidiendo sin parar: sólo el tic de 30 s vuelve a pedir. */
    @Test
    fun `sin respuesta del servidor no se vuelve a pedir en bucle`() = runTest(dispatcher) {
        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        calendario()
        advanceUntilIdle()
        coVerify(exactly = 1) { lasReservas.fetchCalendar(any(), any(), any(), any()) }
    }

    /** El PIN del gerente trajo las citas y las clases no; el tic de 30 s vuelve a dar 403 y no las puede tapar. */
    @Test
    fun `las citas que llegaron sin sus clases no se tapan si luego falla todo`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())), Result.failure(IllegalStateException("HTTP 500")))
        val vm = calendario()
        advanceUntilIdle()

        contestan(Result.failure(sinPermiso(conPin = true)), Result.failure(IllegalStateException("HTTP 403")))
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertNull(vm.state.value.sinLeer)
        assertTrue("siguen faltando las clases", vm.state.value.faltanSoloClases)
        assertEquals(1, vm.state.value.reservations.size)
    }

    /** Con el SERVIDOR colgado, el tic de 30 s cortaba la primera lectura justo antes de su plazo: nunca fallaba y nunca avisaba. */
    @Test
    fun `una recarga automatica no corta la lectura en camino, tampoco la de abrir la pantalla`() = runTest(dispatcher) {
        val enCamino = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        contestan(Result.success(emptyList()))
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } coAnswers { enCamino.await() }
        val vm = calendario()
        advanceUntilIdle()
        vm.refresh(background = true)
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()
        coVerify(exactly = 1) { lasReservas.fetchCalendar(any(), any(), any(), any()) }

        hayServidor.value = false
        enCamino.complete(Result.failure(java.net.SocketTimeoutException("timeout")))
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)
        assertFalse(vm.state.value.isLoading)
    }

    /** La respuesta en camino puede ser de antes del cambio (una cita movida): se pide otra al terminar, no 30 s después. */
    @Test
    fun `un cambio con una lectura en camino se vuelve a leer al terminar`() = runTest(dispatcher) {
        val enCamino = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        contestan(Result.success(emptyList()))
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } coAnswers { enCamino.await() }
        val vm = calendario()
        advanceUntilIdle()
        cambios.emit(Unit)
        advanceUntilIdle()

        contestan(Result.success(listOf(citaDeHoy("movida"))))
        enCamino.complete(Result.success(listOf(citaDeHoy("vieja"))))
        advanceUntilIdle()
        assertEquals(listOf("movida"), vm.state.value.reservations.map { it.id })
    }

    /** Quien apagó «Mostrar clases» no tiene por qué enterarse de que las clases fallaron. */
    @Test
    fun `con las clases apagadas, su fallo no se avisa`() = runTest(dispatcher) {
        contestan(Result.success(emptyList()), Result.failure(IllegalStateException("HTTP 500")))
        val vacio = calendario(conClases = false)
        advanceUntilIdle()
        assertNull(vacio.state.value.sinLeer)

        contestan(Result.success(listOf(citaDeHoy())), Result.failure(IllegalStateException("HTTP 500")))
        val conCitas = calendario(conClases = false)
        advanceUntilIdle()
        assertFalse(conCitas.state.value.faltanSoloClases)
    }

    /** hz:d4b40380:D10: tras el PIN del gerente cada tic vuelve a dar 403. Lo leído se queda, y dice desde cuándo no se pone al día. */
    @Test
    fun `lo ya leido que deja de ponerse al dia dice desde cuando, y al ponerse al dia se quita`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())))
        val vm = calendario()
        advanceUntilIdle()
        assertNull("recién leído", vm.state.value.sinActualizarDesde)
        val leido = vm.state.value.leidoDesde
        assertTrue(leido != null)

        contestan(Result.failure(sinPermiso(conPin = true)), Result.failure(IllegalStateException("HTTP 403")))
        repeat(2) { vm.refresh(showLoading = false, background = true); advanceUntilIdle() }
        assertEquals("la hora de la última lectura buena, no la del último intento", leido, vm.state.value.sinActualizarDesde)
        assertNull(vm.state.value.sinLeer)

        vm.setDate(vm.state.value.today.plusDays(20))
        advanceUntilIdle()
        assertNull("ese día nunca se leyó: ahí va el letrero completo", vm.state.value.sinActualizarDesde)
        assertEquals(FalloDelCalendario.SIN_PERMISO_CON_PIN, vm.state.value.sinLeer)

        contestan(Result.success(emptyList()))
        vm.refresh()
        advanceUntilIdle()
        assertNull(vm.state.value.sinActualizarDesde)
    }

    /** El tic se detiene sin red, así que nada falla: al volver, la hora se iba con la franja y la agenda vieja parecía al día. */
    @Test
    fun `al volver la red, la hora se queda hasta que una lectura sale bien`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())))
        val vm = calendario()
        advanceUntilIdle()
        val leido = vm.state.value.leidoDesde

        hayServidor.value = false
        advanceUntilIdle()
        assertEquals("sin red se sigue viendo, con su hora", leido, vm.state.value.leidoDesde)
        hayServidor.value = true
        advanceUntilIdle()
        assertEquals(leido, vm.state.value.sinActualizarDesde)

        vm.refresh(background = true)
        advanceUntilIdle()
        assertNull(vm.state.value.sinActualizarDesde)
    }

    /** Llegaron las citas y no sus clases, y luego falla todo: «faltan las clases» no dice que las citas ya son viejas. */
    @Test
    fun `las citas viejas dicen su hora aunque falten las clases`() = runTest(dispatcher) {
        contestan(Result.success(listOf(citaDeHoy())), Result.failure(IllegalStateException("HTTP 500")))
        val vm = calendario()
        advanceUntilIdle()
        assertNull("las citas acaban de llegar", vm.state.value.sinActualizarDesde)
        val deLasCitas = vm.state.value.citasDe?.hora

        contestan(Result.failure(sinPermiso(conPin = true)), Result.failure(IllegalStateException("HTTP 403")))
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()
        assertTrue(vm.state.value.faltanSoloClases)
        assertEquals(deLasCitas, vm.state.value.sinActualizarDesde)
    }

    @Test
    fun `la hora es la de la lista mas atrasada, y con las clases apagadas solo cuentan las citas`() {
        val nueve = java.time.ZonedDateTime.of(2026, 12, 24, 9, 2, 0, 0, ZoneId.of("America/Mexico_City"))
        val hoy = nueve.toLocalDate()
        val dias = DiasDelCalendario(hoy, hoy)
        val fallanLasClases = CalendarUiState(
            selectedDate = hoy,
            citasDe = LecturaDelCalendario(dias, nueve.plusHours(2)),
            clasesDe = LecturaDelCalendario(dias, nueve),
            falloDeClases = FalloDelCalendario.SERVIDOR,
        )
        assertEquals(nueve, fallanLasClases.sinActualizarDesde)
        assertNull(fallanLasClases.copy(showClassSessions = false).sinActualizarDesde)
        assertNull("esas clases nunca llegaron: ya lo dice su propio aviso", fallanLasClases.copy(clasesDe = null).sinActualizarDesde)

        assertEquals("Sin actualizar desde las 09:02", textoSinActualizar(nueve, hoy))
        assertEquals("Sin actualizar desde el 24 de dic, 09:02", textoSinActualizar(nueve, hoy.plusDays(1)))
    }

    /**
     * Cualquier 500 apaga la conexión de todo el POS y el ping la prende a los 10 s. Si eso contara como «volvió la red», unas clases que
     * siempre dan 500 se pedirían sin fin y la caja se quedaría en «Sin conexión».
     */
    @Test
    fun `un 500 que se repite espera el tic, no se vuelve a pedir en cuanto regresa la senal`() = runTest(dispatcher) {
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } returns Result.success(listOf(citaDeHoy()))
        coEvery { lasClases.fetchList(any(), any(), any(), any()) } coAnswers {
            hayServidor.value = false
            backgroundScope.launch { kotlinx.coroutines.delay(10_000); hayServidor.value = true }
            Result.failure(IllegalStateException("HTTP 500"))
        }
        aLaVista(calendario())
        advanceTimeBy(41_000)
        runCurrent()
        coVerify(exactly = 2) { lasClases.fetchList(any(), any(), any(), any()) }
    }

    /** Un día que sólo tiene clases y dan 500: la señal que baja y sube no cambia el motivo por «Sin conexión». */
    @Test
    fun `el corte no le gana al motivo de las clases`() = runTest(dispatcher) {
        contestan(Result.success(emptyList()), Result.failure(IllegalStateException("HTTP 500")))
        val vm = calendario()
        advanceUntilIdle()
        listOf(false, true).forEach { hay ->
            hayServidor.value = hay
            advanceUntilIdle()
            assertEquals("con la señal en $hay", FalloDelCalendario.SERVIDOR, vm.state.value.sinLeer)
        }
    }

    // MARK: - hz:d4b40380:D12: la tableta amanece con el calendario de ayer

    private val anoche = ZonedDateTime.of(2026, 12, 23, 20, 0, 0, 0, ZoneId.of("America/Mexico_City"))
    private var ahora = anoche

    /** Corre [prueba] con el reloj del negocio en [ahora]. */
    private fun conReloj(prueba: suspend kotlinx.coroutines.test.TestScope.() -> Unit) {
        mockkObject(VenueTimeZone)
        try {
            every { VenueTimeZone.now(any()) } answers { ahora }
            runTest(dispatcher) { prueba() }
        } finally {
            unmockkObject(VenueTimeZone)
        }
    }

    @Test
    fun `quien veia hoy amanece en el dia nuevo, y se leen sus citas`() = conReloj {
        contestan(Result.success(listOf(stub("ayer", ReservationStatus.CONFIRMED))))
        val vm = calendario()
        advanceUntilIdle()
        assertEquals("2026-12-23", vm.state.value.selectedDate.toString())

        ahora = anoche.plusHours(12)
        contestan(Result.success(listOf(stub("hoy", ReservationStatus.CONFIRMED))))
        vm.refresh(background = true) // volver a la pestaña
        advanceUntilIdle()

        assertEquals("2026-12-24", vm.state.value.today.toString())
        assertEquals("2026-12-24", vm.state.value.selectedDate.toString())
        assertEquals(listOf("hoy"), vm.state.value.reservations.map { it.id })
        coVerify(exactly = 1) { lasReservas.fetchCalendar("2026-12-24", "2026-12-24", any(), any()) }
    }

    /** En Semana no se ve qué día está elegido: cuenta que la semana a la vista sea la de hoy. */
    @Test
    fun `en Semana pasa a la semana nueva aunque antes hubiera tocado otro dia`() = conReloj {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        advanceUntilIdle()
        vm.setDate(LocalDate.of(2026, 12, 22))
        vm.setView(CalendarView.WEEK)
        advanceUntilIdle()

        ahora = anoche.plusDays(5)
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertEquals("2026-12-28", vm.state.value.selectedDate.toString())
        coVerify(exactly = 1) { lasReservas.fetchCalendar("2026-12-27", "2027-01-02", any(), any()) }
    }

    @Test
    fun `quien veia otro dia y pasa a Semana al cambiar el dia ve la semana de ese dia`() = conReloj {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        advanceUntilIdle()
        vm.setDate(LocalDate.of(2026, 12, 22))

        ahora = anoche.plusDays(5)
        vm.setView(CalendarView.WEEK)
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertEquals("2026-12-28", vm.state.value.today.toString())
        assertEquals("2026-12-22", vm.state.value.selectedDate.toString())
    }

    @Test
    fun `quien veia otro dia se queda ahi, y solo cambia cual es hoy`() = conReloj {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        advanceUntilIdle()
        vm.setDate(java.time.LocalDate.of(2026, 12, 28))
        advanceUntilIdle()

        ahora = anoche.plusHours(12)
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertEquals("2026-12-24", vm.state.value.today.toString())
        assertEquals("2026-12-28", vm.state.value.selectedDate.toString())
    }

    /** Sin red no hay recargas: el día también tiene que cambiar, y el de hoy no se leyó, así que no parece un día sin citas. */
    @Test
    fun `sin internet tambien cambia el dia, y dice que no se pudo leer`() = conReloj {
        contestan(Result.success(listOf(stub("ayer", ReservationStatus.CONFIRMED))))
        val vm = calendario()
        aLaVista(vm)
        runCurrent()
        hayServidor.value = false
        contestan(Result.failure(java.net.SocketTimeoutException("timeout")))
        runCurrent() // la red se fue antes de medianoche

        ahora = anoche.plusHours(12)
        advanceTimeBy(31_000)
        runCurrent()

        assertEquals("2026-12-24", vm.state.value.selectedDate.toString())
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)
    }

    /** La lectura en camino es de ayer: al terminar se pide la de hoy, y mientras tanto no se ve un día vacío sin más. */
    @Test
    fun `si el dia cambia con una lectura en camino, al terminar se lee el dia nuevo`() = conReloj {
        val deAyer = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        contestan(Result.success(emptyList()))
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } coAnswers { deAyer.await() }
        val vm = calendario()
        advanceUntilIdle()

        ahora = anoche.plusHours(12)
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()
        assertTrue(vm.state.value.isLoading)
        coVerify(exactly = 1) { lasReservas.fetchCalendar(any(), any(), any(), any()) }

        val deHoy = kotlinx.coroutines.CompletableDeferred<Result<List<Reservation>>>()
        coEvery { lasReservas.fetchCalendar(any(), any(), any(), any()) } coAnswers { deHoy.await() }
        deAyer.complete(Result.success(listOf(stub("ayer", ReservationStatus.CONFIRMED))))
        advanceUntilIdle()
        assertTrue("todavía no se sabe qué hay hoy", vm.state.value.isLoading)

        deHoy.complete(Result.success(listOf(stub("hoy", ReservationStatus.CONFIRMED))))
        advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertEquals(listOf("hoy"), vm.state.value.reservations.map { it.id })
    }

    @Test
    fun `quien toca ayer antes de que la pantalla se entere del dia nuevo se queda en ayer`() = conReloj {
        contestan(Result.success(emptyList()))
        val vm = calendario()
        advanceUntilIdle()

        ahora = anoche.plusHours(12)
        vm.setDate(anoche.toLocalDate())
        vm.refresh(showLoading = false, background = true)
        advanceUntilIdle()

        assertEquals("2026-12-24", vm.state.value.today.toString())
        assertEquals("2026-12-23", vm.state.value.selectedDate.toString())
    }

    // MARK: - hz:0e9fdf20:D4: las canceladas, terminadas y «No se presentó» sólo se piden si se van a ver

    @Test
    fun `pide todos los estados solo si alguno se va a ver`() = runTest(dispatcher) {
        val deFabrica = CalendarUiState().visibleStatuses
        val prender = mapOf<String, (CalendarViewModel) -> Unit>(
            "terminadas" to { it.setVisibleStatuses(deFabrica + ReservationStatus.COMPLETED) },
            "no se presentó" to { it.setVisibleStatuses(deFabrica + ReservationStatus.NO_SHOW) },
            "canceladas" to { it.setShowCancelled(true) },
        )
        for ((cual, prende) in prender) {
            contestan(Result.success(emptyList()))
            val pedidas = mutableListOf<Boolean>()
            coEvery { lasReservas.fetchCalendar(any(), any(), any(), any(), capture(pedidas)) } returns Result.success(emptyList())
            val vm = calendario()
            advanceUntilIdle()
            prende(vm)
            vm.setView(CalendarView.WEEK)
            advanceUntilIdle()
            vm.refresh(showLoading = false, background = true)
            advanceUntilIdle()
            assertEquals(cual, listOf(false, true, true), pedidas)

            vm.setVisibleStatuses(setOf(ReservationStatus.PENDING))
            vm.setShowCancelled(false)
            vm.setView(CalendarView.DAY)
            advanceUntilIdle()
            assertEquals(cual, listOf(false, true, true, false), pedidas)
        }
    }

    /** Lo leído no las traía: la cuadrícula vacía diría que no hay ninguna. */
    @Test
    fun `P1 al prender un estado que no se habia leido, si falla y no hay ninguna cita que ver, lo dice`() = runTest(dispatcher) {
        fun contesta(reservas: Result<List<Reservation>>) {
            coEvery { lasReservas.fetchCalendar(any(), any(), any(), any(), any()) } returns reservas
        }
        val noVino = setOf(ReservationStatus.NO_SHOW)
        val sinRed = Result.failure<List<Reservation>>(java.net.SocketTimeoutException("timeout"))
        contestan(Result.success(listOf(citaDeHoy())))
        val vm = calendario()
        advanceUntilIdle()
        contesta(sinRed)

        vm.setVisibleStatuses(noVino)
        vm.setView(CalendarView.DAY)
        advanceUntilIdle()
        assertEquals(FalloDelCalendario.SIN_RED, vm.state.value.sinLeer)

        vm.setVisibleStatuses(noVino + ReservationStatus.CONFIRMED)
        assertNull("con una cita a la vista se queda la cuadrícula", vm.state.value.sinLeer)
        assertNotNull(vm.state.value.sinActualizarDesde)

        // Ya leídas con todos los estados y no hay ninguna: eso sí se sabe, aunque la recarga falle.
        contesta(Result.success(listOf(citaDeHoy())))
        vm.refresh()
        advanceUntilIdle()
        contesta(sinRed)
        vm.setVisibleStatuses(noVino)
        vm.refresh()
        advanceUntilIdle()
        assertNull(vm.state.value.sinLeer)
        assertNotNull(vm.state.value.sinActualizarDesde)
    }
}
