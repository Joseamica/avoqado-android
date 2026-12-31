package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.cashdrawer.data.PapelDeApertura
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.presentation.sinToqueRepetido

/** hz:308c6202:D1 — en «Abrir caja»: ¿sale el papel para que lo firme quien recibe el efectivo? El renglón entero se toca. */
@Composable
internal fun InterruptorDelPapel(prendido: Boolean, enabled: Boolean, onCambiar: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = AvoqadoTheme.spacing.md)
            .toggleable(value = prendido, enabled = enabled, role = Role.Switch, onValueChange = onCambiar),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Imprimir comprobante para firmar",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = prendido, onCheckedChange = null, enabled = enabled)
    }
}

/** Quién abrió la caja y a qué hora, con el botón para sacar otra vez su papel. */
@Composable
internal fun RenglonDeApertura(texto: String, imprimiendo: Boolean, onImprimir: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f, fill = false),
        )
        IconButton(onClick = onImprimir, enabled = !imprimiendo) {
            Icon(imageVector = Icons.Filled.Print, contentDescription = "Imprimir comprobante de apertura")
        }
    }
}

/**
 * El papel no salió: se dice en CUALQUIER pantalla, porque la caja también se abre desde un cobro y un aviso encima lo detendría. Sólo en su
 * negocio y a quien opera la caja, que se mira también AL TOCAR: pudieron quitársela con la franja ya pintada (Codex código r1 #2).
 */
@Composable
fun FranjaDelPapelDeApertura(papel: PapelDeApertura, venueId: String?, puedeOperar: () -> Boolean) {
    val aviso by papel.aviso.collectAsState()
    val imprimiendo by papel.imprimiendo.collectAsState()
    FranjaDelPapelDeApertura(aviso, venueId, puedeOperar, imprimiendo, { aviso?.let { papel.imprimir(it.caja) } }, papel::entendido)
}

@Composable
internal fun FranjaDelPapelDeApertura(
    aviso: PapelDeApertura.Aviso?,
    venueId: String?,
    puedeOperar: () -> Boolean,
    imprimiendo: Boolean,
    onVolver: () -> Unit,
    onEntendido: () -> Unit,
) {
    if (aviso == null || aviso.caja.venueId != venueId || !puedeOperar()) return
    // hz:76b70307:D1: al cerrar la franja de arriba, ésta sube a su lugar y el toque repetido la cerraba sin que nadie la leyera.
    var y by remember { mutableFloatStateOf(0f) }
    val tocar = sinToqueRepetido(aviso to y)
    Row(
        modifier = Modifier
            .onGloballyPositioned { y = it.positionInRoot().y }
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer)
            .padding(horizontal = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when (aviso.falla) {
                PapelDeApertura.Falla.SIN_IMPRESORA -> "No hay impresora de tickets para el comprobante del monto inicial."
                PapelDeApertura.Falla.NO_SALIO -> "No salió el comprobante del monto inicial. Revisa la impresora."
            },
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        TextButton(enabled = !imprimiendo, onClick = { tocar { if (puedeOperar()) onVolver() else onEntendido() } }) { Text(if (imprimiendo) "Imprimiendo…" else "Volver a imprimir") }
        TextButton(onClick = { tocar(onEntendido) }) { Text("Entendido") }
    }
}
