package com.avoqado.pos.articles.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.designsystem.components.AvoqadoRefreshable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.categories.CategoryListView
import com.avoqado.pos.articles.presentation.coupons.CouponListView
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackListView
import com.avoqado.pos.articles.presentation.discounts.DiscountListView
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupListView
import com.avoqado.pos.articles.presentation.options.OptionsView
import com.avoqado.pos.articles.presentation.products.ProductListView
import com.avoqado.pos.articles.presentation.units.UnitsView
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.PlanGate
import com.avoqado.pos.designsystem.components.TierBadge
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

// MARK: - Entry Point

@Composable
fun ArticlesScreen(
    isTablet: Boolean,
    onDismiss: () -> Unit,
    viewModel: ArticlesViewModel = hiltViewModel(),
) {
    // Overlay del Más (spec de refresco §4.8): LaunchedEffect cubre el "al
    // mostrarse" (el ON_RESUME de la Activity NO dispara al abrir un overlay)
    // y LifecycleResumeEffect el regreso desde background. La duplicación la
    // absorbe el single-flight del gate.
    LaunchedEffect(Unit) { viewModel.autoRefresh() }
    LifecycleResumeEffect(Unit) {
        viewModel.autoRefresh()
        onPauseOrDispose { }
    }

    if (isTablet) {
        TabletArticlesLayout(
            viewModel = viewModel,
            onDismiss = onDismiss,
        )
    } else {
        PhoneArticlesLayout(
            viewModel = viewModel,
            onDismiss = onDismiss,
        )
    }
}

// MARK: - Tablet Layout

@Composable
private fun TabletArticlesLayout(
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val selectedSection by viewModel.selectedSection.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    // hz:5fad4f26:D4: sólo las secciones donde a quien está adentro le queda algo que hacer (`AccionDeArticulos`).
    val visibleSections = viewModel.seccionesVisibles()
    // Si el permiso cambió con la pantalla abierta, no se queda enseñando una sección que ya no se lista (Codex r1 de D4).
    LaunchedEffect(visibleSections, selectedSection) {
        if (selectedSection !in visibleSections) visibleSections.firstOrNull()?.let(viewModel::selectSection)
    }

    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Long)
            // Reset so a 2nd identical failure re-triggers the effect (before,
            // errorMessage was never cleared → repeat errors showed nothing).
            viewModel.clearError()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Row(modifier = Modifier.fillMaxSize()) {
        // Sidebar (280dp)
        Column(
            modifier = Modifier
                .width(280.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            // Header: back button on its own line, title below
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
            ) {
                CircleBackButton(onClick = onDismiss)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Catálogo",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Section rows
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                visibleSections.forEach { section ->
                    SectionRow(
                        section = section,
                        isSelected = section == selectedSection,
                        onClick = { viewModel.selectSection(section) },
                        tierBadgeLabel = sectionTierBadge(section, viewModel),
                        tierBadgeTier = viewModel.promotionsTier,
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
            if (visibleSections.isEmpty()) SinNadaQueAdministrar() else SectionContent(section = selectedSection, viewModel = viewModel)
        }
    }

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter),
    )
    } // end outer Box
}

// MARK: - Phone Layout

