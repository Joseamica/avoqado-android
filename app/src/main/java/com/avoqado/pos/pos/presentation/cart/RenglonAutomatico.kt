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
import java.math.BigDecimal

/*
 * hz:3d4be3d8:D3: cómo se lee en la caja el descuento que se puso solo. Lo usan el renglón del carrito, su detalle, «Por
 * producto» y «Cancelar productos».
 */

/** «Hora feliz (20 %)». Si el nombre ya dice su porcentaje («20% café»), no se repite. */
internal val AutomaticoDelRenglon.etiqueta: String
    get() {
        val numero = BigDecimal.valueOf(porcentaje).stripTrailingZeros().toPlainString()
        val yaLoDice = Regex("(?<![\\d.,])${numero.replace(".", "[.,]")}\\s*%").containsMatchIn(nombre)
        return if (yaLoDice) nombre else "$nombre ($numero %)"
    }

/** El automático que se nombra: el vigente, si rebaja al menos un centavo. */
private val CartItem.automaticoALaVista: AutomaticoDelRenglon?
    get() = automaticoVigente?.takeIf { itemDiscountCents > 0 }

/** Los renglones a los que el contador de [id] mandó piezas desde [antes], con cuántas. */
private fun List<CartItem>.conPiezasAparte(antes: List<CartItem>, id: String): List<Pair<CartItem, Int>> =
    filter { it.id != id }.map { r -> r to r.quantity - (antes.find { it.id == r.id }?.quantity ?: 0) }.filter { (_, deMas) -> deMas > 0 }

/** Quita una de las piezas que fueron aparte; null = no hay ninguna. */
internal fun List<CartItem>.sinUnaAparte(antes: List<CartItem>, id: String): List<CartItem>? {
    val ultimo = conPiezasAparte(antes, id).lastOrNull()?.first ?: return null
    return mapNotNull { if (it !== ultimo) it else it.copy(quantity = it.quantity - 1).takeIf { queda -> queda.quantity > 0 } }
}

/**
 * Lo que se lee bajo el contador de [id]: sin decirlo, su número no se mueve y parece que el toque falló. null = nada fue aparte. [ahora]: el
 * automático que le toca en este momento a otra pieza; sin él, se dice que el de este renglón ya no aplica.
 */
internal fun avisoDePiezasAparte(antes: List<CartItem>, despues: List<CartItem>, id: String, ahora: AutomaticoDelRenglon?): String? {
    val yaNoAplica = despues.find { it.id == id }?.automaticoALaVista?.takeIf { ahora == null }
    return despues.conPiezasAparte(antes, id).joinToString(" ") { (aparte, cuantas) ->
        val van = if (cuantas == 1) "1 más va aparte" else "$cuantas más van aparte"
        val con = aparte.automaticoALaVista
        when {
            con != null -> "$van, con «${con.etiqueta}»."
            yaNoAplica != null -> "$van, a precio completo: «${yaNoAplica.nombre}» ya no aplica."
            else -> "$van, a precio completo."
        }
    }.ifEmpty { null }
}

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
    LineaDeRebaja(automatico.etiqueta, item.itemDiscountCents, modifier, estilo, color, colorDelImporte, maxLineas)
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
                text = automatico.etiqueta,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = LINEAS_DEL_NOMBRE,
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
