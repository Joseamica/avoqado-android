package com.avoqado.pos.notifications.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.onlineorders.presentation.sinToqueRepetido
import kotlinx.coroutines.delay

/**
 * ¿Se ve la franja? PURA. Aparece sólo con la caja [libre] (nada a medias), porque al salir recorre la pantalla hacia abajo y el toque
 * caería en otro producto. Ya puesta, se queda aunque empiecen una venta, por lo mismo; sólo un cobro la esconde.
 */
internal fun seVeLaFranja(seVeia: Boolean, hayAviso: Boolean, libre: Boolean, cobrando: Boolean): Boolean =
    hayAviso && !cobrando && (seVeia || libre)

/** hz:9a208117:D1 · «Nueva reserva de mesa: 3 personas, sábado…» con «Ver» y «Entendido», junto a las demás franjas de arriba. */
@Composable
internal fun FranjaDeReservaDeMesa(
    aviso: AppNotification?,
    libre: Boolean,
    cobrando: Boolean,
    /** Nadie está tocando la caja. */
    quieta: () -> Boolean,
    onVer: (AppNotification) -> Unit,
    onEntendido: () -> Unit,
) {
    var seVe by remember { mutableStateOf(false) }
    LaunchedEffect(aviso != null, libre, cobrando) {
        val sale = seVeLaFranja(seVe, aviso != null, libre, cobrando)
        // Teclea un importe o va a tocar una mesa: espera a que suelte la pantalla.
        if (sale && !seVe) while (!quieta()) delay(250)
        seVe = sale
    }
    // El último, para que al irse no se vacíe a media animación.
    var ultimo by remember { mutableStateOf(aviso) }
    if (aviso != null) ultimo = aviso
    AnimatedVisibility(visible = seVe && aviso != null && !cobrando, enter = slideInVertically { -it }, exit = slideOutVertically { -it }) {
        val visto = ultimo ?: return@AnimatedVisibility
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = visto.title,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // Si llega otro justo al tocar, el toque no abre el que no se leyó.
            val tocar = sinToqueRepetido(visto.id)
            // Con algo a medias, irse a la reserva lo perdería: se apaga hasta que la caja quede libre.
            TextButton(onClick = { tocar { onVer(visto) } }, enabled = libre) { Text("Ver") }
            TextButton(onClick = { tocar(onEntendido) }) { Text("Entendido") }
        }
    }
}
