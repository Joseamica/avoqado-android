package com.avoqado.pos.designsystem.components

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:1c2e2347:D7 (tableta, 22-dic): al girar con «Se necesita autorización» abierto, el teclado quedaba detrás de «Vender tarjeta» y el
 * gerente no tenía dónde teclear su código hasta cerrar el formulario.
 *
 * Protege el ORDEN de las ventanas, no cuántos cuadros espera: aquí todas vuelven en el mismo instante. Que 10 alcancen se comprueba girando
 * una tableta.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class TecladoDelGerenteAlGirarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val coordinador = ManagerOverrideCoordinator(mockk(relaxed = true))
    private val quienPide = CoroutineScope(Dispatchers.Default)

    @After fun soltar() = quienPide.cancel()

    /** Como la app: el teclado en la raíz y, dentro del armazón, un formulario a toda la pantalla con otra ventana adentro. */
    private fun abrir(teclado: @Composable () -> Unit) {
        val app: @Composable () -> Unit = {
            AvoqadoTheme {
                teclado()
                Scaffold { margen ->
                    Box(Modifier.padding(margen)) {
                        AvoqadoFullScreenModal(title = "Tarjetas de regalo", onDismiss = {}) {
                            AvoqadoDialog(title = "Cancelar venta", onDismiss = {}) { Text("Se cancelan juntas") }
                        }
                    }
                }
            }
        }
        rule.setContent(app)
        // La pantalla que nace al girar se pinta desde su `onCreate`, igual que `MainActivity`.
        rule.activity.application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks by mockk(relaxed = true) {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                    (activity as ComponentActivity).setContent(content = app)
            },
        )
        rule.waitForIdle()
    }

    private fun pedirPin() {
        quienPide.launch(start = CoroutineStart.UNDISPATCHED) { coordinador.preauthorize("giftCards:manage") }
    }

    private fun girar() {
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
    }

    /** El título de la ventana que quedó hasta arriba. */
    private fun laDeArriba(): String {
        rule.waitForIdle()
        val arriba = ShadowDialog.getLatestDialog().window!!.decorView
        return listOf("Se necesita autorización", "Cancelar venta", "Tarjetas de regalo").single {
            (rule.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().root as ViewRootForTest).view.rootView === arriba
        }
    }

    @Test fun `al girar, el teclado vuelve a quedar encima del formulario y de su ventana`() {
        abrir { TecladoDelGerente(coordinador) { null } }
        pedirPin()
        assertEquals("Se necesita autorización", laDeArriba())
        girar()
        assertEquals("Se necesita autorización", laDeArriba())
        girar()
        assertEquals("Se necesita autorización", laDeArriba())
    }

    @Test fun `con la pantalla hecha no espera, sale en el acto`() {
        abrir { TecladoDelGerente(coordinador) { null } }
        rule.mainClock.autoAdvance = false
        pedirPin()
        rule.mainClock.advanceTimeBy(48) // tres cuadros, menos de los que espera al girar
        rule.onNodeWithText("Se necesita autorización").assertExists()
    }

    /** Así estaba: si ésta deja de reproducir el error, la de arriba ya no prueba nada. */
    @Test fun `puesto a secas en la raiz, al girar queda detras`() {
        abrir {
            val prompt by coordinador.prompt.collectAsState()
            prompt?.let { ManagerOverrideSheet(prompt = it, venueId = null, onSubmit = { _, _ -> error("no se teclea") }, onDismiss = {}) }
        }
        pedirPin()
        assertEquals("Se necesita autorización", laDeArriba())
        girar()
        assertEquals("Cancelar venta", laDeArriba())
    }
}
