package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.presentation.checkout.TileSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:94a235df:D5: con una categoría abierta en «Todos los productos», «atrás» minimizaba el POS en vez de volver a las categorías. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasCierraCategoriaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var encima by mutableStateOf(false)
    private var alFondo = 0

    private fun montar() {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en el aparato lo hace `atrasNoCierraLaCaja`
            })
        }
        rule.setContent {
            AvoqadoTheme {
                CuadriculaDeProductos(
                    allProductsUnfiltered = listOf(Product(id = "p1", name = "Cafe", priceValue = 40.0, categoryId = "a")),
                    categoriesUnfiltered = listOf(ProductCategory("a", "Bebidas")), isLoading = false, familias = emptyMap(),
                    packs = emptyList(), onPackTap = null, menuCategoryIds = null, onVerTodo = null, tileSize = TileSize.MEDIANO,
                    onProductTap = {}, onFamiliaTap = {},
                )
                if (encima) BackHandler { encima = false }   // la ficha, «Peso» o el escáner abiertos sobre la categoría
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Bebidas").performClick()
        rule.onNodeWithText("Cafe").assertExists()
    }

    private fun atras() {
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test fun `atras regresa a las categorias y el segundo ya sale como siempre`() {
        montar()
        atras()
        rule.onNodeWithText("Cafe").assertDoesNotExist()
        rule.onNodeWithText("Bebidas").assertExists()
        assertEquals(0, alFondo)

        atras()
        assertEquals(1, alFondo)
    }

    @Test fun `lo que se abra encima de la categoria se cierra primero`() {
        montar()
        rule.runOnIdle { encima = true }
        atras()
        rule.onNodeWithText("Cafe").assertExists()

        atras()
        rule.onNodeWithText("Cafe").assertDoesNotExist()
        assertEquals(0, alFondo)
    }

    /** En el teléfono «Ver cuenta» tapa el menú de la mesa: su «atrás» tiene que registrarse al abrirse, después del de la categoría. */
    @Test fun `la cuenta de la mesa en telefono atiende atras antes que la categoria de abajo`() {
        val fuente = File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        val cuenta = fuente.substringAfter("            if (showPhoneCheck) {\n", "").substringBefore("Box(modifier")
        assertTrue("BackHandler(enabled = !showPayment) { showPhoneCheck = false }" in cuenta)
    }

    /** El cobro vive dentro de `CheckoutScreen`, que no se monta aquí: se vigila que se trague el «atrás» antes de su pantalla. */
    @Test fun `con el cobro abierto atras no cierra la categoria de abajo`() {
        val cobro = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
            .substringAfter("// Payment flow overlay (full screen").substringBefore("PaymentFlowScreen(")
        assertTrue("BackHandler {}" in cobro)
    }
}
