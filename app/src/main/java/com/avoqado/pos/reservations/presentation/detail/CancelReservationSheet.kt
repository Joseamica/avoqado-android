package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.designsystem.components.HojaQueEnvia
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.reservations.presentation.components.displayLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CancelReservationSheet(
    onDismiss: () -> Unit,
    formatter: VenueDateTimeFormatter,
    viewModel: ReservationDetailViewModel = hiltViewModel(),
) {
    var reason by remember { mutableStateOf("") }
    val state by viewModel.state.collectAsState()
    val r = state.reservation
    var elegido by remember { mutableStateOf<DestinoDelDeposito?>(null) }

    LaunchedEffect(viewModel) { viewModel.leerParaCancelar() }
    LaunchedEffect(state.justCompletedAction) {
        if (state.justCompletedAction == ReservationAction.CANCEL) onDismiss()
    }
    // D6 · B (Codex A2 #3 y #4): si la reserva ya no se puede cancelar (otra recepción la canceló, o ya llegó), el botón se apaga y
    // la hoja se queda abierta con su aviso; antes se cerraba sola y el aviso se perdía.
    val yaNoSePuede = r?.let { !ReservationStateMachine.canExecute(it.status, ReservationAction.CANCEL) } == true
    // hz:0e9fdf20:D4: si la cambian de hora se cierra y la ficha lo dice. A media cancelación espera a que el SERVIDOR conteste.
    val seMovio = state.cambioDeHora && !yaNoSePuede && state.pendingAction == null && state.justCompletedAction == null
    LaunchedEffect(seMovio) {
        if (seMovio) {
            viewModel.avisarQueCambioDeHora()
            onDismiss()
        }
    }
    val cosa = com.avoqado.pos.reservations.domain.cosaDe(r, viewModel.cosa)
    // hz:0e9fdf20:D4: sin haberla leído no se sabe qué pasa con lo que ya pagó, y no se confirma.
    fun dinero() = depositoAlCancelar(r?.depositDecision, elegido)
    // El botón rojo sale donde estaba «Cancelar», y si se devuelve sin preguntar ya mueve dinero: no toma los toques que ya venían.
    // Tampoco mientras se escribe el motivo: el teclado flotante no lo tapa, y sus toques no pasan por la hoja.
    val calma = rememberCalmaDeLaVentana(
        listOf(r, state.pendingAction, state.error, reason), dedoDeAntes = remember { mutableStateOf(false) }, hastaConfirmar = true,
    )

    HojaQueEnvia(enviando = state.pendingAction == ReservationAction.CANCEL, onCerrar = onDismiss, enLaHoja = calma.modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            // Lo de arriba se desplaza; el motivo del fallo y el botón quedan a la vista con el teclado abierto y acostada
            // (hz:94a235df:D15).
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text("Cancelar $cosa", style = MaterialTheme.typography.headlineSmall)
                r?.let { Text(formatter.cuando(it), style = MaterialTheme.typography.bodyMedium) }
                Text(
                    "Esta acción no se puede deshacer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.padding(8.dp))
                when {
                    r != null -> DepositoAlCancelar(
                        r, elegido, onElegir = { elegido = it }, enabled = state.pendingAction == null && !yaNoSePuede && calma.abierta,
                    )
                    state.isLoading -> Text("Cargando…", style = MaterialTheme.typography.bodyMedium)
                    else -> {
                        Text("No pudimos leer la $cosa.", style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = viewModel::leerParaCancelar, shape = RoundedCornerShape(50)) { Text("Reintentar") }
                        val isOnline by viewModel.isOnline.collectAsState()
                        if (!isOnline) Text(ReservationRepository.mensajeSinRed(ReservationAction.CANCEL), style = MaterialTheme.typography.bodySmall)
                    }
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Motivo (opcional)") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(50),
                )
            }
            // A failed cancel used to be invisible: state.error was set on this
            // sheet's VM instance but never rendered — the button just reverted.
            // D6: sin red o «no sabemos si se guardó» es un aviso neutro, nunca en rojo.
            state.error?.let { err ->
                Text(
                    err,
                    color = if (state.errorSinRed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            // Recién cancelada aquí mismo se está cerrando: no hay nada que explicar.
            if (r != null && yaNoSePuede && state.justCompletedAction == null) {
                Text(porQueNoSeCancela(r.status), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.padding(12.dp))
            Button(
                onClick = {
                    val que = dinero() // al tocar y no al pintar: lo último que eligió
                    viewModel.runAction(
                        ReservationAction.CANCEL,
                        ReservationRepository.ActionPayload.Cancel(
                            reason.takeIf { it.isNotBlank() }, que.deposit?.name, r?.startsAt.takeIf { que.deposit != null },
                        ),
                    )
                },
                enabled = state.pendingAction == null && !yaNoSePuede && r != null && !dinero().falta && !seMovio && calma.quieta,
                modifier = calma.delBoton.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                shape = RoundedCornerShape(50),
            ) {
                Text(
                    if (state.pendingAction == ReservationAction.CANCEL) GUARDANDO else "Confirmar cancelación",
                )
            }
            Spacer(Modifier.padding(8.dp))
        }
    }
}

private fun porQueNoSeCancela(status: ReservationStatus) = when (status) {
    ReservationStatus.CHECKED_IN -> "El cliente ya llegó: ya no se puede cancelar."
    ReservationStatus.NO_SHOW -> "Ya está en «${status.displayLabel}»." // en minúsculas y sin comillas no se entiende
    else -> "Ya está ${status.displayLabel.lowercase()}."
}
