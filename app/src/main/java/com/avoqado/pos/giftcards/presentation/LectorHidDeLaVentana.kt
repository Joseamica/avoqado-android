package com.avoqado.pos.giftcards.presentation

import android.app.Dialog
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.avoqado.pos.timeclock.presentation.PinEnPantalla
import java.util.WeakHashMap

@Composable
fun LectorHidDeLaVentana(procesar: (KeyEvent) -> Boolean) {
    val actual by rememberUpdatedState(procesar)
    val dialogo = (LocalView.current.parent as? DialogWindowProvider)?.window?.callback as? Dialog
    DisposableEffect(dialogo) {
        val soltar = dialogo?.let { escucharLectorEnDialogo(it) { evento -> actual(evento) } }
        onDispose { soltar?.invoke() }
    }
}

/**
 * Con una ventana encima, las teclas de la pistola no pasan por `MainActivity`: su Enter apretaba el botón con el foco. En «Cambio» un
 * disparo con «Elige cómo se paga la diferencia» abierta cobró en efectivo sin que nadie lo tocara (Sunmi D3, 15-dic).
 *
 * Los botones de una ventana se aprietan con el dedo: ningún Enter los aprieta. No se intenta saber si es de la pistola o de una persona
 * (por ritmo, por las letras de antes): cada regla dejaba pasar un disparo o le quitaba el Enter a la persona (PR #561, cinco rondas), y
 * en ANDROID no hay teclado (founder, 17-nov). Con el cursor en un campo o un PIN en ESTA ventana, el Enter llega como siempre.
 */
@Composable
fun SinDisparosDeLaPistola() {
    val vista = LocalView.current
    LectorHidDeLaVentana { e -> enterParaUnBoton(e, vista) }
}

/** La misma regla para las ventanas y para la pantalla principal (`MainActivity`), donde va el cobro del mostrador: «Pagar con saldo». */
internal fun enterParaUnBoton(e: KeyEvent, conElFoco: View?): Boolean =
    (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
        (conElFoco == null || !conElFoco.onCheckIsTextEditor() && conElFoco !in PinEnPantalla.ventanas)

/** Android guarda UN oyente por ventana y el segundo borraba al primero: aquí caben el lector de la hoja y el filtro de la pistola. */
private val oyentes = WeakHashMap<Dialog, MutableList<(KeyEvent) -> Boolean>>()

internal fun escucharLectorEnDialogo(dialogo: Dialog, procesar: (KeyEvent) -> Boolean): () -> Unit {
    val deEstaVentana = oyentes.getOrPut(dialogo) { mutableListOf() }
    deEstaVentana += procesar
    // Todos ven cada tecla, aunque otro ya se la haya quedado: el lector necesita el Enter que cierra el código.
    dialogo.setOnKeyListener { _, _, evento -> deEstaVentana.toList().map { it(evento) }.any { it } }
    return {
        deEstaVentana -= procesar
        if (deEstaVentana.isEmpty()) {
            oyentes -= dialogo
            dialogo.setOnKeyListener(null)
        }
    }
}
