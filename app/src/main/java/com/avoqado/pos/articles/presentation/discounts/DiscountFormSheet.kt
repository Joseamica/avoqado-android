package com.avoqado.pos.articles.presentation.discounts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.DiscountScope
import com.avoqado.pos.articles.data.model.DiscountType
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.AvisoAlGuardar
import com.avoqado.pos.articles.presentation.products.avisoDeImporte
import com.avoqado.pos.articles.presentation.avisoDeSelectorVacio
import com.avoqado.pos.articles.presentation.selectorDisponible
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Info
import com.avoqado.pos.designsystem.theme.Success

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiscountFormSheet(
    discount: AdminDiscount?,
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val products by viewModel.products.collectAsState()
    val categories by viewModel.categories.collectAsState()
    // hz:5fad4f26:D7: elegir artículos o categorías pide leer el menú; sin él, sólo «Orden» (o el alcance que ya tenía).
    // También si el servidor ya negó esas listas aunque el permiso guardado en el POS diga que sí (Codex r1).
    val permisoDelMenu = remember { viewModel.puedeLeerElMenu }
    val negadas by viewModel.listasNegadas.collectAsState()
    // hz:00e03653:D16: «No hay … disponibles» sólo si de verdad no hay.
    val lecturas by viewModel.lecturas.collectAsState()
    val puedeLeerElMenu = selectorDisponible(permisoDelMenu, negadas, ArticleSection.PRODUCTS, ArticleSection.CATEGORIES)

    var name by remember { mutableStateOf(discount?.name ?: "") }
    var saveError by remember { mutableStateOf<String?>(null) }
    val enDuda = remember { mutableSetOf<String>() }
    var type by remember { mutableStateOf(discount?.discountType ?: DiscountType.PERCENTAGE) }
    var value by remember {
        mutableStateOf(
            if (discount?.discountType == DiscountType.COMP) "" else discount?.value?.let {
                if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
            } ?: "",
        )
    }
    var scope by remember { mutableStateOf(discount?.discountScope ?: DiscountScope.ORDER) }
    var active by remember { mutableStateOf(discount?.active ?: true) }
    var requiresApproval by remember { mutableStateOf(discount?.requiresApproval ?: false) }
    var selectedTargetItemIds by remember {
        mutableStateOf(discount?.targetItemIds?.toSet() ?: emptySet())
    }
    var selectedTargetCategoryIds by remember {
        mutableStateOf(discount?.targetCategoryIds?.toSet() ?: emptySet())
    }

    val isEditing = discount != null

    val formScopes = listOf(DiscountScope.ORDER, DiscountScope.ITEM, DiscountScope.CATEGORY)
    val eraDeTodos = discount?.esDeTodosLosProductos == true
    val hasValidTargets = when (scope) {
        // Vacía sólo vale si así se guardó: quitarle el último a uno con productos no lo vuelve de todos.
        DiscountScope.ITEM -> selectedTargetItemIds.isNotEmpty() || eraDeTodos
        DiscountScope.CATEGORY -> selectedTargetCategoryIds.isNotEmpty()
        else -> true
    }

    LaunchedEffect(Unit) { viewModel.cargarListasDelDescuento() }

    // D7 (Codex r2 y r3): si el «no» del menú llega con la hoja abierta, lo que ya no se ve no se guarda. Al editar, el
    // alcance vuelve al guardado (si el elegido ya no se puede) y la selección a la guardada; en uno nuevo el alcance no
    // cambia solo: se limpia su selección y «Crear» queda apagado ([alcanceValido]) hasta que elija «Orden».
    LaunchedEffect(puedeLeerElMenu) {
        if (!puedeLeerElMenu) {
            scope = alcanceAlPerderElMenu(scope, discount?.discountScope)
            selectedTargetItemIds = discount?.targetItemIds?.toSet() ?: emptySet()
            selectedTargetCategoryIds = discount?.targetCategoryIds?.toSet() ?: emptySet()
        }
    }
    val alcanceValido = alcanceElegible(scope, puedeLeerElMenu, discount?.discountScope)

    AvisoAlGuardar(saveError) { saveError = null }

    AvoqadoFullScreenModal(
        title = if (isEditing) "Editar descuento" else "Nuevo descuento",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = if (isEditing) "Guardar" else "Crear",
        onPrimaryAction = {
            // hz:00e03653:D1: «12,5» o vacío se guardaba como 0 y el descuento no descontaba. Una cortesía no lleva valor.
            val campo = if (type == DiscountType.PERCENTAGE) "porcentaje" else "monto"
            val aviso = when {
                type == DiscountType.COMP -> null
                value.isBlank() -> "Escribe el $campo del descuento."
                else -> avisoDeImporte(campo, value, ejemplo = if (type == DiscountType.PERCENTAGE) "12.5" else "1250.50")
            }
            if (aviso != null) {
                saveError = aviso
                return@AvoqadoFullScreenModal
            }
            val handle: (Boolean) -> Unit = { ok ->
                if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo."
            }
            val resolvedValue = if (type == DiscountType.COMP) {
                100.0
            } else {
                value.toDoubleOrNull() ?: 0.0
            }
            if (isEditing) {
                viewModel.updateDiscount(
                    discountId = discount!!.id,
                    name = name,
                    type = type,
                    value = resolvedValue,
                    scope = scope,
                    active = active,
                    requiresApproval = requiresApproval,
                    // Sin el menú la selección no se ve y la hoja promete conservarla: viaja sólo el alcance (hz:212e7ce1:D2, Codex r2 #6 a r6).
                    targetItemIds = selectedTargetItemIds.toList().takeIf { puedeLeerElMenu },
                    targetCategoryIds = selectedTargetCategoryIds.toList().takeIf { puedeLeerElMenu },
                    // D7 (Codex r1): si no tocó el alcance ni su selección, no se reenvían, salvo que esta hoja ya haya mandado otros y el de
                    // ahora se vea: uno que la hoja no ofrece (Modificador…) no lo eligió nadie aquí.
                    enviarAlcance = alcanceTocado(discount, scope, selectedTargetItemIds, selectedTargetCategoryIds) ||
                        ("scope" in enDuda && scope in formScopes),
                    abiertoCon = discount,
                    enDuda = enDuda,
                    onResult = handle,
                )
            } else {
                viewModel.createDiscount(
                    name = name,
                    type = type,
                    value = resolvedValue,
                    scope = scope,
                    active = active,
                    requiresApproval = requiresApproval,
                    targetItemIds = selectedTargetItemIds.toList(),
                    targetCategoryIds = selectedTargetCategoryIds.toList(),
                    onResult = handle,
                )
            }
        },
        primaryActionEnabled = name.isNotBlank() && !isSaving && hasValidTargets && alcanceValido,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            // MARK: - DETALLES
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Nombre del descuento") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = name.isBlank(),
            )

            // MARK: - TIPO Y VALOR
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "TIPO Y VALOR",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    DiscountType.entries.forEach { dt ->
                        FilterChip(
                            selected = type == dt,
                            onClick = {
                                type = dt
                                if (dt == DiscountType.COMP) value = ""
                            },
                            label = { Text(dt.label) },
                        )
                    }
                }

                // Value field — hidden for COMP type
                if (type != DiscountType.COMP) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = {
                            Text(
                                if (type == DiscountType.PERCENTAGE) "Porcentaje" else "Monto",
                            )
                        },
                        prefix = if (type == DiscountType.FIXED) {
                            { Text("$") }
                        } else {
                            null
                        },
                        suffix = if (type == DiscountType.PERCENTAGE) {
                            { Text("%") }
                        } else {
                            null
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }

            // MARK: - ALCANCE
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "ALCANCE",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    formScopes.forEach { ds ->
                        FilterChip(
                            selected = scope == ds,
                            onClick = { scope = ds },
                            enabled = alcanceElegible(ds, puedeLeerElMenu, discount?.discountScope),
                            label = { Text(ds.label) },
                        )
                    }
                }

                avisoSinMenu(puedeLeerElMenu, discount?.discountScope, scope)?.let { aviso ->
                    Text(
                        text = aviso,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Sin leer el menú no hay lista que enseñar: la selección que ya tenía se guarda tal cual (D7).
            if (scope == DiscountScope.ITEM && puedeLeerElMenu) {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    Text(
                        text = "PRODUCTOS OBJETIVO",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (eraDeTodos) {
                        Text(
                            text = if (selectedTargetItemIds.isEmpty()) {
                                "Es para todos los productos. Elige alguno sólo si quieres limitarlo."
                            } else {
                                "Al guardar, dejará de ser para todos: sólo aplicará a lo que elegiste."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (products.isEmpty()) {
                        Text(
                            text = avisoDeSelectorVacio(
                                ArticleSection.PRODUCTS,
                                lecturas[ArticleSection.PRODUCTS],
                                viewModel.puede(AccionDeArticulos.CREAR_PRODUCTO),
                            ).orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        ) {
                            products.forEach { product ->
                                val selected = selectedTargetItemIds.contains(product.id)
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        selectedTargetItemIds = if (selected) {
                                            selectedTargetItemIds - product.id
                                        } else {
                                            selectedTargetItemIds + product.id
                                        }
                                    },
                                    label = { Text(product.name) },
                                )
                            }
                        }
                    }
                }
            }

            if (scope == DiscountScope.CATEGORY && puedeLeerElMenu) {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    Text(
                        text = "CATEGORÍAS OBJETIVO",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (categories.isEmpty()) {
                        Text(
                            text = avisoDeSelectorVacio(ArticleSection.CATEGORIES, lecturas[ArticleSection.CATEGORIES])
                                ?: "No hay categorías disponibles",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        ) {
                            categories.forEach { category ->
                                val selected = selectedTargetCategoryIds.contains(category.id)
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        selectedTargetCategoryIds = if (selected) {
                                            selectedTargetCategoryIds - category.id
                                        } else {
                                            selectedTargetCategoryIds + category.id
                                        }
                                    },
                                    label = { Text(category.name) },
                                )
                            }
                        }
                    }
                }
            }

            // MARK: - OPCIONES
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "OPCIONES",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Activo switch (green tint)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Activo",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        // El texto cede y envuelve; el Switch nunca se recorta.
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = AvoqadoTheme.spacing.md),
                    )
                    Switch(
                        checked = active,
                        onCheckedChange = { active = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.surface,
                            checkedTrackColor = Success,
                        ),
                    )
                }

                // Requiere aprobación switch (blue tint)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Requiere aprobación",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        // El texto cede y envuelve; el Switch nunca se recorta.
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = AvoqadoTheme.spacing.md),
                    )
                    Switch(
                        checked = requiresApproval,
                        onCheckedChange = { requiresApproval = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.surface,
                            checkedTrackColor = Info,
                        ),
                    )
                }
            }
        }
    }
}

