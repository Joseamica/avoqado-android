package com.avoqado.pos.inventory.presentation

import com.avoqado.pos.customers.domain.sinAcentos
import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.designsystem.components.AvoqadoRefreshable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.designsystem.components.PlanGate
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.components.TierBadge
import com.avoqado.pos.designsystem.components.ruedaDeLado
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.inventory.data.BorradorDeConteo
import com.avoqado.pos.inventory.data.ConteoEnCurso
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.data.model.StockSortOption
import com.avoqado.pos.inventory.presentation.purchaseorders.AvisoDeLaFicha
import com.avoqado.pos.inventory.presentation.purchaseorders.PurchaseOrderDetailView
import com.avoqado.pos.inventory.presentation.purchaseorders.PurchaseOrdersView
import com.avoqado.pos.inventory.presentation.transfers.TransferDetailView
import com.avoqado.pos.inventory.presentation.transfers.TransfersView
import com.avoqado.pos.inventory.presentation.traslados.InterVenueTransfersView
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import com.avoqado.pos.inventory.waste.presentation.LogWasteScreen
import com.avoqado.pos.onlineorders.presentation.debeQuedarseArriba
import com.avoqado.pos.inventory.waste.presentation.preseleccionDesdeInventario
import com.avoqado.pos.scale.ScaleCaptureViewModel
import com.avoqado.pos.scale.ScaleUsageContext
import com.avoqado.pos.scale.configuredProfileFor
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// hz:fadcb147:D27/D28 — la lista vacía porque la carga falló sin red. Sin red es un estado normal: tono neutro, sin «No hay…».
const val SIN_RED_EXISTENCIAS = "Sin conexión: la lista aparecerá al recuperar la conexión."
const val SIN_RED_CONTEOS = "Sin conexión: los conteos aparecerán al recuperar la conexión."

/** El aviso gris de [SIN_RED_EXISTENCIAS] y [SIN_RED_CONTEOS]. */
@Composable
private fun AvisoSinRed(texto: String) {
    Text(
        text = texto,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xl),
    )
}

