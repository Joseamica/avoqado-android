package com.avoqado.pos.designsystem.components

import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import com.avoqado.pos.giftcards.presentation.SinDisparosDeLaPistola

/** El `AlertDialog` de Material con el filtro de la pistola: es otra ventana, y un disparo aceptaba un pedido en línea o borraba un producto. */
@Composable
fun AvoqadoAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) = AlertDialog(
    onDismissRequest = onDismissRequest,
    // Dentro del botón, que siempre existe: el filtro se engancha a la ventana en la que se pinta.
    confirmButton = { SinDisparosDeLaPistola(); confirmButton() },
    dismissButton = dismissButton,
    title = title,
    text = text,
)
