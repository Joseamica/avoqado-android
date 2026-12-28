package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.reservations.presentation.detail.ventanaQuieta
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CalmaDeLaVentanaTest {
    @get:Rule val rule = createComposeRule()

    /** hz:0e9fdf20:D4 (Codex ventanas r3 #4): al esconderse el teclado, el botón rojo baja a donde iba el dedo. */
    @Test fun `P1 si el boton que confirma se mueve, espera otra vez`() {
        var teclado by mutableStateOf(300.dp)
        var confirmadas = 0
        rule.setContent {
            val calma = rememberCalmaDeLaVentana("Ana", remember { mutableStateOf(false) }, hastaConfirmar = true)
            Column(calma.modifier) {
                Spacer(Modifier.height(400.dp - teclado))
                TextButton({ confirmadas++ }, calma.delBoton, enabled = calma.quieta) { Text("Confirmar") }
            }
        }
        val boton = rule.onNodeWithText("Confirmar")
        rule.ventanaQuieta()
        boton.assertIsEnabled()
        teclado = 0.dp
        rule.waitForIdle()
        boton.performClick()
        rule.waitForIdle()
        assertEquals(0, confirmadas)
        rule.ventanaQuieta()
        boton.performClick()
        assertEquals(1, confirmadas)
    }
}
