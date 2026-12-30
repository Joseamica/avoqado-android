package com.avoqado.pos.articles.presentation.creditpacks

import com.avoqado.pos.designsystem.components.AvoqadoExposedDropdownMenu
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPackItem
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.AvisoAlGuardar
import com.avoqado.pos.articles.presentation.products.avisoDeImporte
import com.avoqado.pos.articles.presentation.renglonesSiCambiaron
import com.avoqado.pos.articles.presentation.avisoDeSelectorVacio
import com.avoqado.pos.articles.presentation.selectorDisponible
import com.avoqado.pos.articles.presentation.coupons.soloDigitosDeLimite
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success

/**
 * hz:5fad4f26:D7: lo que dice el paquete a quien no puede ver el menú (`menu:read`). Al crear, el SERVIDOR pide al menos un
 * artículo (`createCreditPackSchema`), así que «Crear» se apaga; al editar, los renglones quedan de lectura. PURA.
 */
internal fun avisoPaqueteSinMenu(editando: Boolean): String =
    if (editando) {
        "Tu puesto no puede ver el menú: el paquete conserva sus productos, pero no los puedes cambiar."
    } else {
        "Tu puesto no puede ver el menú: un paquete necesita al menos un producto, así que no lo puedes crear."
    }

/**
 * hz:5fad4f26:D7 (Codex r1): los renglones que se mandan al editar. Sin leer el menú, ninguno (`null` = el servidor deja los
 * que tiene): los renglones se ven pero no se tocan. Con él, sólo si cambiaron ([renglonesSiCambiaron]). PURA.
 */
internal fun renglonesDelPaquete(
    puedeLeerElMenu: Boolean,
    leidos: List<CreditPackItem>?,
    actuales: List<ArticlesViewModel.CreditPackItemInput>,
): List<ArticlesViewModel.CreditPackItemInput>? = if (puedeLeerElMenu) renglonesSiCambiaron(leidos, actuales) else null

/**
 * hz:5fad4f26:D7 (Codex r2): ¿cambió algo en los renglones? Si el «no» del menú llega después de un cambio (2 → 3 créditos), ese
 * cambio ya no se puede guardar: los renglones regresan a lo guardado y la hoja lo dice ([AVISO_PAQUETE_CAMBIOS_DESCARTADOS]). PURA.
 */
internal fun hayCambiosDeRenglones(leidos: List<CreditPackItem>?, actuales: List<ArticlesViewModel.CreditPackItemInput>): Boolean =
    renglonesSiCambiaron(leidos, actuales) != null

/**
 * hz:5fad4f26:D7 (Codex r3): ¿«Crear/Guardar» del paquete? Uno NUEVO necesita al menos un renglón con artículo (el SERVIDOR
 * rechaza `items: []`) y el menú a la vista para elegirlos; al editar, los renglones son opcionales (sin cambios no se mandan). PURA.
 */
internal fun paqueteSePuedeGuardar(
    nombre: String,
    guardando: Boolean,
    editando: Boolean,
    puedeLeerElMenu: Boolean,
    renglones: List<ArticlesViewModel.CreditPackItemInput>,
    /** D7 (Codex r4): los artículos del catálogo a la vista; uno del borrador que ya no está ([renglonNoDisponible]) apaga «Crear». */
    disponibles: Set<String>,
): Boolean = nombre.isNotBlank() && !guardando && (
    editando || (puedeLeerElMenu && renglones.isNotEmpty() && renglones.none { renglonNoDisponible(it.productId, disponibles) })
)

/**
 * hz:5fad4f26:D7 (Codex r4): el renglón tiene un artículo que ya no está en el catálogo (el DUEÑO lo desactivó mientras el menú
 * estaba bloqueado). El borrador se conserva, el renglón lo dice ([AVISO_RENGLON_NO_DISPONIBLE]) y «Crear» se apaga hasta
 * reemplazarlo o quitarlo: el SERVIDOR rechazaría el paquete. PURA.
 */
internal fun renglonNoDisponible(productId: String, disponibles: Set<String>): Boolean =
    productId.isNotBlank() && productId !in disponibles

internal const val AVISO_RENGLON_NO_DISPONIBLE = "Este producto ya no está disponible: elige otro o quítalo."