@Composable
private fun PhoneArticlesLayout(
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val errorMessage by viewModel.errorMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    // hz:5fad4f26:D4: sólo las secciones donde a quien está adentro le queda algo que hacer (`AccionDeArticulos`).
    val visibleSections = viewModel.seccionesVisibles()

    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            // Larga, y se limpia al quitarse: si no, el mismo motivo dos veces seguidas no volvía a salir.
            snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Long)
            viewModel.clearError()
        }
    }

    var showingSection by remember { mutableStateOf<ArticleSection?>(null) }
    // Como la flecha de la sección: de vuelta a la lista (hz:94a235df:D12). La lista la cierra «Más».
    BackHandler(enabled = showingSection != null) { showingSection = null }
    // Si el permiso cambió con la pantalla abierta, no se queda dentro de una sección que ya no se lista (Codex r1 de D4).
    LaunchedEffect(visibleSections) { if (showingSection != null && showingSection !in visibleSections) showingSection = null }

    Box(modifier = Modifier.fillMaxSize()) {
    if (showingSection != null) {
        val section = showingSection!!
        Column(modifier = Modifier.fillMaxSize()) {
            // Header with back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = { showingSection = null })
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = section.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(modifier = Modifier.weight(1f)) {
                SectionContent(section = section, viewModel = viewModel)
            }
        }
    } else {
        // Section list
        Column(modifier = Modifier.fillMaxSize()) {
            // Header with back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = onDismiss)
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = "Catálogo",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (visibleSections.isEmpty()) SinNadaQueAdministrar()
                visibleSections.forEach { section ->
                    SectionRow(
                        section = section,
                        isSelected = false,
                        onClick = {
                            viewModel.selectSection(section)
                            showingSection = section
                        },
                        tierBadgeLabel = sectionTierBadge(section, viewModel),
                        tierBadgeTier = viewModel.promotionsTier,
                    )
                }
            }
        }
    }

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(Alignment.BottomCenter),
    )
    } // end outer Box
}

// MARK: - Section Row

@Composable
private fun SectionRow(
    section: ArticleSection,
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
            .then(
                if (isSelected) {
                    Modifier.background(bgColor)
                } else {
                    Modifier.background(bgColor)
                }
            )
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
            style = MaterialTheme.typography.bodyMedium,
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

// MARK: - Plan gating (PROMOTIONS, Pro)

/** Sections gated by the PROMOTIONS feature (discounts/coupons MANAGEMENT). */
private val promotionsGatedSections = setOf(
    ArticleSection.DISCOUNTS,
    ArticleSection.COUPONS,
)

/** Tier badge label for a section row, or null when the section is available. */
private fun sectionTierBadge(section: ArticleSection, viewModel: ArticlesViewModel): String? =
    if (section in promotionsGatedSections && !viewModel.hasPromotions) {
        viewModel.promotionsTierLabel
    } else {
        null
    }

// MARK: - Section Content Dispatcher

@Composable
private fun SectionContent(
    section: ArticleSection,
    viewModel: ArticlesViewModel,
) {
    // Blur-preview paywall: gated sections stay discoverable in the sidebar
    // and PREVIEW the real management UI (blurred + inert) behind the upsell
    // card. Checkout discount application is untouched — only management is
    // gated; the entitlement decision (PlanManager, fail-open) is unchanged.
    PlanGate(
        locked = section in promotionsGatedSections && !viewModel.hasPromotions,
        featureName = section.label,
        requiredTierLabel = viewModel.promotionsTierLabel,
        tier = viewModel.promotionsTier,
    ) {
        // Gesto de refresco (spec §4.7): isRefreshing = SOLO el gesto manual.
        val isManualRefreshing by viewModel.isManualRefreshing.collectAsState()
        AvoqadoRefreshable(
            isRefreshing = isManualRefreshing,
            onRefresh = viewModel::manualRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            when (section) {
                ArticleSection.PRODUCTS -> ProductListView(viewModel = viewModel)
                ArticleSection.CATEGORIES -> CategoryListView(viewModel = viewModel)
                ArticleSection.MODIFIERS -> ModifierGroupListView(viewModel = viewModel)
                ArticleSection.OPTIONS -> OptionsView(viewModel = viewModel)
                ArticleSection.DISCOUNTS -> DiscountListView(viewModel = viewModel)
                ArticleSection.COUPONS -> CouponListView(viewModel = viewModel)
                ArticleSection.CREDIT_PACKS -> CreditPackListView(viewModel = viewModel)
                ArticleSection.UNITS -> UnitsView(viewModel = viewModel)
            }
        }
    }
}

/** El permiso se retiró con «Artículos» abierta y ya no queda nada que administrar: se dice, en vez de una pantalla vacía (D4). */
internal const val TEXTO_SIN_NADA_QUE_ADMINISTRAR =
    "Tu puesto ya no tiene permiso para cambiar nada en «Catálogo». Pídeselo a quien administra el negocio."

@Composable
private fun SinNadaQueAdministrar() {
    Text(
        text = TEXTO_SIN_NADA_QUE_ADMINISTRAR,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(AvoqadoTheme.spacing.xl),
    )
}
