package com.avoqado.pos.articles.presentation.modifiers

import androidx.compose.foundation.layout.Arrangement
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.products.avisoDeImporte
import com.avoqado.pos.articles.presentation.coupons.soloDigitosDeLimite
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

// MARK: - Local form state

private data class InlineModifierState(
    val id: String? = null,
    val name: String = "",
    val price: String = "0",
    val isDeleted: Boolean = false,
    val key: Long = System.nanoTime(),
)

// MARK: - ModifierGroupFormSheet

@Composable
fun ModifierGroupFormSheet(
    group: ModifierGroup?,
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val isEditing = group != null

    // MARK: - Form state
    var groupName by remember { mutableStateOf(group?.name ?: "") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var required by remember { mutableStateOf(group?.required ?: false) }
    var allowMultiple by remember { mutableStateOf(group?.allowMultiple ?: false) }
    var minSelections by remember { mutableStateOf(group?.minSelections?.toString() ?: "") }
    var maxSelections by remember { mutableStateOf(group?.maxSelections?.toString() ?: "") }
    val modifiers = remember {
        mutableStateListOf<InlineModifierState>().apply {
            group?.modificadoresEditables()?.forEach { m ->
                add(
                    InlineModifierState(
                        id = m.id,
                        name = m.name,
                        price = m.price?.toString() ?: "0",
                        key = m.id.hashCode().toLong(),
                    ),
                )
            }
        }
    }
    var showDeleteModifierDialog by remember { mutableStateOf<Int?>(null) }

    // MARK: - Delete modifier confirmation dialog
    if (showDeleteModifierDialog != null) {
        val index = showDeleteModifierDialog!!
        AvoqadoAlertDialog(
            onDismissRequest = { showDeleteModifierDialog = null },
            title = { Text("Eliminar modificador") },
            text = { Text("Ya no se ofrecerá al vender. Las ventas y los reportes anteriores no cambian. Puedes volver a activarlo desde la lista de modificadores.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        modifiers[index] = modifiers[index].copy(isDeleted = true)
                        showDeleteModifierDialog = null
                    },
                ) {
                    Text(
                        text = "Eliminar",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteModifierDialog = null }) {
                    Text("Cancelar")
                }
            },
        )
    }

    // MARK: - Sheet
    if (saveError != null) {
        AvoqadoDialog(
            title = "No se pudo guardar",
            description = saveError ?: "",
            onDismiss = { saveError = null },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { saveError = null })
            },
            content = {},
        )
    }

    AvoqadoFullScreenModal(
        title = if (isEditing) "Editar grupo" else "Nuevo grupo",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = if (isEditing) "Guardar" else "Crear",
        onPrimaryAction = {
            // hz:00e03653:D1: «12,50» se guardaba como 0 (el extra salía gratis). Vacío sí es gratis.
            modifiers.filterNot { it.isDeleted }.firstNotNullOfOrNull { avisoDeImporte("precio de «${it.name.trim()}»", it.price) }?.let {
                saveError = it
                return@AvoqadoFullScreenModal
            }
            val handle: (Boolean) -> Unit = { ok ->
                if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo."
            }
            if (isEditing) {
                val filas = modifiers.toList()
                viewModel.updateModifierGroup(
                    groupId = group!!.id,
                    name = groupName,
                    required = required,
                    allowMultiple = allowMultiple,
                    minSelections = if (allowMultiple) minSelections.toIntOrNull() else null,
                    maxSelections = if (allowMultiple) maxSelections.toIntOrNull() else null,
                    originalModifiers = group.modificadoresEditables(),
                    currentModifiers = filas.map {
                        ArticlesViewModel.InlineModifier(
                            id = it.id,
                            name = it.name,
                            price = it.price.toDoubleOrNull() ?: 0.0,
                            isDeleted = it.isDeleted,
                        )
                    },
                    onModificadorCreado = { indice, id ->
                        // Por llave: mientras guarda, quitar una fila nueva recorre las posiciones de las demás.
                        val fila = modifiers.indexOfFirst { it.key == filas[indice].key }
                        if (fila >= 0) modifiers[fila] = modifiers[fila].copy(id = id)
                    },
                    // hz:5fad4f26:D10: lo que el SERVIDOR no dejó quitar sigue activo en caja: la hoja lo vuelve a enseñar.
                    onSiguenActivas = { ids ->
                        ids.forEach { id ->
                            val fila = modifiers.indexOfFirst { it.id == id }
                            if (fila >= 0) modifiers[fila] = modifiers[fila].copy(isDeleted = false)
                        }
                    },
                    abiertoCon = group,
                    onResult = handle,
                )
            } else {
                viewModel.createModifierGroup(
                    name = groupName,
                    required = required,
                    allowMultiple = allowMultiple,
                    minSelections = if (allowMultiple) minSelections.toIntOrNull() else null,
                    maxSelections = if (allowMultiple) maxSelections.toIntOrNull() else null,
                    modifiers = modifiers.filter { !it.isDeleted }.map {
                        ArticlesViewModel.InlineModifier(
                            name = it.name,
                            price = it.price.toDoubleOrNull() ?: 0.0,
                        )
                    },
                    onResult = handle,
                )
            }
        },
        // Una opción sin nombre la rechaza el servidor DESPUÉS de guardar el nombre del grupo: se pide antes (Codex r1 de D4).
        primaryActionEnabled = groupName.isNotBlank() && !isSaving && modifiers.none { !it.isDeleted && it.name.isBlank() },
        primaryActionDisabledReason = when {
            isSaving -> null
            groupName.isBlank() -> "Ponle nombre al grupo de modificadores"
            else -> "Ponle nombre a cada opción o quítala"
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            // MARK: - GROUP DETAILS section
            OutlinedTextField(
                value = groupName,
                onValueChange = { groupName = it },
                label = { Text("Nombre del grupo (ej: Tamaño)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                isError = groupName.isBlank(),
            )

            // MARK: - SELECTION RULES section
            SwitchRow(
                label = "Requerido",
                checked = required,
                onCheckedChange = { required = it },
            )
            SwitchRow(
                label = "Permitir múltiples",
                checked = allowMultiple,
                onCheckedChange = { allowMultiple = it },
            )

            if (allowMultiple) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = minSelections,
                        onValueChange = { minSelections = soloDigitosDeLimite(it, minSelections) },
                        label = { Text("Mín") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                    OutlinedTextField(
                        value = maxSelections,
                        onValueChange = { maxSelections = soloDigitosDeLimite(it, maxSelections) },
                        label = { Text("Máx") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
            }

            // MARK: - OPTIONS section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "OPCIONES",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Modifier rows
                modifiers.forEachIndexed { index, mod ->
                    if (!mod.isDeleted) {
                        key(mod.key) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = mod.name,
                                    onValueChange = { modifiers[index] = modifiers[index].copy(name = it) },
                                    label = { Text("Nombre") },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                )
                                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                                OutlinedTextField(
                                    value = mod.price,
                                    onValueChange = { modifiers[index] = modifiers[index].copy(price = it) },
                                    label = { Text("$") },
                                    modifier = Modifier.width(80.dp),
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                )
                                IconButton(
                                    onClick = {
                                        if (mod.id != null) {
                                            showDeleteModifierDialog = index
                                        } else {
                                            modifiers.removeAt(index)
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Eliminar modificador",
                                        tint = if (mod.id != null) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // "Agregar" button. Una opción nueva es un alta (`menu:create`): quien sólo puede editar no la ve (D4).
                if (viewModel.puede(AccionDeArticulos.CREAR_MODIFICADORES)) TextButton(
                    onClick = { modifiers.add(InlineModifierState()) },
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                    )
                    Text("Agregar")
                }
            }
        }
    }
}

// MARK: - SwitchRow helper

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
