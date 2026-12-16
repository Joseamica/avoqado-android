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
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.cantidadLegible
import com.avoqado.pos.inventory.data.model.renglonConDecimales
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// MARK: - Receive Stock Sheet

internal const val SI_SON_LAS_MISMAS = "Si son las mismas, toca «Volver» y pon ese renglón en 0."

/** Lo que dice la ficha si «¿Son otras?» llegó con la hoja ya cerrada: ahí no hay captura que confirmar (Codex r22 #2). */
internal const val SI_SON_OTRAS_CAPTURA_DE_NUEVO = "Si son otras, abre «Recibir mercancía» y captúralas de nuevo."

/** Lo que falta por recibir, en piezas enteras: la tablet recibe en enteros (un renglón con decimales se recibe en el panel: 0 aquí). */
internal fun porRecibir(item: PurchaseOrderItem): Int =
    if (renglonConDecimales(item)) 0 else (item.orderedQuantity - item.receivedQuantity).coerceAtLeast(0.0).toInt()

/** Lo que la hoja manda: los renglones con cantidad, topada a lo que falta, y el «Ya recibidos» que se vio en cada uno. */
internal fun capturaDe(renglones: List<PurchaseOrderItem>, cantidades: Map<String, String>): List<ReceiveItemRequest> =
    renglones.mapNotNull { item ->
        val falta = porRecibir(item)
        val qty = (cantidades[item.id]?.toIntOrNull() ?: 0).coerceAtMost(falta)
        if (qty > 0) {
            ReceiveItemRequest(purchaseOrderItemId = item.id, receivedQuantity = qty, quantityReceivedBefore = item.receivedQuantity.toInt())
        } else {
            null
        }
    }

/**
 * Lo que queda en el campo «Recibir» tras teclear: sólo dígitos, con tope en lo que falta. El campo se puede dejar VACÍO (cuenta como
 * 0): antes, al borrarlo volvía a «0» con el cursor delante, y teclear «2» daba «20» o el máximo (hz:b269897f:D12, visto en aparato).
 */
internal fun cantidadTecleada(texto: String, falta: Int): String {
    val digitos = texto.filter { it.isDigit() }
    if (digitos.isEmpty()) return ""
    // Más dígitos de los que caben en un Int es más de lo que falta.
    return (digitos.toIntOrNull() ?: falta).coerceAtMost(falta).toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiveStockSheet(
    order: PurchaseOrder,
    viewModel: InventoryViewModel,
    onDismiss: () -> Unit,
) {
    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        ReceiveStockContenido(order = order, viewModel = viewModel, onDismiss = onDismiss)
    }
}

