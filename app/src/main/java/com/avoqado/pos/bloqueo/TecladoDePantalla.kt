package com.avoqado.pos.bloqueo

import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor

/**
 * Escribir con el teclado de la pantalla también es usar la caja (hz:f240839f:D11): sus letras llegan al campo por su propio canal, no son
 * toques ni teclas de la ventana, y la caja se bloqueaba con la persona escribiendo. Va en la raíz del POS: sus ventanas lo heredan.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun OirElTecladoDePantalla(candado: CandadoDePantalla, contenido: @Composable () -> Unit) = InterceptPlatformTextInput(
    remember(candado) {
        PlatformTextInputInterceptor { pedido, sistema ->
            sistema.startInputMethod { datos -> CanalQueSeOye(pedido.createInputConnection(datos), candado::actividad) }
        }
    },
    contenido,
)

/** Sólo oye lo que escribe, borra o manda; lo que el teclado lee por su cuenta no es una persona. Lo demás pasa tal cual. */
private class CanalQueSeOye(canal: InputConnection, private val alEscribir: () -> Unit) : InputConnectionWrapper(canal, false) {
    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        alEscribir()
        return super.setComposingText(text, newCursorPosition)
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        alEscribir()
        return super.commitText(text, newCursorPosition)
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        alEscribir()
        return super.deleteSurroundingText(beforeLength, afterLength)
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        alEscribir()
        return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
    }

    override fun performEditorAction(editorAction: Int): Boolean {
        alEscribir()
        return super.performEditorAction(editorAction)
    }

    // Desde Android 13 y 14 el teclado puede usar éstas, que no pasan por las de arriba.
    @RequiresApi(33)
    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        alEscribir()
        return super.setComposingText(text, newCursorPosition, textAttribute)
    }

    @RequiresApi(33)
    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        alEscribir()
        return super.commitText(text, newCursorPosition, textAttribute)
    }

    @RequiresApi(34)
    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        alEscribir()
        return super.replaceText(start, end, text, newCursorPosition, textAttribute)
    }
}
