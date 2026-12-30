package com.avoqado.pos.articles.presentation.products

import com.avoqado.pos.pos.data.ProductoSinConfirmar
import com.avoqado.pos.designsystem.components.AvoqadoExposedDropdownMenu
import androidx.compose.foundation.background
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.articles.presentation.avisoDeListaNegada
import com.avoqado.pos.articles.presentation.avisoDeSelectorVacio
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.AVISO_FICHA_SIN_CONEXION
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.IvaEnLectura
import com.avoqado.pos.articles.data.model.InventoryMethod
import com.avoqado.pos.articles.data.model.MeasurementUnit
import com.avoqado.pos.articles.data.model.ProductType
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.inventory.presentation.BandaDeAvisoDeConteo
import com.avoqado.pos.inventory.waste.domain.etiquetaDeUnidad
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success

/**
 * hz:8241b8ca:D2 y D4: por qué no se puede mandar el importe tecleado, o `null` si se puede (vacío también: es «sin precio» o «sin
 * costo»). Sin este aviso, «1,250» no se mandaba, el producto quedaba en $0 y decía «¡Producto creado!». Las comas no se quitan
 * solas: «12,50» se volvería 1250. [ejemplo] es un valor que tenga sentido en ese campo (un porcentaje no es 1250.50). PURA.
 */
internal fun avisoDeImporte(campo: String, texto: String, ejemplo: String = "1250.50"): String? {
    if (texto.isBlank()) return null
    val importe = texto.toDoubleOrNull()?.takeIf { it.isFinite() }
    return when {
        importe == null -> "El $campo no es válido: escríbelo sin comas, por ejemplo $ejemplo"
        importe < 0 -> "El $campo no puede ser negativo."
        else -> null
    }
}

/**
 * El precio de un producto siempre se pide. Vacío, al crear quedaba en $0 (hz:00e03653:D5) y al editar conservaba el viejo y decía
 * «¡Producto actualizado!» (hz:00e03653:D1). Un 0 escrito sí pasa.
 */
internal fun avisoDePrecio(precio: String): String? =
    if (precio.isBlank()) "Escribe el precio del producto." else avisoDeImporte("precio", precio)

