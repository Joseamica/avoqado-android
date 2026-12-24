package com.avoqado.pos.designsystem.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay

/** Lo que tarda el segundo toque de un doble toque. */
private const val DOBLE_TOQUE_MS = 500L

/**
 * hz:446f6f48:D9: false el primer medio segundo desde que [loQueSeVe] SE VE. La ventana que acaba de salir queda bajo el segundo toque de un
 * doble toque, que la contestaba sin leer: la pregunta en un teléfono, y sin internet el aviso, con «Entendido» donde estaba «Quitar» (visto en
 * una tableta). También sirve para una lista que se acomoda sola bajo el dedo (hz:99e19f75:D12).
 */
@Composable
internal fun yaSePudoLeer(loQueSeVe: Any): Boolean {
    var ya by remember(loQueSeVe) { mutableStateOf(false) }
    LaunchedEffect(loQueSeVe) {
        withFrameNanos { }
        delay(DOBLE_TOQUE_MS)
        ya = true
    }
    return ya
}