/**
 * hz:5fad4f26:D7 (Codex r5): ¿el renglón dice [AVISO_RENGLON_NO_DISPONIBLE]? En uno nuevo, con el catálogo ya cargado, aunque
 * haya quedado VACÍO (el DUEÑO desactivó el último artículo). Mientras carga, todavía no se sabe: no se marca. PURA.
 */
internal fun marcarRenglonNoDisponible(editando: Boolean, productId: String, disponibles: Set<String>, cargandoCatalogo: Boolean): Boolean =
    !editando && !cargandoCatalogo && renglonNoDisponible(productId, disponibles)

internal const val AVISO_PAQUETE_CAMBIOS_DESCARTADOS =
    "Tu puesto no puede ver el menú: los cambios a los productos no se pueden guardar con este puesto; quedaron como estaban."

/** hz:212e7ce1:D2 (Codex r8): los productos ya viajaron y no se sabe si entraron: no se puede decir que «quedaron como estaban». */
internal const val AVISO_PAQUETE_PRODUCTOS_EN_DUDA =
    "Tu puesto no puede ver el menú: ya no puedes cambiar los productos. Toca «Guardar» para dejarlos como se ven aquí."

// MARK: - Local state class for an item row

private data class CreditPackItemState(
    val productId: String = "",
    val quantity: String = "1",
    val key: Long = System.nanoTime(),
    /** D679: renglón Ilimitado. Aquí sólo se conserva (sin cantidad ni cambio de producto); se configura en el DASHBOARD. */
    val unlimited: Boolean = false,
    /** D7: el nombre que trae el paquete, para enseñarlo aunque no se pueda leer el menú. */
    val nombre: String = "",
)

/** Los renglones como los trae el paquete guardado. */
private fun renglonesGuardados(pack: CreditPack?): List<CreditPackItemState> = pack?.items.orEmpty().map { item ->
    CreditPackItemState(
        productId = item.productId,
        quantity = item.quantity.toString(),
        key = item.id.hashCode().toLong(),
        unlimited = item.unlimited,
        nombre = item.product?.name.orEmpty(),
    )
}

