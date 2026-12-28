package com.avoqado.pos.navigation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:801a9cf9:D2 (Codex r12 y r13): el «no tienes permiso» sólo lo lee la persona a la que se lo dijeron. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class VentanaDeRechazoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val avisos = ErrorNotifier()
    private var sesion by mutableLongStateOf(1)
    private var hayPantalla by mutableStateOf(true)
    private var tapada by mutableStateOf(false)

    private fun abrir() = rule.setContent { AvoqadoTheme { if (hayPantalla) VentanaDeRechazo(avisos, sesion, tapada) } }
    private fun leido() = rule.onNodeWithText("Pídeselo al gerente.")

    @Test fun `el que llegó sin pantalla lo lee quien sigue, y no quien entró después`() {
        for ((quienEsta, loLee) in listOf(1L to true, 2L to false)) {
            sesion = 1; hayPantalla = false
            if (quienEsta == 1L) abrir()
            rule.waitForIdle()
            avisos.notify("Pídeselo al gerente.", sesion = 1)
            sesion = quienEsta; hayPantalla = true
            rule.waitForIdle()
            if (loLee) { leido().assertIsDisplayed(); rule.onNodeWithText("Entendido").performClick() }
            leido().assertDoesNotExist()
        }
        // El de antes no estorba: lo que le digan a ella sí lo lee.
        avisos.notify("Pídeselo al gerente.", sesion = 2)
        rule.waitForIdle()
        leido().assertIsDisplayed()
    }

    @Test fun `el que ya se estaba leyendo se va con quien lo leía, y uno sin dueño le sale a quien esté`() {
        abrir()
        avisos.notify("Pídeselo al gerente.", sesion = 1)
        rule.waitForIdle()
        leido().assertIsDisplayed()
        sesion = 2
        rule.waitForIdle()
        leido().assertDoesNotExist()
        avisos.notify("Pídeselo al gerente.")
        rule.waitForIdle()
        leido().assertIsDisplayed()
    }

    /** Codex r14: se borraba al pintarlo. Girar la tableta, o destaparla ya girada, dejaba a la cajera sin saber por qué no se hizo. */
    @Test fun `girar la tableta no lo pierde, tampoco con la caja tapada, y sólo se va al cerrarlo`() {
        abrir()
        for (conLaCajaTapada in listOf(false, true)) {
            tapada = conLaCajaTapada
            avisos.notify("Pídeselo al gerente.", sesion = 1)
            rule.waitForIdle()
            if (tapada) leido().assertDoesNotExist() else leido().assertIsDisplayed()
            hayPantalla = false; rule.waitForIdle()
            hayPantalla = true; rule.waitForIdle()
            tapada = false; rule.waitForIdle()
            leido().assertIsDisplayed()
            rule.onNodeWithText("Entendido").performClick()
            leido().assertDoesNotExist()
            hayPantalla = false; rule.waitForIdle()
            hayPantalla = true; rule.waitForIdle()
            leido().assertDoesNotExist()
        }
    }

    @Test fun `cerrar uno no borra el que llegó mientras se leía`() {
        avisos.notify("Pídeselo al gerente.", sesion = 1)
        val leyendo = avisos.forbiddenError.value
        avisos.notify("Otro.", sesion = 1)
        avisos.clear(leyendo)
        assertEquals("Otro.", avisos.forbiddenError.value?.mensaje)
    }
}