// MARK: - ProductDetailView

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductDetailView(
    product: ArticleProduct?,  // null = create mode
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val categories by viewModel.categories.collectAsState()
    val lecturas by viewModel.lecturas.collectAsState()
    val negadas by viewModel.listasNegadas.collectAsState()
    val isSaving by viewModel.isSaving.collectAsState()

    // MARK: - Form State
    var name by remember { mutableStateOf(product?.name ?: "") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var description by remember { mutableStateOf(product?.description ?: "") }
    var type by remember { mutableStateOf(product?.productType ?: ProductType.REGULAR) }
    var categoryId by remember { mutableStateOf(product?.categoryId) }
    var sku by remember { mutableStateOf(product?.sku ?: "") }
    var gtin by remember { mutableStateOf(product?.gtin ?: "") }
    var price by remember { mutableStateOf(product?.price?.toString() ?: "") }
    var cost by remember { mutableStateOf(product?.cost?.toString() ?: "") }
    // r2 R2-14: una ficha abierta desde el catálogo guardado (sin red) queda en lectura toda su vida; se fija al ABRIR.
    val abiertaSinConexion = remember { product?.desdeCatalogoGuardado == true }
    // hz:5fad4f26:D4: quien no puede editar abre la ficha para VERLA; «Guardar» y «Eliminar artículo» dicen por qué no.
    val accionDeGuardar = if (product == null) AccionDeArticulos.CREAR_PRODUCTO else AccionDeArticulos.EDITAR_PRODUCTO
    val puedeGuardar = viewModel.puede(accionDeGuardar)
    val puedeEliminar = viewModel.puede(AccionDeArticulos.ELIMINAR_PRODUCTO)
    var isActive by remember { mutableStateOf(product?.active ?: true) }
    var trackInventory by remember { mutableStateOf(product?.trackInventory ?: false) }
    var inventoryMethod by remember {
        mutableStateOf(
            product?.inventoryMethod?.let {
                try { InventoryMethod.valueOf(it) } catch (_: Exception) { null }
            } ?: InventoryMethod.QUANTITY
        )
    }
    // hz:8241b8ca:D11: la unidad se queda como llegó; una que la lista no ofrece (BOTTLE, CASE) no se vuelve «Unidad» al guardar.
    val unidadGuardada = product?.unit?.takeIf { it.isNotBlank() }
    var unit by remember { mutableStateOf(unidadGuardada ?: MeasurementUnit.UNIT.name) }
    var durationMinutes by remember { mutableStateOf(product?.durationMinutes?.toString() ?: "") }
    var showDeleteDialog by remember { mutableStateOf(false) }
    val enDuda = remember { mutableSetOf<String>() }

    // MARK: - Save action
    fun onSave() {
        // hz:8241b8ca:D7: «1.5» o «90 min» se mandaban como «sin duración» y borraban la que tenía; con 0 o negativa el SERVIDOR
        // rechaza después toda cita del servicio. Vacío sigue siendo quitarla.
        if (type == ProductType.APPOINTMENTS_SERVICE && durationMinutes.isNotBlank() && (durationMinutes.toIntOrNull() ?: 0) <= 0) {
            saveError = "La duración no es válida: escribe los minutos en número entero, por ejemplo 90"
            return
        }
        val handle: (Boolean) -> Unit = { ok ->
            if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo."
        }
        // Si dejó de ver costos con la ficha abierta, lo tecleado ya no se ve ni se puede corregir: no cuenta (Codex ANDROID r1 #2).
        val costo = if (viewModel.veCostos) cost else ""
        // Vaciar el SKU no se puede guardar (la base lo pide siempre): se dice, en vez de cerrar como si se hubiera borrado.
        val sinSku = "Escribe el SKU del producto.".takeIf { sku.isBlank() && !product?.sku.isNullOrBlank() }
        (sinSku ?: avisoDePrecio(price) ?: avisoDeImporte("costo", costo))?.let {
            saveError = it
            return
        }
        if (product == null) {
            viewModel.createProduct(
                name = name,
                description = description.ifBlank { null },
                type = type,
                categoryId = categoryId,
                sku = sku.ifBlank { null },
                gtin = gtin.ifBlank { null },
                price = price.toDoubleOrNull(),
                cost = costo.toDoubleOrNull(),
                isActive = isActive,
                trackInventory = trackInventory,
                inventoryMethod = if (trackInventory) inventoryMethod.name else null,
                unit = if (trackInventory) unit else null,
                durationMinutes = durationMinutes.toIntOrNull(),
                onResult = handle,
            )
        } else {
            viewModel.updateProduct(
                productId = product.id,
                name = name,
                description = description.ifBlank { null },
                type = type,
                categoryId = categoryId,
                sku = sku.ifBlank { null },
                gtin = gtin.ifBlank { null },
                price = price.toDoubleOrNull(),
                cost = costo.toDoubleOrNull(),
                isActive = isActive,
                trackInventory = trackInventory,
                inventoryMethod = if (trackInventory) inventoryMethod.name else null,
                unit = if (trackInventory && inventoryMethod == InventoryMethod.QUANTITY) unit else null,
                durationMinutes = durationMinutes.toIntOrNull(),
                abiertaSinConexion = abiertaSinConexion,
                abiertaCon = product,
                enDuda = enDuda,
                onResult = handle,
            )
        }
    }

    if (saveError != null) {
        AvoqadoDialog(
            title = if (saveError == ProductoSinConfirmar.message) "No se pudo confirmar" else "No se pudo guardar",
            description = saveError ?: "",
            onDismiss = { saveError = null },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { saveError = null })
            },
            content = {},
        )
    }

    AvoqadoFullScreenModal(
        title = if (product == null) "Nuevo producto" else "Editar producto",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = if (product == null) "Crear" else "Guardar",
        onPrimaryAction = { onSave() },
        primaryActionEnabled = name.isNotBlank() && !isSaving && !abiertaSinConexion && puedeGuardar,
        primaryActionDisabledReason = when {
            isSaving || abiertaSinConexion -> null
            !puedeGuardar -> accionDeGuardar.motivo
            else -> "Ponle nombre al producto"
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {

            // Abierta sin red: trae precio y campos viejos; para editar se cierra y se abre con conexión (r2 R2-14).
            if (abiertaSinConexion) item { BandaDeAvisoDeConteo(AVISO_FICHA_SIN_CONEXION) }

            // MARK: 1. Avatar
            item {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(120.dp)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = name.take(2).uppercase().ifEmpty { "?" },
                            style = MaterialTheme.typography.headlineLarge.copy(
                                fontSize = 36.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // MARK: 2. DETALLES
            item {
                SectionCard(title = "DETALLES") {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = {
                            Text("Nombre")
                        },
                        placeholder = {
                            Text("Nombre del producto *")
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = {
                            Text("Descripción (opcional)")
                        },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                    )
                }
            }

            // MARK: 3. TIPO Y CATEGORIA
            item {
                SectionCard(title = "TIPO Y CATEGORÍA") {
                    DropdownSelector(
                        label = "Tipo",
                        options = ProductType.entries,
                        selected = type,
                        display = { it.label },
                        onSelected = { type = it },
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    CategoryDropdownSelector(
                        // Una categoría apagada no viene en la lista: sin la del producto, no habría cómo volver a ella.
                        categories = (categories + listOfNotNull(product?.category)).distinctBy { it.id },
                        selectedId = categoryId,
                        // hz:8241b8ca:D10: la categoría es obligatoria en la base; «Sin categoría» sólo vale al crear (el SERVIDOR pone una).
                        ofrecerSinCategoria = product == null,
                        onSelected = { categoryId = it },
                    )
                    // hz:00e03653:D16: sin las categorías sólo se ofrecía «Sin categoría», como si no hubiera otras.
                    // hz:40b5938b:D3: y si el puesto no las puede ver, tampoco se decía.
                    val avisoDeCategorias = when {
                        categories.isNotEmpty() -> null
                        ArticleSection.CATEGORIES in negadas -> avisoDeListaNegada(ArticleSection.CATEGORIES, puedeCrear = false)
                        else -> avisoDeSelectorVacio(ArticleSection.CATEGORIES, lecturas[ArticleSection.CATEGORIES])
                    }
                    avisoDeCategorias?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // MARK: 3.5. DURACION (services only)
            if (type == ProductType.APPOINTMENTS_SERVICE) {
                item {
                    SectionCard(title = "DURACIÓN DEL SERVICIO") {
                        OutlinedTextField(
                            value = durationMinutes,
                            onValueChange = { durationMinutes = it },
                            label = { Text("Duración (minutos)") },
                            placeholder = { Text("Ej: 30, 60, 90") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        if (durationMinutes.isNotBlank()) {
                            val mins = durationMinutes.toIntOrNull() ?: 0
                            if (mins > 0) {
                                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                                Text(
                                    text = if (mins >= 60) {
                                        val h = mins / 60
                                        val m = mins % 60
                                        if (m > 0) "= ${h}h ${m}min" else "= ${h}h"
                                    } else {
                                        "= ${mins}min"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // MARK: 4. PRECIO Y CODIGOS
            item {
                SectionCard(title = "PRECIO Y CÓDIGOS") {
                    OutlinedTextField(
                        value = sku,
                        onValueChange = { sku = it },
                        label = { Text("SKU") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    OutlinedTextField(
                        value = gtin,
                        onValueChange = { gtin = it },
                        label = { Text("Código de barras") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    OutlinedTextField(
                        value = price,
                        onValueChange = { price = it },
                        label = { Text(if (product?.soldByWeight == true) "Precio por kilo" else "Precio") },
                        prefix = { Text("$") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    if (viewModel.veCostos) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                        OutlinedTextField(
                            value = cost,
                            onValueChange = { cost = it },
                            label = { Text(if (product?.soldByWeight == true) "Costo por kilo" else "Costo") },
                            prefix = { Text("$") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        )
                    }
                }
            }

            // MARK: 5. IMPUESTOS — D2 (IVA por producto, plan 7): en lectura; se cambia en el dashboard.
            item {
                SectionCard(title = "IMPUESTOS") {
                    Text(
                        text = if (product == null) IvaEnLectura.TITULO_ALTA else IvaEnLectura.titulo(product.ivaTratamiento),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = IvaEnLectura.AYUDA,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // MARK: 6. INVENTARIO
            item {
                SectionCard(title = "INVENTARIO") {
                    SwitchRow(
                        label = "Rastrear inventario",
                        subtitle = "Controla existencias de este producto",
                        checked = trackInventory,
                        onCheckedChange = { trackInventory = it },
                    )
                    if (trackInventory) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                        InventoryMethod.entries.forEach { method ->
                            RadioRow(
                                label = method.label,
                                description = method.description,
                                selected = inventoryMethod == method,
                                onClick = { inventoryMethod = method },
                            )
                        }
                        if (inventoryMethod == InventoryMethod.RECIPE) {
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                            Text(
                                text = "La receta se configura después de crear el producto desde la sección de inventario",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (inventoryMethod == InventoryMethod.QUANTITY) {
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                            DropdownSelector(
                                label = "Unidad de medida",
                                options = (MeasurementUnit.entries.map { it.name } + listOfNotNull(unidadGuardada)).distinct(),
                                selected = unit,
                                display = { nombre ->
                                    MeasurementUnit.entries.firstOrNull { it.name == nombre }
                                        ?.let { "${it.label} (${it.abbreviation})" }
                                        ?: etiquetaDeUnidad(nombre)
                                },
                                onSelected = { unit = it },
                            )
                        }
                    }
                }
            }

            // MARK: 7. MODIFICADORES (edit mode only, read-only)
            if (product != null && !product.modifierGroups.isNullOrEmpty()) {
                item {
                    SectionCard(title = "MODIFICADORES") {
                        product.modifierGroups.forEachIndexed { index, join ->
                            if (index > 0) {
                                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                            }
                            Text(
                                text = join.group?.name ?: "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "${if (join.group?.required == true) "Requerido" else "Opcional"} · ${join.group?.modifierCount ?: 0} ${if (join.group?.modifierCount == 1) "opción" else "opciones"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // MARK: 8. Active toggle
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                ) {
                    SwitchRow(
                        label = "Activo",
                        checked = isActive,
                        onCheckedChange = { isActive = it },
                        checkedThumbColor = Success,
                        modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
                    )
                }
            }

            // MARK: 9. Delete button (edit mode only, y sólo con permiso de eliminar: D4)
            if (product != null && puedeEliminar) {
                item {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(onClick = { showDeleteDialog = true }, enabled = !abiertaSinConexion) {
                            Text(
                                text = "Eliminar producto",
                                color = if (abiertaSinConexion) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            // Bottom padding
            item { Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl)) }
        }
    }

    // MARK: - Delete confirmation dialog
    if (showDeleteDialog && product != null) {
        AvoqadoAlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("Eliminar producto") },
            text = { Text("Esta acción no se puede deshacer. El producto será eliminado permanentemente.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteProduct(product.id)
                    showDeleteDialog = false
                    onDismiss()
                }) {
                    Text("Eliminar", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

// MARK: - SectionCard

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            letterSpacing = 0.8.sp,
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                ),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        ) {
            Column(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
                content()
            }
        }
    }
}

// MARK: - SwitchRow

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    checkedThumbColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = checkedThumbColor,
            ),
        )
    }
}

// MARK: - RadioRow

@Composable
private fun RadioRow(
    label: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onClick,
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - DropdownSelector (generic)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> DropdownSelector(
    label: String,
    options: List<T>,
    selected: T,
    display: (T) -> String,
    onSelected: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = display(selected),
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        AvoqadoExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = display(option),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    onClick = {
                        onSelected(option)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

// MARK: - CategoryDropdownSelector

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryDropdownSelector(
    categories: List<com.avoqado.pos.articles.data.model.ArticleCategory>,
    selectedId: String?,
    ofrecerSinCategoria: Boolean,
    onSelected: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedName = categories.find { it.id == selectedId }?.name ?: "Sin categoría"

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = selectedName,
            onValueChange = {},
            readOnly = true,
            label = { Text("Categoría") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        AvoqadoExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (ofrecerSinCategoria) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Sin categoría",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    onClick = {
                        onSelected(null)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
            categories.forEach { category ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = category.name,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    onClick = {
                        onSelected(category.id)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}