/** Lo que se manda de los renglones (los que tienen producto). */
private fun List<CreditPackItemState>.comoEntrada(): List<ArticlesViewModel.CreditPackItemInput> =
    filter { it.productId.isNotBlank() }.map {
        ArticlesViewModel.CreditPackItemInput(productId = it.productId, quantity = it.quantity.toIntOrNull() ?: 1, unlimited = it.unlimited)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreditPackFormSheet(
    pack: CreditPack?,
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val products by viewModel.products.collectAsState()
    val cargandoListas by viewModel.isLoading.collectAsState()
    val lecturas by viewModel.lecturas.collectAsState()
    // D7: sin leer el menú no hay productos que elegir; los renglones que ya tiene se ven y se conservan. También si el
    // servidor ya negó los productos aunque el permiso guardado en el POS diga que sí (Codex r1).
    val permisoDelMenu = remember { viewModel.puedeLeerElMenu }
    val negadas by viewModel.listasNegadas.collectAsState()
    val puedeLeerElMenu = selectorDisponible(permisoDelMenu, negadas, ArticleSection.PRODUCTS)

    // MARK: - Form state
    var name by remember { mutableStateOf(pack?.name ?: "") }
    var saveError by remember { mutableStateOf<String?>(null) }
    val enDuda = remember { mutableSetOf<String>() }
    var description by remember { mutableStateOf(pack?.description ?: "") }
    var price by remember { mutableStateOf(pack?.price?.let {
        if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
    } ?: "") }
    var validityDays by remember { mutableStateOf(pack?.validityDays?.toString() ?: "") }
    var maxPerCustomer by remember { mutableStateOf(pack?.maxPerCustomer?.toString() ?: "") }
    var active by remember { mutableStateOf(pack?.active ?: true) }

    val items = remember { mutableStateListOf<CreditPackItemState>().apply { addAll(renglonesGuardados(pack)) } }

    val isEditing = pack != null

    // D7 (Codex r2): si el «no» del menú llega con la hoja abierta, los renglones regresan a lo guardado (lo que no se ve no se
    // guarda: `items` ya no se manda) y, si había cambios, la hoja lo dice.
    var cambiosDescartados by remember { mutableStateOf(false) }
    // Sólo al EDITAR (Codex r3): en uno nuevo el borrador se conserva mientras el menú esté bloqueado; «Crear» se apaga
    // ([paqueteSePuedeGuardar]) y se prende otra vez si vuelve el permiso, con sus renglones.
    LaunchedEffect(puedeLeerElMenu) {
        if (!puedeLeerElMenu && isEditing) {
            if (hayCambiosDeRenglones(pack?.items, items.comoEntrada())) cambiosDescartados = true
            items.clear()
            items.addAll(renglonesGuardados(pack))
        }
    }

    AvisoAlGuardar(saveError) { saveError = null }

    AvoqadoFullScreenModal(
        title = if (isEditing) "Editar paquete" else "Nuevo paquete",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = if (isEditing) "Guardar" else "Crear",
        onPrimaryAction = {
            // hz:00e03653:D1: «1,250» viajaba como 0 y el SERVIDOR decía «debe ser mayor a 0», que no era la causa.
            // La cantidad vacía se guardaba como 1: un paquete de 10 quedaba de 1.
            val sinCantidad = items.firstOrNull { it.productId.isNotBlank() && !it.unlimited && (it.quantity.toIntOrNull() ?: 0) < 1 }
            // hz:00e03653:D13: el renglón agregado sin elegir producto se tiraba y la hoja decía que se guardó.
            val sinProducto = items.any { it.productId.isBlank() }
            val aviso = avisoDeImporte("precio", price)
                ?: sinCantidad?.let { "Escribe la cantidad de «${it.nombre}»." }
                ?: if (sinProducto) "Elige el producto de cada renglón o quítalo." else null
            if (aviso != null) {
                saveError = aviso
                return@AvoqadoFullScreenModal
            }
            val handle: (Boolean) -> Unit = { ok ->
                if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo."
            }
            val packItems = items.comoEntrada()
            if (isEditing) {
                viewModel.updateCreditPack(
                    packId = pack!!.id,
                    name = name,
                    description = description.ifBlank { null },
                    price = price.toDoubleOrNull() ?: 0.0,
                    validityDays = validityDays.toIntOrNull(),
                    maxPerCustomer = maxPerCustomer.toIntOrNull(),
                    active = active,
                    // Los que ya viajaron en un guardado que falló van otra vez como se ven, aunque la persona los haya regresado o ya no pueda
                    // cambiarlos: si no, la hoja decía «Cantidad: 10» y se quedaban 12 (hz:212e7ce1:D2, Codex r7 #1).
                    items = renglonesDelPaquete(puedeLeerElMenu, pack.items, packItems) ?: packItems.takeIf { "items" in enDuda },
                    abiertoCon = pack,
                    enDuda = enDuda,
                    onResult = handle,
                )
            } else {
                viewModel.createCreditPack(
                    name = name,
                    description = description.ifBlank { null },
                    price = price.toDoubleOrNull() ?: 0.0,
                    validityDays = validityDays.toIntOrNull(),
                    maxPerCustomer = maxPerCustomer.toIntOrNull(),
                    active = active,
                    items = packItems,
                    onResult = handle,
                )
            }
        },
        // D7: un paquete nuevo necesita artículos; sin leer el menú no hay cómo elegirlos (el aviso dice por qué).
        primaryActionEnabled = paqueteSePuedeGuardar(
            name, isSaving, isEditing, puedeLeerElMenu, items.comoEntrada(), disponibles = products.map { it.id }.toSet(),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            // MARK: - DETALLES
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "DETALLES",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Descripción (opcional)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 4,
                )
            }

            // MARK: - PRECIO Y VALIDEZ
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "PRECIO Y VALIDEZ",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = price,
                    onValueChange = { price = it },
                    label = { Text("Precio") },
                    prefix = { Text("$") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = validityDays,
                    onValueChange = { validityDays = soloDigitosDeLimite(it, validityDays) },
                    label = { Text("Días de validez") },
                    placeholder = { Text("Sin límite") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = maxPerCustomer,
                    onValueChange = { maxPerCustomer = soloDigitosDeLimite(it, maxPerCustomer) },
                    label = { Text("Máx. por cliente") },
                    placeholder = { Text("Ilimitado") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }

            // MARK: - ARTICULOS INCLUIDOS
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "PRODUCTOS INCLUIDOS",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                items.forEachIndexed { index, item ->
                    key(item.key) {
                        CreditPackItemRow(
                            item = item,
                            products = products,
                            soloLectura = !puedeLeerElMenu,
                            // D7 (Codex r4 y r5): en uno nuevo, con el catálogo ya cargado (aunque esté vacío), un artículo que ya no está se marca.
                            noDisponible = marcarRenglonNoDisponible(
                                editando = isEditing,
                                productId = item.productId,
                                disponibles = products.map { it.id }.toSet(),
                                cargandoCatalogo = cargandoListas && products.isEmpty(),
                            ),
                            onProductSelected = { productId ->
                                // D7: con su nombre, para enseñarlo aunque luego se bloquee el menú (el borrador se conserva).
                                items[index] = items[index].copy(
                                    productId = productId,
                                    nombre = products.firstOrNull { it.id == productId }?.name.orEmpty(),
                                )
                            },
                            onQuantityChanged = { qty ->
                                items[index] = items[index].copy(quantity = soloDigitosDeLimite(qty, items[index].quantity))
                            },
                            onRemove = { items.removeAt(index) },
                        )
                    }
                }

                // "Agregar" button
                if (puedeLeerElMenu) {
                    TextButton(
                        onClick = { items.add(CreditPackItemState()) },
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                        )
                        Text(text = "Agregar")
                    }
                    if (products.isEmpty()) avisoDeSelectorVacio(
                        ArticleSection.PRODUCTS,
                        lecturas[ArticleSection.PRODUCTS],
                        viewModel.puede(AccionDeArticulos.CREAR_PRODUCTO),
                    )?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        text = when {
                            "items" in enDuda -> AVISO_PAQUETE_PRODUCTOS_EN_DUDA
                            cambiosDescartados -> AVISO_PAQUETE_CAMBIOS_DESCARTADOS
                            else -> avisoPaqueteSinMenu(editando = isEditing)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // MARK: - Active toggle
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
        }
    }
}

// MARK: - Item row sub-composable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreditPackItemRow(
    item: CreditPackItemState,
    products: List<com.avoqado.pos.articles.data.model.ArticleProduct>,
    /** D7: sin leer el menú el renglón se ve (con el nombre que trae el paquete) pero no se cambia ni se quita. */
    soloLectura: Boolean,
    noDisponible: Boolean,
    onProductSelected: (String) -> Unit,
    onQuantityChanged: (String) -> Unit,
    onRemove: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedProduct = remember(products, item.productId) {
        products.firstOrNull { it.id == item.productId }
    }

    // D679: un renglón Ilimitado no enseña su cantidad (99,999 por dentro) ni deja cambiar o quitar su producto: eso es del panel.
    if (item.unlimited || soloLectura) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
        ) {
            OutlinedTextField(
                value = selectedProduct?.name ?: item.nombre,
                onValueChange = {},
                readOnly = true,
                enabled = false,
                label = { Text("Producto") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Text(
                text = if (item.unlimited) "Ilimitado (se configura en el panel)" else "Cantidad: ${item.quantity}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs)) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
    ) {
        // Product dropdown picker
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
            modifier = Modifier.weight(1f),
        ) {
            OutlinedTextField(
                // D7: el que ya no está se ve con su nombre y en rojo, no como «Seleccionar...».
                value = selectedProduct?.name ?: item.nombre,
                onValueChange = {},
                readOnly = true,
                isError = noDisponible,
                label = { Text("Seleccionar...") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                modifier = Modifier
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
                singleLine = true,
            )
            AvoqadoExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                products.forEach { product ->
                    DropdownMenuItem(
                        text = { Text(product.name) },
                        onClick = {
                            onProductSelected(product.id)
                            expanded = false
                        },
                    )
                }
            }
        }

        // Quantity prefix label
        Text(
            text = "x",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xs),
        )

        // Quantity field
        OutlinedTextField(
            value = item.quantity,
            onValueChange = onQuantityChanged,
            modifier = Modifier.width(60.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )

        // Delete button
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Eliminar",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (noDisponible) {
        Text(
            text = AVISO_RENGLON_NO_DISPONIBLE,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    }
}
