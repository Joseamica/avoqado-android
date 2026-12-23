package com.avoqado.pos.pos.presentation.product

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
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.CategoriasDelAlta
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CreateProductRequest
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.SocketTimeoutException

/** hz:310453f8:D10: sin internet, «No se pudo crear» enseñaba el texto del sistema en inglés («Failed to connect to /192.168…»). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CrearProductoEnEspanolTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun guardarFalla(error: Throwable, seLee: String) {
        val repo = mockk<ProductsRepository> {
            coEvery { fetchMenuCategories() } returns CategoriasDelAlta.Lista(emptyList())
            coEvery { createProduct(any()) } returns Result.failure(error)
        }
        rule.setContent {
            AvoqadoTheme { CreateProductView(productsRepository = repo, initialName = "Agua", onProductCreated = {}, onDismiss = {}) }
        }
        rule.onNode(hasSetTextAction() and hasText("Precio", substring = true)).performTextInput("20")
        rule.onNodeWithText("Guardar").performClick()
        rule.onNodeWithText("No se pudo crear").assertIsDisplayed()
        rule.onNodeWithText(seLee).assertIsDisplayed()
    }

    @Test fun `conexion rechazada se lee como sin conexion`() =
        guardarFalla(ConnectException("Failed to connect to /10.0.0.1:3000"), "Sin conexión. Revisa la red e inténtalo de nuevo.")

    @Test fun `tiempo agotado dice que el servidor tardo`() =
        guardarFalla(SocketTimeoutException("timeout"), "El servidor tardó demasiado en responder. Inténtalo de nuevo.")

    @Test fun `el motivo del servidor en espanol se ve tal cual`() =
        guardarFalla(Exception("Ya existe un producto con ese SKU"), "Ya existe un producto con ese SKU")

    @Test fun `sin mensaje queda el texto de siempre`() =
        guardarFalla(Exception(), "No se pudo crear el producto. Intenta de nuevo.")

    // hz:310453f8:D14: si borran el SKU va uno fijo del formulario; sin él el SERVIDOR inventa otro y repetir podía duplicar.
    @Test fun `con el SKU borrado, los dos Guardar mandan el mismo`() {
        val pedidos = mutableListOf<CreateProductRequest>()
        val repo = mockk<ProductsRepository> {
            coEvery { fetchMenuCategories() } returns CategoriasDelAlta.Lista(emptyList())
            coEvery { createProduct(capture(pedidos)) } returns Result.failure(Exception())
        }
        rule.setContent {
            AvoqadoTheme {
                CreateProductView(productsRepository = repo, initialName = "Agua", initialSku = "BORRAME1", onProductCreated = {}, onDismiss = {})
            }
        }
        rule.onNode(hasSetTextAction() and hasText("Precio", substring = true)).performTextInput("20")
        rule.onNode(hasSetTextAction() and hasText("BORRAME1")).performTextClearance()
        repeat(2) {
            rule.onNodeWithText("Guardar").performClick()
            rule.onNodeWithText("Entendido").performClick()
        }

        assertEquals(2, pedidos.size)
        assertFalse(pedidos[0].sku.isNullOrBlank())
        assertEquals(pedidos[0].sku, pedidos[1].sku)
    }
}
