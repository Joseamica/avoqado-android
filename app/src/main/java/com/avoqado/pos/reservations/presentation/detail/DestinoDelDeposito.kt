package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.pos.presentation.checkout.palabraDelAnticipo
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ToqueEnLaCaja
import com.avoqado.pos.reservations.data.ToquesEnLaCaja
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import java.time.Instant

/** Lo que se contesta en «¿Qué hacemos con sus $300.00?», en el orden en que sale. Se llaman como los espera el SERVIDOR. */
enum class DestinoDelDeposito { REFUND, KEEP, SETTLED }

/** Las que esta caja conoce: una nueva del SERVIDOR se ignora. */
internal fun List<String>.destinos(): List<DestinoDelDeposito> = DestinoDelDeposito.entries.filter { it.name in this }

internal const val EFECTIVO = "CASH"
internal fun comoLoDejo(paidWith: String?) = if (paidWith == EFECTIVO) "en efectivo" else "por transferencia"

/** hz:0e9fdf20:D24 · lo que se le dice a quien lo entrega, ya registrado. */
internal val ToqueEnLaCaja.queSeLeEntrega: String get() = if (paidWith == EFECTIVO) "Entrégale $cuanto en efectivo" else "Ahora transfiérele $cuanto"

/**
 * Desde la raíz de la app: ya quedó registrada la devolución y falta dársela. Sale en cualquier pantalla, y otra vez si la tableta se apagó,
 * hasta que alguien toque «Listo» (Codex código r1 #2). La ✕ no dice que ya se los dieron: sólo la quita de enfrente (r2 #3). También la duda,
 * si su ficha no está a la vista: la siguiente persona no tenía cómo enterarse (r3 #1).
 */
@Composable
internal fun EntregarLoDevuelto(toques: ToquesEnLaCaja, venueId: String?, sesion: Any? = Unit) {
    LaunchedEffect(sesion) { toques.abrirVentana() } // otra persona: que se entere
    val cerradas = toques.cerradas.collectAsState().value
    val aLaVista = toques.aLaVista.collectAsState().value
    val falta = toques.todos.collectAsState().value.find {
        it.venueId == venueId && it.llave !in cerradas && (it.porEntregar || it.enDuda && it.reservationId != aLaVista)
    } ?: return
    key(falta.llave, falta.porEntregar) {
        var noSeGuardo by remember { mutableStateOf(false) }
        val calma = rememberCalmaDeLaVentana(falta.llave, remember { mutableStateOf(false) }, hastaConfirmar = true)
        AvoqadoDialog(
            title = if (falta.porEntregar) falta.queSeLeEntrega else "No sabemos si se registró",
            description = if (falta.porEntregar) {
                "Es el anticipo de ${falta.deQuien} y su devolución ya quedó registrada. Cuando se los des, toca «Listo». Si cierras esta ventana, queda pendiente en su cita."
            } else {
                "${falta.queEs.replaceFirstChar(Char::uppercase)}. " +
                    (if (falta.accion == ReservationAction.DEPOSIT_PAY_BACK) "No entregues nada todavía" else "No le cobres otra vez") + ": abre su cita y toca «Revisar»."
            },
            onDismiss = { toques.cerrarVentana(falta.llave) },
            dismissOnClickOutside = false,
            enLaVentana = calma.modifier,
            actionButton = {
                PrimaryButton(
                    if (falta.porEntregar) "Listo" else "Entendido",
                    onClick = { if (falta.porEntregar) noSeGuardo = !toques.entregado(falta.llave) else toques.cerrarVentana(falta.llave) },
                    modifier = calma.delBoton, enabled = calma.quieta, fullWidth = true,
                )
            },
        ) {
            if (noSeGuardo) Text("No se pudo guardar en este aparato. Toca «Listo» otra vez.", color = MaterialTheme.colorScheme.error)
        }
    }
}

/** Lo dejó en la caja y desde aquí se le puede devolver. */
internal val Reservation.seDevuelveAqui: Boolean get() = depositAtRegister?.canPayBack == true

/** hz:0e9fdf20:D24: al cancelarla o marcar que no vino, lo de la caja no se decide todavía: se dice. Null, no dejó nada ahí. */
internal val Reservation.loQueDejoAqui: String?
    get() = if (depositPaidWith == null || !dineroSinDecidir) null
        else "Dejó ${montoDelAnticipo(depositAmount)} ${comoLoDejo(depositPaidWith)}. Después eliges si se le devuelven."

/** Ya pagó y nadie ha dicho qué se hace con eso. */
internal val Reservation.dineroSinDecidir: Boolean
    get() = depositStatus == DepositStatus.PAID && refundStatus == null && depositSettledAt == null

internal val Reservation.yaTermino: Boolean get() = runCatching { !Instant.parse(endsAt).isAfter(Instant.now()) }.getOrDefault(false)

