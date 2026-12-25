package com.avoqado.pos.articles.presentation.coupons

import com.avoqado.pos.designsystem.components.AvoqadoExposedDropdownMenu
import androidx.compose.foundation.layout.Arrangement
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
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
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import com.avoqado.pos.articles.data.model.AdminCoupon
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.avisoDeSelectorVacio
import com.avoqado.pos.articles.presentation.selectorDisponible
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success

/**
 * Al editar, un límite vacío se manda como `null` y quita el límite. Por eso sólo se acepta un cambio de puros dígitos y
 * un largo que cabe en un Int; cualquier otro se ignora y el campo se queda como estaba. Si se limpiara el texto, pegar
 * «abc» encima del límite dejaría el campo vacío y lo borraría sin que nadie lo pidiera. Sólo borrar lo deja vacío.
 */
internal fun soloDigitosDeLimite(texto: String, anterior: String): String =
    if (texto.length <= 9 && texto.all(Char::isDigit)) texto else anterior

/**
 * hz:5fad4f26:D7 (Codex r2): ¿se puede «Crear/Guardar» el cupón? Uno NUEVO necesita elegir su descuento de la lista: sin poder
 * verla (permiso o un «no» del servidor), no, aunque quede un id en el formulario. Al editar el descuento no se cambia. PURA.
 */
internal fun cuponSePuedeGuardar(codigo: String, discountId: String, guardando: Boolean, editando: Boolean, puedeLeerDescuentos: Boolean): Boolean =
    codigo.isNotBlank() && discountId.isNotBlank() && !guardando && (editando || puedeLeerDescuentos)

