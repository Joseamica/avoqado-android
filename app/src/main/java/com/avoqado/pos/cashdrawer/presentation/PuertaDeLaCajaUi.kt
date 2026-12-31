package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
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
    onAbrir: (fondoCents: Int, papel: PedidoDelPapel) -> Unit,
    onCerrar: () -> Unit,
) {
    when (estado) {
        null -> Unit
        is HojaDeAbrirCaja.Estado.Pidiendo -> OpenDrawerSheet(
            onConfirm = onAbrir,
            onDismiss = { if (!estado.abriendo) onCerrar() },
            antes = estado.antes,
            revisando = estado.revisando,
            imprimir = estado.imprimir,
            titulo = estado.titulo,
            abriendo = estado.abriendo,
            error = estado.error,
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
