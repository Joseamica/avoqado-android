package com.avoqado.pos.estimates.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.estimates.presentation.EstimatesViewModel.EstimateItemInput
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:00e03653:D4: con «1,250» el presupuesto se creaba en $0, y una cantidad ilegible se volvía 1, sin avisar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class PresupuestoIlegibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val enviados = mutableListOf<List<EstimateItemInput>>()
    private val vm = mockk<EstimatesViewModel>(relaxed = true) {
        every { isSaving } returns MutableStateFlow(false)
        every { borrador } returns BorradorDePresupuesto()
        every { createEstimate(any(), any(), any(), any(), any(), capture(enviados), any()) } returns Unit
    }

    @Before fun abrir() = rule.setContent { AvoqadoTheme { CreateEstimateSheet(viewModel = vm, onDismiss = {}) } }

    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta))
    private fun campos(etiqueta: String) = rule.onAllNodes(hasSetTextAction() and hasText(etiqueta))
    private fun toca(texto: String) = rule.onNodeWithText(texto).performClick()
    private fun item(nombre: String, cantidad: Int, precio: Double) =
        EstimateItemInput(productName = nombre, quantity = cantidad, unitPrice = precio)

    /** «Crear» no manda nada, sale [aviso] y lo que estaba escrito se queda. */
    private fun creaYAvisa(aviso: String, tecleado: String? = null) {
        toca("Crear")
        rule.onNodeWithText("No se pudo crear").assertIsDisplayed()
        rule.onNodeWithText(aviso).assertIsDisplayed()
        assertEquals(emptyList<Any>(), enviados)
        toca("Entendido")
        tecleado?.let { campo(it).assertIsDisplayed() }
    }

    @Test fun `precio con coma o negativo no se manda, y corregido si`() {
        campo("Producto").performTextInput("Silla")
        campo("Precio").performTextInput("1,250")
        creaYAvisa("El precio de «Silla» no es válido: escríbelo sin comas, por ejemplo 1250.50", "1,250")

        campo("Precio").performTextReplacement("-5")
        creaYAvisa("El precio de «Silla» no puede ser negativo.", "-5")

        campo("Precio").performTextReplacement("1250.50")
        toca("Crear")
        assertEquals(listOf(listOf(item("Silla", 1, 1250.5))), enviados)
    }

    @Test fun `con varios productos dice cual esta mal`() {
        campo("Producto").performTextInput("Silla")
        campo("Precio").performTextInput("900")
        toca("Agregar")
        campos("Producto")[1].performTextInput("Mesa")
        campos("Precio")[1].performTextInput("12,50")
        creaYAvisa("El precio de «Mesa» no es válido: escríbelo sin comas, por ejemplo 1250.50", "12,50")
    }

    @Test fun `precio vacio avisa, y un 0 escrito si se manda`() {
        campo("Producto").performTextInput("Entrega")
        creaYAvisa("Escribe el precio de «Entrega». Si no se cobra, escribe 0.")

        campo("Precio").performTextInput("0")
        toca("Crear")
        assertEquals(listOf(listOf(item("Entrega", 1, 0.0))), enviados)
    }

    @Test fun `la cantidad no se vuelve 1 sin avisar`() {
        campo("Producto").performTextInput("Silla")
        campo("Precio").performTextInput("900")
        campo("Cant.").performTextReplacement("8")
        // Tecleado letra por letra: el «2.5» que ignoraba el punto acababa en 25 (auditoría r2).
        campo("Cant.").performTextClearance()
        for (tecla in listOf("2", ".", "5")) campo("Cant.").performTextInput(tecla)
        creaYAvisa("La cantidad de «Silla» tiene que ser un número entero de 1 en adelante, sin puntos ni comas.", "2.5")
        for (malo in listOf("-2", "2,000", "dos")) {
            campo("Cant.").performTextReplacement(malo)
            creaYAvisa("La cantidad de «Silla» tiene que ser un número entero de 1 en adelante, sin puntos ni comas.", malo)
        }

        campo("Cant.").performTextReplacement("0")
        creaYAvisa("Escribe la cantidad de «Silla».", "0")
        campo("Cant.").performTextClearance()
        creaYAvisa("Escribe la cantidad de «Silla».")

        campo("Cant.").performTextReplacement("10 ")
        toca("Crear")
        assertEquals(listOf(listOf(item("Silla", 10, 900.0))), enviados)
    }

    @Test fun `un presupuesto normal sigue igual y el renglon sin nombre no estorba`() {
        campo("Producto").performTextInput("Silla")
        campo("Precio").performTextInput("900")
        toca("Agregar")
        campos("Producto")[1].performTextInput("Mesa")
        campos("Cant.")[1].performTextReplacement("2")
        campos("Precio")[1].performTextInput("1250.50")
        toca("Agregar")
        toca("Crear")
        assertEquals(listOf(listOf(item("Silla", 1, 900.0), item("Mesa", 2, 1250.5))), enviados)
    }

    @Test fun `un renglon con precio y sin nombre no se pierde callado`() {
        campo("Producto").performTextInput("Silla")
        campo("Precio").performTextInput("900")
        toca("Agregar")
        campos("Precio")[1].performTextInput("1250")
        creaYAvisa("Escribe el producto del renglón con precio 1250, o elimínalo.", "1250")
    }
}
