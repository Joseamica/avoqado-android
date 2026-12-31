package com.avoqado.pos.pos.presentation.cart

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.DiscountText
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem

/*
 * hz:3d4be3d8:D3: cómo se lee en la caja el descuento que se puso solo. Lo usan el renglón del carrito, su detalle, «Por
 * producto», «Cancelar productos», y la ficha y el peso antes de agregar.
 */

/** «Hora feliz (20 %)», «Cafés ($10 c/u)» o «Cremas ($10/kg)». Si el nombre ya dice su porcentaje o su monto («20% café»), no se repite. */
internal fun AutomaticoDelRenglon.etiqueta(porKilo: Boolean): String {
    montoLeido?.let { monto ->
        // «$1500» y «$10.00» también son el suyo; «$100» y «$10,000» no son «$10».
        val escrito = monto.drop(1).replace(",", ",?").replace(".", "[.,]")
        val yaLoDice = Regex("\\$\\s*$escrito(?:[.,]00)?(?![\\d]|[.,]\\d)").containsMatchIn(nombre)
        return if (yaLoDice) nombre else "$nombre ($monto${if (porKilo) "/kg" else " c/u"})"
    }
    val yaLoDice = Regex("(?<![\\d.,])${porcentajeLeido.replace(".", "[.,]")}\\s*%").containsMatchIn(nombre)
    return if (yaLoDice) nombre else "$nombre ($porcentajeLeido %)"
}

/** El precio que va arriba de [LineaDelAutomatico]: el completo, porque la rebaja ya se lee abajo. Sin esa línea, lo que se cobra. */
internal val CartItem.precioSobreSuRebaja: Int
    get() = if (automaticoALaVista != null) grossPrice else totalPrice

// `DiscountText` no se lee sobre la superficie oscura (3.4:1).
private val colorDeLaRebaja: Color
    @Composable get() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Success else DiscountText

/** «Hora feliz (20 %) −$10.00». Nada si no rebaja. */
@Composable
internal fun LineaDelAutomatico(
    item: CartItem,
    modifier: Modifier = Modifier,
    estilo: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    colorDelImporte: Color = colorDeLaRebaja,
    maxLineas: Int = 2,
) {
    val automatico = item.automaticoALaVista ?: return
    LineaDeRebaja(automatico.etiqueta(porKilo = item.weightKg != null), item.itemDiscountCents, modifier, estilo, color, colorDelImporte,
        automatico.renglones(maxLineas))
}

/** Una rebaja bajo su producto: «Hora feliz −$20.00». Si no caben juntos, el importe baja al siguiente renglón: nunca se sale ni se corta. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LineaDeRebaja(
    nombre: String,
    cents: Int,
    modifier: Modifier = Modifier,
    estilo: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    colorDelImporte: Color = colorDeLaRebaja,
    maxLineas: Int = 2,
) {
    FlowRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        Text(text = nombre, style = estilo, color = color, maxLines = maxLineas, overflow = TextOverflow.Ellipsis)
        Text(text = "−${formatMoneyFromCents(cents)}", style = estilo, color = colorDelImporte)
    }
}

/** Un nombre larguísimo no saca de la pantalla lo que va abajo en el detalle. */
private const val LINEAS_DEL_NOMBRE = 3

/** «($10.50/kg)» pide más renglones que «(20 %)» con la letra grande, y lo que se cortaría es justo el monto (hz:2eb4740a:D14). */
private fun AutomaticoDelRenglon.renglones(deSiempre: Int) = if (montoCents != null) 4 else deSiempre

/**
 * El automático en el detalle del producto: su rebaja con «Quitar» o, si se quitó, su nombre en gris con «Volver a poner». Con algo puesto a
 * mano, o si no rebaja nada, no sale. [onCambiar] null = el precio ya no se puede mover: se lee, sin botón, y quitado ya no se nombra.
 * [enElRenglon]: va debajo de su producto en la lista (una mesa, «Agregar productos»), sin el margen ni la raya del detalle.
 */
@Composable
internal fun AutomaticoEnElDetalle(item: CartItem, onCambiar: ((quitar: Boolean) -> Unit)?, enElRenglon: Boolean = false) {
    val automatico = item.copy(automaticoQuitado = false).automaticoALaVista ?: return
    val puesto = !item.automaticoQuitado
    if (!puesto && onCambiar == null) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (enElRenglon) Modifier
                else Modifier.heightIn(min = 56.dp).padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.xxs),
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        if (puesto) {
            LineaDelAutomatico(
                item, Modifier.weight(1f), MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurface,
                maxLineas = LINEAS_DEL_NOMBRE,
            )
        } else {
            Text(
                text = automatico.etiqueta(porKilo = item.weightKg != null),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = automatico.renglones(LINEAS_DEL_NOMBRE),
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (onCambiar != null) {
            val boton = if (puesto) "Quitar" else "Volver a poner"
            TextButton(onClick = { onCambiar(puesto) }) {
                Text(boton, Modifier.semantics { contentDescription = "$boton ${automatico.nombre}" })
            }
        }
    }
    if (!enElRenglon) HorizontalDivider()
}
