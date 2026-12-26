package com.avoqado.pos.transactions

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.PantallaDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:801a9cf9:D2: como en Square, hasta saber cómo quedó el reembolso no se sale, y lo dice la misma pantalla hasta tocar «Listo». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class PantallaDelReembolsoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val quienEnvia = CoroutineScope(Dispatchers.Unconfined)

    @After fun soltar() {
        quienEnvia.cancel()
        ReembolsoEnPantalla.estado.value = null
        PantallaDelPos.guardandoAlta.value = false
    }

    private fun enviar(comoQuedo: EstadoDelReembolso.Termino?): CompletableDeferred<Unit> {
        val contesta = CompletableDeferred<Unit>()
        quienEnvia.async(start = CoroutineStart.UNDISPATCHED) {
            ReembolsoEnPantalla.mientras("Reembolsando $300.00…", { comoQuedo }) { contesta.await() }
        }
        rule.waitForIdle()
        return contesta
    }

    @Test fun `no se sale mientras va en camino, y la misma pantalla dice cómo quedó hasta tocar Listo`() {
        rule.setContent { AvoqadoTheme { PantallaDelReembolso() } }
        rule.waitForIdle()
        val contesta = enviar(EstadoDelReembolso.Termino("Reembolso completado", "$300.00\nEfectivo", hecho = true))
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        assertTrue("ni las pestañas ni la persona cambian", PantallaDelPos.guardandoAlta.value)

        rule.mainClock.autoAdvance = false
        contesta.complete(Unit)
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Reembolso completado").assertIsDisplayed()
        rule.onNodeWithText("$300.00\nEfectivo").assertIsDisplayed()
        rule.onNodeWithText("Reembolsando $300.00…").assertDoesNotExist()
        rule.onNodeWithText("Listo").assertIsNotEnabled() // el toque impaciente de la espera no lo contesta sin leer
        assertFalse(PantallaDelPos.guardandoAlta.value)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithText("Listo").performClick()
        rule.onNodeWithText("Reembolso completado").assertDoesNotExist()
        assertNull(ReembolsoEnPantalla.estado.value)
    }

    @Test fun `lo que dice la hoja no lo dice esta pantalla, y si el envío se corta también se quita`() {
        rule.setContent { AvoqadoTheme { PantallaDelReembolso() } }
        rule.waitForIdle()
        enviar(null).complete(Unit)
        rule.onNodeWithText("Reembolsando $300.00…").assertDoesNotExist()

        enviar(null)
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        quienEnvia.cancel()
        rule.waitForIdle()
        rule.onNodeWithText("Reembolsando $300.00…").assertDoesNotExist()
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }
}
