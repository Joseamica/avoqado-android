package com.avoqado.pos.settings.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// MARK: - Change Mode Sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChangeModeSheet(
    posModeManager: PosModeManager,
    /** El candado del modo (`CambioDeModo.cambiar`, hz:66afeac5): nunca `switchMode` directo. */
    cambiarModo: suspend (PosMode) -> com.avoqado.pos.settings.domain.ResultadoDelCambio,
    onDismiss: () -> Unit,
    /** Reservas solo se ofrece si el venue tiene la feature activa (+plan). */
    reservationsAvailable: Boolean = false,
) {
    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ChangeModeContent(
            posModeManager = posModeManager,
            cambiarModo = cambiarModo,
            reservationsAvailable = reservationsAvailable,
            onListo = onDismiss,
        )
    }
}

/** El cuerpo de [ChangeModeSheet]: «¡Listo!» llama `onListo`. */
@Composable
fun ChangeModeContent(
    posModeManager: PosModeManager,
    /** El candado del modo (`CambioDeModo.cambiar`, hz:66afeac5): nunca `switchMode` directo. */
    cambiarModo: suspend (PosMode) -> com.avoqado.pos.settings.domain.ResultadoDelCambio,
    /** Reservas solo se ofrece si el venue tiene la feature activa (+plan). */
    reservationsAvailable: Boolean = false,
    onListo: () -> Unit,
    mostrarEncabezado: Boolean = true,
) {
    val currentMode by posModeManager.currentMode.collectAsState()
    val modes = PosMode.entries.filter { it != PosMode.RESERVATIONS || reservationsAvailable }
    // El giro del negocio no cambia mientras la hoja está abierta.
    val modoSugerido = remember { posModeManager.modoSugerido() }
    // Un cambio a la vez (el PIN puede tardar); el aviso se queda hasta el siguiente toque.
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var enCurso by remember { androidx.compose.runtime.mutableStateOf(false) } // no `Saveable`: al girar muere la tarea y quedaría trabado
    var aviso by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }

    com.avoqado.pos.designsystem.components.ImmersiveWindow()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AvoqadoTheme.spacing.lg),
    ) {
        if (mostrarEncabezado) {
            Text(
                text = "Modo de punto de venta",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
        }

        Text(
            text = "Elige el modo de operación para este dispositivo",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        aviso?.let {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("modo-aviso"),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

        modes.forEachIndexed { index, mode ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            ModeRow(
                mode = mode,
                isSelected = mode == currentMode,
                isSugerido = mode == modoSugerido,
                onClick = {
                    // El modo que ya está no hace nada: no debe tragarse el siguiente toque (Codex b2 #3).
                    if (!enCurso && mode != posModeManager.currentMode.value) {
                        enCurso = true
                        aviso = null
                        scope.launch {
                            try {
                                when (val r = cambiarModo(mode)) {
                                    is com.avoqado.pos.settings.domain.ResultadoDelCambio.Aviso -> aviso = r.texto
                                    // La navegación se recrea con el modo nuevo (pulso de 700 ms); mientras, otro toque no cambia otra vez (Codex b1 #3).
                                    com.avoqado.pos.settings.domain.ResultadoDelCambio.Cambiado -> kotlinx.coroutines.delay(1_000)
                                    com.avoqado.pos.settings.domain.ResultadoDelCambio.Cancelado -> Unit
                                }
                            } finally {
                                enCurso = false
                            }
                        }
                    }
                },
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        PrimaryButton(
            text = "¡Listo!",
            onClick = onListo,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
    }
}

// MARK: - Mode Row

/// Ícono por modo. Vive aquí (junto al selector) pero es `internal` porque el
/// menú Más pinta el modo actual con el MISMO ícono: duplicar el `when` era
/// garantía de que un día divergieran.
internal fun posModeIcon(mode: PosMode): ImageVector = when (mode) {
    PosMode.RETAIL -> Icons.Outlined.Storefront
    PosMode.RESTAURANT -> Icons.Outlined.Restaurant
    PosMode.RESERVATIONS -> Icons.Outlined.CalendarMonth
}

@Composable
private fun ModeRow(
    mode: PosMode,
    isSelected: Boolean,
    /** El giro del negocio apunta a este modo. Informa; no lo selecciona. */
    isSugerido: Boolean,
    onClick: () -> Unit,
) {
    val icon = posModeIcon(mode)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(AvoqadoTheme.dimensions.iconXLarge),
            tint = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = mode.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = mode.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isSugerido) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = "Sugerido para tu giro",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(
                            horizontal = AvoqadoTheme.spacing.sm,
                            vertical = AvoqadoTheme.spacing.xxs,
                        ),
                )
            }
            Text(
                text = "Activo en 1 dispositivo",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        RadioButton(
            selected = isSelected,
            onClick = onClick,
            colors = RadioButtonDefaults.colors(
                selectedColor = MaterialTheme.colorScheme.primary,
            ),
        )
    }
}