/** Lo pidió el personal y el cliente todavía no lo paga. */
internal val Reservation.anticipoSinPagar: Boolean get() = depositRequestedAt != null && depositStatus == DepositStatus.PENDING

/**
 * hz:0e9fdf20:D5 · su banco manda sobre este pago, o null. En la ficha va primero: con [Reservation.depositSettledAt] diría «Ya se descontó en
 * la caja». «Reembolsado» sin devolución nuestra es que se lo regresó su banco. Los textos son los del panel.
 */
internal val Reservation.loQueDiceSuBanco: String?
    get() = when {
        depositStatus == DepositStatus.DISPUTED -> "El cliente reclamó este pago a su banco y el banco ya retiró el dinero."
        depositStatus == DepositStatus.REFUNDED && refundStatus == null -> "El banco le regresó este pago al cliente."
        else -> null
    }?.let { if (porLlegar) "$it Cóbrale completo cuando llegue." else it }

/** Como lo dice la ficha: «26 de dic, 2026 · 06:00 – 06:30». */
internal fun VenueDateTimeFormatter.cuando(r: Reservation) = "${formatDate(r.startsAt)} · ${formatTime(r.startsAt)} – ${formatTime(r.endsAt)}"

internal val Reservation.palabra: String get() = palabraDelAnticipo(pagadoAlReservar = depositRequestedAt == null)
internal val Reservation.palabraConMayuscula: String get() = palabra.replaceFirstChar(Char::uppercase)

/** Lo que ya pagó, según quien pregunta; null si no se puede leer. */
internal val Reservation.montoQueSePregunta: String? get() = montoDelAnticipo(depositDecision?.amount ?: depositQuestion?.amount)

internal val Reservation.queHacemosConSuDinero: String
    get() = montoQueSePregunta?.let { "¿Qué hacemos con sus $it?" } ?: "¿Qué hacemos con su dinero?"

/** Viva se decide al cancelarla o al marcar que no vino; si ya llegó, lo que queda es la caja. */
internal fun destinosPosibles(r: Reservation, c: ReservationsCapability): List<DestinoDelDeposito> =
    if (r.loQueDiceSuBanco != null || (r.status != ReservationStatus.NO_SHOW && r.status != ReservationStatus.CANCELLED)) {
        emptyList()
    } else {
        val deja = r.depositDecision?.options.orEmpty()
        // hz:0e9fdf20:D24: lo de la caja no lo devuelve esa ruta, así que el SERVIDOR no lo pone ahí: se devuelve desde esta ficha.
        (if (r.seDevuelveAqui && deja.isNotEmpty()) deja + DestinoDelDeposito.REFUND.name else deja).destinos().filter {
            when (it) {
                DestinoDelDeposito.REFUND -> true
                DestinoDelDeposito.KEEP -> c.canCancel || !r.seDevuelveAqui
                DestinoDelDeposito.SETTLED -> c.canUpdate
            }
        }
    }

/**
 * En «No se presentó», devolverle o decir que sí vino piden además editar: sin eso sólo quedaría quedarse con el dinero. Lo de la caja lo
 * devuelve quien puede reembolsar, aunque no cancele citas; a quien no, el SERVIDOR le pide el PIN de un gerente (Codex código r1 #5).
 */
internal fun puedeDecidir(r: Reservation, c: ReservationsCapability): Boolean =
    r.seDevuelveAqui || (c.canCancel && (c.canUpdate || r.status != ReservationStatus.NO_SHOW))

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
                DestinoDelDeposito.REFUND -> "Se le devuelven" to
                    "${if (r.depositPaidWith == null) "A su tarjeta" else comoLoDejo(r.depositPaidWith).replaceFirstChar(Char::uppercase)}. No se puede deshacer"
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

/** Lo que viaja con la acción. [falta]: se pregunta ([opciones]) y nadie ha contestado algo que todavía se pueda. */
internal data class QueSeManda(
    val deposit: DestinoDelDeposito? = null,
    val falta: Boolean = false,
    val opciones: List<DestinoDelDeposito> = emptyList(),
)

/**
 * hz:0e9fdf20:D4: qué viaja al cancelar, según lo que está pintado: si la hoja dijo «Se le devuelven», eso se manda, aunque el SERVIDOR ya
 * fuera a preguntar. Si ya había contestado y al releer sólo queda devolverle, se le vuelve a preguntar: pudo elegir otra cosa.
 */
internal fun depositoAlCancelar(d: DecisionDelDeposito?, elegido: DestinoDelDeposito?): QueSeManda = when (d?.onCancel) {
    "ASK" -> queSeManda(d.cancelOptions.destinos(), elegido)
    "REFUND" -> if (elegido == null) QueSeManda(DestinoDelDeposito.REFUND) else queSeManda(listOf(DestinoDelDeposito.REFUND), elegido)
    else -> QueSeManda()
}

