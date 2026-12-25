package com.avoqado.pos.kds.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.data.ComandaImpresa
import com.avoqado.pos.kds.data.VigilanteDeReparto
import com.avoqado.pos.kds.data.nombreDeProveedor
import com.avoqado.pos.onlineorders.presentation.sinToqueRepetido

/**
 * El pedido que no salió completo en papel del que habla la franja: el que se puede reimprimir o, si no hay, el más reciente. El texto,
 * «Reimprimir» y «Entendido» son de ÉSE (hz:d97109a2:D7: el folio de uno salía con la impresora de otro). PURA.
 */
internal fun avisoConFalla(avisos: List<ComandaImpresa>): ComandaImpresa? =
    avisos.firstOrNull { it.porReimprimir.isNotEmpty() } ?: avisos.filter { !it.salioEnPapel }.maxByOrNull { it.createdAt }

/**
 * Texto de la franja: el pedido que falló o, sin fallas, el más reciente (con SU proveedor; sin él, [proveedor], el de los canales
 * conectados), cuántos van y, si salió una parte, en qué impresora faltó. PURA.
 */
internal fun textoDeLaFranjaDeReparto(avisos: List<ComandaImpresa>, proveedor: String): String {
    val falla = avisoConFalla(avisos)
    val aviso = falla ?: avisos.maxByOrNull { it.createdAt } ?: return ""
    val nombre = aviso.proveedor?.let(::nombreDeProveedor) ?: proveedor
    val base = if (avisos.size == 1) {
        "Nuevo pedido de $nombre #${aviso.orderNumber}"
    } else {
        "Nuevo pedido de $nombre #${aviso.orderNumber} (${avisos.size} nuevos)"
    }
    if (falla == null) return base
    val enParte = falla.porReimprimir.isNotEmpty() || falla.sinReimprimir.isNotEmpty()
    return "$base · no salió en ${if (enParte) falla.faltaron.joinToString(" ni en ") else "papel"}, revisa la impresora"
}

/**
 * Banda global «Nuevo pedido de Rappi #folio» con «Entendido» (y «Reimprimir» si salió sólo una parte). Vive junto a
 * `BannerDePedidoEnLinea`, en el tope de las dos disposiciones del NavGraph: se ve en CUALQUIER pantalla, también en
 * Cobrar. Color de acento, nunca el rojo de error: un pedido nuevo es una buena noticia.
 */
@Composable
fun BannerDeReparto(vigilante: VigilanteDeReparto, modifier: Modifier = Modifier) {
    val avisos by vigilante.avisos.collectAsState()
    val proveedor by vigilante.proveedor.collectAsState()
    var y by remember { mutableFloatStateOf(0f) }
    AnimatedVisibility(
        visible = avisos.isNotEmpty(),
        enter = slideInVertically { -it },
        exit = slideOutVertically { -it },
        modifier = modifier.onGloballyPositioned { y = it.positionInRoot().y },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = AvoqadoTheme.spacing.lg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = textoDeLaFranjaDeReparto(avisos, proveedor),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            val falla = avisoConFalla(avisos)
            val vistos = falla?.let { listOf(it.kdsId) } ?: avisos.map { it.kdsId } // los de ESTE texto, no los que lleguen antes del toque
            // hz:76b70307:D1: al cerrar uno, el siguiente sale en el mismo lugar; si se quita una franja de arriba, ésta sube.
            val tocar = sinToqueRepetido(vistos to y)
            falla?.takeIf { it.porReimprimir.isNotEmpty() }?.let { aviso ->
                TextButton(onClick = { tocar { vigilante.reimprimir(aviso.kdsId) } }) { Text("Reimprimir") }
            }
            TextButton(onClick = { tocar { vigilante.entendido(vistos) } }) { Text("Entendido") }
        }
    }
}
