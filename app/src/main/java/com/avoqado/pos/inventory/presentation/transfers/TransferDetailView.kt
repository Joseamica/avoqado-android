package com.avoqado.pos.inventory.presentation.transfers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.inventory.data.model.InventoryTransfer
import com.avoqado.pos.inventory.data.model.TransferItem
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.purchaseorders.StatusBadge

// MARK: - Transfer Detail

@Composable
fun TransferDetailView(
    transfer: InventoryTransfer,
    viewModel: InventoryViewModel,
    onBack: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    // El estado que el usuario VIO al abrir «¿Cancelar?»: si la ficha se refresca con el diálogo abierto, se manda ése (Codex r2 #1)
    var cancelarDesde by remember { mutableStateOf<String?>(null) }

    // «Cancelar» junto a «Enviar» se leía como «cerrar» y dejaba la transferencia cancelada para siempre (hz:8a5afd58:D6).
    cancelarDesde?.let { visto ->
        AvoqadoDialog(
            title = "¿Cancelar la transferencia?",
            description = "${transfer.fromLocationName} → ${transfer.toLocationName}. Quedará como «Cancelado» y no se puede deshacer.",
            onDismiss = { cancelarDesde = null },
            actionButton = {
                PrimaryButton(
                    text = "Cancelar transferencia",
                    fullWidth = true,
                    enabled = !isSaving,
                    onClick = {
                        cancelarDesde = null
                        viewModel.updateTransferStatus(transfer.id, "CANCELLED", visto) { onBack() }
                    },
                )
            },
        ) {}
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleBackButton(onClick = onBack)
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Detalle de transferencia",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge(status = transfer.status, label = transfer.statusDisplay)
                    // Sin nombre no se pinta: la palabra "por" colgando sola se lee
                    // como un texto a medio cargar. Visto en pantalla sobre una
                    // orden cuyo `createdById` venía vacío del server.
                    if (transfer.createdByName.isNotBlank()) {
                    Text(
                        text = "por ${transfer.createdByName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Todo lo de en medio desplaza junto (leyenda, tarjetas, notas y artículos): con letra grande o una nota larga
        // nada queda fuera de alcance (Codex r3 y r4). El encabezado y los botones se quedan fijos.
        LazyColumn(modifier = Modifier.weight(1f)) {
            item {
                Column {
                    // Arriba y en todo estado: una nota larga no la tapa, y un «Completado» también se lee como si hubiera movido existencias
                    Text(
                        text = TRANSFERENCIA_SOLO_REGISTRO,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = AvoqadoTheme.spacing.lg, end = AvoqadoTheme.spacing.lg, top = AvoqadoTheme.spacing.md),
                    )

                    // Info cards (From / To / Items)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AvoqadoTheme.spacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        InfoCard(
                            label = "Origen",
                            value = transfer.fromLocationName,
                            modifier = Modifier.weight(1f),
                        )
                        InfoCard(
                            label = "Destino",
                            value = transfer.toLocationName,
                            modifier = Modifier.weight(1f),
                        )
                        InfoCard(
                            label = "Artículos",
                            value = "${transfer.totalItems}",
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Notes (if any)
                    transfer.notes?.let { notes ->
                        if (notes.isNotBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = AvoqadoTheme.spacing.lg),
                            ) {
                                Text(
                                    text = "Notas",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                                Text(
                                    text = notes,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                            }
                        }
                    }

                    // Items table header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(
                                horizontal = AvoqadoTheme.spacing.lg,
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
                            text = "Cantidad",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
                        )
                        Text(
                            text = "Unidad",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
                        )
                    }
                }
            }
            items(transfer.items, key = { it.id }) { item ->
                Column(modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                    TransferItemRow(item = item)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }

        // Action buttons based on status
        if (transfer.status == "DRAFT" || transfer.status == "IN_TRANSIT") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                // Cancel button
                OutlinedButton(
                    onClick = { cancelarDesde = transfer.status },
                    enabled = !isSaving,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = Error,
                    ),
                ) {
                    Text(
                        text = "Cancelar transferencia",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    )
                }

                if (transfer.status == "DRAFT") {
                    // Send (mark as in transit)
                    PrimaryButton(
                        text = "Enviar",
                        onClick = {
                            viewModel.updateTransferStatus(transfer.id, "IN_TRANSIT", transfer.status) {
                                onBack()
                            }
                        },
                        enabled = !isSaving,
                        modifier = Modifier.weight(1f),
                    )
                } else if (transfer.status == "IN_TRANSIT") {
                    // Complete
                    PrimaryButton(
                        text = "Completar",
                        onClick = {
                            viewModel.updateTransferStatus(transfer.id, "COMPLETED", transfer.status) {
                                onBack()
                            }
                        },
                        enabled = !isSaving,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

// MARK: - Transfer Item Row

@Composable
private fun TransferItemRow(item: TransferItem) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.productName,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${item.quantity}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )
        Text(
            text = item.unit ?: "—",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )
    }
}

// MARK: - Info Card

@Composable
private fun InfoCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(AvoqadoTheme.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
