package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.CloseButton
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

private val BILLETES = listOf(2_000, 5_000, 10_000, 20_000, 50_000, 100_000)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EfectivoRecibidoEnMesa(
    totalCents: Int,
    esUltimo: Boolean,
    puedeConfirmar: Boolean,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
    recibidoInicialCents: Int?,
    preparando: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    val enWindows = LocalEsEscritorio.current
    val foco = remember { FocusRequester() }
    var mostrarEditor by rememberSaveable(totalCents, recibidoInicialCents, preparando) {
        mutableStateOf(preparando || recibidoInicialCents != null)
    }
    var recibido by rememberSaveable(totalCents, recibidoInicialCents) { mutableIntStateOf(recibidoInicialCents ?: 0) }
    var conservaSugerencia by rememberSaveable(totalCents, recibidoInicialCents) { mutableStateOf(recibidoInicialCents != null) }
    fun teclear(caracter: Char?, borrar: Boolean): Boolean {
        recibido = montoConTecla(if (conservaSugerencia && !borrar) 0 else recibido, caracter, borrar) ?: return false
        conservaSugerencia = false
        return true
    }
    fun confirmar() {
        if (puedeConfirmar && recibido >= totalCents && recibido > 0) onConfirm(recibido)
    }
    fun borrarRecibido() {
        recibido = 0
        conservaSugerencia = false
    }

    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = null,
        conXPropia = true,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .focusRequester(foco)
                .onPreviewKeyEvent { evento ->
                    if (enWindows && evento.key == Key.Escape) {
                        if (evento.type == KeyEventType.KeyDown) onDismiss()
                        return@onPreviewKeyEvent true
                    }
                    if (!puedeConfirmar || !mostrarEditor) return@onPreviewKeyEvent false
                    if (evento.key == Key.Enter || evento.key == Key.NumPadEnter) {
                        if (!enWindows && evento.type == KeyEventType.KeyDown && !conservaSugerencia) confirmar()
                        return@onPreviewKeyEvent true
                    }
                    if (enWindows && evento.key == Key.Spacebar) return@onPreviewKeyEvent true
                    if (evento.type != KeyEventType.KeyDown || evento.isCtrlPressed || evento.isAltPressed ||
                        evento.isMetaPressed || evento.isShiftPressed
                    ) return@onPreviewKeyEvent false
                    if (enWindows && evento.key == Key.F5) {
                        confirmar()
                        return@onPreviewKeyEvent true
                    }
                    if (preparando && evento.key == Key.C) {
                        borrarRecibido()
                        return@onPreviewKeyEvent true
                    }
                    teclear(evento.utf16CodePoint.takeIf { it > 0 }?.toChar(), evento.key == Key.Backspace)
                }
                .focusable()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = espacio.lg, vertical = espacio.md),
            verticalArrangement = Arrangement.spacedBy(espacio.sm),
        ) {
            LaunchedEffect(mostrarEditor) { foco.requestFocus() }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (mostrarEditor) "Monto recibido" else "¿Cuánto recibiste?",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                )
                CloseButton(onClick = onDismiss)
            }
            val etiqueta = when {
                preparando -> "Monto de este pago"
                esUltimo -> "Último pago por confirmar"
                else -> "Abono a la mesa"
            }
            RenglonDeImporte(etiqueta, formatMoneyFromCents(totalCents), true)
            if (!puedeConfirmar) {
                Text(
                    PaymentFlowViewModel.ABONO_SIN_CONEXION,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (mostrarEditor) {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(espacio.md)) {
                        RenglonDeImporte("Efectivo recibido", formatMoneyFromCents(recibido), true, MaterialTheme.typography.displayMedium)
                        if (preparando) BorrarMonto(recibido != 0, ::borrarRecibido)
                    }
                }
                TecladoDePago(true, { it.forEach { digito -> teclear(digito, false) } }, { teclear(null, true) })
                when {
                    recibido == 0 -> AvisoDeCambioEnMesa("Cambio a devolver", "—")
                    recibido < totalCents -> AvisoDeCambioEnMesa("Falta recibir", formatMoneyFromCents(totalCents - recibido))
                    else -> AvisoDeCambioEnMesa("Cambio a devolver", formatMoneyFromCents(recibido - totalCents))
                }
                PrimaryButton(
                    text = when {
                        preparando -> "Preparar efectivo"
                        esUltimo -> "Revisar último pago"
                        else -> "Registrar ${formatMoneyFromCents(totalCents)} en efectivo"
                    },
                    onClick = ::confirmar,
                    enabled = recibido >= totalCents && recibido > 0,
                    modifier = Modifier.sinTeclasDeClic(enWindows),
                    fullWidth = true,
                    tecla = "F5",
                )
            } else {
                Text(
                    when {
                        preparando -> "Elige cuánto recibiste para agregar el efectivo a los pagos por registrar."
                        esUltimo -> "Elige cuánto recibiste para revisar el último pago."
                        else -> "Toca el billete recibido para registrar el pago."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val siguienteMultipleDe50 = ((totalCents.toLong() / 5_000) + 1) * 5_000
                val sugerencia = BILLETES.firstOrNull { it > totalCents }
                    ?: siguienteMultipleDe50.takeIf { it <= Int.MAX_VALUE }?.toInt()
                sugerencia?.let { billete ->
                    OutlinedButton(
                        onClick = { onConfirm(billete) },
                        modifier = Modifier.fillMaxWidth().sinTeclasDeClic(enWindows),
                    ) {
                        RenglonDeImporte("Recibí ${formatCompactAmount(billete)}", "Cambio ${formatMoneyFromCents(billete - totalCents)}", true)
                    }
                }
                TextButton(onClick = { mostrarEditor = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Keyboard, contentDescription = null, modifier = Modifier.padding(end = espacio.sm))
                    Text("Escribir cuánto recibí", textDecoration = TextDecoration.Underline)
                }
            }
        }
    }
}