/** Lo mismo al marcar «No se presentó» o contestar «No vino». Quien no puede cancelar la marca igual, y su dinero queda sin decidir. */
internal fun depositoAlNoVenir(d: DecisionDelDeposito?, elegido: DestinoDelDeposito?, puedeCancelar: Boolean): QueSeManda =
    queSeManda(if (puedeCancelar) d?.noShowOptions.orEmpty().destinos() else emptyList(), elegido)

/** Si no queda ninguna que esta caja conozca no falta nada: se manda sin respuesta, y el botón no se apaga para siempre. */
private fun queSeManda(opciones: List<DestinoDelDeposito>, elegido: DestinoDelDeposito?): QueSeManda {
    val deposit = elegido?.takeIf { it in opciones }
    return QueSeManda(deposit, falta = deposit == null && opciones.isNotEmpty(), opciones)
}

@Composable
private fun QueHacemosConSuDinero(
    r: Reservation, opciones: List<DestinoDelDeposito>, elegido: DestinoDelDeposito?, onElegir: (DestinoDelDeposito) -> Unit, enabled: Boolean,
) {
    Text(r.queHacemosConSuDinero, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    DestinoDelDepositoOpciones(r, opciones, elegido, onElegir, enabled)
}

/** Nada, «Se le devuelven $300.00 a su tarjeta.» o la pregunta. También la usa la clase. */
@Composable
internal fun DepositoAlCancelar(r: Reservation, elegido: DestinoDelDeposito?, onElegir: (DestinoDelDeposito) -> Unit, enabled: Boolean) {
    r.loQueDejoAqui?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.md))
        return
    }
    val dinero = depositoAlCancelar(r.depositDecision, elegido)
    if (dinero == QueSeManda()) return
    Column(Modifier.padding(bottom = AvoqadoTheme.spacing.md)) {
        if (dinero.opciones.isNotEmpty()) {
            QueHacemosConSuDinero(r, dinero.opciones, elegido, onElegir, enabled)
        } else {
            Text(
                r.montoQueSePregunta?.let { "Se le devuelven $it a su tarjeta." } ?: "Se le devuelve su dinero a su tarjeta.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** «No se presentó» y «No vino» cuando hay dinero que decidir: [titulo] es el botón que se tocó. Se cierra al tocar; lo que sigue se ve en la ficha. */
@Composable
internal fun NoSePresentoDialog(
    r: Reservation,
    titulo: String,
    formatter: VenueDateTimeFormatter,
    puedeCancelar: Boolean,
    isOnline: Boolean,
    hayDedo: State<Boolean>,
    onDismiss: () -> Unit,
    onMarcar: (DestinoDelDeposito?) -> Unit,
) {
    var elegido by remember(r.depositDecision, r.startsAt) { mutableStateOf<DestinoDelDeposito?>(null) }
    fun dinero() = depositoAlNoVenir(r.depositDecision, elegido, puedeCancelar)
    // La reserva entera: así no falta nada de lo que se lee. No borra lo elegido.
    val calma = rememberCalmaDeLaVentana(listOf(r, puedeCancelar, isOnline), hayDedo, hastaConfirmar = true)
    AvoqadoDialog(
        title = titulo,
        description = NO_SE_PRESENTO_PREGUNTA,
        onDismiss = onDismiss,
        enLaVentana = calma.modifier,
        actionButton = {
            PrimaryButton(
                text = titulo, onClick = { onDismiss(); onMarcar(dinero().deposit) }, modifier = calma.delBoton,
                enabled = calma.quieta && isOnline && !dinero().falta, fullWidth = true,
            )
        },
    ) {
        // Aquí y no en los renglones: AvoqadoDialog no se desliza sin teclado, y la hoja y la ficha ya se deslizan solas.
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(formatter.cuando(r), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.padding(8.dp))
            val dejo = r.loQueDejoAqui
            if (dejo != null) {
                Text(dejo, style = MaterialTheme.typography.bodyMedium)
            } else if (dinero().opciones.isNotEmpty()) {
                QueHacemosConSuDinero(r, dinero().opciones, elegido, onElegir = { elegido = it }, enabled = isOnline && calma.abierta)
            } else if (!puedeCancelar && !r.depositDecision?.noShowOptions.isNullOrEmpty()) {
                Text(
                    (r.montoQueSePregunta?.let { "Sus $it quedan" } ?: "Su dinero queda") + " sin decidir: pide a un gerente que conteste en la reserva.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (!isOnline) Text(ReservationRepository.mensajeSinRed(ReservationAction.NO_SHOW), style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal const val NO_SE_PRESENTO_PREGUNTA = "¿Confirmas que el cliente no se presentó?"