// MARK: - Entry Point

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InventoryScreen(
    isTablet: Boolean,
    viewModel: InventoryViewModel = hiltViewModel(),
    scaleViewModel: ScaleCaptureViewModel = hiltViewModel(),
) {
    val selectedSection by viewModel.selectedSection.collectAsState()
    val selectedPO by viewModel.selectedPurchaseOrder.collectAsState()
    val selectedTransfer by viewModel.selectedTransfer.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val stockItems by viewModel.stockItems.collectAsState()
    val stockCounts by viewModel.stockCounts.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    // Show error as Snackbar
    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            // Un aviso largo («No supimos si se guardó la recepción…») no se alcanza a leer en 4 s: se queda hasta cerrarlo
            // (full-testing en aparato, 8-dic: a los 6 s ya no estaba).
            if (it.length > 120) {
                snackbarHostState.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Indefinite)
            } else {
                snackbarHostState.showSnackbar(it)
            }
            viewModel.clearError()
        }
    }

    // Va ANTES de los returns tempranos: sale encima de lo que quede en pantalla (la lista, tras recibir).
    val avisoDeExito by viewModel.avisoDeExito.collectAsState()
    avisoDeExito?.let {
        AvoqadoSuccessToast(message = it.titulo, subtitle = it.subtitulo, onDismiss = viewModel::avisoDeExitoVisto)
    }

    // También antes de los returns: se ve sobre el detalle y sobre la hoja de crear, y se queda hasta cerrarlo (hz:8a5afd58:D5).
    val errorDeTransferencia by viewModel.errorDeTransferencia.collectAsState()
    errorDeTransferencia?.let {
        AvisoDeLaFicha(titulo = "No se pudo confirmar", texto = it, onCerrar = viewModel::errorDeTransferenciaVisto)
    }

    // Disparadores del spec de refresco §4.8: entrada + regreso de background.
    // Van ANTES de los returns tempranos (composición incondicional). La doble
    // llamada la absorbe el single-flight del gate; con un conteo en curso el
    // guard del ViewModel deja el auto-refresh en SkippedBusy.
    // El detalle tiene su propia revalidación autoritativa. Mientras está encima, pedir aquí la
    // lista también duplicaría exactamente el mismo GET en cada regreso a primer plano.
    LaunchedEffect(Unit) {
        if (viewModel.selectedDetail.value == null) viewModel.autoRefresh()
    }
    LifecycleResumeEffect(Unit) {
        if (viewModel.selectedDetail.value == null) viewModel.autoRefresh()
        onPauseOrDispose { }
    }

    // Stock counting state
    val showCounting by viewModel.showCounting.collectAsState()
    val showReview by viewModel.showReview.collectAsState()
    val showCountTypeSheet by viewModel.showCountTypeSheet.collectAsState()
    val selectedDetail by viewModel.selectedDetail.collectAsState()
    val scaleSettings by viewModel.scaleIntegrationSettings.collectAsState()
    val scaleState by scaleViewModel.state.collectAsState()

    LaunchedEffect(showCounting) {
        if (showCounting) {
            viewModel.loadScaleIntegrationSettings()
        } else {
            scaleViewModel.stop()
        }
    }
    LaunchedEffect(showCounting, scaleSettings) {
        if (showCounting) {
            scaleViewModel.start(scaleSettings, ScaleUsageContext.STOCK_COUNT)
        }
    }
    DisposableEffect(Unit) {
        onDispose { scaleViewModel.stop() }
    }

    // Show counting view (full screen)
    if (showCounting) {
        StockCountingView(
            viewModel = viewModel,
            isTablet = isTablet,
            scaleState = scaleState,
            scaleConfigured =
                scaleSettings?.configuredProfileFor(ScaleUsageContext.STOCK_COUNT) != null,
            onRetryScale = scaleViewModel::retry,
        )
        return
    }

    // Show review view (full screen)
    if (showReview) {
        StockCountReviewView(viewModel = viewModel, isTablet = isTablet)
        return
    }

    // Show count detail view (full screen)
    if (selectedDetail != null) {
        StockCountDetailView(
            count = selectedDetail!!,
            viewModel = viewModel,
            isTablet = isTablet,
            onBack = { viewModel.selectCountDetail(null) },
        )
        return
    }

    // Show PO detail if one is selected
    if (selectedPO != null) {
        PurchaseOrderDetailView(
            order = selectedPO!!,
            viewModel = viewModel,
            onBack = { viewModel.selectPurchaseOrder(null) },
        )
        return
    }

    // Show transfer detail if one is selected
    if (selectedTransfer != null) {
        TransferDetailView(
            transfer = selectedTransfer!!,
            viewModel = viewModel,
            onBack = { viewModel.selectTransfer(null) },
        )
        return
    }

    // «Registrar merma» desde Inventario (founder, 23-sep): el MISMO formulario que en «Más», a pantalla completa.
    val mermaDesdeInventario by viewModel.mermaDesdeInventario.collectAsState()
    mermaDesdeInventario?.let { merma ->
        LogWasteScreen(
            onDismiss = { viewModel.cerrarMerma() },
            idApertura = merma.id,
            preseleccion = merma.preseleccion,
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (isTablet) {
            TabletInventoryLayout(
                selectedSection = selectedSection,
                onSectionSelected = { viewModel.selectSection(it) },
                isLoading = isLoading,
                stockItemsEmpty = stockItems.isEmpty(),
                stockCountsEmpty = stockCounts.isEmpty(),
                viewModel = viewModel,
            )
        } else {
            PhoneInventoryLayout(
                selectedSection = selectedSection,
                onSectionSelected = { viewModel.selectSection(it) },
                isLoading = isLoading,
                stockItemsEmpty = stockItems.isEmpty(),
                stockCountsEmpty = stockCounts.isEmpty(),
                viewModel = viewModel,
            )
        }

        // Snackbar for error feedback
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    // Count type bottom sheet
    if (showCountTypeSheet) {
        AvoqadoModalBottomSheet(
            onDismissRequest = { viewModel.closeCountTypeSheet() },
        ) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            StockCountTypeSheet(viewModel = viewModel)
        }
    }

    // Detalle de artículo tocado en la Descripción general
    val selectedStockItem by viewModel.selectedStockItem.collectAsState()
    selectedStockItem?.let { item ->
        val rawMaterials by viewModel.countableRawMaterials.collectAsState()
        val preseleccion = preseleccionDesdeInventario(item, esInsumo = rawMaterials.any { it.id == item.id })
        StockItemDetailSheet(
            item = item,
            onDismiss = { viewModel.selectStockItem(null) },
            onRegistrarMerma = if (muestraRegistrarMerma(viewModel) && preseleccion != null) {
                { viewModel.abrirMerma(preseleccion) }
            } else {
                null
            },
        )
    }
}

/** Lo decide el ViewModel, con el interruptor observado: se vuelve a preguntar si lo prenden o apagan con la pantalla abierta. */
@Composable
private fun muestraRegistrarMerma(viewModel: InventoryViewModel): Boolean =
    viewModel.muestraRegistrarMerma(viewModel.pinDeGerentePrendido.collectAsState().value)