/** Lo de adentro de la hoja, con sus ventanas. Aparte de la hoja para que las pruebas toquen sus botones de verdad (Codex r22 #3). */
@Composable
internal fun ReceiveStockContenido(
    order: PurchaseOrder,
    viewModel: InventoryViewModel,
    onDismiss: () -> Unit,
) {
    // La hoja se bloquea mientras SU recepción viaja, aunque otra operación apague el «Guardando» general (Codex r21 #1).
    val guardando by viewModel.isSaving.collectAsState()
    val recibiendo by viewModel.recibiendo.collectAsState()
    val isSaving = guardando || recibiendo

    // La orden tal como se vio al abrir la hoja: sus «Ya recibidos» viajan como `quantityReceivedBefore`. Si la orden se
    // recarga con la hoja abierta, lo que se ve y lo que se manda no cambian (hz:b269897f:D1).
    val foto = remember { order }
    // Los renglones cerrados como «Dañado» / «No se tramitará» sin mercancía no se ofrecen (Codex r14 #3).
    val renglones = remember { foto.items.filterNot { it.cerradoSinMercancia } }

    val invSheetError by viewModel.errorMessage.collectAsState()
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.clearErrorMessage() }
    val receivedQuantities = remember {
        mutableStateMapOf<String, String>().apply {
            // Cada renglón propone lo que falta (pedido − ya recibido).
            renglones.forEach { item -> put(item.id, porRecibir(item).toString()) }
        }
    }

    // «¿Son otras?» (hz:b269897f:D1, founder 8-dic «A»): el SERVIDOR vio esa misma cantidad hace minutos. Nada entró.
    // La ventana es como la de Square al recibir (vista el 8-dic; founder 8-dic tras r21): «Sí, llegaron otras» manda la captura de la
    // hoja con la confirmación y «Volver» sólo cierra la ventana. La captura NUNCA la toca la ventana: si eran las mismas, ENCARGADO
    // pone ese renglón en 0. Una pregunta que quedó de otra hoja se olvida al abrir ésta (Codex r17 #1, r19 #1).
    val repetida by viewModel.recepcionRepetida.collectAsState()
    val enviar = { confirmarRepetida: Boolean ->
        val items = capturaDe(renglones, receivedQuantities)
        if (items.isNotEmpty()) {
            viewModel.receivePurchaseOrder(
                poId = foto.id,
                items = items,
                onSuccess = { onDismiss() },
                onResuelta = { onDismiss() },
                confirmarRepetida = confirmarRepetida,
            )
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.cerrarRepetida() }
    repetida?.takeIf { it.poId == foto.id }?.let { r ->
        AvoqadoDialog(
            title = "¿Son otras?",
            onDismiss = { viewModel.cerrarRepetida() },
            // Los dos botones van en la zona fija de la ventana: siempre a la vista, también en horizontal, con letra grande o nombres
            // largos (Codex r19 #3, r20 #3, r21 #3).
            actionButton = {
                Column {
                    PrimaryButton(
                        text = "Sí, llegaron otras",
                        // Manda lo que la hoja tiene AHORA, con la confirmación y un número de envío nuevo.
                        onClick = {
                            viewModel.cerrarRepetida()
                            enviar(true)
                        },
                        fullWidth = true,
                    )
                    androidx.compose.material3.TextButton(
                        onClick = { viewModel.cerrarRepetida() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Volver") }
                }
            },
        ) {
            // El texto es lo único que cede espacio, y se desplaza.
            Text(
                text = r.texto + "\n\n" + SI_SON_LAS_MISMAS,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        }
    }

    if (invSheetError != null) {
        // El mismo aviso que el de la ficha: el texto se desplaza y «Entendido» queda fijo (Codex r24 #1).
        AvisoDeLaFicha(titulo = "No se pudo completar", texto = invSheetError ?: "", onCerrar = { viewModel.clearErrorMessage() })
    }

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
                text = "Producto o insumo",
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
        renglones.forEach { item ->
            val maxReceivable = porRecibir(item)
            ReceiveItemRow(
                item = item,
                maxReceivable = maxReceivable,
                receivedText = receivedQuantities[item.id] ?: "",
                // Mientras se manda, lo tecleado no cambia (hz:b269897f:D1, Codex r10 #3): al llegar el «entró» la ficha se
                // cierra, y lo escrito durante el envío se perdía sin aviso.
                enabled = !isSaving,
                onReceivedChange = { text -> receivedQuantities[item.id] = cantidadTecleada(text, maxReceivable) },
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
                enviar(false)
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

// MARK: - Receive Item Row

@Composable
private fun ReceiveItemRow(
    item: PurchaseOrderItem,
    maxReceivable: Int,
    receivedText: String,
    onReceivedChange: (String) -> Unit,
    enabled: Boolean = true,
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
                    text = "Ya recibidos: ${cantidadLegible(item.receivedQuantity)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (renglonConDecimales(item)) "Recíbelo desde el panel" else "Por recibir: $maxReceivable",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Ordered quantity
        Text(
            text = cantidadConPresentacion(item.orderedQuantity, item),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )

        // Editable received quantity
        OutlinedTextField(
            value = receivedText,
            onValueChange = onReceivedChange,
            // Un renglón con fracción (1.5 kg) no se captura aquí: el campo queda en 0 y apagado.
            enabled = enabled && !renglonConDecimales(item),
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
