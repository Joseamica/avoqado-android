package com.avoqado.pos.payment.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:7bbc2870:D1 (tableta de pruebas): «atrás» escondía la hoja de Propina sin cerrarla y el cobro dejaba de responder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class PropinaConAtrasTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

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

        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()

        rule.onNodeWithText("Sin propina").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(1, sinPropina)
        assertEquals(0, elegidas)
    }
}
