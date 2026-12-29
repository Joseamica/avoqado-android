package com.avoqado.pos.referrals.presentation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.designsystem.components.TierBadge
import com.avoqado.pos.designsystem.components.textoDelCandado
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.referrals.domain.model.ValidationResult
import kotlinx.coroutines.flow.collectLatest

/**
 * UI states the section can be in. Kept separate from [ValidationResult] so
 * the section can also surface in-flight + idle states without expanding
 * the domain enum.
 */
sealed class ReferralCaptureUiState {
    data object Idle : ReferralCaptureUiState()
    data object Validating : ReferralCaptureUiState()
    data class Valid(val referrerName: String, val discountPercent: Int) : ReferralCaptureUiState()
    data class Invalid(val reason: ValidationResult.Reason) : ReferralCaptureUiState()
}

/**
 * "¿Te recomendó alguien?" referral capture section, embedded in the cart
 * panel of the checkout flow.
 *
 * **States:**
 * - [ReferralCaptureUiState.Idle] — empty input + "Validar" button (disabled
 *   until a code is typed).
 * - [ReferralCaptureUiState.Validating] — spinner overlay on the button.
 * - [ReferralCaptureUiState.Valid] — green confirmation + "Quitar" CTA.
 * - [ReferralCaptureUiState.Invalid] — red copy + reason + "Intentar otro código".
 *
 * Stateless composable — all data flows down via [code] + [uiState], all
 * actions bubble up via the lambdas. Hosted by [CartPanelView] (Plan 5B
 * integration point).
 *
 * @param customerSelected required for validation. When false, the section
 *   shows a hint to pick a customer first and disables the input.
 * @param planAllowsReferrals plan gate (REFERRAL_PROGRAM, Pro). When false the
 *   section stays visible as a compact teaser with the tier badge instead of
 *   the capture input (visible-teaser pattern; defaults to true = fail-open).
 */
