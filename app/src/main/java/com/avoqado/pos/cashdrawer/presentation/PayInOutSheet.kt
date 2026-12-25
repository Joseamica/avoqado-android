package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.material3.SheetState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PayInOutSheet(
    isPayIn: Boolean,
    onConfirm: (amountCents: Int, note: String?) -> Unit,
    onDismiss: () -> Unit,
    /** Retiro: se está registrando. El botón queda ocupado y la hoja no se cierra hasta tener la respuesta. */
    ocupado: Boolean = false,
    /** Retiro: por qué no se registró. Va dentro de la hoja, con lo escrito intacto. */
    error: String? = null,
    /** Retiro: al confirmar, un gerente teclea su PIN. */
    conPin: Boolean = false,
) {
    var amountText by rememberSaveable { mutableStateOf("") }
    var noteText by rememberSaveable { mutableStateOf("") }
    val ocupadoAhora by rememberUpdatedState(ocupado)

    val title = if (isPayIn) "Registrar entrada de efectivo" else "Registrar retiro de efectivo"
    val subtitle = when {
        isPayIn -> "Ingresa el monto y una nota opcional para la entrada de efectivo."
        conPin -> "Ingresa el monto y el concepto. Al confirmar, un gerente lo autoriza con su PIN."
        else -> "Ingresa el monto y el concepto del retiro de efectivo."
    }
    val montoValido = amountText.isNotBlank() && (amountText.toDoubleOrNull() ?: 0.0) > 0

    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        // Mientras se registra no se esconde (arrastrar o tocar fuera): un rechazo quedaría en una hoja oculta.
        sheetState = estadoDeHojaDeCaja { it != SheetValue.Hidden || !ocupadoAhora },
        // En Windows la X baja la hoja sin preguntar: mientras se registra, sin X.
        conXPropia = ocupado,
        // Atrás y Esc tampoco preguntaban y la dejaban invisible, tragándose los toques (hz:a5fa2439:D5). Igual que [OpenDrawerSheet].
        alAtras = onDismiss,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        val foco = LocalFocusManager.current // el de la ventana de la hoja, no el de la pantalla de atrás
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                // Al deslizarse, la rueda del mouse bajaría la hoja sin «soltarla»: mientras se registra no le llega, como en [CloseDrawerSheet].
                .then(if (ocupado) Modifier.nestedScroll(SobranteQueNoLlegaALaHoja) else Modifier)
                // En una tableta acostada el teclado deja ~290 dp: «Confirmar» se alcanza deslizando, como en «Cerrar caja».
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .padding(bottom = AvoqadoTheme.spacing.xxxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            OutlinedTextField(
                value = amountText,
                onValueChange = { newValue ->
                    if (newValue.isEmpty() || newValue.matches(Regex("^\\d*\\.?\\d{0,2}$"))) {
                        amountText = newValue
                    }
                },
                label = { Text("Monto ($)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                readOnly = ocupado,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            OutlinedTextField(
                value = noteText,
                onValueChange = { noteText = it },
                // En el retiro el concepto es obligatorio: sale en el comprobante que firman los dos.
                label = { Text(if (isPayIn) "Nota (opcional)" else "Concepto") },
                singleLine = true,
                readOnly = ocupado,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )

            error?.let {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            Button(
                onClick = {
                    val amount = amountText.toDoubleOrNull() ?: 0.0
                    val cents = (amount * 100).roundToInt() // P2 Codex: toInt() truncaba centavos
                    val note = noteText.ifBlank { null }
                    // Suelta el teclado: con el campo enfocado, al llegar un rechazo se volvía a abrir solo y tapaba el motivo.
                    foco.clearFocus()
                    onConfirm(cents, note)
                },
                enabled = montoValido && (isPayIn || noteText.isNotBlank()) && !ocupado,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(
                    text = if (ocupado) "Registrando…" else "Confirmar",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * El estado de una hoja de Caja, nuevo al girar (22-dic): la hoja que sobrevivía al giro podía quedar fuera de la
 * pantalla, invisible y comiéndose los toques (medido en la CPAD, con el teclado flotante). Lo tecleado no vive aquí.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun estadoDeHojaDeCaja(puedeCambiar: (SheetValue) -> Boolean = { true }): SheetState =
    key(LocalConfiguration.current.orientation) {
        rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = puedeCambiar)
    }
