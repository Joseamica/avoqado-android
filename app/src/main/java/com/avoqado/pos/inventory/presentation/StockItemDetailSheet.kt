package com.avoqado.pos.inventory.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import com.avoqado.pos.inventory.waste.domain.etiquetaDeUnidad
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.pos.presentation.product.MiniaturaConIniciales

/**
 * Detalle de un artículo tocado en Inventario → Descripción general.
 * Solo lectura: muestra lo que el overview ya trae del server, sin otro fetch.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StockItemDetailSheet(
    item: StockItem,
    onDismiss: () -> Unit,
    /** «Registrar merma» con ESTE artículo ya elegido; null = sin permiso o el artículo no admite merma. */
    onRegistrarMerma: (() -> Unit)? = null,
) {
    AvoqadoModalBottomSheet(onDismissRequest = onDismiss) {
        ImmersiveWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .padding(bottom = AvoqadoTheme.spacing.xxxl),
        ) {
            // Encabezado: imagen (o iniciales) + nombre + categoría
            Row(verticalAlignment = Alignment.CenterVertically) {
                // D16 (3-nov): si la foto no carga (sin red) quedan las iniciales, como Square; antes, un recuadro gris vacío.
                MiniaturaConIniciales(
                    url = item.imageUrl,
                    nombre = item.name,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md)),
                )
                Spacer(modifier = Modifier.size(AvoqadoTheme.spacing.lg))
                Column {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    item.categoryName?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            // Existencias: las tres cifras que el overview ya conoce
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                StockFigure(label = "En mano", value = item.onHand, unit = item.unit)
                StockFigure(label = "Disponible", value = item.available, unit = item.unit)
                StockFigure(label = "En pedido", value = item.onOrder, unit = item.unit)
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            DetailRow(label = "SKU", value = item.sku)
            DetailRow(label = "Código de barras (GTIN)", value = item.gtin)
            DetailRow(label = "Unidad", value = item.unit?.let(::etiquetaDeUnidad))
            DetailRow(
                label = "Seguimiento",
                value = when (item.inventoryMethod) {
                    "RECIPE" -> "Por receta (se calcula de sus ingredientes)"
                    null -> null
                    else -> "Existencia propia"
                },
            )
            onRegistrarMerma?.let { registrar ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
                PrimaryButton(text = TextosMerma.TITULO, onClick = registrar, fullWidth = true)
            }
        }
    }
}

@Composable
private fun StockFigure(label: String, value: Double, unit: String?) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = formatStockQuantity(value) + (unit?.let { " ${etiquetaDeUnidad(it)}" } ?: ""),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private fun formatStockQuantity(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString() else String.format("%.2f", value)
