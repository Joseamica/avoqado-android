package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.avoqado.pos.bloqueo.cuentaComoUso
import com.avoqado.pos.giftcards.presentation.SinDisparosDeLaPistola

/*
 * Los avisos, calendarios y menús de Material con el filtro de la pistola (hz:f28a005c:D9). Cada uno es otra ventana: sus teclas no pasan por
 * `MainActivity`, y un disparo aceptaba un pedido en línea o elegía el motivo de un reembolso. `TodaVentanaFiltraLaPistolaTest` no deja usar
 * los de Material directo. Y usarlos cuenta como usar la caja (hz:f240839f:D11), sin barrera: con ella, un aviso abierto y solo ya no dejaría
 * que se bloqueara.
 */

@Composable
fun AvoqadoAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) = AlertDialog(
    onDismissRequest = onDismissRequest,
    modifier = Modifier.cuentaComoUso().anilloDeFoco(),
    // Dentro del botón, que siempre existe: el filtro se engancha a la ventana en la que se pinta.
    confirmButton = { SinDisparosDeLaPistola(); confirmButton() },
    dismissButton = dismissButton,
    title = title,
    text = text,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AvoqadoDatePickerDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) = DatePickerDialog(
    onDismissRequest = onDismissRequest,
    modifier = Modifier.cuentaComoUso().anilloDeFoco(),
    confirmButton = { SinDisparosDeLaPistola(); confirmButton() },
    dismissButton = dismissButton,
    content = content,
)

/** Un menú es un `Popup`, sin `Dialog` al cual engancharse: el Enter se queda en la columna de sus renglones. */
@Composable
fun AvoqadoDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) = DropdownMenu(expanded, onDismissRequest, modifier.cuentaComoUso().anilloDeFoco().sinTeclasDeClic(!LocalEsEscritorio.current), content = content)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExposedDropdownMenuBoxScope.AvoqadoExposedDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) = ExposedDropdownMenu(expanded, onDismissRequest, Modifier.cuentaComoUso().anilloDeFoco().sinTeclasDeClic(!LocalEsEscritorio.current), content = content)