@Composable
fun ReferralCaptureSection(
    code: String,
    uiState: ReferralCaptureUiState,
    customerSelected: Boolean,
    onCodeChange: (String) -> Unit,
    onValidate: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    planAllowsReferrals: Boolean = true,
    planLabel: String = "Pro",
    planTier: PlanTier? = null,
    /** hz:f0195707:D2: false si la cuenta no trae ese descuento (otro lo reemplazó, o hay vales): no se dice que se aplicó. */
    descuentoEnLaCuenta: Boolean = true,
    /** hz:6944c202:D2: true mientras el campo del código tiene el cursor. */
    onEscribiendo: (Boolean) -> Unit = {},
) {
    val keyboard = LocalSoftwareKeyboardController.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        // Header — gift icon + label (+ tier badge when plan-gated)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.CardGiftcard,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
            Text(
                text = "¿Te recomendó alguien?",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!planAllowsReferrals) {
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                TierBadge(tierLabel = planLabel, tier = planTier)
            }
        }

        // Plan gate (Pro): compact teaser instead of the capture input —
        // the surface is small, so a full-screen gate would be overkill.
        if (!planAllowsReferrals) {
            Text(
                text = textoDelCandado(planLabel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        if (!customerSelected) {
            Text(
                text = "Selecciona un cliente primero para usar un código de referido.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        when (val state = uiState) {
            ReferralCaptureUiState.Idle,
            ReferralCaptureUiState.Validating -> InputRow(
                code = code,
                onCodeChange = onCodeChange,
                onValidate = {
                    keyboard?.hide()
                    onValidate()
                },
                isValidating = state is ReferralCaptureUiState.Validating,
                onEscribiendo = onEscribiendo,
            )

            is ReferralCaptureUiState.Valid -> ValidBanner(
                referrerName = state.referrerName,
                discountPercent = state.discountPercent.takeIf { descuentoEnLaCuenta },
                onClear = onClear,
            )

            is ReferralCaptureUiState.Invalid -> InvalidBanner(
                reason = state.reason,
                onTryAgain = onClear,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InputRow(
    code: String,
    onCodeChange: (String) -> Unit,
    onValidate: () -> Unit,
    isValidating: Boolean,
    onEscribiendo: (Boolean) -> Unit,
) {
    // Al validar, el campo se va con el cursor puesto y no avisa que lo soltó.
    DisposableEffect(Unit) { onDispose { onEscribiendo(false) } }
    // El teclado sube en varios cuadros y el deslizamiento pierde al campo a medio camino: en cada alto se pide entero a la vista.
    val aLaVista = remember { BringIntoViewRequester() }
    val teclado = WindowInsets.ime
    val densidad = LocalDensity.current
    var conCursor by remember { mutableStateOf(false) }
    LaunchedEffect(conCursor) {
        if (conCursor) snapshotFlow { teclado.getBottom(densidad) }.collectLatest {
            withFrameNanos { } // El carrito ya con su alto nuevo.
            aLaVista.bringIntoView()
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        OutlinedTextField(
            value = code,
            // hz:9520ac8a:D5: sin `uppercase()` aquí (se come letras). El teclado escribe en mayúsculas y el repositorio las envía así.
            onValueChange = { raw -> onCodeChange(raw.take(64)) },
            placeholder = { Text("CÓDIGO") },
            singleLine = true,
            enabled = !isValidating,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
                keyboardType = KeyboardType.Text,
            ),
            keyboardActions = KeyboardActions(
                onDone = { if (code.isNotBlank()) onValidate() },
            ),
            textStyle = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            ),
            modifier = Modifier.weight(1f).bringIntoViewRequester(aLaVista).onFocusChanged {
                conCursor = it.isFocused
                onEscribiendo(it.isFocused)
            },
        )
        Button(
            onClick = onValidate,
            enabled = !isValidating && code.isNotBlank(),
            modifier = Modifier.height(52.dp),
        ) {
            if (isValidating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                )
            } else {
                Text("Validar")
            }
        }
    }
}

@Composable
private fun ValidBanner(
    referrerName: String,
    discountPercent: Int?,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
            .background(Color(0xFF22C55E).copy(alpha = 0.12f))
            .padding(AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = Color(0xFF15803D),
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Referido por $referrerName",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (discountPercent != null) {
                Text(
                    text = "Se aplicó $discountPercent% de descuento",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        OutlinedButton(
            onClick = onClear,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Text("Quitar")
        }
    }
}

@Composable
private fun InvalidBanner(
    reason: ValidationResult.Reason,
    onTryAgain: () -> Unit,
) {
    val errorColor = Color(0xFFDC2626)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
            .background(errorColor.copy(alpha = 0.08f))
            .padding(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                tint = errorColor,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = reasonHeadline(reason),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = errorColor,
                )
                Text(
                    text = reasonExplanation(reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedButton(onClick = onTryAgain, modifier = Modifier.fillMaxWidth()) {
            Text("Intentar otro código")
        }
    }
}

private fun reasonHeadline(reason: ValidationResult.Reason): String = when (reason) {
    ValidationResult.Reason.PROGRAM_INACTIVE -> "Programa inactivo"
    ValidationResult.Reason.CODE_NOT_FOUND -> "Código no encontrado"
    ValidationResult.Reason.SELF_REFERRAL -> "No puedes referirte a ti mismo"
    ValidationResult.Reason.EXISTING_CUSTOMER -> "Cliente recurrente"
    ValidationResult.Reason.UNKNOWN -> "No se pudo validar el código"
}

private fun reasonExplanation(reason: ValidationResult.Reason): String = when (reason) {
    ValidationResult.Reason.PROGRAM_INACTIVE -> "Esta sucursal no tiene el programa de referidos activo."
    ValidationResult.Reason.CODE_NOT_FOUND -> "No encontramos a quién pertenece este código."
    ValidationResult.Reason.SELF_REFERRAL -> "El código pertenece al mismo cliente seleccionado."
    ValidationResult.Reason.EXISTING_CUSTOMER -> "El código es para la primera compra de un cliente."
    ValidationResult.Reason.UNKNOWN -> "Intenta de nuevo o usa otro código."
}

// ──────────────────────────────────────────────────────────────────────────
// Previews
// ──────────────────────────────────────────────────────────────────────────

@Preview(name = "Referral - Idle", showBackground = true)
@Composable
private fun PreviewIdle() {
    Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
        ReferralCaptureSection(
            code = "",
            uiState = ReferralCaptureUiState.Idle,
            customerSelected = true,
            onCodeChange = {},
            onValidate = {},
            onClear = {},
        )
    }
}

@Preview(name = "Referral - Valid", showBackground = true)
@Composable
private fun PreviewValid() {
    Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
        ReferralCaptureSection(
            code = "ANA-2026",
            uiState = ReferralCaptureUiState.Valid(
                referrerName = "Ana López",
                discountPercent = 10,
            ),
            customerSelected = true,
            onCodeChange = {},
            onValidate = {},
            onClear = {},
        )
    }
}

@Preview(name = "Referral - Existing customer", showBackground = true)
@Composable
private fun PreviewExistingCustomer() {
    Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
        ReferralCaptureSection(
            code = "ANA-2026",
            uiState = ReferralCaptureUiState.Invalid(
                ValidationResult.Reason.EXISTING_CUSTOMER,
            ),
            customerSelected = true,
            onCodeChange = {},
            onValidate = {},
            onClear = {},
        )
    }
}

@Preview(name = "Referral - No customer", showBackground = true)
@Composable
private fun PreviewNoCustomer() {
    Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
        ReferralCaptureSection(
            code = "",
            uiState = ReferralCaptureUiState.Idle,
            customerSelected = false,
            onCodeChange = {},
            onValidate = {},
            onClear = {},
        )
    }
}
