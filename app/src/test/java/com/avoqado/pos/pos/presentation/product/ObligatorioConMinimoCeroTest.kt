package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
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

/** hz:00e03653:D12: «Requerido 0/1» en rojo y «Agregar» dejaba pasar el producto sin elegir (la cocina no sabía el término). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class ObligatorioConMinimoCeroTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val agregados = mutableListOf<List<SelectedModifier>>()

    private fun ficha(requerido: Boolean, conOtroSinOpciones: Boolean = false) {
        // El reloj de Robolectric arranca casi en 0 y la ficha toma el primer toque como doble (< 500 ms desde 0).
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
        val termino = ModifierGroupData(
            id = "g1", name = "Término", required = requerido, minSelections = 0, maxSelections = 1,
            modifiers = listOf(Modifier(id = "m1", name = "Medio"), Modifier(id = "m2", name = "Bien cocido")),
        )
        val carne = Product(
            id = "p1", name = "Hamburguesa", priceValue = 120.0,
            modifierGroups = listOfNotNull(
                ProductModifierGroupEntry(id = "e1", groupId = "g1", group = termino),
                ProductModifierGroupEntry(
                    id = "e2", groupId = "g2",
                    group = ModifierGroupData(id = "g2", name = "Pan", required = true, minSelections = 0, modifiers = emptyList()),
                ).takeIf { conOtroSinOpciones },
            ),
        )
        rule.setContent {
            AvoqadoTheme {
                ProductDetailPanel(
                    isTablet = true, product = carne, onAddToCart = { _, extras, _, _, _, _, _, _ -> agregados += extras }, onDismiss = {},
                )
            }
        }
    }

    @Test fun `sin elegir no se agrega, y al elegir si`() {
        ficha(requerido = true)
        rule.onNodeWithText("Requerido 0/1").assertExists()
        rule.onNodeWithText("Agregar al carrito").assertIsNotEnabled()

        rule.onNodeWithText("Medio").performClick()
        rule.onNodeWithText("Agregar al carrito").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("Medio"), agregados.single().map { it.modifierName })
    }

    @Test fun `uno opcional sigue sin pedir nada`() {
        ficha(requerido = false)
        rule.onNodeWithText("Agregar al carrito").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, agregados.size)
    }

    /** Auditoría r1 #1: con todas sus opciones archivadas pedía «Falta elegir: Pan» sin nada que tocar, y el producto no se podía vender. */
    @Test fun `un obligatorio sin opciones no frena la venta`() {
        ficha(requerido = false, conOtroSinOpciones = true)
        rule.onNodeWithText("Pan").assertDoesNotExist()
        rule.onNodeWithText("Agregar al carrito").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, agregados.size)
    }
}
