package com.avoqado.pos.designsystem.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * Estrella de 5 picos con las puntas redondeadas (founder, 30-nov: «menos puntiaguda» que la de Material). El centro es más
 * ancho (radio interior 0.5 del exterior, contra 0.38 de la clásica) y un trazo con esquinas redondas del mismo color le
 * redondea las puntas. Relleno y trazo son negros: `Icon` la pinta del color que le pidan.
 */
val EstrellaRedonda: ImageVector by lazy {
    ImageVector.Builder(name = "EstrellaRedonda", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .apply {
            path(fill = SolidColor(Color.Black), stroke = SolidColor(Color.Black), strokeLineWidth = 2.6f, strokeLineJoin = StrokeJoin.Round) {
                (0 until 10).forEach { i ->
                    val radio = if (i % 2 == 0) 9.6f else 4.9f
                    val angulo = Math.toRadians(-90.0 + i * 36.0)
                    val x = 12f + radio * cos(angulo).toFloat()
                    val y = 12.6f + radio * sin(angulo).toFloat()
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
        }.build()
}

/** Lo que dice el renglón bajo las estrellas: qué significa cada una, o qué hacer si todavía no hay. */
fun textoDeLaCalificacion(estrellas: Int): String = when (estrellas) {
    1 -> "Mala"
    2 -> "Regular"
    3 -> "Buena"
    4 -> "Muy buena"
    5 -> "¡Excelente!"
    else -> "Toca una estrella"
}

/**
 * Las 5 estrellas de la calificación. [seleccion] es cuántas van pintadas; mientras el dedo aprieta una, se pintan hasta esa
 * (en la 2.ª pantalla el toque ya manda la calificación, así el cliente ve qué eligió). La que se pinta da un brinquito.
 * [tamano] es el tope: si las 5 no caben a lo ancho, se encogen parejo (hz:e37ffebf:D2: en 360 dp la quinta no se veía).
 */
@Composable
fun EstrellasDeCalificacion(
    seleccion: Int,
    onToque: (Int) -> Unit,
    tamano: Dp,
    separacion: Dp,
    colorLleno: Color,
    colorVacio: Color,
    modifier: Modifier = Modifier,
) {
    val toques = remember { List(5) { MutableInteractionSource() } }
    val apretada = toques.mapIndexed { i, fuente -> if (fuente.collectIsPressedAsState().value) i + 1 else 0 }.maxOrNull() ?: 0
    val pintadas = maxOf(seleccion, apretada)
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(separacion)) {
        (1..5).forEach { n ->
            val llena = n <= pintadas
            val color by animateColorAsState(if (llena) colorLleno else colorVacio, label = "color-estrella")
            val escala by animateFloatAsState(
                if (llena) 1.08f else 1f,
                spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                label = "escala-estrella",
            )
            Icon(
                imageVector = EstrellaRedonda,
                contentDescription = "$n estrellas",
                tint = color,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = tamano)
                    .aspectRatio(1f)
                    .clip(CircleShape)
                    .clickable(interactionSource = toques[n - 1], indication = null) { onToque(n) }
                    .padding(tamano * 0.06f)
                    .scale(escala),
            )
        }
    }
}
