package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.util.VenueTimeZone
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.RescheduleNotificationChannel
import com.avoqado.pos.reservations.domain.ReservationAction
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val repository: ReservationRepository,
    private val classSessionRepository: ClassSessionRepository,
    private val secureStorage: SecureStorage,
    private val connectivityMonitor: ConnectivityMonitor,
) : ViewModel() {

    val cosa: String get() = com.avoqado.pos.reservations.domain.cosaQueSeReserva(secureStorage.venueType)

    private val zone: ZoneId get() = ZoneId.of(secureStorage.venueTimezone ?: "America/Mexico_City")
    val venueZoneId: ZoneId get() = zone

    private val initialView: CalendarView = secureStorage.calendarViewForCurrentVenue
        ?.let { runCatching { CalendarView.valueOf(it) }.getOrNull() }
        ?: CalendarView.DAY

    private val _state = MutableStateFlow(
        CalendarUiState(
            today = VenueTimeZone.now(zone.id).toLocalDate(),
            selectedDate = VenueTimeZone.now(zone.id).toLocalDate(),
            view = initialView,
            showClassSessions = secureStorage.showClassSessionsForCurrentVenue,
        ),
    )
    val state: StateFlow<CalendarUiState> = _state.asStateFlow()

    val isOnline: StateFlow<Boolean> = combine(
        connectivityMonitor.isConnected,
        connectivityMonitor.isServerReachable,
    ) { connected, serverReachable -> connected && serverReachable }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = true,
        )

    private var fetchJob: Job? = null

    /** Algo cambió con una lectura en camino: su respuesta puede ser de antes del cambio, así que al terminar se lee otra vez. */
    private var otraLectura = false

    init {
        // Nadie pidió esta carga: la pantalla se abrió sola. Su 403 se dice en
        // el calendario (`state.sinLeer`), nunca como modal encima de otra pantalla.
        fetch(background = true)
        // Refetch whenever a reservation mutation happens elsewhere (cancel, reschedule, edit,
        // create, state transition) so the calendar stays in sync without depending on
        // ON_RESUME, which doesn't fire when nested sheets close on top of this screen.
        viewModelScope.launch {
            merge(repository.changes, classSessionRepository.changes)
                .collect { if (fetchJob?.isActive == true) otraLectura = true else fetch(showLoading = false, background = true) }
        }
        viewModelScope.launch { isOnline.drop(1).collect { _state.update { it.copy(huboCorte = true) } } }
    }

    /**
     * Mientras la pantalla está a la vista: pide al abrirla o volver a ella, en cuanto vuelve la red y cada 30 s. Nadie lo tocó: si el
     * server dice 403 se dice en la pantalla, pero jamás salta un modal sobre el mesero.
     */
    suspend fun mantenerAlDia() {
        refresh(background = true)
        isOnline.collectLatest { hayRed ->
            while (!hayRed) { // sin red no hay recargas, pero el día sí cambia
                revisarElDia()
                delay(30_000)
            }
            // Un 500 también apaga y prende `isOnline` (como en «Pedidos»): pedir en el acto lo repetiría sin fin. Ése espera el tic.
            val contestoMal = _state.value.run { FalloDelCalendario.SERVIDOR in listOf(falloDeCitas, falloDeClases) }
            if (!contestoMal) refresh(background = true)
            while (true) {
                delay(30_000)
                refresh(showLoading = false, background = true)
            }
        }
    }

    private fun revisarElDia() {
        if (pasarAlDiaNuevo()) fetch(showLoading = false, background = true)
    }

    /**
     * hz:d4b40380:D12: el calendario sigue vivo al cambiar de pestaña y toda la noche, y «hoy» se calculaba una sola vez: en la mañana
     * enseñaba las citas de ayer como las de hoy. Quien veía hoy (en Semana, la semana de hoy) pasa al día nuevo; quien veía otra fecha se queda en ella.
     * Contesta si cambió el día que se ve.
     */
    private fun pasarAlDiaNuevo(): Boolean {
        val hoy = VenueTimeZone.now(zone.id).toLocalDate()
        val s = _state.value
        if (hoy == s.today) return false
        if (DiasDelCalendario(s.today, s.today) !in s.diasEnPantalla) {
            _state.update { it.copy(today = hoy) }
            return false
        }
        // Todavía no se sabe qué hay en el día nuevo: «cargando», no un día sin citas. Si va una lectura en camino, es de ayer.
        _state.update { it.copy(today = hoy, selectedDate = hoy, isLoading = true) }
        if (fetchJob?.isActive == true) otraLectura = true
        return true
    }

    fun setDate(date: LocalDate) {
        pasarAlDiaNuevo() // antes de mover la fecha: quien toca «ayer» se queda en ayer
        _state.update { it.copy(selectedDate = date) }
        fetch()
    }

    fun setView(view: CalendarView) {
        pasarAlDiaNuevo() // antes de cambiar lo que se ve: decide con lo que la persona estaba viendo
        _state.update { it.copy(view = view) }
        secureStorage.calendarViewForCurrentVenue = view.name
        fetch()
    }

    fun setVisibleStatuses(statuses: Set<ReservationStatus>) {
        _state.update { it.copy(visibleStatuses = statuses) }
    }

    fun setShowCancelled(show: Boolean) {
        _state.update { it.copy(showCancelled = show) }
    }

    fun setShowClassSessions(show: Boolean) {
        _state.update { it.copy(showClassSessions = show) }
        secureStorage.showClassSessionsForCurrentVenue = show
    }

    /**
     * @param background la recarga corre SOLA ([mantenerAlDia]: al volver a la
     * pestaña, al volver la red y cada 30 s). El botón de recargar de la barra la deja en `false`:
     * ése sí es un toque, y su "no" tiene que verse.
     */
    fun refresh(showLoading: Boolean = true, background: Boolean = false) {
        pasarAlDiaNuevo()
        fetch(showLoading = showLoading, background = background)
    }

    private val _rescheduleSubmitting = MutableStateFlow(false)
    val rescheduleSubmitting: StateFlow<Boolean> = _rescheduleSubmitting.asStateFlow()

    private val _rescheduleOverCapacityConfirmation = MutableStateFlow<String?>(null)
    val rescheduleOverCapacityConfirmation: StateFlow<String?> =
        _rescheduleOverCapacityConfirmation.asStateFlow()

    private data class PendingRescheduleRetry(
        val vista: Reservation,
        val newStarts: ZonedDateTime,
        val newEnds: ZonedDateTime,
        val channel: RescheduleNotificationChannel?,
        val customMessage: String?,
        val onResult: (Boolean, Throwable?) -> Unit,
    )

    private var pendingRescheduleRetry: PendingRescheduleRetry? = null

    fun reschedule(
        /** Como se veía al arrastrarla: si alguien ya le cambió el horario, el SERVIDOR no guarda (hz:4088e050:D6). */
        vista: Reservation,
        newStarts: ZonedDateTime,
        newEnds: ZonedDateTime,
        channel: RescheduleNotificationChannel?,
        customMessage: String?,
        /** El error tal cual (D6 · B): la pantalla decide si es un aviso en gris o un rechazo. */
        onResult: (Boolean, Throwable?) -> Unit,
    ) {
        performReschedule(
            PendingRescheduleRetry(
                vista,
                newStarts,
                newEnds,
                channel,
                customMessage,
                onResult,
            ),
            allowOverCapacity = false,
        )
    }

    private fun performReschedule(request: PendingRescheduleRetry, allowOverCapacity: Boolean) {
        _rescheduleSubmitting.value = true
        viewModelScope.launch {
            val result = repository.runAction(
                reservationId = request.vista.id,
                action = ReservationAction.RESCHEDULE,
                payload = ReservationRepository.ActionPayload.Reschedule(
                    startsAt = request.newStarts.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ISO_INSTANT),
                    endsAt = request.newEnds.withZoneSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ISO_INSTANT),
                    notificationChannel = request.channel,
                    customMessage = request.customMessage,
                    allowOverCapacity = true.takeIf { allowOverCapacity },
                    expectedStartsAt = request.vista.startsAt,
                    expectedEndsAt = request.vista.endsAt,
                ),
            )
            _rescheduleSubmitting.value = false
            val apiError = result.exceptionOrNull() as? ReservationApiException
            if (!allowOverCapacity && apiError?.code == "OVER_CAPACITY_CONFIRMATION_REQUIRED") {
                pendingRescheduleRetry = request
                _rescheduleOverCapacityConfirmation.value = buildString {
                    append(apiError.message)
                    apiError.preview?.let { append("\nOcupación: $it.") }
                }
                return@launch
            }
            pendingRescheduleRetry = null
            _rescheduleOverCapacityConfirmation.value = null
            // hz:4088e050:D6: su lugar de hoy vino en el mismo «no»: se enseña aunque la relectura del calendario falle.
            (result.exceptionOrNull() as? ReservationRepository.YaLaMovieronException)?.let { e ->
                _state.update { s ->
                    s.copy(reservations = s.reservations.map { if (it.id == request.vista.id) e.comoEsta(it) ?: it else it })
                }
            }
            request.onResult(result.isSuccess, result.exceptionOrNull())
        }
    }

    fun confirmRescheduleOverCapacity() {
        val request = pendingRescheduleRetry ?: return
        _rescheduleOverCapacityConfirmation.value = null
        performReschedule(request, allowOverCapacity = true)
    }

    fun dismissRescheduleOverCapacity() {
        pendingRescheduleRetry = null
        _rescheduleOverCapacityConfirmation.value = null
    }

    private fun fetch(showLoading: Boolean = true, background: Boolean = false) {
        // D26 (Codex código r4): una recarga AUTOMÁTICA (el tic de 30 s, volver a la pestaña) no reemplaza la lectura que va en
        // camino. Si la pidió la persona, puede estar esperando el PIN del gerente, y cancelarla dejaba el teclado para una carga
        // que ya nadie iba a mostrar. Si es automática, con el SERVIDOR colgado el tic la cortaba justo antes de su plazo (30 s):
        // nunca fallaba, y la pantalla se quedaba en blanco sin decir nada.
        if (background && fetchJob?.isActive == true) return
        val dias = _state.value.diasEnPantalla
        // El aviso de la carga anterior se queda hasta saber cómo salió ésta: quitarlo antes enseñaba la cuadrícula vacía cada 30 s.
        if (showLoading) _state.update { it.copy(isLoading = true) }
        fetchJob?.cancel()
        otraLectura = false
        fetchJob = viewModelScope.launch {
            val fromString = dias.desde.format(DateTimeFormatter.ISO_LOCAL_DATE)
            val toString = dias.hasta.format(DateTimeFormatter.ISO_LOCAL_DATE)
            // D26: reservas y clases piden «ver reservas»; con la misma marca, sin el permiso sale UN PIN de gerente.
            val rafaga = java.util.UUID.randomUUID().toString()
            val reservationsDeferred = async {
                repository.fetchCalendar(fromString, toString, background = background, rafaga = rafaga)
            }
            val classSessionsDeferred = async {
                classSessionRepository.fetchList(fromString, toString, background = background, rafaga = rafaga)
            }
            val r = reservationsDeferred.await()
            val classResult = classSessionsDeferred.await()
            // Ya no va en camino: lo que se dispare con el estado nuevo (la red que volvió) sí puede pedir otra.
            fetchJob = null
            val lectura = LecturaDelCalendario(dias, VenueTimeZone.now(zone.id))
            // Cada lista entra por su cuenta: la que falla deja lo que ya se veía.
            _state.update {
                it.copy(
                    isLoading = it.diasEnPantalla != dias, // el día cambió con esta lectura en camino: falta la del nuevo
                    reservations = r.getOrDefault(it.reservations),
                    citasDe = if (r.isSuccess) lectura else it.citasDe,
                    classSessions = classResult.getOrDefault(it.classSessions),
                    clasesDe = if (classResult.isSuccess) lectura else it.clasesDe,
                    falloDeCitas = r.exceptionOrNull()?.let(FalloDelCalendario::de),
                    falloDeClases = classResult.exceptionOrNull()?.let(FalloDelCalendario::de),
                    huboCorte = false,
                )
            }
            if (otraLectura) fetch(showLoading = false, background = true)
        }
    }

    val visibleReservations: List<Reservation>
        get() {
            val s = _state.value
            return s.reservations.filter {
                it.classSessionId == null &&
                    ((it.status in s.visibleStatuses) || (s.showCancelled && it.status == ReservationStatus.CANCELLED))
            }
        }

    val visibleClassSessions: List<com.avoqado.pos.reservations.data.model.ClassSession>
        get() {
            val s = _state.value
            return if (s.showClassSessions) s.classSessions else emptyList()
        }
}