@Composable
private fun TabletInventoryLayout(
    selectedSection: InventorySection,
    onSectionSelected: (InventorySection) -> Unit,
    isLoading: Boolean,
    stockItemsEmpty: Boolean,
    stockCountsEmpty: Boolean,
    viewModel: InventoryViewModel,
) {
    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // Sidebar (280dp) - matching ArticlesScreen pattern
        Column(
            modifier = Modifier
                .width(280.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            // Header
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
            ) {
                Text(
                    text = "Inventario",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Section rows
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                InventorySection.entries.forEach { section ->
                    SectionRow(
                        section = section,
                        isSelected = section == selectedSection,
                        onClick = { onSectionSelected(section) },
                        tierBadgeLabel = sectionTierBadge(section, viewModel),
                        tierBadgeTier = viewModel.inventoryTier,
                    )
                }
            }
        }

        // Hairline divider
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Content area
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            InventorySectionContentOrLoading(
                isLoading = isLoading,
                stockItemsEmpty = stockItemsEmpty,
                stockCountsEmpty = stockCountsEmpty,
                selectedSection = selectedSection,
                viewModel = viewModel,
            )
        }
    }
}

@Composable
private fun PhoneInventoryLayout(
    selectedSection: InventorySection,
    onSectionSelected: (InventorySection) -> Unit,
    isLoading: Boolean,
    stockItemsEmpty: Boolean,
    stockCountsEmpty: Boolean,
    viewModel: InventoryViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Text(
            text = "Inventario",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(
                horizontal = AvoqadoTheme.spacing.lg,
                vertical = AvoqadoTheme.spacing.md,
            ),
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        val fila = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .ruedaDeLado(fila)
                .horizontalScroll(fila)
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            InventorySection.entries.forEach { section ->
                PhoneSectionChip(
                    section = section,
                    isSelected = section == selectedSection,
                    onClick = { onSectionSelected(section) },
                    tierBadgeLabel = sectionTierBadge(section, viewModel),
                    tierBadgeTier = viewModel.inventoryTier,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            InventorySectionContentOrLoading(
                isLoading = isLoading,
                stockItemsEmpty = stockItemsEmpty,
                stockCountsEmpty = stockCountsEmpty,
                selectedSection = selectedSection,
                viewModel = viewModel,
            )
        }
    }
}

@Composable
private fun PhoneSectionChip(
    section: InventorySection,
    isSelected: Boolean,
    onClick: () -> Unit,
    tierBadgeLabel: String? = null,
    tierBadgeTier: PlanTier? = null,
) {
    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isSelected) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(
                horizontal = AvoqadoTheme.spacing.md,
                vertical = AvoqadoTheme.spacing.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
    ) {
        Text(
            text = section.label,
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
        )
        if (tierBadgeLabel != null) {
            TierBadge(tierLabel = tierBadgeLabel, tier = tierBadgeTier)
        }
    }
}

@Composable
private fun InventorySectionContentOrLoading(
    isLoading: Boolean,
    stockItemsEmpty: Boolean,
    stockCountsEmpty: Boolean,
    selectedSection: InventorySection,
    viewModel: InventoryViewModel,
) {
    when {
        isLoading && stockItemsEmpty && stockCountsEmpty -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                AvoqadoBrandLoader(size = 72.dp)
                // 🔴 Codex r8: con WiFi sin internet las existencias tardan hasta el timeout, y la merma no las
                // necesita (su catálogo vive en el aparato): el botón se queda a la vista mientras cargan.
                if (selectedSection == InventorySection.OVERVIEW && muestraRegistrarMerma(viewModel)) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
                    ) {
                        BotonRegistrarMerma(onClick = { viewModel.abrirMerma(null) })
                    }
                }
            }
        }
        else -> {
            SectionContent(section = selectedSection, viewModel = viewModel)
        }
    }
}

// MARK: - Section Row (matching ArticlesScreen SectionRow)

@Composable
private fun SectionRow(
    section: InventorySection,
    isSelected: Boolean,
    onClick: () -> Unit,
    tierBadgeLabel: String? = null,
    tierBadgeTier: PlanTier? = null,
) {
    val bgColor = if (isSelected) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left border bar for selected state
        if (isSelected) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(48.dp)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }

        Text(
            text = section.label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isSelected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier
                .weight(1f)
                .padding(
                    horizontal = if (isSelected) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.md,
                ),
        )
        if (tierBadgeLabel != null) {
            TierBadge(
                tierLabel = tierBadgeLabel,
                tier = tierBadgeTier,
                modifier = Modifier.padding(end = AvoqadoTheme.spacing.md),
            )
        }
    }
}

