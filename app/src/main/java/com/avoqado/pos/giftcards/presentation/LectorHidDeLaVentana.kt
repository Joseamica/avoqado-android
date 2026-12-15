package com.avoqado.pos.giftcards.presentation

import android.app.Dialog
import android.view.KeyEvent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.avoqado.pos.pos.data.LectorHidBus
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
 * Sólo se ignora el Enter que cierra un código leído: el de una persona pasa, las letras también y, con el cursor en un campo o un
 * teclado de PIN en pantalla, todo sigue igual.
 */
@Composable
fun SinDisparosDeLaPistola() {
    val mirador = remember { LectorHidBus() }
    val vista = LocalView.current
    LectorHidDeLaVentana { e ->
        mirador.procesar(e) && (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
            !vista.onCheckIsTextEditor() && PinEnPantalla.cuantos == 0
    }
}

internal fun escucharLectorEnDialogo(dialogo: Dialog, procesar: (KeyEvent) -> Boolean): () -> Unit {
    dialogo.setOnKeyListener { _, _, evento -> procesar(evento) }
    return { dialogo.setOnKeyListener(null) }
}
