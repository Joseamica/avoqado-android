package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.EstrellaRedonda
import com.avoqado.pos.designsystem.components.EstrellasDeCalificacion
import com.avoqado.pos.designsystem.components.textoDeLaCalificacion
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning

@Composable
fun RatingScreen(
    onRatingSubmitted: (Int) -> Unit,
    onSkip: () -> Unit,
    /**
     * Salir del cobro. Sin esto el mesero quedaba ATRAPADO: esta pantalla no
     * tenía X, el back está deshabilitado en el diálogo del pago, y las
     * estrellas sólo avanzan. Para salir había que atravesar propina y método
     * de pago — tres pantallas, con el cliente enfrente. Square muestra la X
     * en todos los pasos del cobro por esto mismo.
     */
    onCancel: (() -> Unit)? = null,
) {
    var rating by remember { mutableIntStateOf(0) }
    // POS de Windows (founder, 19-oct): F12 = Omitir (sigue el cobro, como F12 = Cobrar en la venta) y Esc = la X.
    // La propina sigue con el mouse: un F12 de más no debe saltarla sin preguntarle al cliente.
    AtajoDeTeclado(Key.F12) { onSkip() }
    AtajoDeTeclado(Key.Escape, activo = onCancel != null) { onCancel?.invoke() }

    Box(modifier = Modifier.fillMaxSize()) {
    if (onCancel != null) {
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TeclaDeAtajo("Esc", Modifier.padding(end = AvoqadoTheme.spacing.sm))
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Cerrar",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "¿Cómo fue tu experiencia?",
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Estrellas redondas y rellenas (founder, 30-nov): vacías en gris suave, elegidas en ámbar, y abajo qué significa.
        EstrellasDeCalificacion(
            seleccion = rating,
            onToque = { rating = it },
            tamano = 60.dp,
            separacion = AvoqadoTheme.spacing.md,
            colorLleno = Warning,
            colorVacio = MaterialTheme.colorScheme.outlineVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        // La palabra es de las estrellas, no un botón más (founder, 1-dic: «Muy buena», «Continuar» y «Omitir» eran tres
        // renglones negros iguales y se confundían). Va pegada a las estrellas, como etiqueta ámbar con su estrellita; los
        // botones quedan aparte, más abajo: «Continuar» ancho y «Omitir» en gris.
        val fondoDeLaPalabra by animateColorAsState(
            if (rating > 0) Warning.copy(alpha = 0.16f) else Color.Transparent,
            label = "fondo-de-la-palabra",
        )
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(fondoDeLaPalabra)
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (rating > 0) {
                Icon(EstrellaRedonda, contentDescription = null, tint = Warning, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
            }
            Text(
                text = textoDeLaCalificacion(rating),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (rating > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl + AvoqadoTheme.spacing.sm))

        PrimaryButton(
            text = "Continuar",
            onClick = { onRatingSubmitted(rating) },
            enabled = rating > 0,
            modifier = Modifier.widthIn(min = 280.dp),
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        TextButton(
            onClick = onSkip,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        ) {
            Text("Omitir")
            TeclaDeAtajo("F12", Modifier.padding(start = AvoqadoTheme.spacing.sm))
        }
    }
    }
}
