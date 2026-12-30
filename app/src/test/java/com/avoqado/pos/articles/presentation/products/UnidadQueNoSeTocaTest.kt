package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:8241b8ca:D11: una unidad que la ficha no ofrece (BOTTLE, CASE: las acepta el catálogo maestro) se abría como «Unidad» y
 * guardar cualquier otro cambio la convertía en pieza.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class UnidadQueNoSeTocaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { categories } returns MutableStateFlow(emptyList())
        every { lecturas } returns MutableStateFlow(emptyMap())
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { isSaving } returns MutableStateFlow(false)
        every { errorMessage } returns MutableStateFlow(null)
        every { puede(any()) } returns true
    }

    private fun abrir(unidad: String?) = rule.setContent {
        val producto = ArticleProduct(id = "p1", name = "Mezcal", price = 200.0, trackInventory = true, unit = unidad)
        AvoqadoTheme { ProductDetailView(product = producto, viewModel = vm, onDismiss = {}) }
    }

    private fun enLaLista(texto: String) {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(texto))
        rule.onNodeWithText(texto).assertIsDisplayed()
    }

    private fun guardaConUnidad(unidad: String) {
        rule.onNodeWithText("Guardar").performClick()
        verify(exactly = 1) {
            vm.updateProduct(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                unit = eq(unidad), any(), any(), any(), any(), any(),
            )
        }
    }

    @Test fun `una unidad que la ficha no ofrece se ve con su nombre y se guarda igual`() {
        abrir("BOTTLE")
        enLaLista("bot")
        guardaConUnidad("BOTTLE")
    }

    @Test fun `una unidad que la app ni conoce tampoco se cambia`() {
        abrir("BARRIL_NUEVO")
        guardaConUnidad("BARRIL_NUEVO")
    }

    @Test fun `una unidad de la lista se sigue guardando igual`() {
        abrir("KILOGRAM")
        enLaLista("Kilogramo (kg)")
        guardaConUnidad("KILOGRAM")
    }

    @Test fun `quien elige otra unidad si la cambia`() {
        abrir("BOTTLE")
        enLaLista("bot")
        rule.onNodeWithText("bot").performClick()
        rule.onNodeWithText("Litro (L)").performClick()
        guardaConUnidad("LITER")
    }

    @Test fun `un producto sin unidad sigue saliendo como Unidad`() {
        abrir(null)
        enLaLista("Unidad (u)")
        guardaConUnidad("UNIT")
    }
}
