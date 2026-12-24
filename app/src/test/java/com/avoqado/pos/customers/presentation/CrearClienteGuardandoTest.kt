package com.avoqado.pos.customers.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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

/** hz:94a235df:D4: la X y «atrás» de «Crear cliente» seguían vivos mientras guardaba, y la persona creada no llegaba a la venta. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CrearClienteGuardandoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val guardando = MutableStateFlow(false)
    private val vm = mockk<CustomersViewModel>(relaxed = true) {
        every { isSaving } returns guardando
        every { altaTerminada } returns MutableStateFlow(null)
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

    /** Robolectric no reproduce que en Android 16 Material le gane al de adentro: se vigila que las tres hojas le quiten su «atrás». */
    @Test fun `las hojas con Crear cliente atienden su propio atras`() {
        listOf("IssueRefundSheet", "TransactionDetailSheet", "exchange/ExchangeScreen").forEach {
            assertTrue(it, "else cerrarHoja" in fuente("transactions/presentation/$it.kt"))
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
