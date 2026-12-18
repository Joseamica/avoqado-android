package com.avoqado.pos.giftcards.presentation

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.avoqado.pos.escritorio.teclado.TecladoDeLaVentana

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
    AvisosPasajeros.Registrar { cerrar() }
    Popup(properties = PopupProperties(focusable = false)) {
        Box(Modifier.fillMaxSize().background(DialogProperties().scrimColor), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cerrar() } })
            contenido()
        }
    }
}

/**
 * Los avisos pasajeros abiertos, el de más arriba al final. Sin el foco, el Esc caía en la ventana de abajo y cerraba «Nombre y notas» con lo
 * escrito (Codex r4 #1): lo atiende el lector de la ventana ANTES que Compose y cierra el aviso de más arriba. Se traga también al soltarlo.
 */
object AvisosPasajeros {
    /** [debajo]: la capa con el foco cuando se abrió; si ahora tiene el foco otra, se abrió después y va encima del aviso. */
    private class Abierto(val cerrar: () -> Unit, val debajo: Any?)
    private val abiertos = mutableListOf<Abierto>()
    private var soltarEsc = false
    private var ultimoEsc = 0L

    fun atenderEsc(e: java.awt.event.KeyEvent): Boolean {
        val tipeo = e.id == java.awt.event.KeyEvent.KEY_TYPED
        if (if (tipeo) e.keyChar != '\u001b' else e.keyCode != java.awt.event.KeyEvent.VK_ESCAPE) return false
        if (e.id == java.awt.event.KeyEvent.KEY_PRESSED) {
            // Sostenido, Windows lo repite (la primera repetición, hasta 1 s después): ya sin aviso, cerraba la ventana de abajo (Codex r5 #5).
            val repetido = soltarEsc && e.`when` - ultimoEsc <= REPETICION_MS
            ultimoEsc = e.`when`
            if (repetido) return true
            // Un diálogo que se abrió después del aviso tiene el foco y va encima: el Esc es suyo, no del aviso de abajo (r5 #6).
            val enfocada = TecladoDeLaVentana.capaEnfocada()
            val arriba = abiertos.lastOrNull()?.takeIf { enfocada == null || enfocada === it.debajo }
            soltarEsc = arriba != null
            arriba?.cerrar?.invoke()
            return soltarEsc
        }
        return soltarEsc.also { if (e.id == java.awt.event.KeyEvent.KEY_RELEASED) soltarEsc = false }
    }

    @Composable
    internal fun Registrar(cerrar: () -> Unit) = DisposableEffect(Unit) {
        val abierto = Abierto(cerrar, TecladoDeLaVentana.capaEnfocada())
        abiertos += abierto
        onDispose { abiertos -= abierto }
    }

    private const val REPETICION_MS = 1_100L
}
