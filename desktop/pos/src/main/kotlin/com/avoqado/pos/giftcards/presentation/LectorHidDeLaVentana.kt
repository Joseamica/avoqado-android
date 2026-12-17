package com.avoqado.pos.giftcards.presentation

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

// Windows ya captura por PistolaDeLaVentana; el campo con foco envía con Enter/IME.
@Composable
fun LectorHidDeLaVentana(procesar: (KeyEvent) -> Boolean) = Unit

// En Windows la pistola sólo se escucha en la ventana de la caja (LectorDePistola).
@Composable
fun SinDisparosDeLaPistola() = Unit

/**
 * Como en ANDROID: el aviso que se quita solo no se queda con el teclado (hz:bddf63f4:D1, Codex r3 #4 y #6). Como diálogo, era la capa
 * con el foco: un disparo con el cursor en «Buscar» caía en él y se perdía. Así las teclas siguen en la pantalla de la caja. Ocupa toda
 * la ventana para que el clic que lo quita no apriete lo de abajo. Con botones es un diálogo como los demás.
 */
@Composable
fun VentanaDeAviso(pasajero: Boolean, alCerrar: () -> Unit, contenido: @Composable () -> Unit) {
    if (!pasajero) {
        Dialog(onDismissRequest = alCerrar, properties = DialogProperties(usePlatformDefaultWidth = false), content = contenido)
        return
    }
    val cerrar by rememberUpdatedState(alCerrar)
    Popup(properties = PopupProperties(focusable = false)) {
        Box(Modifier.fillMaxSize().background(DialogProperties().scrimColor), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cerrar() } })
            contenido()
        }
    }
}
