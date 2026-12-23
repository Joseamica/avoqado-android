package com.avoqado.pos.onlineorders.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.ComandaIncompleta
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import kotlinx.coroutines.launch

/**
 * hz:d97109a2:D7: «El pedido #17 no salió en Barra. Revisa la impresora.», en CUALQUIER pantalla, con «Reimprimir» (el pedido completo) y
 * «Entendido». Uno a la vez, el más viejo: cada texto y cada botón son del MISMO pedido.
 * hz:a5bfc2b4:D1: los de salida que no salieron en ninguna impresora van juntos en UNA franja que sólo trae «Entendido» (para todos los que cuenta):
 * el SERVIDOR sigue pidiendo sus comandas y salen solas en cuanto una caja puede; reimprimirlas sacaría dos.
 */
@Composable
fun BannerDeComandaIncompleta(impresion: ImpresionDePedidoEnLinea, puedeReimprimir: Boolean, modifier: Modifier = Modifier) {
    val avisos by impresion.incompletas.collectAsState()
    FranjaDeComandaIncompleta(avisos.filter(impresion::esDeAqui), puedeReimprimir, { impresion.reimprimir(it) }, impresion::entendido, modifier)
}

@Composable
internal fun FranjaDeComandaIncompleta(
    avisos: List<ComandaIncompleta>,
    puedeReimprimir: Boolean,
    reimprimir: suspend (ComandaIncompleta) -> Unit,
    entendido: (orderId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val aviso = avisos.firstOrNull() ?: return
    val alcance = rememberCoroutineScope()
    var enviando by remember { mutableStateOf(false) }
    val folio = aviso.pedido.orderNumber
    val nadaSalio = aviso.faltan.isEmpty()
    // Una clase entera sale a la misma hora: de una en una serían ocho franjas y ocho toques.
    val juntas = if (nadaSalio) avisos.filter { it.faltan.isEmpty() } else listOf(aviso)
    val franjas = avisos.distinctBy { if (it.faltan.isEmpty()) "" else it.pedido.orderId }.size
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer)
            .padding(horizontal = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = (
                when {
                    !nadaSalio -> TextosPedidosEnLinea.noSalioEn(folio, aviso.faltan)
                    juntas.size > 1 -> TextosPedidosEnLinea.comandasNoSalieron(juntas.map { it.pedido.orderNumber })
                    else -> TextosPedidosEnLinea.comandaNoSalio(folio)
                }
                ) + if (franjas > 1) " (1 de $franjas)" else "",
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            // Los folios nunca se cortan. Con impresora, 4: en un teléfono caben, y un nombre larguísimo no empuja a «Cobrar».
            maxLines = if (nadaSalio) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (puedeReimprimir && !nadaSalio) {
            TextButton(
                enabled = !enviando,
                onClick = {
                    if (!enviando) {
                        enviando = true
                        alcance.launch { try { reimprimir(aviso) } finally { enviando = false } }
                    }
                },
            ) { Text(if (enviando) TextosPedidosEnLinea.REIMPRIMIENDO else TextosPedidosEnLinea.REIMPRIMIR) }
        }
        TextButton(enabled = !enviando, onClick = { juntas.forEach { entendido(it.pedido.orderId) } }) { Text("Entendido") }
    }
}
