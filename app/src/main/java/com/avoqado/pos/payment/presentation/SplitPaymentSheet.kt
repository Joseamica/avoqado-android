package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.presentation.cart.LineaDelAutomatico
import com.avoqado.pos.pos.presentation.cart.precioSobreSuRebaja
import com.avoqado.pos.core.util.aCentavos

// MARK: - Split Payment Types

enum class SplitType(val label: String) {
    FULL_PAYMENT("Pago completo"),
    BY_PRODUCT("Por producto"),
    EQUAL_PARTS("Partes iguales"),
    CUSTOM_AMOUNT("Monto personalizado"),
}

data class SplitConfig(
    val type: SplitType = SplitType.FULL_PAYMENT,
    val selectedItemIds: List<String> = emptyList(),
    val numberOfParts: Int = 2,
    val customAmountCents: Int = 0,
)

// MARK: - Split Payment Sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SplitPaymentSheet(
    totalCents: Int,
    items: List<CartItem>,
    allowByProduct: Boolean = true,
    /** D10: «Por producto» se ve pero en gris, con esta razón (null = se puede). Apagado se ve y se explica. */
    porProductoApagado: String? = null,
    /** hz:14c40593:D4 (H46): en Mesas «Por producto» es separar la cuenta, y eso es de su hoja. null = se elige aquí, de [items] (Cobrar). */
    onPorProducto: (() -> Unit)? = null,
    /** hz:08ce1314:D1: ya se cobró una de «Partes iguales» y faltan estas personas: la hoja abre ahí. null = cuenta sin empezar a dividir. */
    personasQueFaltan: Int? = null,
    /** hz:14c40593:D13: propina ya elegida para toda la cuenta y sin cobrar. Al dividir se quita (cada persona pone la suya), y aquí se dice. */
    propinaQueSeQuitaCents: Int = 0,
    onDismiss: () -> Unit,
    onConfirm: (SplitConfig) -> Unit,
) {
    var selectedOption by rememberSaveable { mutableStateOf(personasQueFaltan?.let { SplitType.EQUAL_PARTS }) }

    AvoqadoModalBottomSheet(
        conXPropia = true,
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.xl),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Dividir cuenta",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (propinaQueSeQuitaCents > 0) {
                Text(
                    text = "Al dividir se quita la propina de ${formatMoneyFromCents(propinaQueSeQuitaCents)} que ya estaba elegida.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm),
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // Sólo lo que sobra: con muchos productos, la pantalla baja o la letra grande se desplaza lo de arriba, y el botón nunca se queda
            // sin alto (hz:2d85d6fc:D2).
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .then(if (selectedOption == null) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            ) {
            if (selectedOption == null) {
                // Option selection
                if (allowByProduct) {
                    SplitOptionRow(
                        title = "Por producto",
                        description = porProductoApagado ?: "Selecciona los productos para este pago",
                        enabled = porProductoApagado == null,
                        onClick = onPorProducto ?: { selectedOption = SplitType.BY_PRODUCT },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                SplitOptionRow(
                    title = "Partes iguales",
                    description = "Divide el total entre varias personas",
                    onClick = { selectedOption = SplitType.EQUAL_PARTS },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SplitOptionRow(
                    title = "Monto personalizado",
                    description = "Ingresa el monto a cobrar",
                    onClick = { selectedOption = SplitType.CUSTOM_AMOUNT },
                )
            } else {
                when (selectedOption) {
                    SplitType.BY_PRODUCT -> ByProductContent(
                        items = items,
                        onBack = { selectedOption = null },
                        onConfirm = { selectedIds ->
                            onConfirm(
                                SplitConfig(
                                    type = SplitType.BY_PRODUCT,
                                    selectedItemIds = selectedIds,
                                ),
                            )
                        },
                    )
                    SplitType.EQUAL_PARTS -> EqualPartsContent(
                        totalCents = totalCents,
                        personasQueFaltan = personasQueFaltan,
                        onBack = { selectedOption = null },
                        onConfirm = { parts ->
                            onConfirm(
                                SplitConfig(
                                    // También la última: la misma pantalla que las demás, con su importe puesto («Pagar» abre en $0.00).
                                    type = SplitType.EQUAL_PARTS,
                                    numberOfParts = parts,
                                ),
                            )
                        },
                    )
                    SplitType.CUSTOM_AMOUNT -> CustomAmountContent(
                        totalCents = totalCents,
                        onBack = { selectedOption = null },
                        onConfirm = { amountCents ->
                            onConfirm(
                                SplitConfig(
                                    type = SplitType.CUSTOM_AMOUNT,
                                    customAmountCents = amountCents,
                                ),
                            )
                        },
                    )
                    else -> { /* FULL_PAYMENT not shown here */ }
                }
            }
            } // fin de lo que toma lo que sobra

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

// MARK: - Option Row

@Composable
private fun SplitOptionRow(
    title: String,
    description: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f)
            .padding(vertical = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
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

// MARK: - By Product Content

@Composable
private fun ByProductContent(
    items: List<CartItem>,
    onBack: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val selectedIds = remember { mutableStateListOf<String>() }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Selecciona productos",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Atrás",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onBack),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        Column(
            modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
        ) {
            items.forEach { item ->
                val isSelected = item.id in selectedIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            // D4 (27-oct): una pieza de un combo marca/desmarca TODO su combo: se cobra completo o nada
                            // (el carrito quita el combo entero; una pieza suelta dejaba dinero sin renglón).
                            val grupo = item.promotionInstanceId
                                ?.let { combo -> items.filter { it.promotionInstanceId == combo }.map { it.id } }
                                ?: listOf(item.id)
                            if (isSelected) selectedIds.removeAll(grupo) else grupo.filterNot { it in selectedIds }.forEach { selectedIds.add(it) }
                        }
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (isSelected) Icons.Filled.CheckBox
                        else Icons.Filled.CheckBoxOutlineBlank,
                        contentDescription = null,
                        tint = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${item.name} x${item.quantity}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        item.modifiersSummaryEnCaja?.let {
                            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        LineaDelAutomatico(item)
                    }
                    Text(
                        text = formatMoney(item.precioSobreSuRebaja / 100.0),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Button(
            onClick = { onConfirm(selectedIds.toList()) },
            enabled = selectedIds.isNotEmpty(),
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onSurface,
                contentColor = MaterialTheme.colorScheme.surface,
                disabledContainerColor = MaterialTheme.colorScheme.outlineVariant,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Text(
                text = "Confirmar selección",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

// MARK: - Equal Parts Content

@Composable
private fun EqualPartsContent(
    totalCents: Int,
    personasQueFaltan: Int?,
    onBack: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var parts by rememberSaveable { mutableIntStateOf(personasQueFaltan ?: 2) }
    // A media división puede faltar una sola persona: paga todo lo que queda.
    val minimo = if (personasQueFaltan == null) 2 else 1
    val perPersonCents = (totalCents + parts - 1) / parts

    Column {
        Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Partes iguales",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Atrás",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onBack),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Total display
        Text(
            text = "${if (personasQueFaltan == null) "Total" else "Por pagar"}: ${formatMoney(totalCents / 100.0)}",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // People counter
        Text(
            text = if (personasQueFaltan == null) "Número de personas" else "Faltan por pagar",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { if (parts > minimo) parts-- },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Remove,
                    contentDescription = "Menos",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }

            Text(
                text = "$parts",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xxxl),
            )

            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { if (parts < 10) parts++ },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Add,
                    contentDescription = "Mas",
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Per-person amount
        Text(
            text = "Monto por persona",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = formatMoney(perPersonCents / 100.0),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        } // fin de lo que se desplaza

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Button(
            onClick = { onConfirm(parts) },
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onSurface,
                contentColor = MaterialTheme.colorScheme.surface,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Text(
                text = if (parts == 1) "Cobrar lo que falta" else "Dividir en $parts partes",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

// MARK: - Custom Amount Content

@Composable
private fun CustomAmountContent(
    totalCents: Int,
    onBack: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var amountText by remember { mutableStateOf("") }
    val amountCents = (amountText.toDoubleOrNull() ?: 0.0).aCentavos()
    val isValid = amountCents > 0 && amountCents <= totalCents

    Column {
        Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Monto personalizado",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Atrás",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onBack),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = "Total de la cuenta: ${formatMoney(totalCents / 100.0)}",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        OutlinedTextField(
            value = amountText,
            onValueChange = { newValue ->
                if (newValue.isEmpty() || newValue.matches(Regex("^\\d*\\.?\\d{0,2}$"))) {
                    amountText = newValue
                }
            },
            label = { Text("Monto a cobrar") },
            prefix = {
                Text(
                    text = "$ ",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.onSurface,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        )

        if (amountCents > totalCents) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = "El monto no puede superar el total",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        } // fin de lo que se desplaza

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Button(
            onClick = { onConfirm(amountCents) },
            enabled = isValid,
            shape = RoundedCornerShape(50),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onSurface,
                contentColor = MaterialTheme.colorScheme.surface,
                disabledContainerColor = MaterialTheme.colorScheme.outlineVariant,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Text(
                text = "Cobrar ${formatMoney(amountCents / 100.0)}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
