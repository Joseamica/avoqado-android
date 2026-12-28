package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.dondeSeCobra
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

private const val UN_GERENTE = "Pide a un gerente que conteste"

/** Con más que esto por delante, «Todavía no le cobramos» puede ser cierto sin que el cliente haya llegado. */
private const val UNA_HORA_MS = 60 * 60_000L

/** Sale [PreguntaDelAnticipoPanel]. */
internal val Reservation.sePreguntaPorSuDinero: Boolean
    get() = loQueDiceSuBanco == null && (depositQuestion != null || !depositDecision?.options.isNullOrEmpty())

internal val Reservation.porLlegar: Boolean get() = status == ReservationStatus.PENDING || status == ReservationStatus.CONFIRMED

/**
 * Sólo si el SERVIDOR pregunta, y sólo lo que aplica a como va la cita y a lo que puede esta persona. Con [Reservation.depositDecision], lo que
 * él deja contestar (hz:0e9fdf20:D4); uno anterior sólo manda [Reservation.depositQuestion] y se decide aquí, como en D1.
 */
internal fun respuestasPosibles(r: Reservation, c: ReservationsCapability): List<RespuestaDelAnticipo> {
    if (!c.canUpdate || r.loQueDiceSuBanco != null) return emptyList()
    r.depositDecision?.options?.let { deja ->
        return RespuestaDelAnticipo.entries.filter {
            when (it) {
                RespuestaDelAnticipo.TODAVIA_NO -> "NOT_CHARGED" in deja
                RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> "CHARGED_REMAINDER" in deja
                // hz:0e9fdf20:D24: lo que se dejó en la caja se devuelve aquí mismo, con el permiso de reembolsar.
                RespuestaDelAnticipo.TODO -> ("CHARGED_ALL" in deja && c.canCancel) || (r.seDevuelveAqui && "CHARGED_REMAINDER" in deja)
                RespuestaDelAnticipo.NO_VINO -> "NO_SHOW" in deja && r.porLlegar
            }
        }
    }
    val pregunta = r.depositQuestion ?: return emptyList()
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
 *
 * hz:0e9fdf20:D4 · en una cancelada o que no se presentó pregunta primero qué se hace con ese dinero; lo de la caja queda detrás de «Sí vino».
 */
@Composable
internal fun PreguntaDelAnticipoPanel(
    state: ReservationDetailUiState,
    isOnline: Boolean,
    /** Otra cosa de esta cita va en camino fuera de [ReservationDetailUiState.pendingAction] («Sí llegó»). */
    ocupada: Boolean,
    formatter: VenueDateTimeFormatter,
    /** Ver [rememberCalmaDeLaVentana]. */
    hayDedo: State<Boolean>,
    /** Con lo que decía al tocar: si la ficha se repinta, la ventana abierta no cambia de texto. */
    porConfirmar: MutableState<Pair<RespuestaDelAnticipo, String>?> = remember { mutableStateOf(null) },
    /** No, si ya se abrió otra ventana de la ficha y todavía no sale. */
    puedeAbrir: () -> Boolean = { true },
    cosa: String = "cita",
    conMesas: Boolean = false,
    ahora: () -> Long = System::currentTimeMillis,
    onDecidir: (DestinoDelDeposito) -> Unit = {},
    /** hz:0e9fdf20:D24: se le devuelve de la caja, con su propia ventana. True: es «Le cobramos todo». */
    onDevolver: (contesta: Boolean) -> Unit = {},
    /** «No vino» con lo que se hace con su dinero; null, sin decidir. */
    onNoVino: (DestinoDelDeposito?) -> Unit = {},
    onContestar: (RespuestaDelAnticipo) -> Unit,
) {
    val r = state.reservation ?: return
    val pregunta = r.depositQuestion
    val deja = r.depositDecision?.options
    if (!r.sePreguntaPorSuDinero) return
    val posibles = state.respuestasDelAnticipo
    val destinos = destinosPosibles(r, state.capability)
    val monto = r.montoQueSePregunta
    val porDonde = if (r.depositPaidWith == null) "a su tarjeta" else comoLoDejo(r.depositPaidWith)
    val seLeRegresa = if (monto == null) "Se le regresa $porDonde" else "Se le regresan $monto $porDonde"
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
            if (yaLlego) "Su cuenta sale con el ${r.palabra} descontado"
            // Contesta al tocarlo, sin ventana: lo que ya no se deshace se dice aquí.
            else "Se marca su llegada y su cuenta sale con el ${r.palabra} descontado" + if (sinRegreso.isEmpty()) "" else ".$sinRegreso"
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> (if (yaLlego) "" else "Se marca su llegada. ") + "No se cobra ni se devuelve nada"
        RespuestaDelAnticipo.TODO -> seLeRegresa
        RespuestaDelAnticipo.NO_VINO -> "Se marca «No se presentó»"
    }
    /** Lo que se pregunta antes; null, el toque ya contesta. Se llama al TOCAR: con la ficha abierta un rato, la hora de pintar ya pasó. */
    fun confirmacion(cual: RespuestaDelAnticipo): String? = when (cual) {
        RespuestaDelAnticipo.TODAVIA_NO -> {
            val falta = VenueDateTimeFormatter.parseIso(r.startsAt)?.let { it.toEpochMilli() - ahora() } ?: 0
            if (r.porLlegar && falta > UNA_HORA_MS) "Se marca su llegada ahora y se abre su cuenta. Su $cosa es a las ${formatter.formatTime(r.startsAt)}" else null
        }
        RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA -> if (sinRegreso.isEmpty()) null else "${renglon(cual)}.$sinRegreso"
        RespuestaDelAnticipo.TODO -> "$seLeRegresa. Sólo si ya pagó completo.$sinRegreso"
        RespuestaDelAnticipo.NO_VINO -> NO_SE_PRESENTO_PREGUNTA
    }

    // Con la ventana abierta, otro aparato contestó o movió la cita: lo que decía ya no es cierto.
    LaunchedEffect(posibles, sinRegreso, r.startsAt) { porConfirmar.value = null }
    var siVino by remember(r.id, r.status) { mutableStateOf(false) }
    val toques = remember { mutableIntStateOf(0) }
    val decidiendo = destinos.isNotEmpty() && !(siVino && posibles.isNotEmpty())
    // Lo que se VE: el segundo toque de «Sí vino» no cae en «Todavía no le cobramos», que ahí marca la llegada sin confirmar.
    val libre = yaSeAsentaron(if (decidiendo) destinos else posibles, state.pendingAction != null, toques.intValue) && isOnline && !ocupada

    if (decidiendo) {
        // Nada marcado de antes: si cambia la cita o lo que se puede contestar, se vuelve a elegir.
        var elegido by remember(r.id, r.status, destinos) { mutableStateOf<DestinoDelDeposito?>(null) }
        PendingPanel(r.queHacemosConSuDinero, lines = emptyList(), modifier = Modifier.cuenta(toques)) {
            if (puedeDecidir(r, state.capability)) {
                DestinoDelDepositoOpciones(r, destinos, elegido, onElegir = { elegido = it }, enabled = libre)
                PrimaryButton(
                    text = if (state.pendingAction == null) "Guardar respuesta" else GUARDANDO,
                    onClick = {
                        val cual = elegido
                        if (cual == DestinoDelDeposito.REFUND && r.depositPaidWith != null) { if (puedeAbrir()) onDevolver(false) } else cual?.let(onDecidir)
                    },
                    enabled = libre && elegido != null,
                    fullWidth = true,
                )
                if (!isOnline) Text(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_KEEP), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(UN_GERENTE, style = MaterialTheme.typography.bodyMedium)
            }
            if (posibles.isNotEmpty()) {
                OutlinedButton(onClick = { siVino = true }, enabled = libre, shape = RoundedCornerShape(50)) { Text("Sí vino") }
            }
        }
        return
    }

    // Una mesa sin servicio no tiene cuenta que abrir con él descontado: lo descuenta quien cobra.
    val loDescuentaLaCaja = deja != null && "NOT_CHARGED" !in deja && pregunta?.orderWithoutDeposit == null &&
        (r.porLlegar || r.status == ReservationStatus.CHECKED_IN)
    PendingPanel("${r.palabraConMayuscula} sin usar${monto?.let { ": $it" }.orEmpty()} · ¿Qué pasó en la caja?", lines = emptyList(), modifier = Modifier.cuenta(toques)) {
        pregunta?.orderWithoutDeposit?.let { cuenta ->
            Text(
                "Su cuenta ${cuenta.orderNumber} se abrió sin descontar el ${r.palabra}." + when {
                    state.noSeDeshace == cuenta.id -> " Ya tiene un pago y su llegada ya no se puede deshacer" + listOfNotNull(
                        r.unpaidOrder?.takeIf { it.id == cuenta.id }?.let { "cobra lo que falta ${dondeSeCobra(it.isTableOrder, conMesas)}" },
                        "contesta aquí qué pasó".takeIf { posibles.isNotEmpty() },
                    ).joinToString(" y ").let { if (it.isEmpty()) "" else ": $it" }
                    state.canUndoCheckIn -> " Si todavía no le cobras, toca «$DESHACER_LLEGADA» y vuelve a marcarla"
                    else -> ""
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!state.capability.canUpdate) {
            Text(UN_GERENTE, style = MaterialTheme.typography.bodyMedium)
        } else if (loDescuentaLaCaja) {
            Text((monto?.let { "Descuéntale los $it" } ?: "Descuéntaselo") + " en la caja y contesta aquí", style = MaterialTheme.typography.bodyMedium)
        }
        posibles.forEach { cual ->
            OutlinedButton(
                onClick = {
                    val antes = confirmacion(cual)
                    if (puedeAbrir()) when {
                        cual == RespuestaDelAnticipo.TODO && r.depositPaidWith != null -> onDevolver(true)
                        antes == null -> onContestar(cual)
                        else -> porConfirmar.value = cual to antes
                    }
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
        if (state.capability.canUpdate && !state.capability.canCancel && deja?.contains("CHARGED_ALL") != false) {
            Text("Si ya le cobraron todo, pide a un gerente que conteste.", style = MaterialTheme.typography.bodyMedium)
        }
        if (!isOnline && posibles.isNotEmpty()) {
            Text(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_SETTLED, r.palabra), style = MaterialTheme.typography.bodySmall)
        }
        if (destinos.isNotEmpty()) OutlinedButton(onClick = { siVino = false }, enabled = libre, shape = RoundedCornerShape(50)) { Text("Volver") }
    }

    // Otro aparato contestó y el recuadro se va con su ventana: la ficha no se queda creyendo que sigue abierta.
    DisposableEffect(Unit) { onDispose { porConfirmar.value = null } }
    porConfirmar.value?.let { (cual, antes) ->
        // Siempre con la hora que se ve: si alguien la movió, no se marca la falta en la nueva (Codex código r1 #4).
        if (cual == RespuestaDelAnticipo.NO_VINO) {
            NoSePresentoDialog(r, cual.texto, formatter, state.capability.canCancel, isOnline, hayDedo, onDismiss = { porConfirmar.value = null }, onMarcar = onNoVino)
        } else {
            val calma = rememberCalmaDeLaVentana(listOf(cual, antes, isOnline), hayDedo, hastaConfirmar = true)
            AvoqadoDialog(
                title = cual.texto,
                description = antes,
                onDismiss = { porConfirmar.value = null },
                enLaVentana = calma.modifier,
                actionButton = {
                    // Se cierra al tocar, como «Deshacer llegada»: lo que sigue se ve en la ficha.
                    PrimaryButton(
                        cual.texto, onClick = { porConfirmar.value = null; onContestar(cual) }, modifier = calma.delBoton,
                        enabled = calma.quieta && isOnline, fullWidth = true,
                    )
                },
            ) {}
        }
    }
}
