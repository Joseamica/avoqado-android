package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.undo.PendingPanel

/** Lo que se contesta en «¿Qué pasó en la caja?», en el orden en que sale. */
enum class RespuestaDelAnticipo(val texto: String, val accion: ReservationAction) {
    TODAVIA_NO("Todavía no le cobramos", ReservationAction.CHECK_IN),
    SOLO_LO_QUE_FALTABA("Le cobramos sólo lo que faltaba", ReservationAction.DEPOSIT_SETTLED),
    TODO("Le cobramos todo", ReservationAction.DEPOSIT_REFUND),
    NO_VINO("No vino", ReservationAction.NO_SHOW),
}

/** Sólo si el SERVIDOR pregunta ([Reservation.depositQuestion]) y sólo lo que aplica a como va la cita y a lo que puede esta persona. */
internal fun respuestasPosibles(r: Reservation, c: ReservationsCapability): List<RespuestaDelAnticipo> {
    val pregunta = r.depositQuestion ?: return emptyList()
    if (!c.canUpdate) return emptyList()
    val porLlegar = r.status == ReservationStatus.PENDING || r.status == ReservationStatus.CONFIRMED
    return RespuestaDelAnticipo.entries.filter {
        when (it) {
            // Con su cuenta ya abierta sin el anticipo no se abre otra: hay que deshacer la llegada.
            RespuestaDelAnticipo.TODAVIA_NO -> (porLlegar || r.status == ReservationStatus.CHECKED_IN) && pregunta.orderWithoutDeposit == null
            RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> true
            RespuestaDelAnticipo.TODO -> c.canCancel
            RespuestaDelAnticipo.NO_VINO -> porLlegar
        }
    }
}

/**
 * hz:0e9fdf20:D1 · el anticipo quedó pagado y nadie sabe si la caja lo descontó. El sistema no decide sobre ese dinero: pregunta. Todo sale
 * de lo que manda el SERVIDOR; con uno viejo no viene la pregunta y no se pinta nada. Lo que devuelve dinero o ya no se deshace se confirma.
 */
@Composable
internal fun PreguntaDelAnticipoPanel(
    state: ReservationDetailUiState,
    isOnline: Boolean,
    /** Otra cosa de esta cita va en camino fuera de [ReservationDetailUiState.pendingAction] («Sí llegó»). */
    ocupada: Boolean,
    onContestar: (RespuestaDelAnticipo) -> Unit,
) {
    val r = state.reservation ?: return
    val pregunta = r.depositQuestion ?: return
    val posibles = state.respuestasDelAnticipo
    val monto = montoDelAnticipo(pregunta.amount)
    val seLeRegresa = if (monto == null) "Se le regresa a su tarjeta" else "Se le regresan $monto a su tarjeta"
    // La llegada que corrige un «No se presentó» ya no se deshace.
    val sinRegreso = if (r.status == ReservationStatus.NO_SHOW) " Su llegada ya no se podrá deshacer." else ""
    fun renglon(cual: RespuestaDelAnticipo) = when (cual) {
        RespuestaDelAnticipo.TODAVIA_NO -> "Se marca su llegada y su cuenta sale con el anticipo descontado"
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> "Se marca su llegada. No se cobra ni se devuelve nada"
        RespuestaDelAnticipo.TODO -> seLeRegresa
        RespuestaDelAnticipo.NO_VINO -> "Se marca «No se presentó»"
    }
    fun confirmacion(cual: RespuestaDelAnticipo): String? = when (cual) {
        RespuestaDelAnticipo.TODAVIA_NO -> null
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> if (sinRegreso.isEmpty()) null else "${renglon(cual)}.$sinRegreso"
        RespuestaDelAnticipo.TODO -> "$seLeRegresa. Sólo si ya pagó completo.$sinRegreso"
        RespuestaDelAnticipo.NO_VINO -> "¿Confirmas que el cliente no se presentó?"
    }

    var porConfirmar by remember { mutableStateOf<RespuestaDelAnticipo?>(null) }
    // Con la ventana abierta, otro aparato contestó o movió la cita: ya no aplica.
    LaunchedEffect(posibles) { if (porConfirmar !in posibles) porConfirmar = null }
    val libre = yaSeAsentaron(posibles, state.pendingAction != null) && isOnline && !ocupada

    PendingPanel("Anticipo sin usar${monto?.let { ": $it" }.orEmpty()} · ¿Qué pasó en la caja?", lines = emptyList()) {
        pregunta.orderWithoutDeposit?.let {
            Text(
                "Su cuenta ${it.orderNumber} se abrió sin descontar el anticipo." +
                    if (state.canUndoCheckIn) " Si todavía no le cobras, toca «$DESHACER_LLEGADA» y vuelve a marcarla" else "",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!state.capability.canUpdate) Text("Pide a un gerente que conteste", style = MaterialTheme.typography.bodyMedium)
        posibles.forEach { cual ->
            OutlinedButton(
                onClick = { if (confirmacion(cual) == null) onContestar(cual) else porConfirmar = cual },
                enabled = libre,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Text(if (cual == state.contestando) GUARDANDO else cual.texto, fontWeight = FontWeight.SemiBold)
                    Text(renglon(cual), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (!isOnline && posibles.isNotEmpty()) {
            Text(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_SETTLED), style = MaterialTheme.typography.bodySmall)
        }
    }

    porConfirmar?.let { cual ->
        AvoqadoDialog(
            title = cual.texto,
            description = confirmacion(cual),
            onDismiss = { porConfirmar = null },
            actionButton = {
                // Se cierra al tocar, como «Deshacer llegada»: lo que sigue se ve en la ficha.
                PrimaryButton(text = cual.texto, onClick = { porConfirmar = null; onContestar(cual) }, enabled = isOnline, fullWidth = true)
            },
        ) {}
    }
}
