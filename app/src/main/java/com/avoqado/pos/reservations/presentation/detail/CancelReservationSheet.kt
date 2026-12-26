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
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.designsystem.components.HojaQueEnvia

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CancelReservationSheet(
    onDismiss: () -> Unit,
    viewModel: ReservationDetailViewModel = hiltViewModel(),
) {
    var reason by remember { mutableStateOf("") }
    var elegido by remember { mutableStateOf<DestinoDelDeposito?>(null) }
    val state by viewModel.state.collectAsState()

    LaunchedEffect(viewModel) { viewModel.leerParaCancelar() }
    LaunchedEffect(state.justCompletedAction) {
        if (state.justCompletedAction == ReservationAction.CANCEL) onDismiss()
    }
    // D6 · B (Codex A2 #3 y #4): si la reserva ya no se puede cancelar (otra recepción la canceló, o ya llegó), el botón se apaga y
    // la hoja se queda abierta con su aviso; antes se cerraba sola y el aviso se perdía.
    val yaNoSePuede = state.reservation?.let { !ReservationStateMachine.canExecute(it.status, ReservationAction.CANCEL) } == true
    // hz:0e9fdf20:D4: sin haberla leído no se sabe qué pasa con lo que ya pagó, y no se confirma.
    val r = state.reservation
    val dinero = depositoAlCancelar(r?.depositDecision, elegido)

    HojaQueEnvia(enviando = state.pendingAction == ReservationAction.CANCEL, onCerrar = onDismiss) {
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
                Text("Cancelar reserva", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Esta acción no se puede deshacer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.padding(8.dp))
                when {
                    r != null -> DepositoAlCancelar(r, elegido, onElegir = { elegido = it }, enabled = state.pendingAction == null && !yaNoSePuede)
                    state.isLoading -> Text("Cargando…", style = MaterialTheme.typography.bodyMedium)
                    else -> {
                        Text("No pudimos leer la reserva.", style = MaterialTheme.typography.bodyMedium)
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
            Spacer(Modifier.padding(12.dp))
            Button(
                onClick = {
                    viewModel.runAction(
                        ReservationAction.CANCEL,
                        ReservationRepository.ActionPayload.Cancel(reason.takeIf { it.isNotBlank() }, dinero.deposit?.name),
                    )
                },
                enabled = state.pendingAction == null && !yaNoSePuede && r != null && !dinero.falta,
                modifier = Modifier.fillMaxWidth(),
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
