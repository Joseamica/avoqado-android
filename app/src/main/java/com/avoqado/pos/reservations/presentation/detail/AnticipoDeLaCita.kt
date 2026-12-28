package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.CajaParaElServidor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.AnticipoPorPedir
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.presentation.undo.PendingPanel

/** hz:0e9fdf20:D24: [YA_LO_PAGO], el que se le pidió por la liga y lo dejó aquí. [LE_COBRAMOS_TODO], la devolución que contesta «¿Qué pasó en la caja?». */
internal enum class VentanaDelAnticipo { PEDIR, YA_LO_PAGO, QUITAR, DEVOLVER, LE_COBRAMOS_TODO }

/** Las dos últimas se llaman como las espera el SERVIDOR. */
internal enum class ComoLoDeja(val texto: String) { LIGA("Mandar la liga"), CASH("En efectivo"), TRANSFER("Por transferencia") }

/** Por qué no se puede mover efectivo desde este aparato; null si hay caja abierta. */
internal fun sinCaja(caja: CajaParaElServidor?, para: String): String? = when (caja) {
    is CajaParaElServidor.Abierta -> null
    null -> "Revisando la caja…"
    CajaParaElServidor.Cerrada -> "Abre la caja para $para en efectivo"
    CajaParaElServidor.PorSubir -> "La caja se abrió sin internet y todavía no termina de subir. Espera un momento"
    CajaParaElServidor.Ninguna -> "Este aparato no lleva caja"
}

private val IMPORTE = Regex("""\d{1,7}(\.\d{1,2})?""")

/** Lo que se teclea, como lo espera el SERVIDOR («100.5»), o null si no es un importe entre el mínimo y el máximo de esta cita. */
internal fun importeDelAnticipo(tecleado: String, pide: AnticipoPorPedir): String? {
    val monto = tecleado.trim().takeIf(IMPORTE::matches)?.toBigDecimal() ?: return null
    val min = pide.min?.toBigDecimalOrNull() ?: return null
    val max = pide.max?.toBigDecimalOrNull() ?: return null
    return monto.takeIf { it in min..max }?.stripTrailingZeros()?.toPlainString()
}

/**
 * hz:0e9fdf20:D24. Recibir o devolver se quedó sin respuesta, o falta entregárselo. Va hasta arriba y en lugar de la pregunta que ya contestó:
 * abajo, junto a su anticipo, quedaba medio tapado (28-dic, en la tableta).
 */
@Composable
internal fun AvisoDeLaCaja(state: ReservationDetailUiState, isOnline: Boolean, ocupada: Boolean, onRevisar: () -> Unit, onEntregar: () -> Unit) {
    val t = state.avisoDeLaCaja ?: return
    val cuanto = "${t.cuanto} ${comoLoDejo(t.paidWith)}"
    when {
        t.porEntregar -> PendingPanel("Falta entregarle $cuanto. La devolución ya quedó registrada.", lines = emptyList()) {
            // Abre la misma ventana de antes: ahí se confirma con calma.
            OutlinedButton(onClick = onEntregar, shape = RoundedCornerShape(50)) { Text("Entregar") }
        }
        !t.enDuda -> PendingPanel("Se está registrando: $cuanto. Espera a que termine.", lines = emptyList())
        else -> PendingPanel(ReservationRepository.sinSaberSiSeGuardo(t.accion), lines = listOf(cuanto)) {
            OutlinedButton(onClick = onRevisar, enabled = isOnline && !ocupada && state.pendingAction == null, shape = RoundedCornerShape(50)) {
                Text(if (state.pendingAction == t.accion) "Revisando…" else "Revisar")
            }
        }
    }
}

