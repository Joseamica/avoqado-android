package com.avoqado.pos.bloqueo

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import io.mockk.clearMocks
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:f240839f:D11: en la tableta se escribe con el teclado de la pantalla, que habla por su propio canal: ni toca la ventana del POS ni le
 * manda teclas. La caja se bloqueaba al minuto con la persona escribiendo el mensaje de «Reprogramar cita».
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TecladoDePantallaTest {
    @get:Rule val rule = createComposeRule()

    private val candado = mockk<CandadoDePantalla>(relaxed = true)
    private var escrito by mutableStateOf("")

    /** El canal por el que el teclado de la pantalla le escribe al campo con el cursor. */
    private fun teclado(): InputConnection {
        val campo = rule.onNode(hasSetTextAction())
        campo.performClick()
        rule.waitForIdle()
        val vista = (campo.fetchSemanticsNode().root as ViewRootForTest).view
        return rule.runOnIdle { vista.onCreateInputConnection(EditorInfo()) }
    }

    private fun cuenta(cuantas: Int, que: String, hacer: () -> Unit) {
        clearMocks(candado, answers = false)
        rule.runOnIdle(hacer)
        rule.waitForIdle()
        try {
            verify(exactly = cuantas) { candado.actividad() }
        } catch (e: AssertionError) {
            throw AssertionError("$que: ${e.message}", e)
        }
    }

    private fun escribir(envoltura: @Composable (@Composable () -> Unit) -> Unit) {
        rule.setContent { OirElTecladoDePantalla(candado) { envoltura { TextField(escrito, { escrito = it }) } } }
        val t = teclado()
        cuenta(1, "la palabra a medio escribir") { t.setComposingText("hol", 1) }
        cuenta(1, "la palabra") { t.commitText("hola", 1) }
        cuenta(1, "con atributos (Android 13)") { t.commitText("s", 1, null) }
        cuenta(1, "borrar") { t.deleteSurroundingText(1, 0) }
        assertEquals("oír no se queda con las letras", "hola", escrito)
        cuenta(1, "«Listo»") { t.performEditorAction(EditorInfo.IME_ACTION_DONE) }
        // El teclado también lee solo, sin que nadie toque nada: eso no es usar la caja.
        cuenta(0, "leer") { t.getTextBeforeCursor(10, 0); t.finishComposingText() }
        assertEquals("hola", escrito)
    }

    @Test fun `escribir en la pantalla de la caja`() = escribir { it() }

    @Test fun `escribir en otra ventana`() = escribir { campo ->
        AvoqadoAlertDialog({}, confirmButton = { TextButton({}) { Text("Entendido") } }, text = campo)
    }
}
