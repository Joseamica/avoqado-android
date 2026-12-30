package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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

/** hz:8241b8ca:D2: un costo con coma («1,250») no se puede leer; antes se omitía y decía «¡Producto creado!» sin costo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class CostoIlegibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun `un costo con coma no se manda y se explica`() {
        val vm = mockk<ArticlesViewModel>(relaxed = true) {
            every { categories } returns MutableStateFlow(emptyList())
            every { lecturas } returns MutableStateFlow(emptyMap())
            every { listasNegadas } returns MutableStateFlow(emptySet())
            every { isSaving } returns MutableStateFlow(false)
            every { errorMessage } returns MutableStateFlow(null)
            every { puede(any()) } returns true
            every { veCostos } returns true
        }
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        rule.onNode(hasSetTextAction() and hasText("Nombre")).performTextInput("Agua")
        rule.onNode(hasSetTextAction() and hasText("Precio")).performTextInput("20")
        rule.onNode(hasSetTextAction() and hasText("Costo")).performTextInput("1,250")
        rule.onNodeWithText("Crear").performClick()

        rule.onNodeWithText("El costo no es válido: escríbelo sin comas, por ejemplo 1250.50").assertIsDisplayed()
        verify(exactly = 0) {
            vm.createProduct(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
    }
}
