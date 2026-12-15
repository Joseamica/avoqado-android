package com.avoqado.pos.giftcards.presentation

import android.app.Dialog
import android.view.KeyEvent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.avoqado.pos.timeclock.presentation.PinEnPantalla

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
 * Con una ventana encima, las teclas de la pistola no pasan por `MainActivity`: su Enter apretaba el primer botón. En «Cambio» un
 * disparo con «Elige cómo se paga la diferencia» abierta cobró en efectivo sin que nadie lo tocara (Sunmi D3, 15-dic).
 *
 * En una ventana sin el cursor en un campo, las letras de un teclado físico no hacen nada: sólo las manda la pistola, y el Enter que
 * sigue es el suyo. No se mide el ritmo a propósito: un código de 3 letras o un Enter tardío se escapaban (Codex r3 #1 y r4 #1). El
 * Enter de una persona pasa; con un campo o un teclado de PIN en pantalla, todo sigue igual.
 */
@Composable
fun SinDisparosDeLaPistola() {
    val vista = LocalView.current
    val filtro = remember { EnterDeLaPistola() }
    LectorHidDeLaVentana { e -> filtro.ignorar(e, hayDondeEscribir = vista.onCheckIsTextEditor() || PinEnPantalla.cuantos > 0) }
}

internal class EnterDeLaPistola {
    private var huboLetras = false
    private var ignoradoMs = -1L
    private var ignorando = false

    /** @return `true` si [e] es el Enter de la pistola: no debe llegar a la ventana (ni al bajar ni al soltar). */
    fun ignorar(e: KeyEvent, hayDondeEscribir: Boolean): Boolean {
        val esEnter = e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!esEnter) {
            // Ni Tab ni espacio: con ellos se mueve una persona. Lo que se escribe en un campo tampoco cuenta (Codex r4 #2).
            if (e.unicodeChar > ' '.code && !hayDondeEscribir) { huboLetras = true; ignoradoMs = -1L }
            return false
        }
        if (e.action == KeyEvent.ACTION_DOWN) {
            // Hay pistolas que mandan dos Enter: el segundo, pegado, también es suyo. Uno posterior ya es de una persona.
            if (ignoradoMs >= 0 && e.eventTime - ignoradoMs > UN_MOMENTO_MS) huboLetras = false
            ignorando = huboLetras && !hayDondeEscribir
            if (ignorando && ignoradoMs < 0) ignoradoMs = e.eventTime
        }
        return ignorando
    }

    private companion object { const val UN_MOMENTO_MS = 1_000L }
}

internal fun escucharLectorEnDialogo(dialogo: Dialog, procesar: (KeyEvent) -> Boolean): () -> Unit {
    dialogo.setOnKeyListener { _, _, evento -> procesar(evento) }
    return { dialogo.setOnKeyListener(null) }
}
