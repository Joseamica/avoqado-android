package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.discounts.DiscountFormSheet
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

/**
 * hz:2eb4740a:D14: un descuento «por producto» sin ninguno elegido es de TODOS (así lo crea el DASHBOARD y lo lee el SERVIDOR). Aquí «Guardar»
 * quedaba apagado, y elegir uno para poder guardar lo dejaba sólo en ése sin decirlo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class DescuentoDeTodosLosProductosTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { products } returns MutableStateFlow(listOf(ArticleProduct(id = "p1", name = "Corte"), ArticleProduct(id = "p2", name = "Tinte")))
        every { categories } returns MutableStateFlow(emptyList())
        every { lecturas } returns MutableStateFlow(emptyMap())
        every { isSaving } returns MutableStateFlow(false)
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { errorMessage } returns MutableStateFlow(null)
        every { puedeLeerElMenu } returns true
        every { puede(any()) } returns true
    }

    private val deTodos = AdminDiscount(id = "d1", name = "Martes", value = 10.0, scope = "ITEM", targetItemIds = emptyList())
    private val esDeTodos = "Es para todos los productos. Elige alguno sólo si quieres limitarlo."
    private val dejaDeSerlo = "Al guardar, dejará de ser para todos: sólo aplicará a lo que elegiste."

    private fun abrir(descuento: AdminDiscount?) =
        rule.setContent { AvoqadoTheme { DiscountFormSheet(discount = descuento, viewModel = vm, onDismiss = {}) } }

    private fun toca(texto: String) = rule.onNodeWithText(texto).performClick()

    private fun guardado(productos: List<String>, enviarAlcance: Boolean) = verify(exactly = 1) {
        vm.updateDiscount(any(), any(), any(), any(), any(), any(), any(), productos, any(), enviarAlcance, any(), any(), any())
    }

    @Test fun `cambiarle el nombre se guarda y sigue siendo de todos`() {
        abrir(deTodos)
        rule.onNodeWithText(esDeTodos).assertIsDisplayed()
        rule.onNode(hasSetTextAction() and hasText("Nombre del descuento")).performTextReplacement("Miércoles")
        toca("Guardar")
        guardado(emptyList(), enviarAlcance = false)
    }

    @Test fun `elegir uno avisa que deja de ser de todos, y quitarlo lo regresa`() {
        abrir(deTodos)
        toca("Corte")
        rule.onNodeWithText(dejaDeSerlo).assertIsDisplayed()
        toca("Corte")
        rule.onNodeWithText(esDeTodos).assertIsDisplayed()
        toca("Tinte")
        toca("Guardar")
        guardado(listOf("p2"), enviarAlcance = true)
    }

    @Test fun `uno con productos que se queda sin ninguno no se guarda como de todos`() {
        abrir(deTodos.copy(targetItemIds = listOf("p1")))
        toca("Corte")
        rule.onNodeWithText("Guardar").assertIsNotEnabled()
        rule.onNodeWithText(esDeTodos).assertDoesNotExist()
        toca("Tinte")
        rule.onNodeWithText(dejaDeSerlo).assertDoesNotExist()
        rule.onNodeWithText("Guardar").assertIsEnabled()
    }

    @Test fun `uno de la cuenta que pasa a productos pide elegir`() {
        abrir(deTodos.copy(scope = "ORDER"))
        toca("Producto")
        rule.onNodeWithText("Guardar").assertIsNotEnabled()
    }

    @Test fun `la lista dice que es de todos`() {
        assertEquals("Todos los productos", deTodos.alcanceEnTexto)
        assertEquals("Todos los productos", deTodos.copy(targetItemIds = null).alcanceEnTexto)
        assertEquals("Producto", deTodos.copy(targetItemIds = listOf("p1")).alcanceEnTexto)
        assertEquals("Cuenta", deTodos.copy(scope = "ORDER").alcanceEnTexto)
    }
}