/** hz:5fad4f26:D7: lo que dice el selector de descuento del cupón a quien no puede ver los descuentos. PURA. */
internal fun avisoCuponSinDescuentos(editando: Boolean): String =
    if (editando) {
        "Tu puesto no puede ver los descuentos: este cupón conserva el que ya tiene."
    } else {
        "Tu puesto no puede ver los descuentos: no puedes elegir a cuál aplica el cupón."
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CouponFormSheet(
    coupon: AdminCoupon?,
    viewModel: ArticlesViewModel,
    onDismiss: () -> Unit,
) {
    val isSaving by viewModel.isSaving.collectAsState()
    val discounts by viewModel.discounts.collectAsState()
    // hz:5fad4f26:D7: sin `discounts:read` el selector no tiene lista: se dice por qué. También si el servidor ya la negó
    // aunque el permiso guardado en el POS diga que sí (Codex r1).
    val permisoDeDescuentos = remember { viewModel.puedeLeerDescuentos }
    val negadas by viewModel.listasNegadas.collectAsState()
    val lecturas by viewModel.lecturas.collectAsState()
    val puedeLeerDescuentos = selectorDisponible(permisoDeDescuentos, negadas, ArticleSection.DISCOUNTS)

    var code by remember { mutableStateOf(coupon?.code ?: "") }
    var saveError by remember { mutableStateOf<String?>(null) }
    var selectedDiscountId by remember { mutableStateOf(coupon?.discountId ?: "") }
    var maxUses by remember { mutableStateOf(coupon?.maxUses?.toString() ?: "") }
    var maxUsesPerCustomer by remember { mutableStateOf(coupon?.maxUsesPerCustomer?.toString() ?: "") }
    var active by remember { mutableStateOf(coupon?.active ?: true) }

    var discountMenuExpanded by remember { mutableStateOf(false) }

    val isEditing = coupon != null

    val selectedDiscount = remember(discounts, selectedDiscountId) {
        // hz:9520ac8a:D4 · B (Codex B r1 #5): el descuento de un cupón que ya existe viaja con él. El premio de referidos ya no está en la
        // lista (para no crearle cupones nuevos), y sin esto el editor de su cupón salía con «Descuento» en blanco.
        discounts.firstOrNull { it.id == selectedDiscountId } ?: coupon?.discount?.takeIf { it.id == selectedDiscountId }
    }

    // D7 (Codex r2): si llega el «no» de los descuentos con la hoja abierta, un cupón NUEVO no se queda con el id que había
    // elegido de una lista que ya no se ve: se limpia, el selector se cierra y «Crear» se apaga ([cuponSePuedeGuardar]).
    val selectorAbierto = !isEditing && puedeLeerDescuentos
    LaunchedEffect(puedeLeerDescuentos) {
        if (!puedeLeerDescuentos && !isEditing) {
            selectedDiscountId = ""
            discountMenuExpanded = false
        }
    }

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
        title = if (isEditing) "Editar cupón" else "Nuevo cupón",
        onDismiss = onDismiss,
        enviando = isSaving,
        primaryActionText = if (isEditing) "Guardar" else "Crear",
        onPrimaryAction = {
            val handle: (Boolean) -> Unit = { ok ->
                if (ok) onDismiss() else saveError = viewModel.errorMessage.value ?: "No se pudo guardar. Intenta de nuevo."
            }
            if (isEditing) {
                viewModel.updateCoupon(
                    couponId = coupon!!.id,
                    code = code,
                    discountId = selectedDiscountId,
                    maxUses = maxUses.toIntOrNull(),
                    maxUsesPerCustomer = maxUsesPerCustomer.toIntOrNull(),
                    active = active,
                    onResult = handle,
                )
            } else {
                viewModel.createCoupon(
                    code = code,
                    discountId = selectedDiscountId,
                    maxUses = maxUses.toIntOrNull(),
                    maxUsesPerCustomer = maxUsesPerCustomer.toIntOrNull(),
                    active = active,
                    onResult = handle,
                )
            }
        },
        primaryActionEnabled = cuponSePuedeGuardar(code, selectedDiscountId, isSaving, isEditing, puedeLeerDescuentos),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            // MARK: - CODIGO section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "CÓDIGO",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = code,
                    // hz:9520ac8a:D5: sin `uppercase()` aquí (se come letras). El teclado escribe en mayúsculas y se envía así.
                    onValueChange = { code = it },
                    label = { Text("Código") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                    ),
                    isError = code.isBlank(),
                )
                Text(
                    text = "3-30 caracteres, letras y números",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // MARK: - DESCUENTO ASOCIADO section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "DESCUENTO ASOCIADO",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ExposedDropdownMenuBox(
                    expanded = discountMenuExpanded,
                    onExpandedChange = { discountMenuExpanded = it && selectorAbierto },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // Al editar el descuento se ve pero no se cambia: el SERVIDOR no lo actualiza (igual que el panel web).
                    OutlinedTextField(
                        value = selectedDiscount?.let { "${it.name} (${it.formattedValue})" } ?: "",
                        onValueChange = {},
                        readOnly = true,
                        enabled = selectorAbierto,
                        label = { Text("Descuento") },
                        trailingIcon = if (!selectorAbierto) null else {
                            { ExposedDropdownMenuDefaults.TrailingIcon(expanded = discountMenuExpanded) }
                        },
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = selectorAbierto)
                            .fillMaxWidth(),
                        isError = selectedDiscountId.isBlank(),
                    )
                    AvoqadoExposedDropdownMenu(
                        expanded = discountMenuExpanded,
                        onDismissRequest = { discountMenuExpanded = false },
                    ) {
                        discounts.forEach { discount ->
                            DropdownMenuItem(
                                text = { Text("${discount.name} (${discount.formattedValue})") },
                                onClick = {
                                    selectedDiscountId = discount.id
                                    discountMenuExpanded = false
                                },
                            )
                        }
                    }
                }
                if (isEditing) {
                    Text(
                        text = "El descuento de un cupón no se cambia. Para usar otro, crea un cupón nuevo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!puedeLeerDescuentos) {
                    Text(
                        text = avisoCuponSinDescuentos(isEditing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (!isEditing && discounts.isEmpty()) {
                    // hz:00e03653:D16: el selector abría vacío y «Crear» quedaba apagado sin decir por qué.
                    avisoDeSelectorVacio(
                        ArticleSection.DISCOUNTS,
                        lecturas[ArticleSection.DISCOUNTS],
                        viewModel.puede(AccionDeArticulos.CREAR_DESCUENTO),
                    )?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // MARK: - LIMITES DE USO section
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(
                    text = "LÍMITES DE USO",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = maxUses,
                    onValueChange = { maxUses = soloDigitosDeLimite(it, maxUses) },
                    label = { Text("Usos totales") },
                    placeholder = { Text("Ilimitado") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = maxUsesPerCustomer,
                    onValueChange = { maxUsesPerCustomer = soloDigitosDeLimite(it, maxUsesPerCustomer) },
                    label = { Text("Usos por cliente") },
                    placeholder = { Text("Ilimitado") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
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
