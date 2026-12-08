package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.inventory.data.RecepcionPendiente
import com.avoqado.pos.inventory.data.model.PurchaseOrder

// MARK: - Recepción sin confirmar (hz:a66e7173:D1, familia 2a v11)
//
// Una recepción cuya respuesta se perdió se queda guardada con su número de envío. Al reabrir la orden el gerente la ve
// aquí, aunque la orden ya diga «Recibida». Sólo «Confirmar»: repite lo mismo con el mismo número y el SERVIDOR contesta la verdad
// («ya entró» o entra ahora). Sin «Corregir» ni «Descartar» (founder, 4-dic, «A»). Nada se manda solo. Ámbar, nunca rojo.

/** «Hay una recepción sin confirmar: +2 «Harina», +1 «Azúcar» (la capturó Ana)». */
fun textoDeRecepcionPendiente(pendiente: RecepcionPendiente, order: PurchaseOrder): String =
    "Hay una recepción sin confirmar: " + pendiente.items.joinToString(", ") { item ->
        val nombre = order.items.firstOrNull { it.id == item.purchaseOrderItemId }?.productName ?: "artículo"
        "+${item.receivedQuantity} «$nombre»"
    } + (pendiente.quienNombre?.takeIf { it.isNotBlank() }?.let { " (la capturó $it)" } ?: "")

@Composable
fun RecepcionPendienteCard(
    pendiente: RecepcionPendiente,
    order: PurchaseOrder,
    enviando: Boolean,
    onConfirmar: () -> Unit,
) {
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
            PrimaryButton(text = "Confirmar", onClick = onConfirmar, isLoading = enviando, enabled = !enviando)
        }
    }
}
