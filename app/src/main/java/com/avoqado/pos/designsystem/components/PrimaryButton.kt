package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/**
 * Los botones de abajo del carrito y de la cuenta de una mesa, según el ancho de SU PANEL y no el de la pantalla: con la tableta parada mide la
 * mitad, y junto a las promociones, la cuarta parte (hz:2eb4740a:D12). Desde el primero van a la mitad; entre los dos, el del importe toma lo que
 * sobra; en uno más angosto ni así cabe «Cobrar $254.15» y van uno arriba del otro.
 */
internal val PANEL_DE_DOS_MITADES = 480.dp
internal val PANEL_DE_BOTONES_APILADOS = 360.dp

/**
 * Botón primario de Avoqado (píldora, alto `buttonLarge`).
 *
 * @param destructive acción que destruye o cobra de menos —anular una cuenta,
 * borrar, dar de cortesía—. Pinta el botón con el color de error del tema en vez
 * de un `Color(0xFFD32F2F)` a mano, que era lo que se venía haciendo en los
 * diálogos de Mesas y no responde a modo claro/oscuro.
 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    fullWidth: Boolean = false,
    destructive: Boolean = false,
    /** Atajo de teclado del POS de Windows, en chiquito a la derecha del texto (en Android no se ve). */
    tecla: String? = null,
    horizontalPadding: Dp = AvoqadoTheme.adaptive.primaryButtonHorizontalPadding,
) {
    val container = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val content = if (destructive) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary

    Button(
        onClick = onClick,
        enabled = enabled && !isLoading,
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            // Mínimo y no fijo: con letra grande o un texto largo, el botón crece en vez de cortar lo que dice.
            .heightIn(min = AvoqadoTheme.dimensions.buttonLarge),
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = horizontalPadding),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
        ),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                // El color del contenido ya cambia al apagarse; con `content` la ruedita no se veía sobre el gris.
                color = LocalContentColor.current,
                strokeWidth = 2.dp,
            )
        } else {
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center, // con letra grande puede salir en dos renglones
            )
            if (tecla != null) {
                TeclaDeAtajo(tecla, Modifier.padding(start = AvoqadoTheme.spacing.sm), color = content.copy(alpha = 0.8f))
            }
        }
    }
}

/** La acción que acompaña a la principal: del mismo alto y con la misma letra que [PrimaryButton], sólo con contorno. */
@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = AvoqadoTheme.dimensions.buttonLarge),
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
    ) {
        Text(text = text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}
