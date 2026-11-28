package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.clicDerecho
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.domain.claveDeSeleccion
import com.avoqado.pos.tables.domain.etiqueta
import com.avoqado.pos.tables.domain.soloLaCuenta

/** Una cuenta de «Sin mesa»: la ficha reducida a esa cuenta y la cuenta misma ([com.avoqado.pos.tables.domain.FloorLayout.cuentasSinMesa]). */
internal typealias CuentaSinMesa = Pair<DiningTable, OpenCheckSummary>

internal const val TEXTO_ABRIR_CUENTA = "+ Abrir cuenta"

/**
 * Tableta con plano: la columna «Sin mesa» a la derecha del lienzo (cuenta con nombre, 27-nov). Una tarjeta por cuenta viva en una
 * ficha y «+ Abrir cuenta» al pie. Las tarjetas se tocan y seleccionan como mesas.
 */
@Composable
internal fun ColumnaSinMesa(
    cuentas: List<CuentaSinMesa>,
    selectedKeys: Set<String>,
    onTap: (DiningTable) -> Unit,
    onLongPress: (DiningTable) -> Unit,
    /** Null: sin `tables:update` no se ofrece (Codex r5 #4). */
    onAbrirCuenta: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.width(220.dp).fillMaxHeight().padding(start = AvoqadoTheme.spacing.md)) {
        Text(
            text = "Sin mesa",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
        )
        val repetidos = nombresRepetidos(cuentas)
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            if (cuentas.isEmpty()) {
                item {
                    Text(
                        text = "Las cuentas de la barra salen aquí.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(cuentas, key = { it.second.id }) { (t, c) ->
                CuentaSinMesaCard(t, c, conFolio = t.etiqueta in repetidos, selected = t.claveDeSeleccion() in selectedKeys,
                    onTap = { onTap(t) }, onLongPress = { onLongPress(t) })
            }
        }
        if (onAbrirCuenta != null) PrimaryButton(
            text = TEXTO_ABRIR_CUENTA,
            onClick = onAbrirCuenta,
            fullWidth = true,
            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.md),
        )
    }
}

/** Teléfono y tableta sin plano: la pestaña «Sin mesa», con «+ Abrir cuenta» arriba y las tarjetas en cuadrícula. */
@Composable
internal fun PestanaSinMesa(
    cuentas: List<CuentaSinMesa>,
    selectedKeys: Set<String>,
    onTap: (DiningTable) -> Unit,
    onLongPress: (DiningTable) -> Unit,
    /** Null: sin `tables:update` no se ofrece (Codex r5 #4). */
    onAbrirCuenta: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (onAbrirCuenta != null) PrimaryButton(
            text = TEXTO_ABRIR_CUENTA,
            onClick = onAbrirCuenta,
            fullWidth = true,
            modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.md),
        )
        if (cuentas.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Text(
                    text = "No hay cuentas sin mesa",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = AvoqadoTheme.spacing.xl),
                )
            }
            return@Column
        }
        val repetidos = nombresRepetidos(cuentas)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 150.dp),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            items(cuentas, key = { it.second.id }) { (t, c) ->
                CuentaSinMesaCard(t, c, conFolio = t.etiqueta in repetidos, selected = t.claveDeSeleccion() in selectedKeys,
                    onTap = { onTap(t) }, onLongPress = { onLongPress(t) })
            }
        }
    }
}

/** Dos tarjetas con el mismo nombre se distinguen por folio (Arreglo #9). */
private fun nombresRepetidos(cuentas: List<CuentaSinMesa>): Set<String> =
    cuentas.groupingBy { it.first.etiqueta }.eachCount().filterValues { it > 1 }.keys

/** El nombre grande, «Barra N» chico, monto · hora y el mesero: el mismo lenguaje que [TableCard] de una mesa ocupada. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CuentaSinMesaCard(
    table: DiningTable,
    check: OpenCheckSummary,
    conFolio: Boolean,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val colors = tableColors(occupied = true, dark = isSystemInDarkTheme())
    val nowMs = rememberFloorClock()
    val shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.fill)
            .border(width = if (selected) 3.dp else 1.dp, color = if (selected) Success else colors.border, shape = shape)
            .clicDerecho(onLongPress)
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .padding(AvoqadoTheme.spacing.md),
    ) {
        Text(
            text = table.etiqueta,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = colors.content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = table.number + (if (conFolio) " · #${check.orderNumber.takeLast(4)}" else ""),
            style = MaterialTheme.typography.labelSmall,
            color = colors.content.copy(alpha = 0.6f),
        )
        Row(modifier = Modifier.padding(top = AvoqadoTheme.spacing.xxs)) {
            val hora = elapsedLabel(check.createdAt, nowMs)
            Text(
                text = textoCuentaEnPlano(check) + (hora?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = colors.content.copy(alpha = 0.85f),
            )
        }
        check.waiterName?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall,
                color = colors.content.copy(alpha = 0.6f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// MARK: - Previews

private val previewCuentas: List<CuentaSinMesa> = listOf(
    OpenCheckSummary("o1", "ORD-0101", total = 245.0, name = "Juan", waiterName = "Ana López", createdAt = "2026-11-27T20:00:00Z"),
    OpenCheckSummary("o2", "ORD-0102", total = 120.5, name = "Juan", createdAt = "2026-11-27T20:10:00Z"),
    OpenCheckSummary("o3", "LOCAL-001", name = "Pepe", isProvisional = true),
).mapIndexed { i, c -> DiningTable("f$i", "Barra ${i + 1}", isTabSlot = true, openOrders = listOf(c)).soloLaCuenta(c) to c }

@Preview(name = "Columna Sin mesa (tableta con plano)", showBackground = true, heightDp = 520)
@Composable
private fun PreviewColumnaSinMesa() {
    ColumnaSinMesa(previewCuentas, emptySet(), {}, {}, {})
}

@Preview(name = "Pestaña Sin mesa (teléfono)", showBackground = true, widthDp = 380, heightDp = 520)
@Composable
private fun PreviewPestanaSinMesa() {
    PestanaSinMesa(previewCuentas, emptySet(), {}, {}, {})
}
