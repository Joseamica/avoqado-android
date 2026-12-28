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
 * hz:3d4be3d8:D3: cómo se lee en la caja el descuento que se puso solo. Lo usan el renglón del carrito, su detalle y «Por producto».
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

/**
 * Las piezas que un cambio de cantidad mandó a otro renglón: sin decirlo, el número de éste no se mueve y parece que el toque falló.
 * [con]: el automático que llevan; null = a precio completo. [yaNoAplica]: el de este renglón, si en este momento ya no toca ninguno.
 */
data class PiezasAparte(val cuantas: Int, val con: AutomaticoDelRenglon?, val yaNoAplica: AutomaticoDelRenglon?) {
    val texto: String
        get() {
            val van = if (cuantas == 1) "1 más va aparte" else "$cuantas más van aparte"
            return when {
                con != null -> "$van, con «${con.etiqueta}»."
                yaNoAplica != null -> "$van, a precio completo: «${yaNoAplica.nombre}» ya no aplica."
                else -> "$van, a precio completo."
            }
        }
}

/** Cada toque del «+» suma al aviso; un cambio que se queda en el renglón (null) lo quita. */
internal fun PiezasAparte?.sumando(nuevas: PiezasAparte?): PiezasAparte? =
    if (this != null && nuevas != null && copy(cuantas = nuevas.cuantas) == nuevas) copy(cuantas = cuantas + nuevas.cuantas) else nuevas

/** Lo que [antes] → [despues] mandó aparte al cambiar la cantidad del renglón [id]; null si todas se quedaron en él. */
internal fun piezasAparte(antes: List<CartItem>, despues: List<CartItem>, id: String, ahora: AutomaticoDelRenglon?): PiezasAparte? {
    fun deMas(renglon: CartItem) = renglon.quantity - (antes.find { it.id == renglon.id }?.quantity ?: 0)
    val destino = despues.find { it.id != id && deMas(it) > 0 } ?: return null
    return PiezasAparte(
        cuantas = deMas(destino),
        con = destino.automaticoALaVista,
        yaNoAplica = despues.find { it.id == id }?.automaticoALaVista.takeIf { ahora == null },
    )
}

/** «Hora feliz (20 %) −$10.00». Nada si no rebaja. Si no caben juntos, el importe baja al siguiente renglón: nunca se sale ni se corta. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LineaDelAutomatico(
    item: CartItem,
    modifier: Modifier = Modifier,
    estilo: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLineas: Int = 2,
) {
    val automatico = item.automaticoALaVista ?: return
    FlowRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        Text(text = automatico.etiqueta, style = estilo, color = color, maxLines = maxLineas, overflow = TextOverflow.Ellipsis)
        Text(
            text = "−${formatMoneyFromCents(item.itemDiscountCents)}",
            style = estilo,
            // `DiscountText` no se lee sobre la superficie oscura (3.4:1).
            color = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Success else DiscountText,
        )
    }
}

/**
 * El automático en el detalle del producto: su rebaja con «Quitar» o, si se quitó, su nombre en gris con «Volver a poner». Con algo puesto a
 * mano, o si no rebaja nada, no sale. [onCambiar] null = el precio ya no se puede mover: se lee, sin botón, y quitado ya no se nombra.
 */
@Composable
internal fun AutomaticoEnElDetalle(item: CartItem, onCambiar: ((quitar: Boolean) -> Unit)?) {
    val automatico = item.copy(automaticoQuitado = false).automaticoALaVista ?: return
    val puesto = !item.automaticoQuitado
    if (!puesto && onCambiar == null) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        if (puesto) {
            LineaDelAutomatico(
                item, Modifier.weight(1f), MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurface, maxLineas = Int.MAX_VALUE,
            )
        } else {
            Text(
                text = automatico.etiqueta,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
        }
        if (onCambiar != null) {
            TextButton(onClick = { onCambiar(puesto) }) { Text(if (puesto) "Quitar" else "Volver a poner") }
        }
    }
    HorizontalDivider()
}