/**
 * hz:5fad4f26:D7 (Codex r1): ¿la persona cambió el alcance o su selección respecto de lo que trajo [guardado]? Si no, al editar
 * no se mandan `scope` ni los ids. Sólo cuenta la selección del alcance FINAL: lo que probó en otro alcance y descartó no se
 * manda, así que no debe forzar a reenviar la selección vieja (Codex r2). PURA.
 */
internal fun alcanceTocado(guardado: AdminDiscount, alcance: DiscountScope, itemIds: Set<String>, categoryIds: Set<String>): Boolean =
    alcance != guardado.discountScope || when (alcance) {
        DiscountScope.ITEM -> itemIds != guardado.targetItemIds.orEmpty().toSet()
        DiscountScope.CATEGORY -> categoryIds != guardado.targetCategoryIds.orEmpty().toSet()
        else -> false
    }

/**
 * hz:5fad4f26:D7 (Codex r2 y r3): el alcance cuando llega el «no» del menú con la hoja abierta.
 * - Al editar, si el elegido ya no se puede elegir (artículos o categorías que no son los guardados), vuelve al GUARDADO:
 *   pasarlo a «Orden» dejaba el descuento para toda la cuenta al guardar.
 * - En uno nuevo no cambia solo: la persona elige «Orden»; mientras, «Crear» queda apagado. PURA.
 */
