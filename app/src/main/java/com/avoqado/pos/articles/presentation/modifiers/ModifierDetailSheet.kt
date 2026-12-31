package com.avoqado.pos.articles.presentation.modifiers

import com.avoqado.pos.designsystem.components.AvoqadoExposedDropdownMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.MeasurementUnit
import com.avoqado.pos.articles.data.model.ModifierInventoryMode
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.AvisoAlGuardar
import com.avoqado.pos.articles.presentation.products.avisoDeImporte
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.waste.domain.TextosMerma

// MARK: - ModifierDetailSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModifierDetailSheet(
    groupId: String,
    modifier: ArticleModifier,  // NOT Modifier — that's Compose's Modifier
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val rawMaterialResults by viewModel.rawMaterialResults.collectAsState()
    val avisoDeInsumos by viewModel.avisoDeInsumos.collectAsState()
    LaunchedEffect(Unit) { viewModel.clearRawMaterialResults() } // lo que se buscó en el extra anterior

    // MARK: - Form state
    var name by remember { mutableStateOf(modifier.name) }
    var price by remember { mutableStateOf(modifier.price?.toString() ?: "0") }
    var active by remember { mutableStateOf(modifier.active ?: true) }
    var trackInventory by remember { mutableStateOf(modifier.rawMaterialId != null) }
    val modoGuardado = ModifierInventoryMode.entries.firstOrNull { it.name == modifier.inventoryMode } ?: ModifierInventoryMode.ADDITION
    var inventoryMode by remember { mutableStateOf(modoGuardado) }
    var selectedMaterial by remember { mutableStateOf(modifier.rawMaterial) }
    var cambioElInsumo by remember { mutableStateOf(false) }
    val cantidadGuardada = modifier.quantityPerUnit?.toBigDecimal()?.toPlainString() ?: ""
    var quantityPerUnit by remember { mutableStateOf(cantidadGuardada) }
    // Con el nombre del SERVIDOR, que tiene más unidades que [MeasurementUnit]. Sin unidad propia, el extra descuenta en la del insumo.
    // En caja, frasco… el SERVIDOR cuenta «Unidad» como el envase entero: se enseña lo que de verdad descuenta.
    val unidadGuardada = modifier.unit.takeUnless { it == "UNIT" && modifier.rawMaterial?.unit in ENVASES } ?: modifier.rawMaterial?.unit
    var unidad by remember { mutableStateOf(unidadGuardada) }
    var materialSearchQuery by remember { mutableStateOf("") }
    var saveError by remember { mutableStateOf<String?>(null) }
    val enDuda = remember { mutableSetOf<String>() }

    AvisoAlGuardar(saveError) { saveError = null }

    AvoqadoFullScreenModal(
        title = "Editar modificador",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = "Guardar",
        onPrimaryAction = {
            val insumo = insumoAlGuardar(trackInventory, selectedMaterial?.id, modifier.rawMaterialId, cambioElInsumo)
            // El que queda contra el que traía, no si lo tocó: elegir uno y arrepentirse no es un cambio (hz:212e7ce1:D2, Codex r1 #6).
            // Y la cantidad como número: 30.00 es 30.0 (Codex r2 #4).
            val tocaInventario = "rawMaterialId" in enDuda || insumo != modifier.rawMaterialId ||
                (trackInventory && (inventoryMode != modoGuardado || quantityPerUnit.toDoubleOrNull() != modifier.quantityPerUnit || unidad != unidadGuardada))
            // hz:00e03653:D1: «12,50» se guardaba como 0 (el extra salía gratis). Vacío sí es gratis. La cantidad sólo cuenta si se ve.
            val aviso = avisoDeImporte("precio", price)
                ?: avisoDeImporte("valor de «Cantidad por uso»", quantityPerUnit, ejemplo = "1.5")
                    .takeIf { trackInventory && selectedMaterial != null }
                // hz:00e03653:D6: sin cantidad el extra queda ligado y nunca descuenta.
                ?: selectedMaterial?.takeIf { trackInventory && tocaInventario && (quantityPerUnit.toDoubleOrNull() ?: 0.0) <= 0.0 }
                    ?.let { "Escribe la cantidad por uso de «${it.name}»: tiene que ser mayor a 0." }
                // El SERVIDOR la guarda sin compararla y luego no descuenta nunca (una onza de un jarabe en ml).
                ?: selectedMaterial?.takeIf { trackInventory && tocaInventario && unidad != null && unidad !in unidadesPara(it.unit) }
                    ?.let { "La unidad no sirve para «${it.name}»: elige otra de la lista." }
                // Quitar con la X el que tenía sí lo desliga.
                ?: "Elige de la lista el insumo de este extra. Si no lleva, apaga «Rastrear inventario»."
                    .takeIf { trackInventory && insumo == null && (modifier.rawMaterialId == null || materialSearchQuery.isNotBlank()) }
            if (aviso != null) {
                saveError = aviso
                return@AvoqadoFullScreenModal
            }
            // Lo que no se ve no viaja; la cantidad y su unidad van siempre juntas.
            val seVe = trackInventory && selectedMaterial != null
            viewModel.updateModifier(
                groupId = groupId,
                modifierId = modifier.id,
                name = name,
                price = price.toDoubleOrNull() ?: 0.0,
                active = active,
                rawMaterialId = insumo,
                inventoryMode = if (trackInventory) inventoryMode.name else null,
                quantityPerUnit = if (seVe) quantityPerUnit.toDoubleOrNull() else null,
                unit = if (seVe) unidad else null,
                enLaUnidadDelInsumo = seVe && unidad !in UNIDADES_QUE_ACEPTA_UN_EXTRA,
                tocaInventario = tocaInventario,
                abiertoCon = modifier,
                enDuda = enDuda,
                // Sólo se cierra si quedó guardado; si no, dice por qué y conserva lo escrito (Codex r2 de D4).
                onResult = { ok -> if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo." },
            )
        },
        primaryActionEnabled = name.isNotBlank() && !isSaving,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            // MARK: - DETALLES section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "DETALLES",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    letterSpacing = 0.8.sp,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isError = name.isBlank(),
                )
                OutlinedTextField(
                    value = price,
                    onValueChange = { price = it },
                    label = { Text("Precio") },
                    prefix = { Text("$") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                SwitchRowWithSubtitle(
                    label = "Activo",
                    checked = active,
                    onCheckedChange = { active = it },
                )
            }

            // MARK: - INVENTARIO section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "INVENTARIO",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    letterSpacing = 0.8.sp,
                )
                SwitchRowWithSubtitle(
                    label = "Rastrear inventario",
                    subtitle = "Controla existencias de este modificador",
                    checked = trackInventory,
                    onCheckedChange = { trackInventory = it },
                )

                if (trackInventory) {
                    // MARK: - Inventory mode radio group
                    Text(
                        text = "Modo",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ModifierInventoryMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = inventoryMode == mode,
                                    onClick = { inventoryMode = mode },
                                )
                                .background(
                                    color = if (inventoryMode == mode) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                                    } else {
                                        androidx.compose.ui.graphics.Color.Transparent
                                    },
                                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.sm),
                                )
                                .padding(vertical = AvoqadoTheme.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = inventoryMode == mode,
                                onClick = { inventoryMode = mode },
                            )
                            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                            Column {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = mode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    // MARK: - Raw material search
                    Text(
                        text = "Insumo",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Con uno elegido no se busca: primero se quita con la X.
                    if (selectedMaterial == null) {
                        OutlinedTextField(
                            value = materialSearchQuery,
                            onValueChange = { query ->
                                materialSearchQuery = query
                                viewModel.searchRawMaterials(query)
                            },
                            label = { Text("Buscar insumo...") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = "Buscar",
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        avisoDeInsumos?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // MARK: - Search results
                    if (rawMaterialResults.isNotEmpty() && selectedMaterial == null) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                                ),
                        ) {
                            items(rawMaterialResults, key = { it.id }) { material ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            // La cantidad estaba en la unidad del insumo anterior: 30 g no son 30 kg.
                                            if (material.unit != unidad) quantityPerUnit = ""
                                            selectedMaterial = material
                                            cambioElInsumo = true
                                            materialSearchQuery = ""
                                            unidad = material.unit
                                            viewModel.clearRawMaterialResults()
                                        }
                                        .padding(
                                            horizontal = AvoqadoTheme.spacing.md,
                                            vertical = AvoqadoTheme.spacing.sm,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = material.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        material.sku?.let {
                                            Text(
                                                text = "SKU: $it",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // MARK: - Selected material card
                    if (selectedMaterial != null) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            ),
                            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(AvoqadoTheme.spacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = selectedMaterial!!.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    selectedMaterial!!.sku?.let {
                                        Text(
                                            text = "SKU: $it",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    selectedMaterial!!.currentStock?.let {
                                        Text(
                                            text = "Stock: $it ${TextosMerma.UNIDADES[selectedMaterial!!.unit].orEmpty()}".trimEnd(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        selectedMaterial = null
                                        cambioElInsumo = true
                                        materialSearchQuery = ""
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Quitar insumo",
                                    )
                                }
                            }
                        }

                        // MARK: - Quantity per use + unit (only after selecting a material)
                        OutlinedTextField(
                            value = quantityPerUnit,
                            onValueChange = { quantityPerUnit = it },
                            label = { Text("Cantidad por uso") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        )

                        // MARK: - Unit dropdown (auto-populated from material)
                        UnitDropdownSelector(
                            unidad = unidad,
                            opciones = unidadesPara(selectedMaterial?.unit),
                            onSelected = { unidad = it },
                        )
                    }
                }
            }
        }
    }
}

// MARK: - SwitchRowWithSubtitle helper

@Composable
private fun SwitchRowWithSubtitle(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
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
        )
    }
}

// MARK: - UnitDropdownSelector

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnitDropdownSelector(
    unidad: String?,
    opciones: List<String>,
    onSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = nombreDeUnidad(unidad),
            onValueChange = {},
            readOnly = true,
            label = { Text("Unidad de medida") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        AvoqadoExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            opciones.forEach { opcion ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = nombreDeUnidad(opcion),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    onClick = {
                        onSelected(opcion)
                        expanded = false
                    },
                )
            }
        }
    }
}

