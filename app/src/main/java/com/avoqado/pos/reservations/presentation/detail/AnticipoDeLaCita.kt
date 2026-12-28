package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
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

internal enum class VentanaDelAnticipo { PEDIR, QUITAR }

private val IMPORTE = Regex("""\d{1,7}(\.\d{1,2})?""")

/** Lo que se teclea, como lo espera el SERVIDOR («100.5»), o null si no es un importe entre el mínimo y el máximo de esta cita. */
internal fun importeDelAnticipo(tecleado: String, pide: AnticipoPorPedir): String? {
    val monto = tecleado.trim().takeIf(IMPORTE::matches)?.toBigDecimal() ?: return null
    val min = pide.min?.toBigDecimalOrNull() ?: return null
    val max = pide.max?.toBigDecimalOrNull() ?: return null
    return monto.takeIf { it in min..max }?.stripTrailingZeros()?.toPlainString()
}

/**
 * Lo que pagó o le falta pagar en línea. hz:0e9fdf20:D23: desde aquí el personal pide el anticipo, manda o copia su liga y lo quita, con los
 * mismos textos que el panel. Todo necesita internet, menos copiar una liga que ya se ve. [seOfrece]: ver [ReservationDetailViewModel.ofreceAnticipo].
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
    /** Los dos, con el `depositRequestedAt` del que está pintado. */
    onMandar: (pedidoEl: String?) -> Unit,
    onQuitar: (pedidoEl: String?) -> Unit,
    onCopiada: () -> Unit,
) {
    val r = state.reservation ?: return
    if (r.depositAmount == null && !seOfrece) return
    val pide = r.depositRequestable?.takeIf { seOfrece }
    val conTelefono = !r.displayPhone.isNullOrBlank()
    val sePuedePedir = pide?.ok == true
    val sePuedeMandar = state.esperaQueLoPague && state.capability.canUpdate && conTelefono
    val liga = r.depositPayUrl
    val toques = remember { mutableIntStateOf(0) }
    // Al pedirlo, «Volver a mandar» sale donde estaba «Pedir anticipo»: quien sigue picando mandaría otro mensaje. Y si alguien pidió otro,
    // los botones son los mismos y el importe no.
    val quieto = yaSeAsentaron(
        listOf(sePuedePedir, sePuedeMandar, liga != null, state.puedeQuitarAnticipo, r.depositRequestedAt), state.pendingAction != null, toques.intValue, alSalir = false,
    )
    val libre = quieto && isOnline && !ocupada
    val portapapeles = LocalClipboardManager.current
    fun abrir(v: VentanaDelAnticipo) {
        if (!puedeAbrir()) return
        ventana.value = v
        onAbrir()
    }

    Column(Modifier.cuenta(toques)) {
        InfoSection(if (r.depositAmount == null) "Anticipo" else r.palabraConMayuscula) {
            if (pide != null) {
                OutlinedButton(
                    onClick = { abrir(VentanaDelAnticipo.PEDIR) },
                    enabled = libre && pide.ok,
                    shape = RoundedCornerShape(50),
                ) { Text(if (state.pendingAction == ReservationAction.DEPOSIT_REQUEST) "Pidiendo…" else PEDIR_ANTICIPO) }
                when {
                    !pide.ok -> Renglon(pide.motivo.orEmpty() + if (pide.code == "DEPOSIT_ONLINE_CHARGES_REQUIRED") " Se conectan en el panel, en Integraciones." else "")
                    !isOnline -> Renglon(ReservationRepository.mensajeSinRed(ReservationAction.DEPOSIT_REQUEST))
                }
                return@InfoSection
            }
            InfoRow("Monto", montoDelAnticipo(r.depositAmount) ?: r.depositAmount)
            InfoRow("Estado", estadoDelAnticipo(r))
            if (r.depositRefundable) Renglon("Para devolverlo: en el panel, desde su $cosa, con «Devolver ${r.palabra}».")
            if (state.esperaQueLoPague) {
                Renglon("No se cancela sola si no paga")
                Renglon(
                    r.depositLinkSentAt?.let { "Enviada por WhatsApp el ${formatter.formatDate(it)}, ${formatter.formatTime(it)}" }
                        ?: if (conTelefono) "Sin enviar" else SIN_TELEFONO,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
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
        }
    }

    // Con la ventana abierta, lo pagó o alguien más lo pidió o lo quitó: ya no aplica. Y si la sección se va, su ventana se olvida.
    LaunchedEffect(sePuedePedir, state.puedeQuitarAnticipo) {
        if (ventana.value == VentanaDelAnticipo.PEDIR && !sePuedePedir) ventana.value = null
        if (ventana.value == VentanaDelAnticipo.QUITAR && !state.puedeQuitarAnticipo) ventana.value = null
    }
    DisposableEffect(Unit) { onDispose { ventana.value = null } }
    // Aquí, no en la ventana: si no salió, al volver a abrirla está lo que se había escrito.
    var tecleado by rememberSaveable(r.id, r.depositRequestedAt) { mutableStateOf("") }
    var porWhatsApp by rememberSaveable(r.id) { mutableStateOf(true) }
    when (ventana.value) {
        VentanaDelAnticipo.PEDIR -> if (pide != null) {
            PedirAnticipoDialog(
                r, pide, isOnline, hayDedo, tecleado, { tecleado = it }, porWhatsApp && conTelefono, { porWhatsApp = it }, conTelefono,
                onDismiss = { ventana.value = null },
            ) { amount ->
                ventana.value = null
                onPedir(amount, porWhatsApp && conTelefono)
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

/** Le manda un mensaje de verdad al cliente: el botón dice cuánto, y espera un segundo sin toques. */
@Composable
private fun PedirAnticipoDialog(
    r: Reservation,
    pide: AnticipoPorPedir,
    isOnline: Boolean,
    hayDedo: State<Boolean>,
    tecleado: String,
    onTeclear: (String) -> Unit,
    porWhatsApp: Boolean,
    onPorWhatsApp: (Boolean) -> Unit,
    conTelefono: Boolean,
    onDismiss: () -> Unit,
    onPedir: (amount: String) -> Unit,
) {
    val amount = importeDelAnticipo(tecleado, pide)
    val calma = rememberCalmaDeLaVentana(listOf(pide.min, pide.max, r.displayPhone, isOnline), hayDedo, hastaConfirmar = true)
    AvoqadoDialog(
        title = PEDIR_ANTICIPO,
        description = "El cliente lo paga en línea y se descuenta de su cuenta al marcar la llegada.",
        onDismiss = onDismiss,
        enLaVentana = calma.modifier,
        actionButton = {
            PrimaryButton(
                amount?.let { "$PEDIR_ANTICIPO de ${montoDelAnticipo(it)}" } ?: PEDIR_ANTICIPO,
                onClick = { amount?.let(onPedir) }, modifier = calma.delBoton,
                enabled = calma.quieta && isOnline && amount != null, fullWidth = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
            OutlinedTextField(
                value = tecleado,
                onValueChange = { nuevo -> onTeclear(nuevo.replace(',', '.').filter { it.isDigit() || it == '.' }) },
                label = { Text("Importe") },
                prefix = { Text("$") },
                singleLine = true,
                // Rojo sólo si ya no hay cómo arreglarlo siguiendo de teclear: con «1» de «100» todavía no está mal.
                isError = amount == null && tecleado.isNotEmpty() &&
                    (!IMPORTE.matches(tecleado.removeSuffix(".")) || tecleado.toBigDecimalOrNull().let { it != null && it > (pide.max?.toBigDecimalOrNull() ?: it) }),
                supportingText = { Text("De ${montoDelAnticipo(pide.min)} a ${montoDelAnticipo(pide.max)}") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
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

@Composable
private fun Renglon(texto: String) = Text(texto, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

internal const val PEDIR_ANTICIPO = "Pedir anticipo"
internal const val QUITAR_ANTICIPO = "Quitar anticipo"
private const val SIN_TELEFONO = "Sin teléfono: copia la liga y mándasela tú"
