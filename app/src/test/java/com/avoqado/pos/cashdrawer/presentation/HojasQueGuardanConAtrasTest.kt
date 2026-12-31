package com.avoqado.pos.cashdrawer.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.avoqado.pos.areatickets.domain.PapelDelAparato
import com.avoqado.pos.areatickets.presentation.HojaDelPapel
import com.avoqado.pos.areatickets.presentation.PapelDelAparatoSheet
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:a5fa2439:D5: «atrás» escondía estas hojas sin preguntar. Si estaban guardando, quien las abrió se negaba a quitarlas y quedaban
 * invisibles, tragándose los toques y sin enseñar el rechazo. Como «Abrir caja» (`HojasDelCobroConAtrasTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class HojasQueGuardanConAtrasTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Como tras un toque real: fuera de ese modo Android le devuelve el foco al primer campo al soltarlo. */
    private fun conElDedo() = InstrumentationRegistry.getInstrumentation().setInTouchMode(true)

    private fun atras() {
        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test
    fun `atras mientras se registra el retiro no esconde su rechazo y sin registrar si lo cierra`() {
        var abierta by mutableStateOf(true)
        var ocupado by mutableStateOf(true)
        var error by mutableStateOf<String?>(null)
        rule.setContent {
            AvoqadoTheme {
                // Como `CashDrawerViewModel.cerrarRetiro`: mientras se registra, no se cierra.
                if (abierta) PayInOutSheet(isPayIn = false, onConfirm = { _, _ -> }, onDismiss = { if (!ocupado) abierta = false }, ocupado = ocupado, error = error)
            }
        }
        rule.waitForIdle()

        atras()
        rule.runOnIdle { ocupado = false; error = "Tu puesto no puede sacar efectivo." }
        rule.onNodeWithText("Tu puesto no puede sacar efectivo.").assertIsDisplayed()

        atras()
        rule.runOnIdle { assertFalse("sin registrar, «atrás» la cierra", abierta) }
    }

    /**
     * hz:ae1ef5f1:D4, SAMSUNG acostada: con el teclado arriba quedan ~290 dp y «Confirmar» no se alcanzaba. Y con «Concepto» enfocado,
     * al llegar el rechazo el campo volvía a abrir el teclado encima del motivo: sin foco no hay quién lo abra.
     */
    @Test
    @Config(qualifiers = "w1005dp-h290dp-land")
    fun `con poca altura se llega a Confirmar y un toque manda un retiro y suelta el teclado`() {
        conElDedo()
        var ocupado by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        val retiros = mutableListOf<Pair<Int, String?>>()
        rule.setContent {
            AvoqadoTheme {
                PayInOutSheet(
                    isPayIn = false, onDismiss = {}, ocupado = ocupado, error = error,
                    onConfirm = { monto, concepto -> retiros += monto to concepto; ocupado = true },
                )
            }
        }
        rule.onNodeWithText("Monto ($)").performTextInput("21")
        rule.onNodeWithText("Concepto").performScrollTo().performClick().performTextInput("Hielo")
        rule.onNodeWithText("Concepto").assertIsFocused()

        rule.onNodeWithText("Confirmar").performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle { assertEquals(listOf<Pair<Int, String?>>(2100 to "Hielo"), retiros) }

        rule.runOnIdle { ocupado = false; error = "No se registró el retiro." }
        rule.onNodeWithText("Concepto").assertIsNotFocused().assertTextContains("Hielo")
        rule.onNodeWithText("Monto ($)").assertIsNotFocused().assertTextContains("21")
        rule.onNodeWithText("No se registró el retiro.").performScrollTo().assertIsDisplayed()
    }

    /** La misma hoja que pide un cobro: con lo ya cobrado arriba del campo, el motivo queda donde estaba el teclado. */
    @Test
    @Config(qualifiers = "w1005dp-h290dp-land")
    fun `Abrir caja suelta el teclado al confirmar para que se lea por que no abrio`() {
        conElDedo()
        val fondos = mutableListOf<Int>()
        rule.setContent {
            AvoqadoTheme { OpenDrawerSheet(onConfirm = { cents, _ -> fondos += cents }, onDismiss = {}, antes = null, revisando = false, imprimir = false) }
        }
        rule.onNodeWithText("Monto inicial ($)").performTextInput("500")
        rule.onNodeWithText("Monto inicial ($)").assertIsFocused()

        rule.onNode(hasText("Abrir caja") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Monto inicial ($)").assertIsNotFocused().assertTextContains("500")
        rule.runOnIdle { assertEquals(listOf(50_000), fondos) }
    }

    @Test
    fun `atras mientras se guarda que hara este aparato no esconde la hoja y sin guardar si la cierra`() {
        var hoja by mutableStateOf<HojaDelPapel?>(
            HojaDelPapel(
                primeraVez = false, venueId = "c123456789012345678901234", terminalId = "c223456789012345678901234", areas = emptyList(),
                areasDeMas = 0, seleccion = PapelDelAparato.Cobra, puedeConfigurar = true, ventaAMedias = false, guardando = true,
            ),
        )
        rule.setContent {
            AvoqadoTheme {
                hoja?.let { actual ->
                    PapelDelAparatoSheet(
                        estado = actual, hayRed = true, onElegir = {}, onGuardar = {}, onAhoraNo = null,
                        // Como `PapelDelAparatoGateViewModel.cerrar`: mientras guarda, no se cierra.
                        onCerrar = { if (hoja?.guardando != true) hoja = null },
                    )
                }
            }
        }
        rule.waitForIdle()

        atras()
        rule.runOnIdle { hoja = hoja?.copy(guardando = false) }
        rule.onNodeWithText("Cobra (caja)").assertIsDisplayed()

        atras()
        rule.runOnIdle { assertFalse("sin guardar, «atrás» la cierra", hoja != null) }
    }
}
