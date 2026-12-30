package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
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
 * hz:8241b8ca:D7: una duración que no se puede leer («1.5», «90 min») se mandaba como «sin duración», borraba la que tenía y decía
 * «¡Producto actualizado!». Con 0 o negativa el SERVIDOR la guarda y luego rechaza toda cita de ese servicio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class DuracionIlegibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { categories } returns MutableStateFlow(emptyList())
        every { lecturas } returns MutableStateFlow(emptyMap())
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { isSaving } returns MutableStateFlow(false)
        every { errorMessage } returns MutableStateFlow(null)
        every { puede(any()) } returns true
    }

    private fun abrirServicio() = rule.setContent {
        val servicio = ArticleProduct(id = "p1", name = "Corte", type = "APPOINTMENTS_SERVICE", price = 200.0, durationMinutes = 90)
        AvoqadoTheme { ProductDetailView(product = servicio, viewModel = vm, onDismiss = {}) }
    }

    private fun guardarCon(texto: String) {
        rule.onNode(hasSetTextAction() and hasText("Duración (minutos)")).performTextReplacement(texto)
        rule.onNodeWithText("Guardar").performClick()
    }

    private fun verificaGuardado(veces: Int, duracion: Int?) = verify(exactly = veces) {
        vm.updateProduct(
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            durationMinutes = duracion?.let { eq(it) } ?: isNull(), any(), any(), any(), any(),
        )
    }

    @Test fun `una duracion que no son minutos enteros mayores que cero no se manda y se explica`() {
        abrirServicio()
        listOf("1.5", "90 min", "0", "-5").forEach { texto ->
            guardarCon(texto)
            rule.onNodeWithText("La duración no es válida: escribe los minutos en número entero, por ejemplo 90").assertIsDisplayed()
            rule.onNodeWithText("Entendido").performClick()
        }
        verify(exactly = 0) {
            vm.updateProduct(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
    }

    @Test fun `vaciar la duracion a proposito sigue quitandola`() {
        abrirServicio()
        guardarCon("")
        verificaGuardado(1, null)
    }

    @Test fun `una duracion entera se manda`() {
        abrirServicio()
        guardarCon("45")
        verificaGuardado(1, 45)
    }
}
