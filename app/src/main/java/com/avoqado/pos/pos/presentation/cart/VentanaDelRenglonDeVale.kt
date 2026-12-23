package com.avoqado.pos.pos.presentation.cart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.CantidadTecleable
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/**
 * La única ventana de un producto que llegó con un vale: al tocarlo y al deslizarlo (hz:310453f8:D2). Quitar sólo éste, dejar menos
 * piezas o quitar el vale completo. Mientras contesta el SERVIDOR sus botones no se tocan; la X sí la cierra (lo pedido sigue su camino
 * y el resultado sale en la cuenta).
 */
@Composable
internal fun VentanaDelRenglonDeVale(
    renglon: RenglonDeVale,
    cambiando: Boolean,
    /** Con cuántas piezas se queda; 0 = quitar sólo éste. */
    onDejar: (Int) -> Unit,
    onQuitarVale: () -> Unit,
    onCerrar: () -> Unit,
) {
    var quedan by remember(renglon.itemId, renglon.piezas) { mutableIntStateOf(renglon.piezas) }
    val porPieza = renglon.centavosPorPieza?.takeIf { renglon.seQuitaSolo && renglon.emitidas > 1 }
    // La pistola termina cada código con Enter: en WINDOWS no puede «picar» el botón que quedó con el foco.
    val sinTeclas = Modifier.fillMaxWidth().sinTeclasDeClic(LocalEsEscritorio.current)
    AvoqadoDialog(
        title = renglon.producto,
        description = when {
            renglon.seQuitaSolo || renglon.productosDelVale == 1 ->
                listOfNotNull(renglon.codigo?.let { "Vale $it" }, if (renglon.productosDelVale == 1) "1 producto" else "${renglon.productosDelVale} productos")
                    .joinToString(" · ")
            else -> avisoDeValeCompleto(renglon)
        },
        modifier = Modifier.conTabAdentro(),
        onDismiss = onCerrar,
        actionButton = {
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                val dejaMenos = quedan != renglon.piezas
                val soloEste = renglon.seQuitaSolo && renglon.productosDelVale > 1
                PrimaryButton(
                    text = when {
                        cambiando -> if (quedan > renglon.piezas) "Regresando…" else "Quitando…"
                        dejaMenos -> "Dejar $quedan ${if (quedan == 1) "pieza" else "piezas"}"
                        soloEste -> "Quitar sólo éste"
                        else -> QUITAR_EL_VALE_COMPLETO
                    },
                    destructive = !dejaMenos,
                    enabled = !cambiando,
                    modifier = sinTeclas,
                    onClick = {
                        when {
                            dejaMenos -> onDejar(quedan)
                            soloEste -> onDejar(0)
                            else -> onQuitarVale()
                        }
                    },
                )
                if (soloEste || dejaMenos) {
                    OutlinedButton(
                        onClick = onQuitarVale,
                        enabled = !cambiando,
                        shape = RoundedCornerShape(50),
                        modifier = sinTeclas.heightIn(min = AvoqadoTheme.dimensions.buttonLarge),
                    ) {
                        Text(QUITAR_EL_VALE_COMPLETO, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        },
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (porPieza != null) {
                Row(
                    modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(AvoqadoTheme.cornerRadius.md)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { quedan-- }, enabled = !cambiando && quedan > 1) {
                        Icon(Icons.Filled.Remove, contentDescription = "Menos", modifier = Modifier.size(AvoqadoTheme.spacing.xl))
                    }
                    CantidadTecleable(cantidad = quedan, onCantidad = { if (!cambiando) quedan = it }, maximo = renglon.emitidas)
                    // El «+» sólo regresa hasta lo que mandó el área: lo demás se agrega a mano, con su precio de hoy.
                    IconButton(onClick = { quedan++ }, enabled = !cambiando && quedan < renglon.emitidas) {
                        Icon(Icons.Filled.Add, contentDescription = "Más", modifier = Modifier.size(AvoqadoTheme.spacing.xl))
                    }
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = formatMoneyFromCents(porPieza?.let { it * quedan } ?: renglon.importeCents),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (porPieza != null) {
            Text(
                text = "El vale traía ${renglon.emitidas}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs),
            )
        }
    }
}

internal const val QUITAR_EL_VALE_COMPLETO = "Quitar el vale completo"

/** «Quitaste Jamón · Deshacer»: fija bajo los productos, y también con el carrito vacío (ahí el vale de una pieza se fue sin preguntar). */
@Composable
internal fun FranjaDeshacerVales(texto: String, onDeshacer: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(start = AvoqadoTheme.spacing.xl, end = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = texto, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onDeshacer) { Text("Deshacer", fontWeight = FontWeight.SemiBold) }
    }
}

/**
 * WINDOWS: Tab da la vuelta DENTRO de la ventana. Suelto, el foco se salía a la pantalla de atrás y el siguiente Enter la tocaba
 * (hz:0555ee15:D26). `composed`: el foco que se mueve es el de la ventana, no el de quien la abre.
 */
private fun Modifier.conTabAdentro(): Modifier = composed {
    val foco = LocalFocusManager.current
    onPreviewKeyEvent { e ->
        if (e.key != Key.Tab) return@onPreviewKeyEvent false
        if (e.type == KeyEventType.KeyDown) foco.moveFocus(if (e.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
        true
    }
}