// MARK: - Plan gating (INVENTORY_TRACKING, Premium)

/**
 * Advanced inventory sections gated by INVENTORY_TRACKING. The basic stock
 * OVERVIEW stays free; METRICS is derived from the gated advanced data and
 * must be gated too (matches backend: the entire inventory suite behind
 * INVENTORY_TRACKING is a Premium-only differentiator — see
 * avoqado-server/src/routes/dashboard/inventory.routes.ts).
 */
private val inventoryGatedSections = setOf(
    InventorySection.COUNTS,
    InventorySection.PURCHASE_ORDERS,
    InventorySection.TRANSFERS,
    // Traslados entre sucursales: el backend los gatea con INVENTORY_TRACKING
    // (inventory.routes.ts monta checkFeatureAccess sobre todo el router).
    InventorySection.INTER_VENUE,
    InventorySection.METRICS,
)

/** Tier badge label for a section, or null when the section is available. */
private fun sectionTierBadge(section: InventorySection, viewModel: InventoryViewModel): String? =
    if (section in inventoryGatedSections && !viewModel.hasInventoryTracking) {
        viewModel.inventoryTierLabel
    } else {
        null
    }

// MARK: - Section Content Dispatcher

@Composable
private fun SectionContent(
    section: InventorySection,
    viewModel: InventoryViewModel,
) {
    // Blur-preview paywall: gated sections stay discoverable and PREVIEW the
    // real advanced-inventory UI (blurred + inert) behind the Premium upsell
    // card; the entitlement decision (PlanManager, fail-open) is unchanged.
    val bloqueado = section in inventoryGatedSections && !viewModel.hasInventoryTracking
    PlanGate(
        locked = bloqueado,
        featureName = section.label,
        requiredTierLabel = viewModel.inventoryTierLabel,
        tier = viewModel.inventoryTier,
    ) {
        val isManualRefreshing by viewModel.isManualRefreshing.collectAsState()
        val sectionBody: @Composable () -> Unit = {
            when (section) {
            InventorySection.OVERVIEW -> {
                val stockItems by viewModel.stockItems.collectAsState()
                val rawMaterials by viewModel.countableRawMaterials.collectAsState()
                val searchQuery by viewModel.searchQuery.collectAsState()
                val sortOption by viewModel.sortOption.collectAsState()
                val productosSinRed by viewModel.existenciasSinRed.collectAsState()
                val insumosSinRed by viewModel.insumosSinRed.collectAsState()
                StockOverviewContent(
                    // Una fuente que falló sin red y quedó vacía: el vacío (o la búsqueda sin resultados) no es la verdad (Codex r2 #5).
                    sinRed = (productosSinRed && stockItems.isEmpty()) || (insumosSinRed && rawMaterials.isEmpty()),
                    items = stockItems,
                    rawMaterials = rawMaterials,
                    searchQuery = searchQuery,
                    sortOption = sortOption,
                    onSearchChange = { viewModel.updateSearch(it) },
                    onSortChange = { viewModel.updateSort(it) },
                    onItemTap = { viewModel.selectStockItem(it) },
                    onRegistrarMerma = if (muestraRegistrarMerma(viewModel)) ({ viewModel.abrirMerma(null) }) else null,
                )
            }
            InventorySection.COUNTS -> {
                val stockCounts by viewModel.stockCounts.collectAsState()
                StockCountsContent(counts = stockCounts, viewModel = viewModel)
            }
            InventorySection.PURCHASE_ORDERS -> {
                PurchaseOrdersView(viewModel = viewModel)
            }
            InventorySection.TRANSFERS -> {
                TransfersView(viewModel = viewModel)
            }
            InventorySection.INTER_VENUE -> {
                InterVenueTransfersView(bloqueado = bloqueado)
            }
            InventorySection.METRICS -> {
                InventoryMetricsView(viewModel = viewModel)
            }
            }
        }
        if (section == InventorySection.INTER_VENUE) {
            // Traslados tiene su propio ViewModel: envolverlo con el gate de
            // ESTE VM animaría un gesto que no refresca lo visible (spec §10).
            sectionBody()
        } else {
            AvoqadoRefreshable(
                isRefreshing = isManualRefreshing,
                onRefresh = viewModel::manualRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                sectionBody()
            }
        }
    }
}

