package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton

/**
 * Lo que pinta la puerta del cobro (Task 16, hz:de3ca3e4:D1): la hoja «Abrir caja «X»» (la misma de «Caja», con su título, la línea
 * «antes de abrir» y el campo «Fondo (sin los $X)») o el aviso «La caja «X» está cerrada…». [onCerrar] = cerrar sin abrir: el cobro
 * no empieza y el carrito se queda como estaba.
 */
@Composable
fun PuertaDeLaCajaUi(
    estado: HojaDeAbrirCaja.Estado?,
    onAbrir: (fondoCents: Int) -> Unit,
    onCerrar: () -> Unit,
) {
    // Fuera del `when`: cerrar la hoja sin querer no pierde lo contado. Si se fue porque la caja abrió, la siguiente empieza de cero.
    val cuenta = rememberSaveable(stateSaver = ConteoSaver) { mutableStateOf(ConteoDeEfectivo()) }
    var seCerroSinAbrir by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(estado == null) {
        if (estado != null) seCerroSinAbrir = false else if (!seCerroSinAbrir) cuenta.value = ConteoDeEfectivo()
    }
    when (estado) {
        null -> Unit
        is HojaDeAbrirCaja.Estado.Pidiendo -> OpenDrawerSheet(
            onConfirm = onAbrir,
            onDismiss = {
                if (!estado.abriendo) {
                    seCerroSinAbrir = true
                    onCerrar()
                }
            },
            antes = estado.antes,
            revisando = estado.revisando,
            titulo = estado.titulo,
            abriendo = estado.abriendo,
            error = estado.error,
            cuenta = cuenta,
        )
        is HojaDeAbrirCaja.Estado.Avisando -> AvoqadoDialog(
            title = estado.titulo,
            onDismiss = onCerrar,
            actionButton = { PrimaryButton(text = "Entendido", onClick = onCerrar, fullWidth = true) },
        ) {
            Text(text = estado.texto, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
