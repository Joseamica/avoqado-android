package com.avoqado.pos.customerdisplay

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:nube0000:nae727f6: el teclado del WhatsApp en la pantalla del cliente. Mide como la de la D3 (1067 × 533 dp).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1067dp-h533dp-land")
class WhatsAppDelClienteEnPantallaTest {
    @get:Rule val compose = createComposeRule()
    private val mandados = mutableListOf<String>()

    private fun teclea(digitos: String) = digitos.forEach { compose.onNode(hasText(it.toString()) and hasClickAction()).performClick() }

    private fun abrirElTeclado() {
        val state = CustomerDisplayState().apply { setPresenting(true); setCustomerCaptureEnabled(true); setTouchCapable(true) }
        compose.setContent { AvoqadoTheme { CustomerDisplayScreen(state, onRating = {}, onTip = {}, onWhatsApp = { mandados += it }) } }
        // Después de `setContent`: al pintar por primera vez, el reloj alcanza al de la prueba anterior y se comía los 30 s del «Gracias» (hz:ae1ef5f1:D3).
        compose.runOnIdle { state.show(CustomerContent.Done(totalCents = 5000, receiptUrl = "https://recibo.prueba/r/1")) }
        compose.onNodeWithText("WhatsApp").performClick()
    }

    @Test
    fun `quien teclea su lada antes del numero ve lo que tecleo y que le sobra, nunca un numero cortado que si se manda`() {
        abrirElTeclado()
        teclea("525591873922")
        compose.onNodeWithText("525591873922").assertIsDisplayed()
        compose.onNodeWithText("Sobran 2 dígitos: un número de México lleva 10").assertIsDisplayed()
        compose.onNodeWithText("Enviar").performClick()
        assertEquals("cortado a «5255918739» saldría al WhatsApp de otra persona", emptyList<String>(), mandados)
    }

    @Test
    fun `quien teclea primero y elige su pais despues manda su numero entero`() {
        abrirElTeclado()
        teclea("11912345678") // Brasil lleva 11: con la bandera de México se quedaba en 10 y salía a otro número
        compose.onNodeWithText("+52").performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Brasil"))
        compose.onNodeWithText("Brasil").performClick()
        compose.onNodeWithText("Enviar").performClick()
        assertEquals(listOf("+5511912345678"), mandados)
    }

    @Test
    fun `con sus 10 digitos se manda con su lada, y con 9 no`() {
        abrirElTeclado()
        teclea("559187392")
        compose.onNodeWithText("Falta 1 dígito: un número de México lleva 10").assertIsDisplayed()
        compose.onNodeWithText("Enviar").performClick()
        assertEquals(emptyList<String>(), mandados)
        teclea("2")
        compose.onNodeWithText("Enviar").performClick()
        assertEquals(listOf("+525591873922"), mandados)
    }
}
