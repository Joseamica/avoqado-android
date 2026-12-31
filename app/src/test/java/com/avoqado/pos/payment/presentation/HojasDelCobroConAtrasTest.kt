package com.avoqado.pos.payment.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja
import com.avoqado.pos.cashdrawer.presentation.PuertaDeLaCajaUi
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:7bbc2870:D1: «atrás» escondía estas hojas sin cerrarlas; invisibles, se tragaban los toques y el cobro dejaba de responder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class HojasDelCobroConAtrasTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun atras() {
        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test
    fun `atras no esconde la propina ni elige por la cajera`() {
        var sinPropina = 0
        var elegidas = 0
        rule.setContent {
            AvoqadoTheme {
                TipSelectionSheet(
                    amountCents = 15000,
                    tipSuggestions = listOf(10, 15, 20),
                    onTipSelected = { elegidas++ },
                    onSkip = { sinPropina++ },
                    onDismiss = { elegidas++ },
                )
            }
        }
        rule.onNodeWithText("Sin propina").assertIsDisplayed()

        atras()

        rule.onNodeWithText("Sin propina").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(1, sinPropina)
        assertEquals(0, elegidas)
    }

    /** hz:2ff61ccf:D3: la segunda persona de una mesa de $115 en partes iguales. */
    @Test
    fun `en una mesa la propina dice de que importe salen los porcentajes`() {
        rule.setContent {
            AvoqadoTheme {
                TipSelectionSheet(
                    amountCents = 5750,
                    tipSuggestions = listOf(10, 15, 20),
                    onTipSelected = {},
                    onSkip = {},
                    onDismiss = {},
                    diceLaBase = true,
                )
            }
        }
        rule.onNodeWithText("Porcentajes sobre $57.50").assertIsDisplayed()
        rule.onNodeWithText("$5.75").assertIsDisplayed()
    }

    @Test
    fun `atras mientras se abre la caja no esconde su error y sin abrir si la cierra`() {
        var estado by mutableStateOf<HojaDeAbrirCaja.Estado?>(HojaDeAbrirCaja.Estado.Pidiendo("venta", "Caja 1", revisando = false, abriendo = true))
        rule.setContent { AvoqadoTheme { PuertaDeLaCajaUi(estado, onAbrir = { _, _ -> }, onCerrar = { estado = null }) } }
        rule.waitForIdle()

        atras()
        rule.runOnIdle { estado = (estado as HojaDeAbrirCaja.Estado.Pidiendo).copy(abriendo = false, error = "No se pudo abrir la caja.") }
        rule.onNodeWithText("No se pudo abrir la caja.").assertIsDisplayed()

        atras()
        assertNull(estado)
    }
}