/** Búsqueda por nombre/SKU/GTIN + orden, compartido por productos e insumos. */
internal fun List<StockItem>.filtrarYOrdenar(
    searchQuery: String,
    sortOption: StockSortOption,
): List<StockItem> {
    val filtered = if (searchQuery.isBlank()) {
        this
    } else {
        val query = searchQuery.lowercase()
        val texto = sinAcentos(searchQuery)
        filter {
            sinAcentos(it.productName).contains(texto) ||
                it.sku?.lowercase()?.contains(query) == true ||
                it.gtin?.lowercase()?.contains(query) == true
        }
    }
    return when (sortOption) {
        StockSortOption.NAME_ASC -> filtered.sortedBy { it.productName }
        StockSortOption.NAME_DESC -> filtered.sortedByDescending { it.productName }
        StockSortOption.STOCK_LOW -> filtered.sortedBy { it.onHand }
        StockSortOption.STOCK_HIGH -> filtered.sortedByDescending { it.onHand }
    }
}

// MARK: - Stock Overview (matching iOS: search + sort + item rows)

/**
 * @param rawMaterials INSUMOS (lo que se cocina con: champiñones, masa, jamón).
 *   Se pueden contar desde el conteo de existencias, pero esta pantalla no los
 *   listaba: el conteo los ajustaba bien y en la descripción general nunca
 *   aparecían, así que parecía que el ajuste no había servido de nada. Van en
 *   su propia sección para no confundir lo que SE VENDE con lo que SE USA.
 */
