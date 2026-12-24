package com.avoqado.pos.customers.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:94a235df:D4: la X y «atrás» de «Crear cliente» seguían vivos mientras guardaba, y la persona creada no llegaba a la venta. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CrearClienteGuardandoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val guardando = MutableStateFlow(false)
    private val terminada = MutableStateFlow<CustomersViewModel.AltaTerminada?>(null)
    private val vm = mockk<CustomersViewModel>(relaxed = true) {
        every { isSaving } returns guardando
        every { altaTerminada } returns terminada
    }
    private var abierto by mutableStateOf(true)
    private var alta by mutableStateOf<Long?>(null)
    private var atrasDeQuienLoAbre = 0

    @After fun soltar() { PantallaDelPos.guardandoAlta.value = false }

    private fun montar() {
        rule.setContent {
            AvoqadoTheme {
                if (abierto) {
                    BackHandler { atrasDeQuienLoAbre++ }   // como el panel de clientes de Cobrar, registrado antes que el formulario
                    CreateCustomerView(
                        viewModel = vm, initialPhone = null, initialName = "Ana", onCustomerCreated = {},
                        onBack = { abierto = false }, alta = alta, onAlta = { alta = it },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    /** hz:94a235df:D11: la hoja de una venta ya cobrada, con el formulario adentro. */
    private fun montarEnHoja() {
        rule.setContent {
            AvoqadoTheme {
                if (abierto) HojaDeClientes(onCerrar = { abierto = false }) {
                    CreateCustomerView(
                        viewModel = vm, initialPhone = null, initialName = "Ana", onCustomerCreated = {},
                        onBack = {}, alta = alta, onAlta = { alta = it },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun arrastrarHaciaAbajo() {
        rule.onNodeWithText("Crear cliente").performTouchInput { swipeDown(startY = 0f, endY = 500f, durationMillis = 100) }
        rule.waitForIdle()
    }

    /** En horizontal la hoja mide 640 dp al centro: el borde izquierdo es fondo. */
    private fun tocarElFondo() {
        rule.onNodeWithContentDescription("Close sheet").performTouchInput { click(Offset(10f, height / 2f)) }
        rule.waitForIdle()
    }

    private fun atrasDeLaHoja() {
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun laHojaSigue(como: String) {
        assertTrue("la hoja se cerro al $como", abierto)
        rule.onNodeWithText("Crear cliente").assertIsDisplayed()
    }

    @Test fun `la hoja no se descarta mientras guarda ni arrastrando ni tocando el fondo ni con atras`() {
        montarEnHoja()
        guardar(true)

        arrastrarHaciaAbajo(); laHojaSigue("arrastrar")
        tocarElFondo(); laHojaSigue("tocar el fondo")
        atrasDeLaHoja(); laHojaSigue("ir atras")
    }

    @Test fun `si el alta falla la hoja sigue y dice el motivo y ya se puede cerrar arrastrando`() {
        montarEnHoja()
        guardar(true)
        arrastrarHaciaAbajo()
        rule.runOnIdle { terminada.value = CustomersViewModel.AltaTerminada(numero = 1L, error = "Ese correo ya existe"); guardando.value = false }
        rule.waitForIdle()

        rule.onNodeWithText("Ese correo ya existe").assertIsDisplayed()
        rule.onNodeWithText("Entendido").performClick()
        laHojaSigue("fallar")
        arrastrarHaciaAbajo()
        assertFalse("sin guardar, arrastrar la cierra", abierto)
    }

    @Test fun `sin guardar, tocar el fondo cierra la hoja`() {
        montarEnHoja()
        tocarElFondo()
        assertFalse(abierto)
    }

    private fun atras() {
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun guardar(si: Boolean) {
        rule.runOnIdle { if (si) alta = 1L; guardando.value = si }
        rule.waitForIdle()
    }

    @Test fun `mientras guarda ni la X ni atras ni las pestanas lo sacan`() {
        montar()
        guardar(true)

        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        atras()
        assertTrue("sigue abierto", abierto)
        assertEquals("atrás no llega a quien lo abrió", 0, atrasDeQuienLoAbre)
        assertTrue("las pestañas esperan", PantallaDelPos.guardandoAlta.value)

        guardar(false)
        rule.onNodeWithContentDescription("Cerrar").assertIsEnabled()
        assertFalse(PantallaDelPos.guardandoAlta.value)
        atras()
        assertEquals(1, atrasDeQuienLoAbre)
    }

    @Test fun `al quitarse el formulario las pestanas quedan libres`() {
        montar()
        guardar(true)
        rule.runOnIdle { abierto = false }
        rule.waitForIdle()
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }

    @Test fun `un formulario nuevo no se traba por el alta de otro que se cerro`() {
        montar()
        rule.runOnIdle { guardando.value = true }   // sigue en camino la de una hoja que se cerró
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Cerrar").assertIsEnabled()
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }

    private fun fuente(ruta: String) = java.io.File("src/main/java/com/avoqado/pos/$ruta").readText()

    /** Las tres pantallas no se montan aquí: se vigila que abran la hoja probada arriba y no una suya. */
    @Test fun `el detalle, el reembolso y el cambio usan esa hoja`() {
        listOf("IssueRefundSheet", "TransactionDetailSheet", "exchange/ExchangeScreen").forEach {
            assertTrue(it, "HojaDeClientes(onCerrar = cerrarHoja)" in fuente("transactions/presentation/$it.kt"))
        }
    }

    /** Las funciones viven dentro del grafo, que no se monta aquí: se vigila que el candado vaya antes que todo. */
    @Test fun `tocar una pestana o Ver no cierra el formulario que esta guardando`() {
        val grafo = fuente("navigation/AvoqadoNavGraph.kt")
        listOf("fun navigateToTab(tab: MainTab, aSuRaiz: Boolean = false) {", "fun tocarPestana(tab: MainTab) {").forEach {
            assertTrue(it, "guardandoAlta.value) return" in grafo.substringAfter(it).substringBefore("ultimaPestana = tab").substringBefore("moreTabReselectionTick++"))
        }
        assertTrue("bandejaSolicitada && !guardandoAlta" in fuente("settings/MoreMenuScreen.kt"))
    }
}
