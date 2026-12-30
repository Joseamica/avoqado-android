package com.avoqado.pos.articles.presentation

import androidx.compose.runtime.Composable
import com.avoqado.pos.articles.data.SIN_SABER
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton

/** Por qué no se guardó una hoja de Artículos. Si se cortó a media petición no se sabe ([SIN_SABER]): el título tampoco dice que «no se pudo». */
@Composable
internal fun AvisoAlGuardar(aviso: String?, onEntendido: () -> Unit) {
    if (aviso == null) return
    AvoqadoDialog(
        title = if (aviso in SIN_SABER) "No se pudo confirmar" else "No se pudo guardar",
        description = aviso,
        onDismiss = onEntendido,
        actionButton = { PrimaryButton(text = "Entendido", onClick = onEntendido) },
        content = {},
    )
}
