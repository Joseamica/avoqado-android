package com.avoqado.pos.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.avoqado.pos.core.data.network.AvisoDeRechazo
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton

/**
 * Los rechazos por permiso (403) eran invisibles: el botón simplemente no hacía nada. Se taparon con un Toast, que en la Sunmi con pantalla
 * de cliente vuelve a ser invisible: el mismo agujero, otra forma.
 *
 * Va en diálogo porque un «no tienes permiso» no es un aviso al paso: la persona acaba de intentar algo, no pasó nada, y necesita entender
 * por qué y a quién pedírselo. Puede aparecer sobre CUALQUIER pantalla de la app, y sólo a quien se lo dijeron: [sesion] es la de ahora.
 */
@Composable
fun VentanaDeRechazo(errorNotifier: ErrorNotifier, sesion: Long, tapada: Boolean) {
    val recibido by errorNotifier.forbiddenError.collectAsState()
    var aviso by remember { mutableStateOf<AvisoDeRechazo?>(null) }
    LaunchedEffect(recibido) {
        recibido?.let {
            aviso = it
            errorNotifier.clear()
        }
    }
    // Con la caja tapada el aviso espera a que se destape (bloqueo de pantalla, hz:5e806e4b).
    aviso?.takeIf { !tapada && (it.sesion == null || it.sesion == sesion) }?.let {
        AvoqadoDialog(
            title = it.titulo,
            description = it.mensaje,
            onDismiss = { aviso = null },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { aviso = null }) },
            content = {},
        )
    }
}
