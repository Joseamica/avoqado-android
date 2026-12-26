package com.avoqado.pos.bloqueo

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Tocar o teclear aquí cuenta como usar la caja: reinicia el reloj del bloqueo. Sólo oye, no se queda con nada. Un `Dialog` es OTRA ventana y
 * lo suyo no llega a la del POS: el que se usa un rato y no pone barrera lleva también el suyo (hz:f240839f:D6).
 */
fun Modifier.cuentaComoUso(candado: CandadoDePantalla): Modifier = this
    .pointerInput(candado) {
        awaitPointerEventScope {
            while (true) {
                val toque = awaitPointerEvent(PointerEventPass.Initial)
                candado.actividad(dedoPuesto = toque.changes.any { it.pressed })
            }
        }
    }
    .onPreviewKeyEvent {
        candado.actividad()
        false
    }
