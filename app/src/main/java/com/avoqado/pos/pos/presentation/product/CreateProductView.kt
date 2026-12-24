package com.avoqado.pos.pos.presentation.product

import com.avoqado.pos.pos.data.ProductoSinConfirmar
import android.util.Log
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.pos.data.CategoriasDelAlta
import com.avoqado.pos.pos.data.categoriaEsOpcional
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.articles.presentation.products.avisoDeImporte
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CreateProductRequest
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import kotlinx.coroutines.launch
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateProductView(
    productsRepository: ProductsRepository,
    initialName: String = "",
    initialSku: String? = null,
    initialGtin: String = "",
    productType: String = "FOOD_AND_BEV",
    /** Se vuelve a preguntar al guardar: el permiso pudo cambiar con el formulario abierto (Codex r1 de D4). */
    puedeCrear: () -> Boolean = { true },
    onProductCreated: (Product) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var createError by remember { mutableStateOf<String?>(null) }
    var price by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<ProductCategory?>(null) }
    var sku by remember { mutableStateOf(initialSku ?: generateRandomSku()) }
    // hz:310453f8:D14: si lo borran, va éste: sin SKU el SERVIDOR inventa otro y, pasados 10 min, repetir dejaba dos.
    val skuSiLoBorran = remember { generateRandomSku() }
    var gtin by remember { mutableStateOf(initialGtin) }
    var durationMinutes by remember { mutableStateOf(if (productType == "CLASS") "60" else "") }
    var maxParticipants by remember { mutableStateOf(if (productType == "CLASS") "10" else "") }
    var isSaving by remember { mutableStateOf(false) }
    var showCategoryPicker by remember { mutableStateOf(false) }
    var menuCategories by remember { mutableStateOf<List<ProductCategory>>(emptyList()) }
    // La categoría es opcional SÓLO cuando ya se supo que no hay lista que ofrecer (el negocio no tiene, o quien crea no
    // puede leerlas): mientras carga sigue siendo obligatoria, para no dar de alta en la categoría por omisión a quien
    // todavía iba a elegir una (Codex r1 de D4). El servidor acepta el alta sin categoría.
    var respuestaDeCategorias by remember { mutableStateOf<CategoriasDelAlta?>(null) }
    val categoriaOpcional = categoriaEsOpcional(respuestaDeCategorias)
    var cargandoCategorias by remember { mutableStateOf(false) }
    // Una consulta a la vez: dos toques de «reintentar» podían borrar con un fallo tardío la lista que ya llegó (Codex r3 de D4).
    val cargarCategorias: suspend () -> Unit = cargar@{
        if (cargandoCategorias) return@cargar
        cargandoCategorias = true
        try {
            val respuesta = productsRepository.fetchMenuCategories()
            menuCategories = (respuesta as? CategoriasDelAlta.Lista)?.categorias.orEmpty()
            respuestaDeCategorias = respuesta
        } finally {
            cargandoCategorias = false
        }
    }

    val coroutineScope = rememberCoroutineScope()
    val canSave = name.isNotBlank() &&
        price.isNotBlank() &&
        (selectedCategory != null || categoriaOpcional) &&
        (productType != "CLASS" || (durationMinutes.toIntOrNull() ?: 0) > 0) &&
        (productType != "CLASS" || (maxParticipants.toIntOrNull() ?: 0) > 0)

    // Guardando no sale: el alta llegaría sin pantalla que la agregue a la venta (hz:310453f8:D5).
    BackHandler { if (!isSaving) onDismiss() }
    // Y tampoco por las pestañas ni las franjas de arriba (hz:94a235df:D3).
    DisposableEffect(isSaving) {
        com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value = isSaving
        onDispose { com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value = false }
    }

    // Fetch menu categories on appear
    LaunchedEffect(Unit) {
        cargarCategorias()
    }

    if (createError != null) {
        AvoqadoDialog(
            title = if (createError == ProductoSinConfirmar.message) "No se pudo confirmar" else "No se pudo crear",
            description = createError ?: "",
            onDismiss = { createError = null },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { createError = null })
            },
            content = {},
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header: X close | spacer | "Guardar" button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(enabled = !isSaving, onClick = onDismiss),   // como «Atrás» (hz:310453f8:D11)
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        tint = LocalContentColor.current.copy(alpha = if (isSaving) 0.3f else 1f),
                        modifier = Modifier.size(18.dp),
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                Button(
                    onClick = {
                        if (!puedeCrear()) {
                            createError = AccionDeArticulos.CREAR_PRODUCTO.motivo
                            return@Button
                        }
                        avisoDeImporte("precio", price)?.let {
                            createError = it
                            return@Button
                        }
                        val priceDouble = price.toDoubleOrNull() ?: return@Button
                        isSaving = true
                        coroutineScope.launch {
                            val request = CreateProductRequest(
                                name = name,
                                price = priceDouble,
                                type = productType,
                                categoryId = selectedCategory?.id,
                                sku = sku.ifBlank { skuSiLoBorran },
                                gtin = gtin.ifBlank { null },
                                duration = durationMinutes.toIntOrNull(),
                                maxParticipants = maxParticipants.toIntOrNull(),
                            )
                            val result = productsRepository.createProduct(request)
                            result.fold(
                                onSuccess = { product ->
                                    Log.d("📦", "Product created: ${product.name}")
                                    onProductCreated(product)
                                },
                                onFailure = { error ->
                                    Log.e("📦", "Create failed: ${error.message}")
                                    isSaving = false
                                    createError = ServerErrorText.humanize(error, "No se pudo crear el producto. Intenta de nuevo.")
                                },
                            )
                        }
                    },
                    enabled = canSave && !isSaving,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        disabledContainerColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                    ),
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                    }
                    Text(
                        text = "Guardar",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            // Form
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AvoqadoTheme.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
            ) {
                Text(
                    text = if (productType == "CLASS") "Crear clase nueva" else "Crear producto nuevo",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )

                // Name (required)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre *") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                // Category picker (required)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            if (selectedCategory == null) MaterialTheme.colorScheme.outline
                            else MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(4.dp),
                        )
                        .clickable {
                            // Sin lista por un fallo, tocar vuelve a pedirla en vez de abrir un selector vacío.
                            if (respuestaDeCategorias == CategoriasDelAlta.Fallo) coroutineScope.launch { cargarCategorias() }
                            else showCategoryPicker = true
                        }
                        .padding(AvoqadoTheme.spacing.lg),
                ) {
                    if (selectedCategory != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        ) {
                            selectedCategory!!.color?.let { colorHex ->
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(parseHexColor(colorHex)),
                                )
                            }
                            Text(
                                text = selectedCategory!!.name,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    } else {
                        Text(
                            // Sin elegir, el SERVIDOR pone la primera categoría del negocio o crea «General» (Codex r3 de D4).
                            text = when {
                                cargandoCategorias -> "Cargando categorías…"
                                respuestaDeCategorias == CategoriasDelAlta.Negada ->
                                    "Categoría automática (tu puesto no puede elegirla)"
                                respuestaDeCategorias == CategoriasDelAlta.Fallo ->
                                    "No se pudieron cargar las categorías · toca para reintentar"
                                categoriaOpcional -> "Categoría automática (este negocio no tiene categorías)"
                                else -> "Categoría *"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Price (required)
                OutlinedTextField(
                    value = price,
                    onValueChange = { price = it },
                    label = { Text("Precio *") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    prefix = { Text("$") },
                )

                // GTIN + SKU side by side
                if (productType == "CLASS") {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = durationMinutes,
                            onValueChange = { durationMinutes = it.filter(Char::isDigit) },
                            label = { Text("Duración (min)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                        OutlinedTextField(
                            value = maxParticipants,
                            onValueChange = { maxParticipants = it.filter(Char::isDigit) },
                            label = { Text("Capacidad") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                } else {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = gtin,
                            onValueChange = { gtin = it },
                            label = { Text("GTIN") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                        OutlinedTextField(
                            value = sku,
                            onValueChange = { sku = it },
                            label = { Text("SKU") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
            }
        }

        // Category picker bottom sheet
        if (showCategoryPicker) {
            AvoqadoModalBottomSheet(
                onDismissRequest = { showCategoryPicker = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                com.avoqado.pos.designsystem.components.ImmersiveWindow()
                Column(
                    modifier = Modifier
                        // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                        // a su ventana, asi que el ajuste va en el contenido.
                        .imePadding()
                        .fillMaxWidth()
                        .padding(bottom = AvoqadoTheme.spacing.xxxl),
                ) {
                    Text(
                        text = "Seleccionar categoría",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(
                            horizontal = AvoqadoTheme.spacing.xl,
                            vertical = AvoqadoTheme.spacing.lg,
                        ),
                    )

                    if (menuCategories.isEmpty()) {
                        Text(
                            text = "No hay categorías disponibles",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(AvoqadoTheme.spacing.xl),
                        )
                    } else {
                        menuCategories.forEach { category ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedCategory = category
                                        showCategoryPicker = false
                                    }
                                    .padding(
                                        horizontal = AvoqadoTheme.spacing.xl,
                                        vertical = AvoqadoTheme.spacing.md,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                            ) {
                                // Color dot
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(
                                            category.color?.let { parseHexColor(it) }
                                                ?: MaterialTheme.colorScheme.surfaceVariant,
                                        ),
                                )
                                Text(
                                    text = category.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                            HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun generateRandomSku(): String {
    val letters = ('A'..'Z').toList()
    val digits = ('0'..'9').toList()
    val randomDigits = (1..5).map { digits.random() }.joinToString("")
    val randomLetters = (1..2).map { letters.random() }.joinToString("")
    return "$randomDigits$randomLetters"
}

private fun parseHexColor(hex: String): Color {
    return try {
        val cleaned = hex.removePrefix("#")
        Color(android.graphics.Color.parseColor("#$cleaned"))
    } catch (_: Exception) {
        Color.Gray
    }
}
