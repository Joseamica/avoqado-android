package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.CategoriasDelAlta
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.presentation.product.CreateProductView
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val AVISO = "El precio no es válido: escríbelo sin comas, por ejemplo 1250.50"

/** hz:8241b8ca:D4: con «1,250» el producto nacía en $0 (o conservaba el precio viejo) y decía que se guardó. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class PrecioIlegibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { searchQuery } returns MutableStateFlow("")
        every { isLoading } returns MutableStateFlow(false)
        every { isSaving } returns MutableStateFlow(false)
        every { vistaSinConexion } returns MutableStateFlow(false)
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { lecturas } returns MutableStateFlow(mapOf(ArticleSection.PRODUCTS to ArticlesRepository.Lectura.Hecha))
        every { lastSaveSuccess } returns MutableStateFlow(null)
        every { errorMessage } returns MutableStateFlow(null)
        every { puede(any()) } returns true
    }

    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta, substring = true))

    private fun altas(veces: Int, precio: Double? = null) = verify(exactly = veces) {
        vm.createProduct(
            any(), any(), any(), any(), any(), any(), if (precio == null) any() else precio,
            any(), any(), any(), any(), any(), any(), any(),
        )
    }

    @Test fun `ficha nueva con coma no se manda y se explica, y corregida si`() {
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        campo("Nombre").performTextInput("Silla")
        campo("Precio").performTextInput("1,250")
        rule.onNodeWithText("Crear").performClick()
        rule.onNodeWithText(AVISO).assertIsDisplayed()
        altas(0)

        rule.onNodeWithText("Entendido").performClick()
        campo("Precio").performTextReplacement("1250")
        rule.onNodeWithText("Crear").performClick()
        altas(1, 1250.0)
    }

    /** hz:00e03653:D5: «Precio variable» apagaba el precio y el SERVIDOR, que no tiene dónde guardarlo, dejaba el producto en $0. */
    @Test fun `la ficha no ofrece precio variable y el precio siempre se puede escribir`() {
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        campo("Precio").performScrollTo().assertIsEnabled()
        rule.onNodeWithText("Tipo de precio").assertDoesNotExist()
        rule.onNodeWithText("Precio fijo").assertDoesNotExist()
    }

    /** hz:00e03653:D5: sin «Precio variable», quien no sabe el precio lo deja vacío: también nacía en $0 y decía «¡Producto creado!». */
    @Test fun `ficha nueva sin precio lo pide, y un cero escrito si pasa`() {
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        campo("Nombre").performTextInput("Silla")
        rule.onNodeWithText("Crear").performClick()
        rule.onNodeWithText("Escribe el precio del producto.").assertIsDisplayed()
        altas(0)

        rule.onNodeWithText("Entendido").performClick()
        campo("Precio").performTextInput("0")
        rule.onNodeWithText("Crear").performClick()
        altas(1, 0.0)
    }

    @Test fun `la fila rapida sin precio lo pide y conserva el nombre`() {
        rule.setContent { AvoqadoTheme { ProductListView(viewModel = vm) } }
        rule.onAllNodes(hasSetTextAction())[1].performTextInput("Silla")
        rule.onAllNodes(hasSetTextAction())[2].performImeAction()
        rule.onNodeWithText("Escribe el precio del producto.").assertIsDisplayed()
        altas(0)

        rule.onNodeWithText("Entendido").performClick()
        campo("Silla").assertIsDisplayed()
    }

    @Test fun `al editar con coma no se manda y se explica`() {
        val silla = ArticleProduct(id = "p1", name = "Silla", price = 900.0)
        rule.setContent { AvoqadoTheme { ProductDetailView(product = silla, viewModel = vm, onDismiss = {}) } }
        campo("Precio").performTextReplacement("1,250")
        rule.onNodeWithText("Guardar").performClick()
        rule.onNodeWithText(AVISO).assertIsDisplayed()
        verify(exactly = 0) {
            vm.updateProduct(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
    }

    @Test fun `la fila rapida con coma se explica y conserva lo tecleado`() {
        rule.setContent { AvoqadoTheme { ProductListView(viewModel = vm) } }
        // [0] buscar, [1] nombre, [2] precio.
        rule.onAllNodes(hasSetTextAction())[1].performTextInput("Silla")
        rule.onAllNodes(hasSetTextAction())[2].performTextInput("1,250")
        rule.onAllNodes(hasSetTextAction())[2].performImeAction()
        rule.onNodeWithText(AVISO).assertIsDisplayed()
        altas(0)

        rule.onNodeWithText("Entendido").performClick()
        campo("Silla").assertIsDisplayed()
        campo("1,250").performTextReplacement("1250")
        campo("1250").performImeAction()
        altas(1, 1250.0)
    }

    @Test fun `crear desde Cobrar con coma se explica en vez de no hacer nada`() {
        val repo = mockk<ProductsRepository> { coEvery { fetchMenuCategories() } returns CategoriasDelAlta.Lista(emptyList()) }
        rule.setContent {
            AvoqadoTheme { CreateProductView(productsRepository = repo, initialName = "Silla", onProductCreated = {}, onDismiss = {}) }
        }
        campo("Precio").performTextInput("1,250")
        rule.onNodeWithText("Guardar").performClick()
        rule.onNodeWithText(AVISO).assertIsDisplayed()
        coVerify(exactly = 0) { repo.createProduct(any()) }
    }

    @Test fun `que se puede mandar y que no`() {
        for (ok in listOf("", "  ", "0", "20", "1250.50", ".5", "1.25E7")) assertNull(ok, avisoDeImporte("precio", ok))
        for (malo in listOf("1,250", "12,50", "$20", "veinte", "NaN", "Infinity")) assertEquals(malo, AVISO, avisoDeImporte("precio", malo))
        assertEquals("El costo no puede ser negativo.", avisoDeImporte("costo", "-5"))
    }
}
