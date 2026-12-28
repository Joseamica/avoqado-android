package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.product.MAX_DE_LA_NOTA
import com.avoqado.pos.pos.presentation.product.notaConEntrega
import com.avoqado.pos.pos.presentation.product.notaDeEntrega
import com.avoqado.pos.pos.presentation.product.tieneNotaRapida

// Aparte de TipoDeOrden.kt a propósito (hz:0dc01bdd:D3): aquél lo leen los recibos y no debe arrastrar Compose (ver su cabecera).

/** hz:0dc01bdd:D3: cómo se entrega la cuenta o la venta, siempre a la vista; tocarla lo cambia. Lo que no se queda ahí resalta. */
@Composable
internal fun PastillaDeTipo(orderType: String?, onClick: () -> Unit) {
    val texto = etiquetaDelTipoDeOrden(mesa = null, orderType)
    val resalta = texto != EN_EL_LOCAL
    val letra = if (resalta) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp)) // la forma de «Cuenta 1 de 2», que va junto
            .background(if (resalta) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(texto, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = letra, maxLines = 1)
        Icon(Icons.Default.ArrowDropDown, contentDescription = "Cambiar tipo de pedido", tint = letra, modifier = Modifier.size(20.dp))
    }
}

/** hz:0dc01bdd:D3: la ventana «Tipo de pedido». Sin saber el [actual] no se abre: «Guardar» escribiría uno que nadie eligió. */
@Composable
internal fun VentanaDeTipo(actual: String?, onDismiss: () -> Unit, onGuardar: (String) -> Unit) {
    var tocado by remember { mutableStateOf<String?>(null) } // sin tocar nada, sigue a la cuenta: otra caja pudo cambiarla
    if (actual == null) return // después de recordarlo: si el tipo deja de saberse un instante, no se olvida lo que se tocó
    val elegido = tocado ?: actual
    AvoqadoDialog(
        title = TIPO_DE_PEDIDO,
        onDismiss = onDismiss,
        actionButton = { PrimaryButton(text = "Guardar", onClick = { onGuardar(elegido) }, fullWidth = true) },
    ) {
        Column {
            FULFILLMENT_OPTIONS.forEach { (codigo, texto) ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { tocado = codigo }.padding(vertical = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = elegido == codigo, onClick = { tocado = codigo })
                    Text(texto, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** hz:0dc01bdd:D3: ¿a este renglón se le puede poner «Para llevar»? */
internal val CartItem.admiteNotaDeEntrega: Boolean
    get() = type is CartItemType.ProductItem && !isPromotionLine && !locked && // la nota de una parte de un combo no llega a la cocina, y un vale no se cambia
        piezasEnCocina == 0 // con otra nota, lo que ya fue a cocina se mandaría otra vez (Codex r1 #8)

/** hz:0dc01bdd:D3: «Para llevar» en UN producto, a un toque. Es su nota de siempre: así llega a la comanda, al ticket y a las apps viejas. Apagada lleva «+»: es algo que se puede poner, no lo que es. */
@Composable
internal fun PastillaDelProducto(item: CartItem, orderType: String?, onNota: (String?) -> Unit, modifier: Modifier = Modifier) {
    if (orderType == null || !item.admiteNotaDeEntrega) return
    val nota = item.itemNote.orEmpty()
    val chip = notaDeEntrega(nota, orderType) ?: return
    val puesta = tieneNotaRapida(nota, chip)
    val nueva = notaConEntrega(nota, chip, MAX_DE_LA_NOTA)
    ChipElegible(if (puesta) chip else "+ $chip", puesta, modifier, habilitada = nueva != null) { if (nueva != null) onNota(nueva.ifBlank { null }) }
}

/** Una opción que se prende y se apaga, como las «Notas rápidas»: prendida se ve invertida. */
@Composable
internal fun ChipElegible(texto: String, puesta: Boolean, modifier: Modifier = Modifier, habilitada: Boolean = true, onClick: () -> Unit) {
    Text(
        text = texto,
        style = MaterialTheme.typography.labelMedium,
        color = if (puesta) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        modifier = modifier
            .alpha(if (habilitada) 1f else 0.4f)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(if (puesta) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant)
            .selectable(selected = puesta, enabled = habilitada, onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
    )
}
