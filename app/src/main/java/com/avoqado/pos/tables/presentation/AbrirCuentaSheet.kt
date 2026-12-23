package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/** El largo máximo del nombre de la cuenta (el SERVIDOR acepta de 1 a 30). */
internal const val MAX_NOMBRE_DE_CUENTA = 30

/** Sin internet y sin fichas libres: no se encola nada (Arreglo #2). */
internal const val SIN_FICHAS_SIN_RED = "No hay lugares de barra libres sin internet: usa una mesa o espera la conexión"

/** El aviso sin red se pinta gris, no rojo. */
internal fun esAvisoSinRed(estado: TableActionState): Boolean = (estado as? TableActionState.Error)?.message == SIN_FICHAS_SIN_RED

/**
 * «+ Abrir cuenta» (cuenta con nombre, 27-nov): nombre y comensales, como la hoja de una mesa libre ([TableCheckSheet]). «Abrir» sigue
 * apagado con el nombre vacío; en el POS de WINDOWS, Enter = Abrir. Lo que pasa al abrir (la ficha, la cola) lo decide
 * [TablesViewModel.abrirCuenta]; esta hoja sólo junta los datos y enseña el estado.
 */
@Composable
internal fun AbrirCuentaSheet(
    actionState: TableActionState,
    onAbrir: (nombre: String, comensales: Int) -> Unit,
) {
    var nombre by remember { mutableStateOf("") }
    var covers by remember { mutableIntStateOf(2) }
    val foco = remember { FocusRequester() }
    val enWindows = LocalEsEscritorio.current
    LaunchedEffect(Unit) { runCatching { foco.requestFocus() } }
    val trabajando = actionState is TableActionState.Working
    val puedeAbrir = nombre.isNotBlank() && !trabajando
    fun abrir(c: Int) { if (puedeAbrir) onAbrir(nombre.trim(), c) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg)
            .padding(bottom = AvoqadoTheme.spacing.xxl),
    ) {
        Text(text = "Abrir cuenta", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
        Text("Nombre", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
        AvoqadoPillTextField(
            value = nombre,
            onValueChange = { nombre = it.take(MAX_NOMBRE_DE_CUENTA) },
            placeholder = "Ej. Juan",
            imeAction = ImeAction.Done,
            keyboardActions = KeyboardActions(onDone = { abrir(covers) }),
            modifier = Modifier
                .focusRequester(foco)
                .onPreviewKeyEvent { e ->
                    val enter = e.key == Key.Enter || e.key == Key.NumPadEnter
                    // En ANDROID el Enter es de la pistola: abría la cuenta con el código en el nombre. «Listo» del teclado no pasa por aquí.
                    if (enWindows && enter && e.type == KeyEventType.KeyDown) abrir(covers)
                    enter
                },
        )
        when (actionState) {
            // Sin red es un estado normal, no un error: gris, como el aviso de isla (regla «todo funciona sin red»).
            is TableActionState.Error -> Text(actionState.message, style = MaterialTheme.typography.bodySmall,
                color = if (esAvisoSinRed(actionState)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm))
            else -> {}
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Comensales", modifier = Modifier.weight(1f))
            IconButton(onClick = { if (covers > 1) covers-- }) { Icon(Icons.Filled.Remove, null) }
            Text("$covers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            IconButton(onClick = { covers++ }) { Icon(Icons.Filled.Add, null) }
        }
        PrimaryButton(text = if (trabajando) "Abriendo..." else "Abrir", onClick = { abrir(covers) }, enabled = puedeAbrir, fullWidth = true)
        // Como en la mesa: abrir sin contar comensales (sin asientos ni propina por grupo).
        TextButton(onClick = { abrir(0) }, enabled = puedeAbrir, modifier = Modifier.fillMaxWidth()) { Text("Sin comensales") }
    }
}

@Preview(name = "Abrir cuenta", showBackground = true)
@Composable
private fun PreviewAbrirCuentaSheet() {
    AbrirCuentaSheet(actionState = TableActionState.Idle, onAbrir = { _, _ -> })
}

@Preview(name = "Abrir cuenta · sin lugares", showBackground = true)
@Composable
private fun PreviewAbrirCuentaSheetSinFichas() {
    AbrirCuentaSheet(actionState = TableActionState.Error(SIN_FICHAS_SIN_RED), onAbrir = { _, _ -> })
}
