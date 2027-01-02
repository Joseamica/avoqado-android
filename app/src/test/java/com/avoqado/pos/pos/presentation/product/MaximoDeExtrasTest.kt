package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.SelectedModifier
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:nube0000:na4a64f4: con «Hasta 1», las casillas de un producto suelto dejaban marcar dos y las cobraban. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class MaximoDeExtrasTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val agregados = mutableListOf<List<SelectedModifier>>()

    private fun ficha(maximo: Int?, requerido: Boolean = false, minimo: Int = 0, varias: Boolean = true) {
        // El reloj de Robolectric arranca casi en 0 y la ficha toma el primer toque como doble (< 800 ms desde 0).
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
        val salsas = ModifierGroupData(
            id = "g1", name = "Salsas", required = requerido, allowMultiple = varias, minSelections = minimo, maxSelections = maximo,
            modifiers = listOf(Modifier(id = "m1", name = "Verde"), Modifier(id = "m2", name = "Roja"), Modifier(id = "m3", name = "Habanero")),
        )
        val producto = Product(
            id = "p1", name = "Flautas", priceValue = 80.0,
            modifierGroups = listOf(ProductModifierGroupEntry(id = "e1", groupId = "g1", group = salsas)),
        )
        rule.setContent {
            AvoqadoTheme {
                ProductDetailPanel(
                    isTablet = true, product = producto, onAddToCart = { _, extras, _, _, _, _, _, _ -> agregados += extras }, onDismiss = {},
                )
            }
        }
    }

    private fun tocar(opcion: String) = rule.onNodeWithText(opcion).performClick()

    private fun agregar(): List<String> {
        rule.onNodeWithText("Agregar al carrito").performSemanticsAction(SemanticsActions.OnClick)
        return agregados.single().map { it.modifierName }
    }

    @Test fun `al llegar al maximo las demas se apagan y no entran`() {
        ficha(maximo = 2)
        rule.onNodeWithText("Hasta 2").assertExists()
        tocar("Verde")
        rule.onNodeWithText("Habanero").assertIsEnabled()
        tocar("Roja")
        rule.onNodeWithText("Habanero").assertIsNotEnabled()
        tocar("Habanero")
        assertEquals(listOf("Verde", "Roja"), agregar())
    }

    @Test fun `quitar una deja elegir otra`() {
        ficha(maximo = 1)
        tocar("Verde")
        rule.onNodeWithText("Verde").assertIsEnabled()
        tocar("Verde")
        tocar("Roja")
        assertEquals(listOf("Roja"), agregar())
    }

    @Test fun `sin maximo no hay letrero ni tope`() {
        ficha(maximo = null)
        rule.onNodeWithText("Hasta", substring = true).assertDoesNotExist()
        listOf("Verde", "Roja", "Habanero").forEach(::tocar)
        assertEquals(3, agregar().size)
    }

    @Test fun `elige una sigue cambiando de opcion al tocar otra`() {
        ficha(maximo = 1, varias = false)
        rule.onNodeWithText("Hasta", substring = true).assertDoesNotExist()
        tocar("Verde")
        tocar("Roja")
        assertEquals(listOf("Roja"), agregar())
    }

    /** Un menú importado puede traer un máximo menor que el mínimo: el tope sube al mínimo, o el producto no se podría vender. */
    @Test fun `un obligatorio con maximo imposible se puede vender`() {
        ficha(maximo = 0, requerido = true, minimo = 1)
        tocar("Verde")
        rule.onNodeWithText("Roja").assertIsNotEnabled()
        assertEquals(listOf("Verde"), agregar())
    }
}
