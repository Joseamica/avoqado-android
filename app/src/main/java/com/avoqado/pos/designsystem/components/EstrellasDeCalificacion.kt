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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * Estrella de 5 picos con las puntas redondeadas (founder, 30-nov: «menos puntiaguda» que la de Material). El centro es más
 * ancho (radio interior 0.5 del exterior, contra 0.38 de la clásica). La redondez va en el dibujo: cada lado se corre
 * [REDONDEO] hacia afuera y cada punta se une con un arco. Con un trazo de esquinas redondas se veía igual en ANDROID, pero el
 * escritorio las pintaba en pico (hz:e37ffebf:D5). Es negra: `Icon` la pinta del color que le pidan.
 */
val EstrellaRedonda: ImageVector by lazy {
    ImageVector.Builder(name = "EstrellaRedonda", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .apply {
            val vertices = List(10) { i ->
                val radio = if (i % 2 == 0) 9.6f else 4.9f
                val angulo = Math.toRadians(-90.0 + i * 36.0)
                Offset(12f + radio * cos(angulo).toFloat(), 12.6f + radio * sin(angulo).toFloat())
            }
            // Cuánto se corre hacia afuera el lado que sale de cada vértice.
            val afuera = List(10) { i ->
                val lado = vertices[(i + 1) % 10] - vertices[i]
                Offset(lado.y, -lado.x) * (REDONDEO / lado.getDistance())
            }
            path(fill = SolidColor(Color.Black)) {
                vertices.forEachIndexed { i, v ->
                    val llega = afuera[(i + 9) % 10]
                    val sale = afuera[i]
                    if (i % 2 == 0) { // punta: un arco entre sus dos lados
                        val desde = v + llega
                        val hasta = v + sale
                        if (i == 0) moveTo(desde.x, desde.y) else lineTo(desde.x, desde.y)
                        arcTo(REDONDEO, REDONDEO, 0f, isMoreThanHalf = false, isPositiveArc = true, hasta.x, hasta.y)
                    } else { // rincón: donde se cruzan los dos lados ya corridos
                        val cruce = v + (llega + sale) * (1f / (1f + (llega.x * sale.x + llega.y * sale.y) / (REDONDEO * REDONDEO)))
                        lineTo(cruce.x, cruce.y)
                    }
                }
                close()
            }
        }.build()
}

private const val REDONDEO = 1.3f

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