/**
 * Lo que pagó o le falta pagar. hz:0e9fdf20:D23: desde aquí el personal pide el anticipo, manda o copia su liga y lo quita, con los
 * mismos textos que el panel. hz:0e9fdf20:D24: y aquí mismo lo recibe o lo devuelve, en efectivo o por transferencia. Todo necesita internet, menos copiar una liga que ya se ve. [seOfrece]: ver [ReservationDetailViewModel.ofreceAnticipo].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AnticipoDeLaCita(
    state: ReservationDetailUiState,
    isOnline: Boolean,
    ocupada: Boolean,
    seOfrece: Boolean,
    formatter: VenueDateTimeFormatter,
    /** Ver [rememberCalmaDeLaVentana]. */
    hayDedo: State<Boolean>,
    ventana: MutableState<VentanaDelAnticipo?>,
    /** No, si ya se abrió otra ventana de la ficha y todavía no sale. */
    puedeAbrir: () -> Boolean,
    cosa: String,
    /** Al abrir una ventana se relee la cita: el teléfono, el precio o el anticipo pudieron cambiar desde que se abrió la ficha. */
    onAbrir: () -> Unit,
    onPedir: (amount: String, porWhatsApp: Boolean) -> Unit,
    /** Con el `depositRequestedAt` del que está pintado. */
    onRecibir: (amount: String, paidWith: String, pedidoEl: String?) -> Unit,
    onDevolver: (contesta: Boolean) -> Unit,
    /** Los dos, con el `depositRequestedAt` del que está pintado. */
    onMandar: (pedidoEl: String?) -> Unit,
    onQuitar: (pedidoEl: String?) -> Unit,
    onCopiada: () -> Unit,
) {
    val r = state.reservation ?: return
    if (r.depositAmount == null && !seOfrece) return
    val conTelefono = !r.displayPhone.isNullOrBlank()
    val sePuedePedir = seOfrece && (state.porLaLiga ?: state.dejandoloAqui) != null
    val yaLoPago = r.depositAmount != null && state.dejandoloAqui != null
    val sePuedeMandar = state.esperaQueLoPague && state.capability.canUpdate && conTelefono
    // Desde el día de la cita se pregunta por ese dinero, y ahí «Le cobramos todo» también marca su llegada: a quien no ha llegado se le puede
    // devolver aparte (Codex código r3 #4). Ya que llegó, o si ya no va a venir, se contesta en su recuadro.
    val sePuedeDevolver = r.seDevuelveAqui && (r.porLlegar || !r.sePreguntaPorSuDinero)
    val liga = r.depositPayUrl
    val toques = remember { mutableIntStateOf(0) }
    // Al pedirlo, «Volver a mandar» sale donde estaba «Pedir anticipo»: quien sigue picando mandaría otro mensaje. Y si alguien pidió otro,
    // los botones son los mismos y el importe no.
    val quieto = yaSeAsentaron(
        listOf(sePuedePedir, yaLoPago, sePuedeMandar, liga != null, state.puedeQuitarAnticipo, sePuedeDevolver, r.depositRequestedAt), state.pendingAction != null, toques.intValue, alSalir = false,
    )
    val libre = quieto && isOnline && !ocupada && state.porRevisar == null
    val portapapeles = LocalClipboardManager.current
    fun abrir(v: VentanaDelAnticipo) {
        if (!puedeAbrir()) return
        ventana.value = v
        onAbrir()
    }

    Column(Modifier.cuenta(toques)) {
        InfoSection(if (r.depositAmount == null) "Anticipo" else r.palabraConMayuscula) {
            if (seOfrece) {
                OutlinedButton(
                    onClick = { abrir(VentanaDelAnticipo.PEDIR) },
                    enabled = libre && sePuedePedir,
                    shape = RoundedCornerShape(50),
                ) {
                    Text(
                        when (state.pendingAction) {
                            ReservationAction.DEPOSIT_REQUEST -> "Pidiendo…"
                            ReservationAction.DEPOSIT_RECEIVE -> GUARDANDO
                            else -> PEDIR_ANTICIPO
                        },
                    )
                }
                when {
                    !sePuedePedir -> Renglon((r.depositRequestable?.takeIf { state.ofreceLaLiga } ?: r.depositCollectable)?.porQueNo.orEmpty())
                    !isOnline -> Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_REQUEST))
                }
                return@InfoSection
            }
            InfoRow("Monto", montoDelAnticipo(r.depositAmount) ?: r.depositAmount)
            InfoRow("Estado", estadoDelAnticipo(r))
            r.depositAtRegister?.let {
                InfoRow("Lo recibió", formatter.quienYCuando(it.receivedBy, it.receivedAt))
                InfoRow("Lo devolvió", formatter.quienYCuando(it.returnedBy, it.returnedAt))
            }
            if (r.depositRefundable) Renglon("Para devolverlo: en el panel, desde su $cosa, con «Devolver ${r.palabra}».")
            if (state.esperaQueLoPague) {
                Renglon("No se cancela sola si no paga")
                Renglon(
                    r.depositLinkSentAt?.let { "Enviada por WhatsApp el ${formatter.formatDate(it)}, ${formatter.formatTime(it)}" }
                        ?: if (conTelefono) "Sin enviar" else SIN_TELEFONO,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                if (yaLoPago) {
                    OutlinedButton(onClick = { abrir(VentanaDelAnticipo.YA_LO_PAGO) }, enabled = libre, shape = RoundedCornerShape(50)) {
                        Text(if (state.pendingAction == ReservationAction.DEPOSIT_RECEIVE) GUARDANDO else YA_LO_PAGO_AQUI)
                    }
                }
                if (sePuedeDevolver) {
                    OutlinedButton(onClick = { abrir(VentanaDelAnticipo.DEVOLVER) }, enabled = libre, shape = RoundedCornerShape(50)) {
                        Text(if (state.pendingAction == ReservationAction.DEPOSIT_PAY_BACK) GUARDANDO else "Devolver ${montoDelAnticipo(r.depositAmount)}")
                    }
                }
                if (sePuedeMandar) {
                    OutlinedButton(onClick = { if (puedeAbrir()) onMandar(r.depositRequestedAt) }, enabled = libre, shape = RoundedCornerShape(50)) {
                        Text(
                            when {
                                state.pendingAction == ReservationAction.DEPOSIT_SEND -> "Mandando…"
                                r.depositLinkSentAt == null -> "Mandar por WhatsApp"
                                else -> "Volver a mandar"
                            },
                        )
                    }
                }
                if (liga != null) {
                    OutlinedButton(
                        onClick = { portapapeles.setText(AnnotatedString(liga)); onCopiada() }, enabled = quieto, shape = RoundedCornerShape(50),
                    ) { Text("Copiar liga") }
                }
                if (state.puedeQuitarAnticipo) {
                    OutlinedButton(onClick = { abrir(VentanaDelAnticipo.QUITAR) }, enabled = libre, shape = RoundedCornerShape(50)) {
                        Text(if (state.pendingAction == ReservationAction.DEPOSIT_REMOVE) "Quitando…" else QUITAR_ANTICIPO)
                    }
                }
            }
            if (!isOnline && state.puedeQuitarAnticipo) Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_REMOVE))
            if (!isOnline && r.seDevuelveAqui) Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_PAY_BACK, r.palabra))
        }
    }

    // Con la ventana abierta, lo pagó o alguien más lo pidió o lo quitó: ya no aplica. Y si la sección se va, su ventana se olvida.
    val aplican = VentanaDelAnticipo.entries.filter {
        when (it) {
            VentanaDelAnticipo.PEDIR -> sePuedePedir
            VentanaDelAnticipo.YA_LO_PAGO -> yaLoPago
            VentanaDelAnticipo.QUITAR -> state.puedeQuitarAnticipo
            VentanaDelAnticipo.DEVOLVER -> r.seDevuelveAqui
            VentanaDelAnticipo.LE_COBRAMOS_TODO -> r.seDevuelveAqui && r.sePreguntaPorSuDinero
        }
    }
    LaunchedEffect(aplican) { if (ventana.value !in aplican) ventana.value = null }
    DisposableEffect(Unit) { onDispose { ventana.value = null } }
    // Aquí, no en la ventana: si no salió, al volver a abrirla está lo que se había escrito.
    var tecleado by rememberSaveable(r.id, r.depositRequestedAt) { mutableStateOf(r.depositAmount.orEmpty()) }
    var porWhatsApp by rememberSaveable(r.id) { mutableStateOf(true) }
    when (val abierta = ventana.value) {
        VentanaDelAnticipo.PEDIR, VentanaDelAnticipo.YA_LO_PAGO -> PedirAnticipoDialog(
            state, r, yaPedido = abierta == VentanaDelAnticipo.YA_LO_PAGO, isOnline, hayDedo, tecleado, { tecleado = it }, porWhatsApp && conTelefono,
            { porWhatsApp = it }, conTelefono, onDismiss = { ventana.value = null },
        ) { amount, como ->
            ventana.value = null
            if (como == ComoLoDeja.LIGA) onPedir(amount, porWhatsApp && conTelefono) else onRecibir(amount, como.name, r.depositRequestedAt)
        }
        VentanaDelAnticipo.DEVOLVER, VentanaDelAnticipo.LE_COBRAMOS_TODO -> {
            val contesta = abierta == VentanaDelAnticipo.LE_COBRAMOS_TODO
            val como = comoLoDejo(r.depositPaidWith)
            val falta = if (r.depositPaidWith == EFECTIVO) sinCaja(state.caja, "devolverlo") else null
            val calma = rememberCalmaDeLaVentana(listOf(r.depositAmount, r.depositPaidWith, falta, isOnline), hayDedo, hastaConfirmar = true)
            AvoqadoDialog(
                title = if (contesta) RespuestaDelAnticipo.TODO.texto else "Devolver ${montoDelAnticipo(r.depositAmount)}",
                description = (if (contesta) "Sólo si ya pagó completo. " else "") +
                    if (r.depositPaidWith == EFECTIVO) "Sale de esta caja. Primero se registra y luego se los entregas."
                    else "Primero se registra y luego se los transfieres tú: Avoqado no mueve ese dinero.",
                onDismiss = { ventana.value = null },
                enLaVentana = calma.modifier,
                actionButton = {
                    PrimaryButton(
                        "Devolver ${montoDelAnticipo(r.depositAmount)} $como", onClick = { ventana.value = null; onDevolver(contesta) }, modifier = calma.delBoton,
                        enabled = calma.quieta && isOnline && falta == null, fullWidth = true,
                    )
                },
            ) {
                falta?.let { Renglon(it) }
                if (!isOnline) Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_PAY_BACK, r.palabra))
            }
        }
        VentanaDelAnticipo.QUITAR -> {
            val calma = rememberCalmaDeLaVentana(listOf(r.depositRequestedAt, isOnline), hayDedo, hastaConfirmar = true)
            AvoqadoDialog(
                title = "$QUITAR_ANTICIPO de ${montoDelAnticipo(r.depositAmount) ?: r.depositAmount}",
                description = "La liga deja de servir. La $cosa no cambia.",
                onDismiss = { ventana.value = null },
                enLaVentana = calma.modifier,
                actionButton = {
                    PrimaryButton(
                        QUITAR_ANTICIPO, onClick = { ventana.value = null; onQuitar(r.depositRequestedAt) }, modifier = calma.delBoton,
                        enabled = calma.quieta && isOnline, fullWidth = true,
                    )
                },
            ) {}
        }
        null -> Unit
    }
}

