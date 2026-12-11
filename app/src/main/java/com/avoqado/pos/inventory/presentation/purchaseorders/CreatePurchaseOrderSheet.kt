package com.avoqado.pos.inventory.presentation.purchaseorders

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.runtime.LaunchedEffect
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.avoqado.pos.designsystem.components.DateVisualTransformation
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.inventory.data.ArticuloYaPedido
import com.avoqado.pos.inventory.data.NuevaOrdenDeCompra
import com.avoqado.pos.inventory.data.RenglonNuevo
import com.avoqado.pos.inventory.data.lineasDeYaPedido
import com.avoqado.pos.inventory.data.model.unitSuffixOf
import com.avoqado.pos.inventory.data.yaPedidoSigueVigente
import com.avoqado.pos.inventory.data.model.Supplier
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// MARK: - Renglón de la hoja (estado local)

/** hz:99a60f18:D1: un renglón de la orden. Una sugerencia que llega tarde nunca pisa lo que la persona escribió. */
private data class RenglonDeLaHoja(
    val id: String,
    val nombre: String,
    val esInsumo: Boolean,
    val cantidad: String = "1",
    /** null mientras la persona no lo toque: se ve el sugerido vigente. */
    val costoTecleado: String? = null,
)

// MARK: - Date helpers

/** Convert epoch millis (UTC) coming from [rememberDatePickerState] into raw DDMMYYYY digits. */
private fun millisToDDMMYYYY(millis: Long): String {
    val sdf = SimpleDateFormat("ddMMyyyy", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return sdf.format(java.util.Date(millis))
}

/** Convert 8-digit raw DDMMYYYY into an ISO-8601 instant at midnight UTC, or null if invalid. */
private fun ddMMYYYYToIsoOrNull(raw: String): String? {
    if (raw.length != 8) return null
    return try {
        val input = SimpleDateFormat("ddMMyyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        val date = input.parse(raw) ?: return null
        val output = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        output.format(date)
    } catch (_: Exception) {
        null
    }
}

// MARK: - Create Purchase Order Sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreatePurchaseOrderSheet(
    viewModel: InventoryViewModel,
    onDismiss: () -> Unit,
    /** La orden ya existe: la lista sube para enseñarla (full-testing en la SAMSUNG: quedaba arriba, fuera de la vista). */
    onCreada: () -> Unit = {},
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val stockItems by viewModel.stockItems.collectAsState()
    val insumos by viewModel.countableRawMaterials.collectAsState()
    val suppliers by viewModel.suppliers.collectAsState()
    val sugerencias by viewModel.sugerencias.collectAsState()
    val calculando by viewModel.calculandoSugerencias.collectAsState()
    val sugerenciasFallaron by viewModel.sugerenciasFallaron.collectAsState()
    val hayReintento by viewModel.hayReintento.collectAsState()
    val avisoDeAlta by viewModel.avisoDeAlta.collectAsState()
    var selectedSupplier by remember { mutableStateOf<Supplier?>(null) }
    val invSheetError by viewModel.errorMessage.collectAsState()
    LaunchedEffect(Unit) {
        viewModel.clearErrorMessage()
        viewModel.abrirHoja()
    }
    // Raw digit-only date string (DDMMYYYY), formatted visually via DateVisualTransformation
    var expectedDate by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var selectedItems by remember { mutableStateOf(listOf<RenglonDeLaHoja>()) }
    // Mientras una orden está en duda, la captura no se edita: «Reintentar» manda exactamente lo que se mandó (no otra orden).
    val editable = !hayReintento && !isSaving
    val idsDeLaHoja = selectedItems.map { it.id }
    LaunchedEffect(selectedSupplier?.id, idsDeLaHoja) { viewModel.costosSugeridos(selectedSupplier?.id, idsDeLaHoja) }
    // Lo que se manda de cada renglón, o por qué todavía no se puede (null = listo).
    fun costoDe(r: RenglonDeLaHoja): String = costoVisible(r.costoTecleado, sugerencias[r.id]?.costo)
    fun faltaEn(r: RenglonDeLaHoja): String? =
        if (calculando || sugerenciasFallaron) null else faltaDelRenglon(r.cantidad, costoDe(r), r.esInsumo, sugerencias[r.id])
    val listos = selectedItems.isNotEmpty() && !calculando && !sugerenciasFallaron &&
        selectedItems.all { sugerencias[it.id] != null && faltaEn(it) == null }
    val estimado = estimar(
        selectedItems.mapNotNull { r ->
            val cantidad = leerCantidad(r.cantidad) ?: return@mapNotNull null
            val costo = leerCosto(costoDe(r), if (r.esInsumo) 8 else 2) ?: return@mapNotNull null
            val iva = sugerencias[r.id]?.ivaCompra ?: return@mapNotNull null
            Triple(cantidad.toDouble(), costo, iva)
        },
    )
    var showProductPicker by remember { mutableStateOf(false) }
    var showSupplierPicker by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    // hz:77bc0e80:D54 — «Ya pedido»: se pregunta al servidor al cambiar los artículos y al volver a la app; no se relee solo con
    // la hoja abierta (dirección B, founder 9-dic: sin consultas de fondo). Sólo avisa; si la consulta falla, no hay red o tarda
    // más de 10 s, no se enseña nada (tampoco un aviso de antes).
    val idsDeLaOrden = selectedItems.map { it.id }.sorted()
    var vueltasALaApp by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        vueltasALaApp++
        onPauseOrDispose { }
    }
    val leidoEnMs = remember { longArrayOf(0L) }
    val yaPedido by produceState(emptyMap<String, ArticuloYaPedido>(), idsDeLaOrden, vueltasALaApp) {
        // Un aviso viejo no se queda a la vista mientras llega el nuevo (Codex r4 #2).
        if (!yaPedidoSigueVigente(leidoEnMs[0], SystemClock.elapsedRealtime())) value = emptyMap()
        value = withTimeoutOrNull(10_000) { viewModel.yaPedidoDe(idsDeLaOrden) } ?: emptyMap()
        leidoEnMs[0] = SystemClock.elapsedRealtime()
    }

    if (invSheetError != null) {
        AvoqadoDialog(
            title = "No se pudo completar",
            description = invSheetError ?: "",
            onDismiss = { viewModel.clearErrorMessage() },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { viewModel.clearErrorMessage() })
            },
            content = {},
        )
    }

    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = "Nueva orden de compra",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            // Supplier (clickable selector — opens SupplierPickerSheet)
            Text(
                text = "Proveedor",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    )
                    .clickable(enabled = editable) { showSupplierPicker = true }
                    .padding(horizontal = AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = selectedSupplier?.name ?: "Selecciona un proveedor",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (selectedSupplier != null) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Expected date — digit-only input, slash formatting via VisualTransformation,
            // trailing calendar icon opens a Material3 DatePickerDialog as an alternative.
            Text(
                text = "Fecha esperada de entrega",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            OutlinedTextField(
                value = expectedDate,
                onValueChange = { raw ->
                    expectedDate = raw.filter { it.isDigit() }.take(8)
                },
                placeholder = { Text("DD/MM/AAAA") },
                singleLine = true,
                visualTransformation = DateVisualTransformation,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                trailingIcon = {
                    IconButton(onClick = { showDatePicker = true }) {
                        Icon(
                            imageVector = Icons.Default.CalendarMonth,
                            contentDescription = "Abrir calendario",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                ),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Items section
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Artículos",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "+ Agregar artículo",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = editable) { showProductPicker = true },
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Display selected items
            if (selectedItems.isEmpty()) {
                Text(
                    text = "Agrega al menos un artículo para crear la orden",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                selectedItems.forEachIndexed { index, item ->
                    val sugerencia = sugerencias[item.id]
                    val unidad = sugerencia?.unidad ?: (stockItems + insumos).firstOrNull { it.id == item.id }?.unit
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.xs)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = item.nombre,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { selectedItems = selectedItems.filterIndexed { i, _ -> i != index } },
                                enabled = editable,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Quitar ${item.nombre}",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        yaPedido[item.id]?.let { pedido ->
                            lineasDeYaPedido(pedido).forEach { linea ->
                                Text(
                                    text = linea,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = item.cantidad,
                                onValueChange = { texto ->
                                    selectedItems = selectedItems.toMutableList().also {
                                        it[index] = item.copy(cantidad = texto)
                                    }
                                },
                                enabled = editable,
                                label = { Text("Cantidad") },
                                suffix = unidad?.let { u -> { Text(unitSuffixOf(u).trim()) } },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f).testTag("cantidad-${item.id}"),
                                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                            )
                            OutlinedTextField(
                                value = costoDe(item),
                                onValueChange = { texto ->
                                    selectedItems = selectedItems.toMutableList().also {
                                        it[index] = item.copy(costoTecleado = texto)
                                    }
                                },
                                enabled = editable,
                                label = { Text("Costo") },
                                prefix = { Text("$") },
                                placeholder = { Text(if (calculando) "…" else "0.00") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f).testTag("costo-${item.id}"),
                                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                            )
                        }
                        faltaEn(item)?.let { falta ->
                            Text(
                                text = falta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = AvoqadoTheme.spacing.xxs),
                            )
                        }
                    }
                    if (index < selectedItems.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                when {
                    calculando -> Text(
                        text = "Calculando IVA…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    sugerenciasFallaron -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Sin conexión: no pudimos calcular el IVA. Toca «Reintentar»",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.costosSugeridos(selectedSupplier?.id, idsDeLaHoja) }) {
                            Text("Reintentar")
                        }
                    }
                    else -> Column(modifier = Modifier.fillMaxWidth()) {
                        LineaDeTotal("Subtotal", estimado.subtotal)
                        LineaDeTotal("IVA estimado", estimado.iva)
                        LineaDeTotal("Total estimado", estimado.total, fuerte = true)
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Notes
            Text(
                text = "Notas (opcional)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                enabled = editable,
                placeholder = { Text("Notas adicionales...") },
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                ),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            avisoDeAlta?.let { aviso ->
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(AvoqadoTheme.spacing.md),
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            }

            // «Crear orden» sólo con proveedor y cada renglón con cantidad, costo e IVA vigentes. En duda, «Reintentar» manda la misma.
            PrimaryButton(
                text = when {
                    isSaving -> "Creando..."
                    hayReintento -> "Reintentar"
                    else -> "Crear orden"
                },
                onClick = {
                    if (hayReintento) {
                        viewModel.reintentarOrden { onCreada(); onDismiss() }
                        return@PrimaryButton
                    }
                    val supplier = selectedSupplier ?: return@PrimaryButton
                    val renglones = selectedItems.map { r ->
                        val sugerencia = sugerencias.getValue(r.id)
                        RenglonNuevo(
                            productId = r.id.takeUnless { r.esInsumo },
                            rawMaterialId = r.id.takeIf { r.esInsumo },
                            quantity = leerCantidad(r.cantidad)!!,
                            unitCost = leerCosto(costoDe(r), if (r.esInsumo) 8 else 2)!!,
                            unit = sugerencia.unidad ?: "PIECE",
                            ivaCompra = sugerencia.ivaCompra,
                        )
                    }
                    viewModel.crearOrdenDeCompra(
                        NuevaOrdenDeCompra(
                            operationId = java.util.UUID.randomUUID().toString(),
                            supplierId = supplier.id,
                            orderDate = java.time.Instant.now().toString(),
                            expectedDeliveryDate = ddMMYYYYToIsoOrNull(expectedDate),
                            notes = notes.ifBlank { null },
                            items = renglones,
                        ),
                        proveedorNombre = supplier.name,
                    ) { onCreada(); onDismiss() }
                },
                enabled = !isSaving && (hayReintento || (selectedSupplier != null && listos)),
                modifier = Modifier.testTag("crear-orden"),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }

    // MARK: - Product picker sheet
    if (showProductPicker) {
        val alreadySelectedIds = selectedItems.map { it.id }.toSet()
        val idsDeInsumos = insumos.map { it.id }.toSet()
        // Productos con existencia propia (los de receta no se compran) más los insumos.
        val availableProducts = (stockItems.filter { it.isCountable && it.id !in idsDeInsumos } + insumos)
            .filter { it.id !in alreadySelectedIds }
        ProductPickerSheet(
            products = availableProducts,
            onProductSelected = { stock ->
                selectedItems = selectedItems + RenglonDeLaHoja(
                    id = stock.id,
                    nombre = stock.name,
                    esInsumo = stock.id in idsDeInsumos,
                )
            },
            onDismiss = { showProductPicker = false },
        )
    }

    // MARK: - Supplier picker sheet
    if (showSupplierPicker) {
        SupplierPickerSheet(
            suppliers = suppliers,
            onSupplierSelected = { selectedSupplier = it },
            onDismiss = { showSupplierPicker = false },
        )
    }

    // MARK: - Date picker dialog
    if (showDatePicker) {
        val datePickerState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            expectedDate = millisToDDMMYYYY(millis)
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("Aceptar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("Cancelar")
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }
}

@Composable
private fun LineaDeTotal(etiqueta: String, monto: Double, fuerte: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = etiqueta,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (fuerte) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = formatMoney(monto),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (fuerte) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
