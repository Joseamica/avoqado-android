package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.inventory.data.RecepcionPendiente
import com.avoqado.pos.inventory.data.model.PurchaseOrder

// MARK: - Recepción sin confirmar (hz:a66e7173:D1, familia 2a v11)
//
// Una recepción cuya respuesta se perdió se queda guardada con su número de envío. Al reabrir la orden el gerente la ve
// aquí, aunque la orden ya diga «Recibida», y decide: nada se manda solo. Ámbar, nunca rojo: puede que ya haya entrado.

/** «Hay una recepción sin confirmar: +2 «Harina», +1 «Azúcar»». */
fun textoDeRecepcionPendiente(pendiente: RecepcionPendiente, order: PurchaseOrder): String =
    "Hay una recepción sin confirmar: " + pendiente.items.joinToString(", ") { item ->
        val nombre = order.items.firstOrNull { it.id == item.purchaseOrderItemId }?.productName ?: "artículo"
        "+${item.receivedQuantity} «$nombre»"
    }

const val TEXTO_DESCARTAR_RECEPCION = "¿Descartar? Revisa «Ya recibidos» antes: si ya entró, no la vuelvas a capturar."

@Composable
fun RecepcionPendienteCard(
    pendiente: RecepcionPendiente,
    order: PurchaseOrder,
    enviando: Boolean,
    onConfirmar: () -> Unit,
    onCorregir: () -> Unit,
    onDescartar: () -> Unit,
) {
    var preguntarDescartar by remember { mutableStateOf(false) }
    if (preguntarDescartar) {
        AvoqadoDialog(
            title = "Descartar recepción",
            description = TEXTO_DESCARTAR_RECEPCION,
            onDismiss = { preguntarDescartar = false },
            actionButton = {
                PrimaryButton(
                    text = "Descartar",
                    destructive = true,
                    fullWidth = true,
                    onClick = {
                        preguntarDescartar = false
                        onDescartar()
                    },
                )
            },
            content = {},
        )
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        color = Warning.copy(alpha = 0.12f),
    ) {
        Column(
            modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Text(
                text = textoDeRecepcionPendiente(pendiente, order),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                PrimaryButton(text = "Confirmar", onClick = onConfirmar, isLoading = enviando, enabled = !enviando)
                TextButton(onClick = onCorregir, enabled = !enviando) { Text("Corregir") }
                TextButton(onClick = { preguntarDescartar = true }, enabled = !enviando) { Text("Descartar") }
            }
        }
    }
}
