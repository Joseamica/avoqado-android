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
import com.avoqado.pos.core.util.VenueDateTimeFormatter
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

/** Con más que esto por delante, «Todavía no le cobramos» puede ser cierto sin que el cliente haya llegado. */
private const val UNA_HORA_MS = 60 * 60_000L

internal val Reservation.porLlegar: Boolean get() = status == ReservationStatus.PENDING || status == ReservationStatus.CONFIRMED

/** Sólo si el SERVIDOR pregunta ([Reservation.depositQuestion]) y sólo lo que aplica a como va la cita y a lo que puede esta persona. */
internal fun respuestasPosibles(r: Reservation, c: ReservationsCapability): List<RespuestaDelAnticipo> {
    val pregunta = r.depositQuestion ?: return emptyList()
    if (!c.canUpdate) return emptyList()
    return RespuestaDelAnticipo.entries.filter {
        when (it) {
            // Con su cuenta ya abierta sin el anticipo no se abre otra: hay que deshacer la llegada.
            RespuestaDelAnticipo.TODAVIA_NO -> (r.porLlegar || r.status == ReservationStatus.CHECKED_IN) && pregunta.orderWithoutDeposit == null
            RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> true
            RespuestaDelAnticipo.TODO -> c.canCancel
            RespuestaDelAnticipo.NO_VINO -> r.porLlegar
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
    /** La hora de su cita, como la dice la ficha. */
    hora: String,
    cosa: String = "cita",
    ahora: () -> Long = System::currentTimeMillis,
    onContestar: (RespuestaDelAnticipo) -> Unit,
) {
    val r = state.reservation ?: return
    val pregunta = r.depositQuestion ?: return
    val posibles = state.respuestasDelAnticipo
    val monto = montoDelAnticipo(pregunta.amount)
    val seLeRegresa = if (monto == null) "Se le regresa a su tarjeta" else "Se le regresan $monto a su tarjeta"
    // Si ya llegó, el SERVIDOR no marca la llegada otra vez.
    val yaLlego = r.status == ReservationStatus.CHECKED_IN || r.status == ReservationStatus.COMPLETED
    val sinRegreso = when {
        // La llegada que corrige un «No se presentó» ya no se deshace.
        r.status == ReservationStatus.NO_SHOW -> " Su llegada ya no se podrá deshacer."
        yaLlego && !state.canUndoCheckIn -> " Esta respuesta ya no se podrá cambiar."
        else -> ""
    }
    fun renglon(cual: RespuestaDelAnticipo) = when (cual) {
        RespuestaDelAnticipo.TODAVIA_NO ->
            if (yaLlego) "Su cuenta sale con el anticipo descontado" else "Se marca su llegada y su cuenta sale con el anticipo descontado"
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> (if (yaLlego) "" else "Se marca su llegada. ") + "No se cobra ni se devuelve nada"
        RespuestaDelAnticipo.TODO -> seLeRegresa
        RespuestaDelAnticipo.NO_VINO -> "Se marca «No se presentó»"
    }
    /** Lo que se pregunta antes; null, el toque ya contesta. Se llama al TOCAR: con la ficha abierta un rato, la hora de pintar ya pasó. */
    fun confirmacion(cual: RespuestaDelAnticipo): String? = when (cual) {
        RespuestaDelAnticipo.TODAVIA_NO -> {
            val falta = VenueDateTimeFormatter.parseIso(r.startsAt)?.let { it.toEpochMilli() - ahora() } ?: 0
            if (r.porLlegar && falta > UNA_HORA_MS) "Se marca su llegada ahora y se abre su cuenta. Su $cosa es a las $hora" else null
        }
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> if (sinRegreso.isEmpty()) null else "${renglon(cual)}.$sinRegreso"
        RespuestaDelAnticipo.TODO -> "$seLeRegresa. Sólo si ya pagó completo.$sinRegreso"
        RespuestaDelAnticipo.NO_VINO -> "¿Confirmas que el cliente no se presentó?"
    }

    /** Con lo que decía al tocar: si la ficha se repinta, la ventana abierta no cambia de texto. */
    var porConfirmar by remember { mutableStateOf<Pair<RespuestaDelAnticipo, String>?>(null) }
    // Con la ventana abierta, otro aparato contestó o movió la cita: lo que decía ya no es cierto.
    LaunchedEffect(posibles, sinRegreso) { porConfirmar = null }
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
                onClick = {
                    val antes = confirmacion(cual)
                    if (antes == null) onContestar(cual) else porConfirmar = cual to antes
                },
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
        if (state.capability.canUpdate && !state.capability.canCancel) {
            Text("Si ya le cobraron todo, pide a un gerente que conteste.", style = MaterialTheme.typography.bodyMedium)
        }
        if (!isOnline && posibles.isNotEmpty()) {
            Text(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_SETTLED), style = MaterialTheme.typography.bodySmall)
        }
    }

    porConfirmar?.let { (cual, antes) ->
        AvoqadoDialog(
            title = cual.texto,
            description = antes,
            onDismiss = { porConfirmar = null },
            actionButton = {
                // Se cierra al tocar, como «Deshacer llegada»: lo que sigue se ve en la ficha.
                PrimaryButton(text = cual.texto, onClick = { porConfirmar = null; onContestar(cual) }, enabled = isOnline, fullWidth = true)
            },
        ) {}
    }
}
