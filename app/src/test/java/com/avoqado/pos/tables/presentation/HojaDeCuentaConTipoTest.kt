package com.avoqado.pos.tables.presentation

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:0dc01bdd:D3: «+ Abrir cuenta» pregunta cómo se entrega; quien pasa a recoger no trae comensales. En un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class HojaDeCuentaConTipoTest {
    @get:Rule val compose = createComposeRule()

    private val hoja = HojaDeCuenta()
    private val abiertas = mutableListOf<Triple<String, Int, String>>()
    private fun hojaAbierta() = compose.setContent {
        AvoqadoTheme { AbrirCuentaSheet(TableActionState.Idle, onAbrir = { nombre, comensales -> abiertas += Triple(nombre, comensales, hoja.tipo) }, hoja = hoja) }
    }
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto).assertCountEquals(0)

    @Test fun `trae los cuatro tipos, empieza En el local y para comer aqui sigue igual`() {
        hojaAbierta()
        compose.onNodeWithText("Tipo de pedido").assertExists()
        compose.onNodeWithText("En el local").assertIsSelected()
        listOf("Para llevar", "Entrega", "Recoger").forEach { compose.onNodeWithText(it).assertIsNotSelected() }
        compose.onNode(hasSetTextAction()).performTextInput("Ana")
        compose.onNodeWithText("Comensales").assertExists()
        compose.onNodeWithText("Abrir").performScrollTo().performClick()
        assertEquals(listOf(Triple("Ana", 2, "DINE_IN")), abiertas)
    }

    @Test fun `con Recoger no pregunta comensales y abre sin ellos, con el boton y con Listo del teclado`() {
        hojaAbierta()
        compose.onNode(hasSetTextAction()).performTextInput("Ana")
        compose.onNodeWithText("Recoger").performClick()
        compose.onNodeWithText("Recoger").assertIsSelected()
        noSeLee("Comensales"); noSeLee("Sin comensales")
        compose.onNodeWithText("Abrir").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performImeAction()
        assertEquals(List(2) { Triple("Ana", 0, "PICKUP") }, abiertas)

        compose.onNodeWithText("En el local").performClick()
        compose.onNodeWithText("Comensales").assertExists()
        compose.onNodeWithText("2").assertExists()
    }

    @Test fun `la hoja de la siguiente cuenta empieza otra vez En el local`() {
        hoja.tipo = "PICKUP"
        hoja.empezar()
        assertEquals("DINE_IN", hoja.tipo)
    }

    @Test fun `la ventana del plano abre la cuenta con el tipo elegido`() {
        hoja.empezar(); hoja.nombre = "Ana"
        val plano = mockk<TablesViewModel>(relaxed = true) {
            every { hojaDeCuenta } returns hoja
            every { actionState } returns MutableStateFlow(TableActionState.Idle)
        }
        compose.setContent { AvoqadoTheme { VentanaAbrirCuenta(plano) {} } }
        // En Robolectric el toque por coordenadas no atina dentro de una hoja (`VentanaSinDisparosDeLaPistolaTest`).
        listOf("Para llevar", "Abrir").forEach { compose.onNodeWithText(it).performSemanticsAction(SemanticsActions.OnClick) }
        verify { plano.abrirCuenta("Ana", 0, "TAKEOUT", any()) }
    }
}
