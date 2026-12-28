package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.util.VenueTimeZone
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.domain.horaPropuesta
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.reservations.presentation.components.ActionSheetCenter
import com.avoqado.pos.reservations.presentation.components.ActionSheetItem
import com.avoqado.pos.reservations.presentation.detail.RescheduleConfirmSheet
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarTabHost(
    onOpenReservation: (String) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onCreateReservation: (LocalDate, LocalTime, Boolean) -> Unit = { _, _, _ -> },
    onCreateClassSession: (LocalDate, LocalTime) -> Unit = { _, _ -> },
    onOpenClassSession: (String) -> Unit = {},
    viewModel: CalendarViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val venueZone = remember(viewModel) { viewModel.venueZoneId }
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()

    var pendingSlot by remember { mutableStateOf<Pair<LocalDate, LocalTime>?>(null) }
    var showSheetForNow by remember { mutableStateOf(false) }
    var pendingReschedule by remember {
        mutableStateOf<Triple<Reservation, ZonedDateTime, ZonedDateTime>?>(null)
    }
    var rescheduleSuccessLabel by remember { mutableStateOf<String?>(null) }
    // D6 · B (Codex A2 #6): si reagendar falla, la confirmación se queda abierta (con su canal y su mensaje) y el aviso adentro.
    var rescheduleAviso by remember { mutableStateOf<String?>(null) }
    var rescheduleAvisoSinRed by remember { mutableStateOf(false) }
    val rescheduleSubmitting by viewModel.rescheduleSubmitting.collectAsStateWithLifecycle()
    val rescheduleOverCapacityConfirmation by
        viewModel.rescheduleOverCapacityConfirmation.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.mantenerAlDia() }
    }

    fun openSheetAtSlot(date: LocalDate, time: LocalTime) {
        pendingSlot = date to time
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        state.selectedDate.format(
                            DateTimeFormatter.ofPattern("MMMM yyyy", Locale("es"))
                        ).replaceFirstChar { it.uppercase() },
                    )
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.refresh() },
                        enabled = !state.isLoading,
                    ) {
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, "Actualizar")
                        }
                    }
                    IconButton(onClick = { showSheetForNow = true }) {
                        Icon(Icons.Filled.Add, "Crear")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.MoreHoriz, "Ajustes")
                    }
                },
                windowInsets = WindowInsets(0),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!isOnline) {
                // D6 · A: sin red es un estado normal, no un error: gris, y sin «acciones pendientes» (ya no hay cola).
                Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                    Text(
                        text = "Sin conexión" + state.leidoDesde?.let {
                            " · " + textoSinActualizar(it, VenueTimeZone.now(venueZone.id).toLocalDate()).replaceFirstChar(Char::lowercase)
                        }.orEmpty(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            val openReschedule: (Reservation, ZonedDateTime, ZonedDateTime) -> Unit = { r, s, e ->
                pendingReschedule = Triple(r, s, e)
            }
            val avisos = listOfNotNull(
                "No se pudieron cargar las clases.".takeIf { state.faltanSoloClases },
                state.sinActualizarDesde?.takeIf { isOnline }?.let {
                    textoSinActualizar(it, VenueTimeZone.now(venueZone.id).toLocalDate())
                },
            )
            if (avisos.isNotEmpty()) {
                AvisoSobreElCalendario(
                    texto = avisos.joinToString(" "),
                    boton = if (state.faltanSoloClases) "Reintentar" else "Actualizar",
                    cargando = state.isLoading,
                    onReintentar = { viewModel.refresh() },
                )
            }
            when (state.view) {
                CalendarView.DAY -> CalendarDayView(
                    state = state,
                    venueZone = venueZone,
                    onSelectDate = viewModel::setDate,
                    onReservationClick = { onOpenReservation(it.id) },
                    onClassSessionClick = { onOpenClassSession(it.id) },
                    onSlotTap = ::openSheetAtSlot,
                    onReservationReschedule = openReschedule,
                    onReintentar = { viewModel.refresh() },
                )
                CalendarView.WEEK -> CalendarWeekView(
                    state = state,
                    venueZone = venueZone,
                    onSelectDate = viewModel::setDate,
                    onReservationClick = { onOpenReservation(it.id) },
                    onClassSessionClick = { onOpenClassSession(it.id) },
                    onSlotTap = ::openSheetAtSlot,
                    onReservationReschedule = openReschedule,
                    onReintentar = { viewModel.refresh() },
                )
            }
        }
    }

    pendingReschedule?.let { (reservation, newStarts, newEnds) ->
        val intento = remember { UUID.randomUUID().toString() }
        RescheduleConfirmSheet(
            reservation = reservation,
            cosa = viewModel.cosa,
            newStarts = newStarts,
            newEnds = newEnds,
            venueZone = venueZone,
            isSubmitting = rescheduleSubmitting,
            aviso = rescheduleAviso,
            avisoSinRed = rescheduleAvisoSinRed,
            sePuede = ReservationStateMachine.canExecute(reservation.status, ReservationAction.RESCHEDULE),
            onConfirm = { channel, message ->
                viewModel.reschedule(
                    vista = reservation,
                    intento = intento,
                    newStarts = newStarts,
                    newEnds = newEnds,
                    channel = channel,
                    customMessage = message,
                ) { success, error ->
                    if (success) {
                        pendingReschedule = null
                        rescheduleAviso = null
                        rescheduleSuccessLabel = "¡${com.avoqado.pos.reservations.domain.cosaDe(reservation, viewModel.cosa).replaceFirstChar(Char::uppercase)} reagendada!"
                    } else if (error is ReservationRepository.YaLaMovieronException) {
                        // hz:4088e050:D6: el calendario ya se está releyendo; desde ahí se vuelve a mover.
                        pendingReschedule = null
                        rescheduleAviso = null
                        scope.launch { snackbar.showSnackbar(error.message.orEmpty(), duration = SnackbarDuration.Long) }
                    } else if (error != null) {
                        // Codex A3 #9: sin saber si se guardó, si la releída ya llegó o se canceló, «Reprogramar cita» se apaga. Su hora no
                        // cambia la confirmación: sigue siendo la que se veía al arrastrarla, que es la que se manda (hz:4088e050:D6).
                        (error as? ReservationRepository.AvisoConReserva)?.current?.let { releida ->
                            pendingReschedule = pendingReschedule?.let { it.copy(first = it.first.copy(status = releida.status)) }
                        }
                        rescheduleAvisoSinRed = error is ReservationRepository.AvisoNeutro ||
                            (error is SesionSinRenovar && !error.motivo.startsWith("servidor:"))
                        rescheduleAviso = if (error is ReservationRepository.AvisoNeutro) {
                            error.message
                        } else {
                            ServerErrorText.humanize(error, "No se pudo reagendar. Inténtalo de nuevo.")
                        }
                    }
                }
            },
            onDismiss = {
                if (!rescheduleSubmitting) {
                    pendingReschedule = null
                    rescheduleAviso = null
                }
            },
        )
    }

    if (rescheduleOverCapacityConfirmation != null) {
        AvoqadoDialog(
            title = "Horario lleno",
            description = rescheduleOverCapacityConfirmation,
            onDismiss = viewModel::dismissRescheduleOverCapacity,
            actionButton = {
                PrimaryButton(
                    text = "Sobre-agendar",
                    onClick = viewModel::confirmRescheduleOverCapacity,
                    isLoading = rescheduleSubmitting,
                )
            },
            content = {
                Text(
                    text = "Los conflictos personales del profesionista no se pueden omitir.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }

    rescheduleSuccessLabel?.let { label ->
        AvoqadoSuccessToast(message = label, onDismiss = { rescheduleSuccessLabel = null })
    }

    val sheetSlot = pendingSlot
    if (sheetSlot != null || showSheetForNow) {
        val target = sheetSlot
            ?: horaPropuesta(state.selectedDate, VenueTimeZone.now(venueZone.id))
        ActionSheetCenter(
            onDismiss = {
                pendingSlot = null
                showSheetForNow = false
            },
            actions = listOf(
                ActionSheetItem(
                    label = "Crear ${viewModel.cosa}",
                    onClick = {
                        onCreateReservation(target.first, target.second, false)
                        pendingSlot = null
                        showSheetForNow = false
                    },
                ),
                ActionSheetItem(
                    label = "Registrar sin ${viewModel.cosa}",
                    onClick = {
                        pendingSlot = null
                        showSheetForNow = false
                        onCreateReservation(VenueTimeZone.now(venueZone.id).toLocalDate(), VenueTimeZone.now(venueZone.id).toLocalTime(), true)
                    },
                ),
                ActionSheetItem(
                    label = "Crear clase",
                    onClick = {
                        onCreateClassSession(target.first, target.second)
                        pendingSlot = null
                        showSheetForNow = false
                    },
                ),
                ActionSheetItem(
                    label = "Crear evento personal",
                    onClick = { showComingSoon(scope, snackbar, "Crear evento personal", 5) },
                ),
                ActionSheetItem(
                    label = "Cancelar",
                    onClick = {},
                    destructive = true,
                ),
            ),
        )
    }
}

private fun showComingSoon(
    scope: kotlinx.coroutines.CoroutineScope,
    snackbar: SnackbarHostState,
    action: String,
    phase: Int,
) {
    scope.launch {
        snackbar.showSnackbar("$action — disponible en Fase $phase")
    }
}