internal fun alcanceAlPerderElMenu(alcance: DiscountScope, alcanceGuardado: DiscountScope?): DiscountScope = when {
    alcanceGuardado == null -> alcance
    alcanceElegible(alcance, puedeLeerElMenu = false, alcanceGuardado = alcanceGuardado) -> alcance
    else -> alcanceGuardado
}

/** Los alcances que se eligen de una lista del menú (`menu:read`). */
private fun DiscountScope.pideElMenu(): Boolean = this == DiscountScope.ITEM || this == DiscountScope.CATEGORY

/**
 * hz:5fad4f26:D7: ¿se puede elegir [alcance]? Sin leer el menú, sólo los que no piden una lista del menú, o el que el descuento
 * ya tenía guardado (se abre y se guarda con su selección intacta). PURA.
 */
internal fun alcanceElegible(alcance: DiscountScope, puedeLeerElMenu: Boolean, alcanceGuardado: DiscountScope?): Boolean =
    puedeLeerElMenu || !alcance.pideElMenu() || alcance == alcanceGuardado

/** hz:5fad4f26:D7: lo que la hoja le dice a quien no puede leer el menú, bajo «Alcance»; `null` si puede. PURA. */
internal fun avisoSinMenu(
    puedeLeerElMenu: Boolean,
    alcanceGuardado: DiscountScope?,
    /** D7 (Codex r3): en uno nuevo que se quedó en «Artículo» o «Categoría», se le dice cómo crearlo. */
    alcanceActual: DiscountScope? = null,
): String? = when {
    puedeLeerElMenu -> null
    alcanceGuardado == DiscountScope.ITEM ->
        "Tu puesto no puede ver el menú: este descuento conserva los productos que ya tiene, pero no los puedes cambiar."
    alcanceGuardado == DiscountScope.CATEGORY ->
        "Tu puesto no puede ver el menú: este descuento conserva las categorías que ya tiene, pero no las puedes cambiar."
    alcanceActual?.pideElMenu() == true ->
        "Tu puesto no puede ver el menú: este descuento sólo puede ser para toda la cuenta. Elige «${DiscountScope.ORDER.label}» para crearlo."
    else -> "Tu puesto no puede ver el menú: este descuento sólo puede ser para toda la cuenta."
}
