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
    Popup(properties = PopupProperties(focusable = false)) {
        AvisosPasajeros.Registrar { cerrar() }
        Box(Modifier.fillMaxSize().background(DialogProperties().scrimColor), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cerrar() } })
            contenido()
        }
    }
}

/**
 * Los avisos pasajeros abiertos, el de más arriba al final. Sin el foco, el Esc caía en la ventana de abajo y cerraba «Nombre y notas» con lo
 * escrito (Codex r4 #1): lo atiende el lector de la ventana ANTES que Compose. Cierra el aviso sólo si es la capa que se dibuja más arriba;
 * si encima hay un diálogo, el Esc es suyo (Codex r5 #6 y r6 #2: adivinarlo por el foco fallaba al volver el foco a una hoja de abajo).
 */
object AvisosPasajeros {
    /** [capa]: la capa del aviso (la de más arriba cuando se abrió); sólo se compara por identidad. */
    private class Abierto(val cerrar: () -> Unit, val capa: Any?)
    private val abiertos = mutableListOf<Abierto>()
    private var abajo = false          // Esc presionado y todavía sin soltar
    private var ultimoEsc = 0L
    private var esDelAviso = false     // este Esc cerró un aviso: su tipeo y su «soltar» tampoco llegan a la ventana
    private var tragarTipeo = false

    fun atenderEsc(e: java.awt.event.KeyEvent): Boolean {
        val tipeo = e.id == java.awt.event.KeyEvent.KEY_TYPED
        if (if (tipeo) e.keyChar != '\u001b' else e.keyCode != java.awt.event.KeyEvent.VK_ESCAPE) return false
        when (e.id) {
            java.awt.event.KeyEvent.KEY_PRESSED -> {
                // Sostenido, Windows lo repite sin soltarlo. Con un aviso abierto la repetición no hace nada: cerraba lo de abajo (r5 #5,
                // r6 #1). Si el «soltar» se perdió (cambió de ventana), un Esc 1 s después ya cuenta como nuevo.
                val repetido = abajo && e.`when` - ultimoEsc <= REPETICION_MS
                abajo = true
                ultimoEsc = e.`when`
                if (repetido) {
                    tragarTipeo = esDelAviso || abiertos.isNotEmpty()
                    return tragarTipeo
                }
                val arriba = TecladoDeLaVentana.capaDeArriba()
                val aviso = abiertos.lastOrNull { arriba == null || it.capa === arriba }
                esDelAviso = aviso != null
                tragarTipeo = esDelAviso
                aviso?.cerrar?.invoke()
                return esDelAviso
            }
            java.awt.event.KeyEvent.KEY_TYPED -> return tragarTipeo.also { tragarTipeo = false }
            java.awt.event.KeyEvent.KEY_RELEASED -> { abajo = false; return esDelAviso.also { esDelAviso = false } }
        }
        return false
    }

    @Composable
    internal fun Registrar(cerrar: () -> Unit) = DisposableEffect(Unit) {
        // Corre ya dentro de la capa del aviso, recién puesta encima de las demás.
        val abierto = Abierto(cerrar, TecladoDeLaVentana.capaDeArriba())
        abiertos += abierto
        onDispose { abiertos -= abierto }
    }

    private const val REPETICION_MS = 1_100L
}
