package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.foundation.background
import com.avoqado.pos.core.util.Plurales
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.customers.domain.sinAcentos
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.designsystem.theme.Info
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import kotlinx.coroutines.launch

// MARK: - Purchase Orders List

@Composable
fun PurchaseOrdersView(viewModel: InventoryViewModel) {
    val veCostos = viewModel.veCostos
    val purchaseOrders by viewModel.purchaseOrders.collectAsState()
    val cargaFallo by viewModel.purchaseOrdersLoadFailed.collectAsState()
    val scope = rememberCoroutineScope()
    var reintentando by remember { mutableStateOf(false) }
    val searchQuery by viewModel.poSearchQuery.collectAsState()
    // hz:e0204fcf:D12 — la hoja abierta la guarda el ViewModel (sobrevive a recrear la pantalla al volver de Inicio).
    val showCreateSheet = viewModel.nuevaOrden.collectAsState().value != null
    val listState = rememberLazyListState()
    // La orden recién creada entra arriba DESPUÉS de cerrar la hoja; si la lista sube antes, se queda anclada en la que era la
    // primera y la nueva queda escondida encima (full-testing en la SAMSUNG). Por eso sube cuando cambia la primera.
    var subirAlCrear by remember { mutableStateOf(false) }

    val filteredOrders = remember(purchaseOrders, searchQuery) {
        val query = sinAcentos(searchQuery)
        if (searchQuery.isBlank()) purchaseOrders
        else purchaseOrders.filter { o ->
            listOf(o.supplierName, o.statusDisplay, o.createdByName).any { sinAcentos(it).contains(query) }
        }
    }

    // Quien estaba hasta arriba sigue hasta arriba: una orden que llega con la recarga (la de otra persona, o la propia si salió de
    // Inventario antes de la respuesta) no queda escondida encima y nadie la captura otra vez. Quien ya bajó conserva su lugar.
    val primera = filteredOrders.firstOrNull()?.id
    val estabaArriba = remember(primera) { Snapshot.withoutReadObservation { listState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(primera) {
        if (subirAlCrear || estabaArriba) {
            subirAlCrear = false
            listState.scrollToItem(0)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Search bar + Add button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.sm,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            // Search bar (pill style)
            SearchPillField(
                query = searchQuery,
                onQueryChange = { viewModel.updatePOSearch(it) },
                placeholder = "Buscar por proveedor",
                modifier = Modifier.weight(1f),
            )

            // Add button: pedir es poner precios (hz:e255fb63:D1)
            if (veCostos) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                        .background(MaterialTheme.colorScheme.primary)
                        .clickable { viewModel.abrirNuevaOrden() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = "Crear orden",
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }

        // Con algo guardado, el aviso va arriba de todo: también si la búsqueda no encuentra nada (Codex D2 r1 #5).
        if (cargaFallo && purchaseOrders.isNotEmpty()) {
            Text(
                text = "No se pudo actualizar: estas son las órdenes guardadas en este aparato.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
            )
        }

        if (cargaFallo && purchaseOrders.isEmpty()) {
            // La carga falló y no hay nada guardado: decirlo, nunca «Sin órdenes de compra» (hz:8a5afd58:D2).
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "No se pudieron cargar las órdenes de compra",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = "Revisa tu conexión y vuelve a intentarlo.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                    PrimaryButton(
                        text = "Reintentar",
                        isLoading = reintentando,
                        enabled = !reintentando,
                        onClick = {
                            reintentando = true
                            scope.launch {
                                try {
                                    viewModel.reintentarOrdenesDeCompra().join()
                                } finally {
                                    reintentando = false
                                }
                            }
                        },
                    )
                }
            }
        } else if (filteredOrders.isEmpty()) {
            // Empty state
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.LocalShipping,
                        contentDescription = null,
                        modifier = Modifier.size(60.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                    Text(
                        text = "Sin órdenes de compra",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = if (searchQuery.isNotEmpty()) {
                            "Intenta con otro término de búsqueda"
                        } else if (!veCostos) {
                            "Cuando se le pida mercancía a un proveedor, aquí la recibes"
                        } else {
                            "Crea tu primera orden de compra para gestionar pedidos a proveedores"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (searchQuery.isEmpty() && veCostos) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                        PrimaryButton(
                            text = "Crear orden de compra",
                            onClick = { viewModel.abrirNuevaOrden() },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
            ) {
                items(filteredOrders, key = { it.id }) { order ->
                    PurchaseOrderRow(
                        order = order,
                        veCostos = veCostos,
                        onClick = { viewModel.selectPurchaseOrder(order) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }

    // Create sheet. El rescate del catálogo (hz:7dc9092c:D8) va en abrirNuevaOrden. Con la sección bajo el candado del plan
    // (vista previa), la captura guardada no se pinta encima (Codex D12 r2 #4).
    if (showCreateSheet && viewModel.hasInventoryTracking && veCostos) {
        CreatePurchaseOrderSheet(
            viewModel = viewModel,
            onDismiss = { viewModel.cerrarNuevaOrden() },
            onCreada = { subirAlCrear = true },
        )
    }
}

// MARK: - Purchase Order Row

@Composable
private fun PurchaseOrderRow(
    order: PurchaseOrder,
    veCostos: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Status icon with colored background
        val (iconBg, iconTint) = statusColors(order.status)

        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.LocalShipping,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = order.supplierName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusBadge(status = order.status, label = order.statusDisplay)
                Text(
                    // Con fecha e importe: "3 artículos" no basta para decidir si
                    // aprobar una orden ni para saber cuál es la de esta semana.
                    text = listOfNotNull(
                        fechaCortaOc(order.createdAt),
                        Plurales.renglones(order.items.size),
                        importeDeLaOrden(order)?.takeIf { veCostos }?.let { "$" + String.format(java.util.Locale.US, "%,.2f", it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Created by
        Text(
            text = order.createdByName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Status Badge (colored pill)

@Composable
fun StatusBadge(
    status: String,
    label: String,
) {
    val (bgColor, textColor) = statusBadgeColors(status)

    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = textColor,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bgColor)
            .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs),
    )
}

// MARK: - Color Helpers

@Composable
private fun statusColors(status: String): Pair<Color, Color> {
    return when (status) {
        // Nombres EXACTOS del enum del server: "COMPLETED", "IN_TRANSIT" y
        // "PARTIALLY_RECEIVED" no existen, así que esos estados caían al gris de
        // borrador y una orden en camino se veía igual que una sin enviar.
        "RECEIVED" -> Success.copy(alpha = 0.15f) to Success
        "SENT", "CONFIRMED", "SHIPPED" -> Info.copy(alpha = 0.15f) to Info
        "PARTIAL", "PENDING_APPROVAL" -> Warning.copy(alpha = 0.15f) to Warning
        "CANCELLED", "REJECTED" -> Error.copy(alpha = 0.15f) to Error
        "APPROVED" -> Success.copy(alpha = 0.15f) to Success
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant // DRAFT
    }
}

@Composable
fun statusBadgeColors(status: String): Pair<Color, Color> {
    return when (status) {
        // Nombres EXACTOS del enum del server: "COMPLETED", "IN_TRANSIT" y
        // "PARTIALLY_RECEIVED" no existen, así que esos estados caían al gris de
        // borrador y una orden en camino se veía igual que una sin enviar.
        "RECEIVED" -> Success.copy(alpha = 0.15f) to Success
        "SENT", "CONFIRMED", "SHIPPED" -> Info.copy(alpha = 0.15f) to Info
        "PARTIAL", "PENDING_APPROVAL" -> Warning.copy(alpha = 0.15f) to Warning
        "CANCELLED", "REJECTED" -> Error.copy(alpha = 0.15f) to Error
        "APPROVED" -> Success.copy(alpha = 0.15f) to Success
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant // DRAFT
    }
}

/** "3 ago, 14:18" en la zona del local; null si no hay fecha. */
private fun fechaCortaOc(iso: String?): String? {
    val texto = iso?.takeIf { it.isNotBlank() } ?: return null
    return runCatching {
        java.time.format.DateTimeFormatter
            .ofPattern("d MMM, HH:mm", java.util.Locale("es", "MX"))
            .format(com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.parse(texto)))
    }.getOrNull()
}