/**
 * Le manda un mensaje de verdad al cliente o mueve la caja: el botón dice cuánto y cómo, y espera un segundo sin toques. Ninguna manera de
 * dejarlo aquí viene marcada: la elige quien ya tiene el dinero enfrente.
 */
@Composable
private fun PedirAnticipoDialog(
    state: ReservationDetailUiState,
    r: Reservation,
    /** Se le pidió por la liga y lo dejó aquí: sólo falta decir cómo. */
    yaPedido: Boolean,
    isOnline: Boolean,
    hayDedo: State<Boolean>,
    tecleado: String,
    onTeclear: (String) -> Unit,
    porWhatsApp: Boolean,
    onPorWhatsApp: (Boolean) -> Unit,
    conTelefono: Boolean,
    onDismiss: () -> Unit,
    onListo: (amount: String, como: ComoLoDeja) -> Unit,
) {
    val maneras = ComoLoDeja.entries.filter { if (it == ComoLoDeja.LIGA) !yaPedido && state.ofreceLaLiga else state.ofreceDejarloAqui }
    fun falta(como: ComoLoDeja): String? = when {
        como == ComoLoDeja.LIGA -> if (state.porLaLiga == null) r.depositRequestable?.porQueNo.orEmpty() else null
        state.dejandoloAqui == null -> r.depositCollectable?.porQueNo.orEmpty()
        else -> if (como == ComoLoDeja.CASH) sinCaja(state.caja, "recibirlo") else null
    }
    var elegida by rememberSaveable { mutableStateOf<ComoLoDeja?>(null) }
    val como = (elegida ?: ComoLoDeja.LIGA).takeIf { it in maneras && falta(it) == null }
    val pide = if (como == ComoLoDeja.LIGA) state.porLaLiga else state.dejandoloAqui ?: state.porLaLiga
    val amount = pide?.let { importeDelAnticipo(tecleado, it) }
    val calma = rememberCalmaDeLaVentana(listOf(pide?.min, pide?.max, r.displayPhone, isOnline, como), hayDedo, hastaConfirmar = true)
    AvoqadoDialog(
        title = if (yaPedido) YA_LO_PAGO_AQUI else PEDIR_ANTICIPO,
        description = when {
            yaPedido -> "Su liga deja de servir y se descuenta de su cuenta al marcar la llegada."
            maneras == listOf(ComoLoDeja.LIGA) -> "El cliente lo paga en línea y se descuenta de su cuenta al marcar la llegada."
            else -> "Se descuenta de su cuenta al marcar la llegada."
        },
        onDismiss = onDismiss,
        enLaVentana = calma.modifier,
        actionButton = {
            PrimaryButton(
                when (como) {
                    null -> "Elige cómo lo deja"
                    ComoLoDeja.LIGA -> amount?.let { "$PEDIR_ANTICIPO de ${montoDelAnticipo(it)}" } ?: PEDIR_ANTICIPO
                    else -> "Recibir ${amount?.let { "${montoDelAnticipo(it)} " }.orEmpty()}${comoLoDejo(como.name)}"
                },
                onClick = { if (amount != null && como != null) onListo(amount, como) }, modifier = calma.delBoton,
                enabled = calma.quieta && isOnline && amount != null && como != null, fullWidth = true,
            )
        },
    ) {
        // Con las tres maneras no cabe en una terminal acostada: sin teclado, AvoqadoDialog no se desliza solo.
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
            OutlinedTextField(
                value = tecleado,
                onValueChange = { nuevo -> onTeclear(nuevo.replace(',', '.').filter { it.isDigit() || it == '.' }) },
                label = { Text("Importe") },
                prefix = { Text("$") },
                singleLine = true,
                // Rojo sólo si ya no hay cómo arreglarlo siguiendo de teclear: con «1» de «100» todavía no está mal.
                isError = amount == null && tecleado.isNotEmpty() &&
                    (!IMPORTE.matches(tecleado.removeSuffix(".")) || tecleado.toBigDecimalOrNull().let { it != null && it > (pide?.max?.toBigDecimalOrNull() ?: it) }),
                supportingText = {
                    Text(if (como == ComoLoDeja.LIGA) "De ${montoDelAnticipo(pide?.min)} a ${montoDelAnticipo(pide?.max)}" else "Hasta ${montoDelAnticipo(pide?.max)}")
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            if (maneras != listOf(ComoLoDeja.LIGA)) {
                Column(Modifier.selectableGroup()) {
                    Text("¿Cómo lo deja?", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    maneras.forEach { cual ->
                        val porQueNo = falta(cual)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(cual == como, enabled = porQueNo == null, role = Role.RadioButton, onClick = { elegida = cual }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = cual == como, onClick = null, enabled = porQueNo == null)
                            Column(Modifier.weight(1f).padding(start = AvoqadoTheme.spacing.sm)) {
                                Text(cual.texto, style = MaterialTheme.typography.bodyLarge)
                                Renglon(
                                    porQueNo ?: when (cual) {
                                        ComoLoDeja.LIGA -> "Lo paga en línea, con su tarjeta"
                                        ComoLoDeja.CASH -> "Entra a esta caja"
                                        ComoLoDeja.TRANSFER -> "Revisa que ya te haya llegado"
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (como == ComoLoDeja.LIGA) Row(
                Modifier.fillMaxWidth().toggleable(porWhatsApp, enabled = conTelefono, role = Role.Switch, onValueChange = onPorWhatsApp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Mandar la liga por WhatsApp", style = MaterialTheme.typography.bodyLarge)
                    Renglon(if (conTelefono) "Al ${r.displayPhone}" else SIN_TELEFONO)
                }
                Switch(checked = porWhatsApp, onCheckedChange = null, enabled = conTelefono)
            }
            if (!isOnline) Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_REQUEST))
        }
    }
}

/** Por qué no, en llano; null si sí se puede. */
private val AnticipoPorPedir.porQueNo: String?
    get() = if (ok) null else motivo.orEmpty() + if (code == "DEPOSIT_ONLINE_CHARGES_REQUIRED") " Se conectan en el panel, en Integraciones." else ""

/** «Lupita Gómez · 28 de dic, 2026, 11:03». */
private fun VenueDateTimeFormatter.quienYCuando(quien: String?, cuando: String?): String =
    listOfNotNull(quien, cuando?.let { "${formatDate(it)}, ${formatTime(it)}" }).joinToString(" · ")

@Composable
private fun Renglon(texto: String) = Text(texto, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

internal const val PEDIR_ANTICIPO = "Pedir anticipo"
internal const val QUITAR_ANTICIPO = "Quitar anticipo"
internal const val YA_LO_PAGO_AQUI = "Ya me lo pagó aquí"
private const val SIN_TELEFONO = "Sin teléfono: copia la liga y mándasela tú"
