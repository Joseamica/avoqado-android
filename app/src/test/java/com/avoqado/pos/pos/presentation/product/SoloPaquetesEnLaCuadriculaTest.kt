package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.TileSize
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:15ec4b14:D8: el negocio que sólo vende paquetes (sin categorías ni productos) veía «No hay productos» y no los podía cobrar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class SoloPaquetesEnLaCuadriculaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val tocados = mutableListOf<String>()

    private fun montar(packs: List<CreditPack>, sinCargar: FalloDeLectura? = null) {
        rule.setContent {
            AvoqadoTheme {
                CuadriculaDeProductos(
                    allProductsUnfiltered = emptyList(), categoriesUnfiltered = emptyList(), isLoading = false, familias = emptyMap(),
                    packs = packs, onPackTap = { tocados += it.id }, menuCategoryIds = null, onVerTodo = null, tileSize = TileSize.MEDIANO,
                    onProductTap = {}, onFamiliaTap = {}, sinCargar = sinCargar, onReintentar = { tocados += "reintentar" },
                )
            }
        }
        rule.waitForIdle()
    }

    @Test fun `con puros paquetes se ven y se tocan`() {
        montar(listOf(CreditPack(id = "k1", name = "Paquete de 8 clases", price = 1200.0)))
        rule.onNodeWithText("No hay productos").assertDoesNotExist()
        rule.onNodeWithText("Paquete de 8 clases").performClick()
        assertEquals(listOf("k1"), tocados)
    }

    @Test fun `sin nada que vender sigue diciendo No hay productos`() {
        montar(emptyList())
        rule.onNodeWithText("No hay productos").assertExists()
    }

    // Visto en la D3: con la app recién abierta sin internet decía «No hay productos» en el negocio que sólo vende paquetes.
    @Test fun `si no se pudieron leer lo dice y se puede reintentar`() {
        montar(emptyList(), sinCargar = FalloDeLectura.SIN_RED)
        rule.onNodeWithText("No hay productos").assertDoesNotExist()
        rule.onNodeWithText("Sin conexión").assertExists()
        rule.onNodeWithText("Reintentar").performClick()
        assertEquals(listOf("reintentar"), tocados)
    }
}
