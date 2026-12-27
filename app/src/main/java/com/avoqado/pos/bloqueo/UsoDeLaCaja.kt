package com.avoqado.pos.bloqueo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Tocar o teclear aquí cuenta como usar la caja: reinicia el reloj del bloqueo. Sólo oye, no se queda con nada. Un `Dialog` es OTRA ventana y
 * lo suyo no llega a la del POS: el que no pone barrera lleva también el suyo (hz:f240839f:D6 y D11; lo exige `TodaVentanaFiltraLaPistolaTest`).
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

/** El de la raíz del POS. Los `Dialog`, hojas y menús lo heredan; null = pintada fuera del POS (una prueba): no cuenta nada. */
val LocalCandado = staticCompositionLocalOf<CandadoDePantalla?> { null }

@Composable
fun Modifier.cuentaComoUso(): Modifier = LocalCandado.current?.let { cuentaComoUso(it) } ?: this
