package com.avoqado.pos.reservations.presentation.detail

import com.avoqado.pos.designsystem.components.AvoqadoDatePickerDialog
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.core.util.FechaDelCalendario
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RescheduleSheet(
    venueTimezone: ZoneId,
    onDismiss: () -> Unit,
    viewModel: ReservationDetailViewModel = hiltViewModel(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val state by viewModel.state.collectAsState()
    val overCapacityConfirmation by viewModel.overCapacityConfirmation.collectAsState()
    val reservation = state.reservation

    // Mientras no se toque nada es el horario de la reserva (null si aún no llega); lo elegido no lo pisa una recarga.
    var elegido by remember { mutableStateOf<Horario?>(null) }
    // hz:4088e050:D6: la reserva de la que partió lo elegido. El SERVIDOR no guarda si alguien ya le cambió el horario.
    var partio by remember { mutableStateOf<Reservation?>(null) }
    fun elige(nuevo: Horario) {
        if (elegido == null) partio = reservation
        elegido = nuevo
    }
    val horario = elegido ?: reservation?.horario(venueTimezone)
    val isValid = horario != null && horario.minutos in 1..horario.tope
    // `null` mientras se sabe: el «Fin» espera apagado, para no ofrecer un cambio que el SERVIDOR ignoraría.
    val catalogo by viewModel.catalogo.collectAsState()
    // Al llegar el catálogo se vuelve a ver, sólo para prenderlo: apagarlo dejaría puesto un fin ya cambiado.
    val duracionFija by produceState<Boolean?>(null, reservation?.id, catalogo) {
        if (value != false) value = reservation?.let { viewModel.duracionFija(it) }
    }
    // Abre con el horario que ya tiene: sin moverlo no hay nada que avisarle al cliente.
    val cambio = horario != reservation?.horario(venueTimezone)

    var showDatePicker by remember { mutableStateOf(false) }
    var pickingTime by remember { mutableStateOf<TimeSlot?>(null) }
    var pendingConfirm by remember {
        mutableStateOf<Pair<ZonedDateTime, ZonedDateTime>?>(null)
    }

    LaunchedEffect(state.justCompletedAction) {
        if (state.justCompletedAction == ReservationAction.RESCHEDULE) onDismiss()
    }

    LaunchedEffect(state.yaLaMovieron) {
        if (state.yaLaMovieron) {
            pendingConfirm = null
            elegido = null
        }
    }

    if (showDatePicker && horario != null) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = FechaDelCalendario.aMilisDelPicker(horario.inicio.toLocalDate()),
        )
        AvoqadoDatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { ms ->
                        // El DatePicker habla en medianoche UTC; la zona del negocio entra al armar la hora.
                        elige(horario.copy(inicio = horario.inicio.with(FechaDelCalendario.deMilisDelPicker(ms))))
                    }
                    showDatePicker = false
                }) { Text("Aceptar") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancelar") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    val slot = pickingTime
    if (slot != null && horario != null) {
        val initial = if (slot == TimeSlot.START) horario.inicio else horario.fin
        val tps = rememberTimePickerState(initialHour = initial.hour, initialMinute = initial.minute)
        AvoqadoAlertDialog(
            onDismissRequest = { pickingTime = null },
            title = { Text(if (slot == TimeSlot.START) "Hora de inicio" else "Hora de fin") },
            text = { TimePicker(state = tps) },
            confirmButton = {
                TextButton(onClick = {
                    val new = LocalTime.of(tps.hour, tps.minute)
                    elige(if (slot == TimeSlot.START) horario.empiezaA(new) else horario.terminaA(new))
                    pickingTime = null
                }) { Text("Aceptar") }
            },
            dismissButton = {
                TextButton(onClick = { pickingTime = null }) { Text("Cancelar") }
            },
        )
    }

    pendingConfirm?.let { (newStarts, newEnds) ->
        if (reservation != null) {
            RescheduleConfirmSheet(
                reservation = reservation,
                cosa = viewModel.cosa,
                newStarts = newStarts,
                newEnds = newEnds,
                venueZone = venueTimezone,
                isSubmitting = state.pendingAction == ReservationAction.RESCHEDULE,
                // Si el envío falla (sin red o «no sabemos si se guardó»: D6), el aviso se pinta DENTRO de
                // la confirmación de pantalla completa: si no, quedaba tapado y se volvía a tocar (Codex r2 #1). No se cierra:
                // se conservan el canal y el mensaje que se escribieron (Codex r3 #3).
                aviso = state.error,
                avisoSinRed = state.errorSinRed,
                sePuede = ReservationStateMachine.canExecute(reservation.status, ReservationAction.RESCHEDULE),
                onConfirm = { channel, message ->
                    viewModel.runAction(
                        ReservationAction.RESCHEDULE,
                        ReservationRepository.ActionPayload.Reschedule(
                            startsAt = newStarts.withZoneSameInstant(java.time.ZoneOffset.UTC).format(DateTimeFormatter.ISO_INSTANT),
                            endsAt = newEnds.withZoneSameInstant(java.time.ZoneOffset.UTC).format(DateTimeFormatter.ISO_INSTANT),
                            notificationChannel = channel,
                            customMessage = message,
                            expectedStartsAt = partio?.startsAt,
                            expectedEndsAt = partio?.endsAt,
                        ),
                    )
                },
                onDismiss = { if (state.pendingAction != ReservationAction.RESCHEDULE) pendingConfirm = null },
            )
        }
    }

    if (overCapacityConfirmation != null) {
        AvoqadoDialog(
            title = "Horario lleno",
            description = overCapacityConfirmation,
            onDismiss = viewModel::dismissOverCapacityReschedule,
            actionButton = {
                PrimaryButton(
                    text = "Sobre-agendar",
                    onClick = viewModel::confirmOverCapacityReschedule,
                    isLoading = state.pendingAction == ReservationAction.RESCHEDULE,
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

    AvoqadoModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Text("Reagendar reserva", style = MaterialTheme.typography.headlineSmall)
            // Failed reschedule was invisible (state.error set, never rendered).
            // Sin red no es una falla: se dice neutro, nunca en rojo (na15bdb8).
            state.error?.let { err ->
                Text(
                    err,
                    color = if (state.errorSinRed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Spacer(Modifier.padding(8.dp))
            OutlinedButton(
                onClick = { showDatePicker = true },
                enabled = horario != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Fecha: ${horario?.inicio?.format(DateTimeFormatter.ofPattern("EEE, dd MMM yyyy")) ?: "—"}")
            }
            Spacer(Modifier.padding(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { pickingTime = TimeSlot.START },
                    enabled = horario != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Inicio: ${horario?.inicio?.format(DateTimeFormatter.ofPattern("HH:mm")) ?: "—"}")
                }
                OutlinedButton(
                    onClick = { pickingTime = TimeSlot.END },
                    enabled = horario != null && duracionFija == false,
                    modifier = Modifier.weight(1f),
                ) {
                    val otroDia = horario != null && horario.fin.toLocalDate() > horario.inicio.toLocalDate()
                    Text("Fin: ${horario?.fin?.format(DateTimeFormatter.ofPattern("HH:mm")) ?: "—"}${if (otroDia) " (día siguiente)" else ""}")
                }
            }
            if (horario != null && duracionFija == true) {
                Spacer(Modifier.padding(4.dp))
                Text(
                    "Al reagendar, la ${viewModel.cosa} dura lo mismo: ${enHoras(horario.minutos)}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (horario != null && !isValid) {
                Spacer(Modifier.padding(4.dp))
                Text(
                    if (horario.minutos <= 0) "La hora de fin debe ser posterior a la hora de inicio"
                    else "La ${viewModel.cosa} puede durar hasta ${enHoras(horario.tope)}",
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.padding(12.dp))
            Button(
                onClick = {
                    pendingConfirm = horario?.let { it.enSuZona(it.inicio) to it.finEnSuZona }
                },
                enabled = isValid && cambio && state.pendingAction != ReservationAction.RESCHEDULE && reservation != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
            ) {
                Text("Continuar")
            }
            Spacer(Modifier.padding(8.dp))
        }
    }
}

private fun enHoras(minutos: Long): String =
    listOfNotNull("${minutos / 60} h".takeIf { minutos >= 60 }, "${minutos % 60} min".takeIf { minutos % 60 > 0 }).joinToString(" ")

private enum class TimeSlot { START, END }

/** En la hora del negocio. Guarda la duración y no el fin: el fin se mueve con el inicio y puede caer al día siguiente. */
private data class Horario(
    val inicio: LocalDateTime,
    val minutos: Long,
    val zona: String,
    /** El de la reserva: la noche que se atrasa el reloj, la 1:30 pasa dos veces, y se queda en la suya. */
    val desfase: ZoneOffset,
    val tope: Long = maxOf(8 * 60L, minutos),
) {
    fun enSuZona(hora: LocalDateTime): ZonedDateTime = VenueTimeZone.fromLocalDateTime(hora, zona, desfase)

    /** Con el reloj del negocio: la noche del cambio de horario, dos horas después de la 1:30 son las 4:30 (hz:b0318b41:D8). */
    val finEnSuZona: ZonedDateTime get() = VenueTimeZone.at(enSuZona(inicio).toInstant().plusSeconds(minutos * 60), zona)
    val fin: LocalDateTime get() = finEnSuZona.toLocalDateTime()

    /** Conserva la duración; si el fin elegido quedó antes del inicio (minutos negativos), conserva ese fin. */
    fun empiezaA(hora: LocalTime): Horario {
        val movido = copy(inicio = inicio.with(hora))
        return if (minutos > 0) movido else movido.terminaA(fin.toLocalTime())
    }

    /** Un fin más temprano es del día siguiente (23:00 a 00:30) si cabe en el [tope] del SERVIDOR: 8 h, o lo que ya duraba. */
    fun terminaA(hora: LocalTime): Horario {
        fun hasta(dia: Long) = Duration.between(
            enSuZona(inicio),
            VenueTimeZone.fromLocalDateTime(inicio.with(hora).plusDays(dia), zona, finEnSuZona.offset),
        ).toMinutes()
        val hoy = hasta(0)
        val manana = hasta(1)
        return copy(minutos = if (hoy < 0 && manana <= tope) manana else hoy)
    }
}

/** De sus dos horas y no de `duration`, que es una copia. */
private fun Reservation.horario(zona: ZoneId): Horario? {
    val inicio = VenueDateTimeFormatter.parseIso(startsAt) ?: return null
    val fin = VenueDateTimeFormatter.parseIso(endsAt) ?: return null
    val enLaZona = VenueTimeZone.at(inicio, zona.id)
    return Horario(enLaZona.toLocalDateTime(), Duration.between(inicio, fin).toMinutes(), zona.id, enLaZona.offset)
}
