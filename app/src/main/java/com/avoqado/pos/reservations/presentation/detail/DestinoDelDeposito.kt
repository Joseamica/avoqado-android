package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationsCapability

/** Lo que se contesta en «¿Qué hacemos con sus $300.00?», en el orden en que sale. Se llaman como los espera el SERVIDOR. */
enum class DestinoDelDeposito { REFUND, KEEP, SETTLED }

/** Las que esta caja conoce: una nueva del SERVIDOR se ignora. */
internal fun List<String>.destinos(): List<DestinoDelDeposito> = DestinoDelDeposito.entries.filter { it.name in this }

/** hz:0e9fdf20:D4: lo que pidió el personal es un «anticipo»; lo que se paga al reservar en línea, un «depósito». */
internal val Reservation.palabra: String get() = if (depositRequestedAt != null) "anticipo" else "depósito"
internal val Reservation.palabraConMayuscula: String get() = palabra.replaceFirstChar(Char::uppercase)

/** Lo que ya pagó, según quien pregunta; null si no se puede leer. */
internal val Reservation.montoQueSePregunta: String? get() = montoDelAnticipo(depositDecision?.amount ?: depositQuestion?.amount)

internal val Reservation.queHacemosConSuDinero: String
    get() = montoQueSePregunta?.let { "¿Qué hacemos con sus $it?" } ?: "¿Qué hacemos con su dinero?"

/** Viva se decide al cancelarla o al marcar que no vino; si ya llegó, lo que queda es la caja. */
internal fun destinosPosibles(r: Reservation, c: ReservationsCapability): List<DestinoDelDeposito> =
    if (r.status != ReservationStatus.NO_SHOW && r.status != ReservationStatus.CANCELLED) {
        emptyList()
    } else {
        r.depositDecision?.options.orEmpty().destinos().filter { it != DestinoDelDeposito.SETTLED || c.canUpdate }
    }

/** En «No se presentó», devolverle o decir que sí vino piden además editar: sin eso sólo quedaría quedarse con el dinero. */
internal fun puedeDecidir(r: Reservation, c: ReservationsCapability): Boolean =
    c.canCancel && (c.canUpdate || r.status != ReservationStatus.NO_SHOW)

/** hz:0e9fdf20:D4 · los renglones de «¿Qué hacemos con sus $300.00?». Nada marcado de antes: [elegido] lo guarda quien los pinta. */
@Composable
internal fun DestinoDelDepositoOpciones(
    r: Reservation,
    opciones: List<DestinoDelDeposito>,
    elegido: DestinoDelDeposito?,
    onElegir: (DestinoDelDeposito) -> Unit,
    enabled: Boolean,
) {
    Column(Modifier.selectableGroup()) {
        opciones.forEach { cual ->
            val (texto, detalle) = when (cual) {
                DestinoDelDeposito.REFUND -> "Se le devuelven" to "A su tarjeta. No se puede deshacer"
                DestinoDelDeposito.KEEP -> "El negocio se los queda" to
                    if (r.customer?.email.isNullOrBlank() && r.guestEmail.isNullOrBlank()) "No tiene correo: avísale tú" else "Se le avisa por correo"
                DestinoDelDeposito.SETTLED ->
                    "Sí vino: ya se los descontamos" to "No se devuelve nada ni se le escribe. No se puede cambiar"
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .selectable(selected = cual == elegido, enabled = enabled, role = Role.RadioButton, onClick = { onElegir(cual) })
                    .padding(vertical = AvoqadoTheme.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = cual == elegido, onClick = null, enabled = enabled)
                Column(Modifier.weight(1f).padding(start = AvoqadoTheme.spacing.sm)) {
                    Text(texto, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(detalle, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
