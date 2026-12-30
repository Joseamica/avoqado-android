package com.avoqado.pos.articles.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.avoqado.pos.articles.data.SIN_SABER
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.pos.data.ProductoSinConfirmar

/**
 * Por qué no se guardó una hoja de Artículos. Si se cortó a media petición no se sabe ([SIN_SABER]) y el título tampoco dice que «no se pudo».
 * Otro fallo no aclara el anterior, sea el que sea: mientras la hoja siga abierta el título ya no cambia, y abajo se lee la causa del último
 * intento (hz:212e7ce1:D2, Codex r3 #3, r4 #2 y #3).
 */
@Composable
internal fun AvisoAlGuardar(aviso: String?, onEntendido: () -> Unit) {
    var quedoEnDuda by remember { mutableStateOf(false) }
    if (aviso == null) return
    // El alta de un producto no se recuerda: su aviso vive en la lista, no en la ficha, y su llave ya sabe qué pasó.
    if (aviso in SIN_SABER && aviso != ProductoSinConfirmar.message) quedoEnDuda = true
    AvoqadoDialog(
        title = if (aviso in SIN_SABER || quedoEnDuda) "No se pudo confirmar" else "No se pudo guardar",
        description = aviso,
        onDismiss = onEntendido,
        actionButton = { PrimaryButton(text = "Entendido", onClick = onEntendido) },
        content = {},
    )
}
