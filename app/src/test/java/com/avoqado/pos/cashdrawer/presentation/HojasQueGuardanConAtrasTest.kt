package com.avoqado.pos.cashdrawer.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.areatickets.domain.PapelDelAparato
import com.avoqado.pos.areatickets.presentation.HojaDelPapel
import com.avoqado.pos.areatickets.presentation.PapelDelAparatoSheet
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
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
