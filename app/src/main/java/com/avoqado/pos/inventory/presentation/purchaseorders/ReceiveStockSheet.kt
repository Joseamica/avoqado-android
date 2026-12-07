package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.foundation.background
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// MARK: - Qué propone la hoja (hz:b269897f:D1)

/**
 * Qué propone la hoja al abrirse. Sin envío rechazado: todo lo que falta, como siempre. Tras «La orden cambió. Vuelve a
 * abrirla.»: lo capturado en cada renglón que sigue con los «Ya recibidos» que se vieron, y 0 en los que cambiaron o no venían.
 */
fun cantidadesPropuestas(order: PurchaseOrder, rechazado: List<ReceiveItemRequest>?): Map<String, Int> =
    order.items.associate { item ->
        val falta = (item.orderedQuantity - item.receivedQuantity).coerceAtLeast(0)
        item.id to if (rechazado == null) {
            falta
        } else {
            rechazado.firstOrNull { it.purchaseOrderItemId == item.id }
                ?.takeIf { it.quantityReceivedBefore == item.receivedQuantity }
                ?.receivedQuantity?.coerceAtMost(falta) ?: 0
        }
    }

/** Los renglones del envío rechazado cuyo «Ya recibidos» ya no es el que se vio: los que hay que volver a capturar. */
fun renglonesQueCambiaron(order: PurchaseOrder, rechazado: List<ReceiveItemRequest>?): List<String> =
    order.items.filter { item ->
        rechazado.orEmpty().any { it.purchaseOrderItemId == item.id && it.quantityReceivedBefore != item.receivedQuantity }
    }.map { it.productName ?: "artículo" }

// MARK: - Receive Stock Sheet

/**
 * @param rechazado lo que el SERVIDOR rechazó con «La orden cambió» en esta orden, si hay (hz:b269897f:D1).
 * @param sinRecargar tras ese 409 la orden no se pudo volver a leer: la hoja lo dice y no propone nada (codex r5 #3).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveStockSheet(
    order: PurchaseOrder,
    viewModel: InventoryViewModel,
    onDismiss: () -> Unit,
    rechazado: List<ReceiveItemRequest>? = null,
    sinRecargar: Boolean = false,
) {
    if (sinRecargar) {
        AvoqadoModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            Column(modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg)) {
                Text(
                    text = "Recibir mercancia",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                AvisoAmbar("No se pudo recargar la orden. Revisa tu conexión y vuelve a tocar «Recibir mercancía».")
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
            }
        }
        return
    }
    val isSaving by viewModel.isSaving.collectAsState()

    // La orden tal como se vio al abrir la hoja: sus «Ya recibidos» viajan como `quantityReceivedBefore`. Si la orden se
    // recarga con la hoja abierta, lo que se ve y lo que se manda no cambian (hz:b269897f:D1).
    val foto = remember { order }
    val porCapturar = remember { renglonesQueCambiaron(foto, rechazado) }

    val invSheetError by viewModel.errorMessage.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.clearErrorMessage() }
    val receivedQuantities = remember {
        mutableStateMapOf<String, String>().apply {
            cantidadesPropuestas(foto, rechazado).forEach { (id, n) -> put(id, n.toString()) }
        }
    }

    if (invSheetError != null) {
        AvoqadoDialog(
            title = "No se pudo completar",
            description = invSheetError ?: "",
            onDismiss = { viewModel.clearErrorMessage() },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { viewModel.clearErrorMessage() })
            },
            content = {},
        )
    }

    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = "Recibir mercancia",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            Text(
                text = foto.supplierName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (porCapturar.isNotEmpty()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                AvisoAmbar("Vuelve a capturar: " + porCapturar.joinToString(", ") { "«$it»" })
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            // Table header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(
                        horizontal = AvoqadoTheme.spacing.md,
                        vertical = AvoqadoTheme.spacing.sm,
                    ),
            ) {
                Text(
                    text = "Artículo",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "Pedido",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
                )
                Text(
                    text = "Recibir",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
                )
            }

            // Item rows
            foto.items.forEach { item ->
                val maxReceivable = (item.orderedQuantity - item.receivedQuantity).coerceAtLeast(0)
                ReceiveItemRow(
                    item = item,
                    maxReceivable = maxReceivable,
                    receivedText = receivedQuantities[item.id] ?: "0",
                    onReceivedChange = { text ->
                        // Only allow digits
                        val filtered = text.filter { it.isDigit() }
                        val normalized = (filtered.toIntOrNull() ?: 0)
                            .coerceAtMost(maxReceivable)
                            .toString()
                        receivedQuantities[item.id] = normalized
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // Confirm button
            PrimaryButton(
                text = if (isSaving) "Enviando..." else "Confirmar recepcion",
                onClick = {
                    if (!foto.canReceiveStock) {
                        viewModel.showError("La orden debe estar enviada antes de recibir mercancía")
                        return@PrimaryButton
                    }
                    val receiveItems = foto.items.mapNotNull { item ->
                        val maxReceivable = (item.orderedQuantity - item.receivedQuantity).coerceAtLeast(0)
                        val qty = (receivedQuantities[item.id]?.toIntOrNull() ?: 0)
                            .coerceAtMost(maxReceivable)
                        if (qty > 0) {
                            ReceiveItemRequest(
                                purchaseOrderItemId = item.id,
                                receivedQuantity = qty,
                                quantityReceivedBefore = item.receivedQuantity,
                            )
                        } else {
                            null
                        }
                    }
                    if (receiveItems.isNotEmpty()) {
                        viewModel.receivePurchaseOrder(
                            poId = foto.id,
                            items = receiveItems,
                            onSuccess = { onDismiss() },
                        )
                    }
                },
                enabled = !isSaving && receivedQuantities.values.any {
                    (it.toIntOrNull() ?: 0) > 0
                } && foto.canReceiveStock,
                isLoading = isSaving,
                fullWidth = true,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

/** Aviso en ámbar, no en rojo: no es un error, es lo que la persona tiene que saber antes de capturar (hz:b269897f:D1). */
@Composable
private fun AvisoAmbar(texto: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        color = Warning.copy(alpha = 0.12f),
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(AvoqadoTheme.spacing.md),
        )
    }
}

// MARK: - Receive Item Row

@Composable
private fun ReceiveItemRow(
    item: PurchaseOrderItem,
    maxReceivable: Int,
    receivedText: String,
    onReceivedChange: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AvoqadoTheme.spacing.md,
                vertical = AvoqadoTheme.spacing.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Product name + already received info
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.productName ?: "---",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (item.receivedQuantity > 0) {
                Text(
                    text = "Ya recibidos: ${item.receivedQuantity}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "Por recibir: $maxReceivable",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Ordered quantity
        Text(
            text = "${item.orderedQuantity}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )

        // Editable received quantity
        OutlinedTextField(
            value = receivedText,
            onValueChange = onReceivedChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
            ),
            textStyle = MaterialTheme.typography.bodyMedium,
        )
    }
}
