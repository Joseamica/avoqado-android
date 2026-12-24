package com.avoqado.pos.articles.presentation.discounts

import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Percent
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.articles.data.ArticlesRepository.Lectura
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.CatalogoSinCargar
import com.avoqado.pos.articles.presentation.avisoDeListaNegada
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.designsystem.components.AvoqadoLoadingState
import com.avoqado.pos.designsystem.components.BotonDeMasAcciones
import com.avoqado.pos.designsystem.components.clicDerecho
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success

private val SuccessSubtleBg = Success.copy(alpha = 0.15f)

@Composable
fun DiscountListView(viewModel: ArticlesViewModel) {
    // hz:5fad4f26:D4: cada botón sale sólo si el SERVIDOR va a aceptar esa llamada.
    val puedeCrear = viewModel.puede(AccionDeArticulos.CREAR_DESCUENTO)
    val puedeEditar = viewModel.puede(AccionDeArticulos.EDITAR_DESCUENTO)
    val puedeEliminar = viewModel.puede(AccionDeArticulos.ELIMINAR_DESCUENTO)
    val discounts by viewModel.discounts.collectAsState()
    // hz:5fad4f26:D7: si el servidor le negó la lista al puesto, «No hay descuentos» sería mentira: se dice por qué.
    val negada = ArticleSection.DISCOUNTS in viewModel.listasNegadas.collectAsState().value
    val lectura = viewModel.lecturas.collectAsState().value[ArticleSection.DISCOUNTS]

    var editingDiscount by remember { mutableStateOf<AdminDiscount?>(null) }
    var showCreateForm by remember { mutableStateOf(false) }
    var deletingDiscount by remember { mutableStateOf<AdminDiscount?>(null) }
    val configuration = LocalConfiguration.current
    val adaptive = AvoqadoTheme.adaptive
    val lowDensityTabletFallback = configuration.densityDpi in 1..220 &&
        adaptive.sizeClass != AvoqadoAdaptiveSizeClass.Compact &&
        (!adaptive.isPortrait || configuration.screenWidthDp <= 900)
    val denseListMode = adaptive.isAggressiveCompact || lowDensityTabletFallback
    val contentHorizontalPadding = if (denseListMode) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg
    val headerVerticalPadding = if (denseListMode) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.md
    val rowVerticalPadding = if (denseListMode) 9.dp else AvoqadoTheme.spacing.md

    // Show form sheet (create or edit)
    if (showCreateForm) {
        DiscountFormSheet(
            discount = null,
            viewModel = viewModel,
            onDismiss = { showCreateForm = false },
        )
    }

    editingDiscount?.let { discount ->
        DiscountFormSheet(
            discount = discount,
            viewModel = viewModel,
            onDismiss = { editingDiscount = null },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // MARK: - Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = contentHorizontalPadding,
                    vertical = headerVerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Descuentos",
                style = if (denseListMode) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (puedeCrear) Box(
                modifier = Modifier
                    .size(if (denseListMode) 34.dp else 36.dp)
                    .background(
                        color = MaterialTheme.colorScheme.primary,
                        shape = CircleShape,
                    )
                    .clickable { showCreateForm = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = "Nuevo descuento",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(if (denseListMode) 18.dp else 20.dp),
                )
            }
        }

        // MARK: - Content
        if (discounts.isEmpty() && lectura == null) {
            AvoqadoLoadingState(
                message = "Cargando descuentos...",
                compact = denseListMode,
            )
        } else if (discounts.isEmpty() && lectura is Lectura.Fallida) {
            CatalogoSinCargar(ArticleSection.DISCOUNTS, lectura.fallo, onReintentar = viewModel::reintentar)
        } else if (discounts.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AvoqadoTheme.spacing.xxxl),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Percent,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = if (negada) avisoDeListaNegada(ArticleSection.DISCOUNTS, puedeCrear) else "No hay descuentos",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    // Invita a crear sólo a quien puede (D4).
                    if (puedeCrear && !negada) Text(
                        text = "Crea tu primer descuento",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(discounts, key = { it.id }) { discount ->
                    DiscountRow(
                        discount = discount,
                        denseMode = denseListMode,
                        horizontalPadding = contentHorizontalPadding,
                        rowVerticalPadding = rowVerticalPadding,
                        onTap = { if (puedeEditar) editingDiscount = discount },
                        onEdit = { editingDiscount = discount }.takeIf { puedeEditar },
                        onDelete = { deletingDiscount = discount }.takeIf { puedeEliminar },
                    )
                }
            }
        }
    }

    // MARK: - Delete confirmation dialog
    deletingDiscount?.let { discount ->
        AvoqadoAlertDialog(
            onDismissRequest = { deletingDiscount = null },
            title = {
                Text(text = "Eliminar descuento")
            },
            text = {
                Text(text = "Esta acción no se puede deshacer")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteDiscount(discount.id)
                    deletingDiscount = null
                }) {
                    Text(
                        text = "Eliminar",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingDiscount = null }) {
                    Text(text = "Cancelar")
                }
            },
        )
    }
}

// MARK: - Discount Row

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DiscountRow(
    discount: AdminDiscount,
    denseMode: Boolean,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    rowVerticalPadding: androidx.compose.ui.unit.Dp,
    onTap: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    var showMenu by remember { mutableStateOf(false) }
    // Sin «Editar» ni «Eliminar» que ofrecer no hay menú: ni mantener presionado, ni clic derecho, ni «⋯» (D4).
    val hayMenu = onEdit != null || onDelete != null
    LaunchedEffect(hayMenu) { if (!hayMenu) showMenu = false }
    val isActive = discount.active ?: false

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clicDerecho { showMenu = hayMenu }   // mouse: clic derecho = mantener presionado (D9, 20-nov)
            .combinedClickable(
                onClick = { onTap() },
                onLongClick = { showMenu = hayMenu },
            )
            .padding(
                horizontal = horizontalPadding,
                vertical = rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md),
    ) {
        // MARK: - Emoji avatar (44x44)
        Box(
            modifier = Modifier
                .size(if (denseMode) 40.dp else 44.dp)
                .background(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = discount.emoji,
                style = if (denseMode) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            )
        }

        // MARK: - Name + info
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
        ) {
            Text(
                text = discount.name,
                style = if (denseMode) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "${discount.formattedValue} · ${discount.discountScope.label}",
                style = if (denseMode) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // MARK: - Status capsule + dropdown anchor
        Box {
            Surface(
                shape = RoundedCornerShape(50),
                color = if (isActive) {
                    SuccessSubtleBg
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
            ) {
                Text(
                    text = if (isActive) "Activo" else "Inactivo",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isActive) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        horizontal = AvoqadoTheme.spacing.sm,
                        vertical = if (denseMode) 1.dp else AvoqadoTheme.spacing.xxs,
                    ),
                )
            }

            AvoqadoDropdownMenu(
                expanded = showMenu && hayMenu,
                onDismissRequest = { showMenu = false },
            ) {
                if (onEdit != null) DropdownMenuItem(
                    text = { Text("Editar") },
                    onClick = {
                        showMenu = false
                        onEdit()
                    },
                )
                if (onDelete != null) DropdownMenuItem(
                    text = {
                        Text(
                            text = "Eliminar",
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                    onClick = {
                        showMenu = false
                        onDelete()
                    },
                )
            }
        }
        // Windows: el mismo menú con un clic, a la vista (D9, 20-nov). En ANDROID no se pinta.
        if (hayMenu) BotonDeMasAcciones(onClick = { showMenu = true })
    }

    // Divider
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .padding(horizontal = horizontalPadding)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}
