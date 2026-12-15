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
 * En una ventana sin el cursor en un campo, las letras de un teclado físico no hacen nada: un Enter que llega pegado a ellas es el que
 * cierra un código leído, y se ignora. No usa el ritmo de `LectorHid` a propósito: un código de 3 letras o una pistola con el Enter
 * tardío se le escapaban (Codex r3 #1). El Enter solo de una persona pasa; con un campo o un teclado de PIN en pantalla, todo sigue igual.
 */
@Composable
fun SinDisparosDeLaPistola() {
    val vista = LocalView.current
    val filtro = remember { EnterDeLaPistola() }
    LectorHidDeLaVentana { e -> filtro.ignorar(e, hayDondeEscribir = vista.onCheckIsTextEditor() || PinEnPantalla.cuantos > 0) }
}

internal class EnterDeLaPistola {
    private var ultimaLetraMs = Long.MIN_VALUE / 2
    private var comido = false

    /** @return `true` si [e] es el Enter que cierra un código leído: no debe llegar a la ventana (ni al bajar ni al soltar). */
    fun ignorar(e: KeyEvent, hayDondeEscribir: Boolean): Boolean {
        val esEnter = e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!esEnter) {
            if (e.unicodeChar > ' '.code) ultimaLetraMs = e.eventTime   // ni Tab ni espacio: con ellos se mueve una persona
            return false
        }
        if (e.action == KeyEvent.ACTION_DOWN) comido = !hayDondeEscribir && e.eventTime - ultimaLetraMs <= PEGADO_A_LAS_LETRAS_MS
        return comido
    }

    private companion object { const val PEGADO_A_LAS_LETRAS_MS = 1_000L }
}

internal fun escucharLectorEnDialogo(dialogo: Dialog, procesar: (KeyEvent) -> Boolean): () -> Unit {
    dialogo.setOnKeyListener { _, _, evento -> procesar(evento) }
    return { dialogo.setOnKeyListener(null) }
}
