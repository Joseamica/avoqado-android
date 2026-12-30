package com.avoqado.pos.articles.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.avoqado.pos.articles.data.SIN_SABER
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.pos.data.ProductoSinConfirmar

/** Por qué no se guardó una hoja de Artículos. Si se cortó a media petición no se sabe ([SIN_SABER]): el título tampoco dice que «no se pudo». */
@Composable
internal fun AvisoAlGuardar(aviso: String?, onEntendido: () -> Unit) {
    // Un reintento sin red no resuelve el guardado anterior: se sigue sin saber, aunque éste ni salió (hz:212e7ce1:D2, Codex r3 #3).
    // El alta de un producto no: su llave ya lo sabe, y su aviso vive en la lista, no en la ficha.
    val enDuda = remember { mutableListOf<String>() }
    if (aviso == null) return
    if (aviso in SIN_SABER && aviso != ProductoSinConfirmar.message) enDuda += aviso
    val texto = enDuda.lastOrNull()?.takeIf { aviso == ServerErrorText.SIN_CONEXION } ?: aviso
    AvoqadoDialog(
        title = if (texto in SIN_SABER) "No se pudo confirmar" else "No se pudo guardar",
        description = texto,
        onDismiss = onEntendido,
        actionButton = { PrimaryButton(text = "Entendido", onClick = onEntendido) },
        content = {},
    )
}