@Composable
private fun StockOverviewContent(
    sinRed: Boolean,
    items: List<StockItem>,
    rawMaterials: List<StockItem>,
    searchQuery: String,
    sortOption: StockSortOption,
    onSearchChange: (String) -> Unit,
    onSortChange: (StockSortOption) -> Unit,
    onItemTap: (StockItem) -> Unit = {},
    /** null = sin permiso: el botón no aparece (la entrada de «Más» es la que explica a quién pedirlo). */
    onRegistrarMerma: (() -> Unit)? = null,
) {
    var showSortSheet by remember { mutableStateOf(false) }
    var showPriceLabels by remember { mutableStateOf(false) }
    var showPrintMenu by remember { mutableStateOf(false) }
    val impresion: PriceLabelViewModel = hiltViewModel()
    val avisoImpresion by impresion.aviso.collectAsState()

    // La búsqueda y el orden se aplican IGUAL a productos e insumos: buscar
    // "champiñón" tiene que encontrarlo esté donde esté.
    val sortedItems = remember(items, searchQuery, sortOption) {
        items.filtrarYOrdenar(searchQuery, sortOption)
    }
    val sortedRawMaterials = remember(rawMaterials, searchQuery, sortOption) {
        rawMaterials.filtrarYOrdenar(searchQuery, sortOption)
    }

    Column {
        // Search bar + sort button (matching iOS: systemGray6 pill)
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
            // Search bar (pill style matching iOS)
            SearchPillField(
                query = searchQuery,
                onQueryChange = onSearchChange,
                placeholder = "Buscar por nombre, SKU o GTIN",
                modifier = Modifier.weight(1f),
            )

            onRegistrarMerma?.let { BotonRegistrarMerma(onClick = it) }

            // Botón de impresora: etiquetas de precio (PRO `PRICE_LABELS`, como Square en
            // Inventario → Stock overview → Print labels) o la lista completa (gratis).
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { showPrintMenu = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Print,
                    contentDescription = "Imprimir",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                AvoqadoDropdownMenu(expanded = showPrintMenu, onDismissRequest = { showPrintMenu = false }) {
                    DropdownMenuItem(
                        text = {
                            Text(if (impresion.locked) "Etiquetas de precio · ${impresion.tierLabel}" else "Etiquetas de precio")
                        },
                        onClick = {
                            showPrintMenu = false
                            showPriceLabels = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Lista de inventario") },
                        onClick = {
                            showPrintMenu = false
                            // La relación COMPLETA, no lo que filtra la búsqueda.
                            impresion.imprimirLista(
                                items.filtrarYOrdenar("", sortOption),
                                rawMaterials.filtrarYOrdenar("", sortOption),
                            )
                        },
                    )
                }
            }

            // Sort button (matching iOS: systemGray6 square)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { showSortSheet = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Sort,
                    contentDescription = "Ordenar",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        if (sortedItems.isEmpty() && sortedRawMaterials.isEmpty()) {
            Box(
                // Desplazable aunque esté vacío: el gesto de refresco DEBE
                // funcionar justo cuando "no veo mis artículos".
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.Center,
            ) {
                if (sinRed) {
                    AvisoSinRed(SIN_RED_EXISTENCIAS)
                } else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Inventory2,
                        contentDescription = null,
                        modifier = Modifier.size(60.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                    Text(
                        text = "Sin productos con inventario",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    if (searchQuery.isNotEmpty()) {
                        Text(
                            text = "Intenta con otro termino de busqueda",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = "Los productos con seguimiento de inventario aparecerán aquí",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
            ) {
                // Sin insumos que mostrar, la lista se ve EXACTAMENTE como antes:
                // los encabezados sólo aparecen cuando de verdad hay dos grupos.
                val conSecciones = sortedRawMaterials.isNotEmpty() && sortedItems.isNotEmpty()

                if (conSecciones) {
                    item(key = "encabezado-productos") { StockSectionHeader("Productos") }
                }
                items(sortedItems, key = { "producto-${it.id}" }) { item ->
                    StockItemRow(item = item, onTap = { onItemTap(item) })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                if (sortedRawMaterials.isNotEmpty()) {
                    if (conSecciones) {
                        item(key = "encabezado-insumos") { StockSectionHeader("Insumos") }
                    }
                    items(sortedRawMaterials, key = { "insumo-${it.id}" }) { item ->
                        // Founder, 23-sep: tocar un insumo no hacía nada (la fila nacía sin `onTap`). iOS sí lo abría.
                        StockItemRow(item = item, onTap = { onItemTap(item) })
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }

    // Sort options sheet
    if (showSortSheet) {
        SortOptionsSheet(
            currentSort = sortOption,
            onSortSelected = {
                onSortChange(it)
                showSortSheet = false
            },
            onDismiss = { showSortSheet = false },
        )
    }

    if (showPriceLabels) {
        PriceLabelSheet(onDismiss = { showPriceLabels = false })
    }

    AvisoDeImpresion(avisoImpresion) { impresion.limpiarAvisoImpresion() }
}

/** Encabezado de grupo dentro de la descripción general ("Productos"/"Insumos"). */
@Composable
private fun StockSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            top = AvoqadoTheme.spacing.lg,
            bottom = AvoqadoTheme.spacing.xs,
        ),
    )
}

// MARK: - Stock Item Row (matching iOS: avatar + name/SKU + stock quantities)

@Composable
private fun StockItemRow(item: StockItem, onTap: () -> Unit = {}) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onTap)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Product initials avatar (matching iOS: systemGray5)
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = item.initials,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.productName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            item.sku?.let { sku ->
                Text(
                    text = "SKU: $sku",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Stock quantity (matching iOS: colored based on level)
        val qtyColor = when {
            item.onHand <= 0 -> MaterialTheme.colorScheme.error
            item.isLowStock -> Warning
            else -> MaterialTheme.colorScheme.onSurface
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = item.currentQuantityDisplay,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (item.onHand <= 0) FontWeight.SemiBold else FontWeight.Bold,
                color = qtyColor,
            )
            // El negativo EXPLICADO: es la señal de descuadre que el conteo
            // corrige (mockup aprobado 2026-08-12). Sin esta línea, el −11 se
            // ve como un bug en vez de como "vendiste más de lo registrado".
            if (item.onHand < 0) {
                Text(
                    text = "vendiste ${formatQtyEntera(-item.onHand)} más de lo registrado — haz un conteo",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/** "11" · "0.75" — sin decimales de sobra para la leyenda del descuadre. */
private fun formatQtyEntera(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString() else String.format("%.2f", value)

// MARK: - Stock Counts Content (matching iOS: count type button + list)

@Composable
private fun StockCountsContent(
    counts: List<StockCount>,
    viewModel: InventoryViewModel,
) {
    val borrador by viewModel.borradorLocal.collectAsState()
    val resultadoNoAplicado by viewModel.resultadoNoAplicado.collectAsState()
    val conteoSinComprobar by viewModel.conteoSinComprobar.collectAsState()
    val sinRed by viewModel.conteosSinRed.collectAsState()
    val cargando by viewModel.conteosCargando.collectAsState()
    // Se relee al volver a la lista: el borrador pudo nacer o morir en la pantalla
    // de conteo, y el StateFlow no se entera de un cambio hecho en disco.
    LaunchedEffect(Unit) { viewModel.refrescarBorradorLocal() }

    // La tarjeta va en los DOS estados. Con la lista vacia es cuando mas se necesita:
    // un conteo local sin crear en el servidor no aparece en `counts`, asi que sin
    // esto el aparato diria «No hay conteos» encima del trabajo del cajero.
    Column(modifier = Modifier.fillMaxSize()) {
        borrador?.let { BorradorPendienteCard(it) { viewModel.continuarBorrador() } }
        // C12: lo que el último conteo NO aplicó por Shopify. Informativo (ámbar), nunca un error.
        resultadoNoAplicado?.takeIf { viewModel.esResultadoDeEstaSucursal(it) }?.let {
            ResultadoNoAplicadoCard(it, onEntendido = viewModel::resultadoNoAplicadoVisto)
        }
        // M1: sin `noAplicados` y sin poder releer el conteo, no se sabe si todo se aplicó: se dice.
        conteoSinComprobar?.takeIf { viewModel.esDeEstaSucursal(it.venueId) }?.let {
            SinComprobarCard(onEntendido = viewModel::conteoSinComprobarVisto)
        }

        // `weight(1f)` y no `fillMaxSize()`: deja explicito quien absorbe el alto
        // sobrante, y sigue siendo correcto si manana alguien mete otro hermano debajo
        // de la lista. (`fillMaxSize()` tampoco se salia de la pantalla: `Column` mide
        // a los hijos SIN peso contra el alto que queda, no contra el total. El
        // trade-off real es el inverso: `weight` colapsa a 0 de alto bajo un padre de
        // altura no acotada —un `verticalScroll`—, y los dos padres de aqui la acotan.)
        if (counts.isEmpty() && (sinRed || cargando)) {
            // Sin «Crea tu primer conteo» ni el botón: el conteo puede existir y no se ve (hz:fadcb147:D27). El SERVIDOR deja
            // crear un segundo «Conteo completo» con otro en progreso. Desplazable para que el gesto de refrescar funcione.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.Center,
            ) { if (sinRed) AvisoSinRed(SIN_RED_CONTEOS) else CircularProgressIndicator() }
        } else if (counts.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                ) {
                    Icon(
                        Icons.Filled.Inventory2,
                        contentDescription = null,
                        modifier = Modifier.size(60.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                    )
                    Text(
                        text = "No hay conteos de inventario",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Crea tu primer conteo para verificar existencias",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    PrimaryButton(
                        text = "Contar existencia",
                        onClick = { viewModel.openCountTypeSheet() },
                    )
                }
            }
        } else {
            Column(modifier = Modifier.weight(1f)) {
                // Header with "Contar existencia" button (matching iOS)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AvoqadoTheme.spacing.lg),
                    horizontalArrangement = Arrangement.End,
                ) {
                    PrimaryButton(
                        text = "Contar existencia",
                        onClick = { viewModel.openCountTypeSheet() },
                    )
                }

                ListaDeConteos(counts = counts, onTap = { viewModel.selectCountDetail(it) })
            }
        }
    }
}

/**
 * La lista de conteos, del más nuevo al más viejo.
 *
 * 🔴 «Si estabas hasta arriba, te quedas hasta arriba» (hz:a66e7173:D6). Al confirmar un conteo la lista se vuelve a leer y el
 * nuevo llega como PRIMERA fila; el anclaje por clave de LazyColumn dejaba arriba a la fila que ya estaba y el conteo recién
 * hecho quedaba fuera de la ventana: parecía que no se había guardado. Es el mismo arreglo de la bandeja de pedidos en línea
 * ([debeQuedarseArriba]): se mira ANTES de la medición nueva y `requestScrollToItem(0)` salta el anclaje sólo en esa medición.
 * Si la persona está más abajo (o deslizando), manda el anclaje de siempre y la lista no se le mueve.
 */
@Composable
internal fun ListaDeConteos(
    counts: List<StockCount>,
    onTap: (StockCount) -> Unit,
    estadoLista: LazyListState = rememberLazyListState(),
) {
    val estabaArriba = estadoLista.firstVisibleItemIndex == 0 && estadoLista.firstVisibleItemScrollOffset == 0 && !estadoLista.isScrollInProgress
    val primeraClaveAhora = counts.firstOrNull()?.id
    val primeraClaveAntes = remember { arrayOfNulls<String>(1) }
    val quedarseArriba = debeQuedarseArriba(estabaArriba, primeraClaveAntes[0], primeraClaveAhora)
    SideEffect {
        if (quedarseArriba) estadoLista.requestScrollToItem(0)
        primeraClaveAntes[0] = primeraClaveAhora
    }

    LazyColumn(
        state = estadoLista,
        contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
    ) {
        items(counts, key = { it.id }) { count ->
            StockCountRow(
                count = count,
                onTap = { onTap(count) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/**
 * «Tienes un conteo sin terminar aqui». Es lo unico que le dice al cajero que su
 * trabajo sigue vivo: el borrador vive en ESTE aparato, asi que ninguna lista del
 * servidor puede mostrarlo.
 */
@Composable
private fun BorradorPendienteCard(
    borrador: BorradorDeConteo,
    onContinuar: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        // Ambar y no rojo: hay trabajo pendiente, no un error.
        color = Warning.copy(alpha = 0.12f),
    ) {
        Row(
            modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = ConteoEnCurso.tituloBorrador(borrador.type),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    // En un telefono el titulo largo («Conteo completo sin terminar en
                    // este aparato») se comeria la tarjeta a renglonazos: se acota a 2.
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = ConteoEnCurso.avanceTexto(
                        ConteoEnCurso.contadas(borrador.lineas),
                        borrador.lineas.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            PrimaryButton(text = ConteoEnCurso.CONTINUAR, onClick = onContinuar)
        }
    }
}

// MARK: - Stock Count Row (matching iOS: colored icon + type + status)

@Composable
private fun StockCountRow(
    count: StockCount,
    onTap: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onTap)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Status icon (matching iOS: green for completed, orange for in-progress)
        val iconBg = when (count.status) {
            "COMPLETED" -> Success.copy(alpha = 0.15f)
            "IN_PROGRESS" -> Warning.copy(alpha = 0.15f)
            else -> MaterialTheme.colorScheme.surfaceVariant
        }
        val iconTint = when (count.status) {
            "COMPLETED" -> Success
            "IN_PROGRESS" -> Warning
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Inventory2,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = count.type.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            // C12: «N no se aplicó» va en ámbar (Shopify retuvo líneas); el resto de la línea, como siempre.
            val avisoNoAplicadas = ConteoEnCurso.avisoNoAplicadas(count)
            Text(
                // Con la fecha: sin ella la lista eran siete entradas idénticas
                // ("Conteo cíclico · Completado · 1 artículos") y no había forma
                // de saber cuál era el de hoy y cuál el del mes pasado — que es
                // justo lo que se necesita para auditar existencias.
                text = buildAnnotatedString {
                    append(listOfNotNull(fechaCortaInv(count.createdAt), ConteoEnCurso.lineaDeEstadoBase(count)).joinToString(" · "))
                    if (avisoNoAplicadas != null) {
                        append(" · ")
                        withStyle(SpanStyle(color = Warning, fontWeight = FontWeight.SemiBold)) { append(avisoNoAplicadas) }
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        count.createdBy?.let { staff ->
            Text(
                text = staff,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - Sort Options Sheet (matching iOS)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SortOptionsSheet(
    currentSort: StockSortOption,
    onSortSelected: (StockSortOption) -> Unit,
    onDismiss: () -> Unit,
) {
    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg),
        ) {
            Text(
                text = "Ordenar por",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.md),
            )

            StockSortOption.entries.forEach { option ->
                val isSelected = option == currentSort
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSortSelected(option) }
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    if (isSelected) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

/**
 * "3 ago, 14:18" — corta y con hora, que es como se distinguen dos conteos del
 * mismo día. Devuelve null si no hay fecha, para no pintar un separador huérfano.
 */
private fun fechaCortaInv(iso: String?): String? {
    val texto = iso?.takeIf { it.isNotBlank() } ?: return null
    return runCatching {
        val instante = java.time.Instant.parse(texto)
        java.time.format.DateTimeFormatter
            .ofPattern("d MMM, HH:mm", java.util.Locale("es", "MX"))
            .format(com.avoqado.pos.core.util.VenueTimeZone.at(instante))
    }.getOrNull()
}

/** «Registrar merma» junto al buscador de Inventario (y durante la carga, que la merma no necesita). */
@Composable
private fun BotonRegistrarMerma(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = TextosMerma.TITULO,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Toast de lo que salió (o no) por la impresora desde Inventario. */
@Composable
internal fun AvisoDeImpresion(aviso: PriceLabelViewModel.AvisoImpresion?, onDismiss: () -> Unit) {
    when (aviso) {
        is PriceLabelViewModel.AvisoImpresion.Hecho ->
            AvoqadoSuccessToast(message = aviso.titulo, subtitle = aviso.subtitulo, onDismiss = onDismiss)
        is PriceLabelViewModel.AvisoImpresion.Error -> AvoqadoErrorToast(message = aviso.mensaje, onDismiss = onDismiss)
        null -> Unit
    }
}