private val PESO = listOf("KILOGRAM", "GRAM", "OUNCE", "POUND")
private val VOLUMEN = listOf("LITER", "MILLILITER", "CUP", "TABLESPOON", "TEASPOON")

/** El SERVIDOR sabe cuántas piezas trae: 1, 12 y 24 (`unitConversion.ts`). */
private val CON_PIEZAS = setOf("PIECE", "DOZEN", "CASE")

/** De éstos no: 1 «Unidad» descuenta el envase entero, así que sólo se ofrece el envase (auditorías r2 y r3). */
private val ENVASES = setOf("BOX", "BAG", "BOTTLE", "CAN", "JAR")

/** Las que el SERVIDOR acepta al guardar un extra (`CreateModifierSchema`); con otra contesta 400. */
private val UNIDADES_QUE_ACEPTA_UN_EXTRA = PESO + VOLUMEN + "UNIT"

/**
 * La unidad del insumo y las de su mismo tipo, como `areUnitsCompatible` del SERVIDOR. Con otra se guarda y no descuenta nunca
 * (auditoría r1 de hz:00e03653:D6). Sin saber la del insumo se ofrecen todas.
 */
internal fun unidadesPara(delInsumo: String?): List<String> = when (delInsumo) {
    null -> UNIDADES_QUE_ACEPTA_UN_EXTRA
    in PESO, "MILLIGRAM", "TON" -> listOf(delInsumo) + PESO
    in VOLUMEN, "FLUID_OUNCE", "PINT", "QUART", "GALLON" -> listOf(delInsumo) + VOLUMEN
    in CON_PIEZAS -> listOf(delInsumo, "UNIT")
    else -> listOf(delInsumo)
}.distinct()

private fun nombreDeUnidad(unidad: String?): String =
    MeasurementUnit.entries.firstOrNull { it.name == unidad }?.let { "${it.label} (${it.abbreviation})" }
        ?: TextosMerma.UNIDADES[unidad] ?: unidad.orEmpty()

/**
 * Si no se tocó el insumo se conserva el que ya tenía: reactivar o renombrar un extra no debe romper su inventario.
 * Si se quitó el que tenía, o se eligió otro y luego se quitó, el extra se queda sin insumo: no se regresa al original.
 */
internal fun insumoAlGuardar(rastrea: Boolean, elegido: String?, actual: String?, cambioElInsumo: Boolean): String? = when {
    !rastrea -> null
    cambioElInsumo -> elegido
    else -> actual
}
