package com.avoqado.pos.payment.presentation

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:afea9bc6:D3 · «Cancelar» de «Procesando pago…» sale justo donde estaba «Reintentar»: el segundo de dos toques rápidos cancelaba la venta
 * (visto en la D3 con un vale: había que escanearlo otra vez).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class ProcesandoNoSeCancelaSinQuererTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun `el segundo toque de dos rapidos no cancela, y un poco despues Cancelar si responde`() {
        var canceladas = 0
        rule.mainClock.autoAdvance = false
        rule.setContent { AvoqadoTheme { PaymentProcessingView(esperandoTerminal = false, onCancel = { canceladas++ }) } }
        rule.mainClock.advanceTimeByFrame()

        rule.mainClock.advanceTimeBy(300)
        rule.onNodeWithText("Cancelar").performClick()
        rule.mainClock.advanceTimeBy(50)
        assertEquals("es el eco del toque anterior", 0, canceladas)

        rule.mainClock.advanceTimeBy(700)
        rule.onNodeWithText("Cancelar").performClick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(1, canceladas)
    }
}
