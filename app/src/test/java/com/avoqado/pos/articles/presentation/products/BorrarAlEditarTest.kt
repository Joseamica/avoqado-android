package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:8241b8ca:D6: borrar «Costo», «Código de barras» o «Descripción» al editar no se mandaba y decía «¡Producto actualizado!».
 * Borrar es `null` explícito; lo que no se toca no puede cambiar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class BorrarAlEditarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val completo = ArticleProduct(
        id = "p1", name = "Agua", description = "Botella de 600 ml", gtin = "7501000000001", price = 20.0, cost = 8.5,
    )

    /** Abre la ficha real (con su ViewModel real), deja que [editar] toque los campos, guarda y devuelve lo que se mandó. */
    private fun guardar(producto: ArticleProduct, editar: () -> Unit): JsonObject {
        val enviado = slot<String>()
        val repository = mockk<ArticlesRepository>(relaxed = true) {
            every { categories } returns MutableStateFlow(emptyList())
            every { errorMessage } returns MutableStateFlow(null)
            every { lecturas } returns MutableStateFlow(emptyMap())
            every { listasNegadas } returns MutableStateFlow(emptySet())
            coEvery { updateProduct("p1", capture(enviado)) } returns true
        }
        val vm = ArticlesViewModel(
            repository,
            mockk<PlanManager>(relaxed = true),
            mockk<RefreshGateFactory>(relaxed = true),
            mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } returns true },
        )
        rule.setContent { AvoqadoTheme { ProductDetailView(product = producto, viewModel = vm, onDismiss = {}) } }
        editar()
        rule.onNodeWithText("Guardar").performClick()
        rule.waitForIdle()
        return Json.parseToJsonElement(enviado.captured).jsonObject
    }

    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta))

    @Test fun `borrar costo, código y descripción los manda como null`() {
        val json = guardar(completo) {
            campo("Costo").performTextClearance()
            campo("Código de barras").performTextClearance()
            campo("Descripción (opcional)").performTextClearance()
        }

        assertEquals(JsonNull, json["cost"])
        assertEquals(JsonNull, json["gtin"])
        assertEquals(JsonNull, json["description"])
    }

    @Test fun `cambiar sólo el nombre no borra nada`() {
        val json = guardar(completo) { campo("Nombre").performTextReplacement("Agua natural") }

        assertEquals(JsonPrimitive(8.5), json["cost"])
        assertEquals("7501000000001", json.getValue("gtin").jsonPrimitive.content)
        assertEquals("Botella de 600 ml", json.getValue("description").jsonPrimitive.content)
    }

    @Test fun `lo que la ficha no traía y sigue vacío no se manda`() {
        val json = guardar(ArticleProduct(id = "p1", name = "Agua", description = "", price = 20.0)) {
            campo("Nombre").performTextReplacement("Agua natural")
        }

        assertFalse(json.containsKey("cost"))
        assertFalse(json.containsKey("gtin"))
        assertFalse(json.containsKey("description"))
    }
}
