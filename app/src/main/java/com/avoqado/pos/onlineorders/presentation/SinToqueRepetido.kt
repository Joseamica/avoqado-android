package com.avoqado.pos.onlineorders.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay

/** Lo que tarda el segundo toque de un doble toque. */
private const val DOBLE_TOQUE_MS = 500L

/**
 * hz:be9ff982:D1: quien repite un toque no acciona lo que la lista le puso debajo del dedo. La acción sale tras medio segundo sin toques desde
 * que el botón SE VE así: [seVeAsi] es lo que lo cambia o lo mueve, y uno ignorado también lo reinicia (hay quien toca en ráfaga). El botón no se
 * apaga: parpadearía. Uso: `val tocar = sinToqueRepetido(…)` y `onClick = { tocar(accion) }`.
 */
@Composable
internal fun sinToqueRepetido(seVeAsi: Any?): (accion: () -> Unit) -> Unit {
    var ignorados by remember { mutableIntStateOf(0) }
    var contesta by remember(seVeAsi, ignorados) { mutableStateOf(false) }
    LaunchedEffect(seVeAsi, ignorados) {
        withFrameNanos { }
        delay(DOBLE_TOQUE_MS)
        contesta = true
    }
    return { accion -> if (contesta) accion() else ignorados++ }
}
