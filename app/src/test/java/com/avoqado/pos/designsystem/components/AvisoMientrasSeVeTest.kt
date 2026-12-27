package com.avoqado.pos.designsystem.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:dcc82294:D6 · Un aviso que se acaba con la app escondida no lo leyó nadie: su tiempo corre sólo mientras se ve. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AvisoMientrasSeVeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var quitados = 0

    @After fun aLaVista() = VentanaALaVista.publicar(true)

    private fun revisar(aviso: @Composable () -> Unit, esconder: () -> Unit, volver: () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent { AvoqadoTheme { aviso() } }
        rule.mainClock.advanceTimeBy(1_000)
        esconder()
        rule.mainClock.advanceTimeBy(60_000)
        assertEquals("escondida, no se quita", 0, quitados)
        volver()
        rule.mainClock.advanceTimeBy(3_000)
        assertEquals("al volver empieza de nuevo", 0, quitados)
        rule.mainClock.advanceTimeBy(1_500)
        assertEquals("y al terminar se quita", 1, quitados)
    }
    private val rojo: @Composable () -> Unit = { AvoqadoErrorToast("No se pudo mover la cuenta", onDismiss = { quitados++ }, durationMs = 4_000) }
    private val gris: @Composable () -> Unit = { AvoqadoWarningToast("Se aplicará al sincronizar", onDismiss = { quitados++ }, durationMs = 4_000) }
    private fun ciclo(estado: Lifecycle.State) = rule.activityRule.scenario.moveToState(estado)

    @Test fun `el rojo espera a que la app vuelva`() = revisar(rojo, { ciclo(Lifecycle.State.CREATED) }, { ciclo(Lifecycle.State.RESUMED) })
    @Test fun `el gris espera a que la app vuelva`() = revisar(gris, { ciclo(Lifecycle.State.CREATED) }, { ciclo(Lifecycle.State.RESUMED) })
    /** En WINDOWS el ciclo de vida no cambia al minimizar: lo dice [VentanaALaVista]. */
    @Test fun `en WINDOWS espera a que la ventana vuelva`() = revisar(rojo, { VentanaALaVista.publicar(false) }, { VentanaALaVista.publicar(true) })
}
