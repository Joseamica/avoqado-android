package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleCategory
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:8241b8ca:D10: al editar, «Sin categoría» no se mandaba: decía «¡Producto actualizado!» y el producto seguía en la suya. En la
 * base la categoría es obligatoria, así que ahí ya no se ofrece. Al crear sí (el SERVIDOR le pone una).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class SinCategoriaAlEditarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Abre la ficha real y despliega el selector tocando el valor que muestra. */
    private fun abrirSelector(producto: ArticleProduct?, seVe: String) {
        val repository = mockk<ArticlesRepository>(relaxed = true) {
            every { categories } returns MutableStateFlow(listOf(ArticleCategory(id = "c1", name = "Bebidas")))
            every { errorMessage } returns MutableStateFlow(null)
        }
        val vm = ArticlesViewModel(
            repository,
            mockk<PlanManager>(relaxed = true),
            mockk<RefreshGateFactory>(relaxed = true),
            mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } returns true },
        )
        rule.setContent { AvoqadoTheme { ProductDetailView(product = producto, viewModel = vm, onDismiss = {}) } }
        rule.onNodeWithText(seVe).performClick()
        rule.waitForIdle()
    }

    @Test fun `al editar no se ofrece Sin categoria`() {
        abrirSelector(ArticleProduct(id = "p1", name = "Agua", categoryId = "c1"), seVe = "Bebidas")

        rule.onAllNodesWithText("Bebidas").assertCountEquals(2) // el campo y la opción: el menú sí se abrió
        rule.onAllNodesWithText("Sin categoría").assertCountEquals(0)
    }

    // Una categoría apagada no viene en la lista: sin la del propio producto, el campo diría «Sin categoría» y no habría cómo volver.
    @Test fun `la categoria apagada del producto sigue en su selector`() {
        abrirSelector(
            ArticleProduct(id = "p1", name = "Huevos", categoryId = "c2", category = ArticleCategory(id = "c2", name = "Desayunos")),
            seVe = "Desayunos",
        )

        rule.onAllNodesWithText("Desayunos").assertCountEquals(2) // el campo y la opción
    }

    @Test fun `al crear se sigue ofreciendo`() {
        abrirSelector(producto = null, seVe = "Sin categoría")

        rule.onAllNodesWithText("Sin categoría").assertCountEquals(2) // el campo y la opción
    }
}
