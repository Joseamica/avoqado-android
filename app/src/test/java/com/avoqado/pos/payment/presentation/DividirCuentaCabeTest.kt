package com.avoqado.pos.payment.presentation

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:2d85d6fc:D2 · Con muchos productos (o la pantalla baja) lo de arriba se quedaba con todo el alto y el botón de confirmar medía 0 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class DividirCuentaCabeTest {
    @get:Rule val compose = createComposeRule()

    private val veinte = (1..20).map {
        CartItem(id = "i$it", type = CartItemType.ProductItem("p$it"), name = "Producto $it", unitPrice = 5_000,
            automatico = AutomaticoDelRenglon("regla", "Hora feliz", 20.0, "firma", "2026-12-29T00:30:00Z"))
    }
    private val fallas = mutableListOf<String>()

    /** Se ve entero y se puede tocar. Junta las fallas para que una pantalla no esconda a la siguiente. */
    private fun revisa(que: String, nodo: SemanticsNodeInteraction): SemanticsNodeInteraction {
        runCatching {
            nodo.assertIsDisplayed()
            assertEquals("lo tapan", nodo.getUnclippedBoundsInRoot(), nodo.getBoundsInRoot())
        }.onFailure { fallas += "$que: ${it.message?.lines()?.first()} ${nodo.getUnclippedBoundsInRoot()}" }
        return nodo
    }

    private fun boton(texto: String): SemanticsNodeInteraction {
        val nodo = revisa("«$texto»", compose.onNodeWithText(texto))
        val letrero = compose.onNodeWithText(texto, useUnmergedTree = true)
        val medida = mutableListOf<TextLayoutResult>().also { letrero.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { f -> f(it) } }.single()
        if (medida.size.height < medida.multiParagraph.height - 2) fallas += "«$texto» sale cortado: ${medida.size} de ${medida.multiParagraph.height}"
        return nodo
    }

    private fun toca(texto: String) {
        val nodo = boton(texto)
        runCatching { nodo.performClick() }
        compose.waitForIdle()
    }

    private fun abre(opcion: String) {
        val nodo = compose.onNodeWithText(opcion)
        runCatching { nodo.performScrollTo() }
        revisa("la opción «$opcion»", nodo).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun atras() {
        val nodo = compose.onNodeWithText("Atrás")
        runCatching { nodo.performScrollTo() }
        revisa("«Atrás»", nodo).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun seLlegaACadaBoton(letra: Float) {
        RuntimeEnvironment.setFontScale(letra)
        val confirmado = mutableListOf<SplitConfig>()
        var propina by mutableStateOf(0)
        compose.setContent {
            AvoqadoTheme { SplitPaymentSheet(totalCents = 80_000, items = veinte, propinaQueSeQuitaCents = propina, onDismiss = {}, onConfirm = { confirmado += it }) }
        }

        abre("Por producto")
        listOf("Producto 20 x1", "Producto 1 x1").forEach { revisa(it, compose.onNodeWithText(it).performScrollTo()).performClick() }
        toca("Confirmar selección")
        atras()
        abre("Partes iguales")
        toca("Dividir en 2 partes")
        atras()
        abre("Monto personalizado")
        val campo = compose.onNode(hasSetTextAction())
        runCatching { campo.performScrollTo() }
        revisa("el monto", campo).performTextInput("100")
        toca("Cobrar $100.00")

        val todo = listOf(
            SplitConfig(SplitType.BY_PRODUCT, selectedItemIds = listOf("i20", "i1")),
            SplitConfig(SplitType.EQUAL_PARTS, numberOfParts = 2),
            SplitConfig(SplitType.CUSTOM_AMOUNT, customAmountCents = 10_000),
        )
        if (confirmado != todo) fallas += "confirmó $confirmado"
        atras()

        // Con el aviso de la propina queda todavía menos alto.
        propina = 750
        listOf("Por producto" to "Confirmar selección", "Partes iguales" to "Dividir en 2 partes", "Monto personalizado" to "Cobrar $0.00").forEach { (opcion, boton) ->
            abre(opcion)
            boton(boton)
            atras()
        }
        assertEquals("", fallas.joinToString("\n"))
    }

    @Test fun `en un celular se llega a cada boton`() = seLlegaACadaBoton(1f)
    @Test fun `en un celular, con la letra al maximo`() = seLlegaACadaBoton(2f)
    @Test @Config(qualifiers = "w1280dp-h800dp-land-mdpi") fun `en una tablet se llega a cada boton`() = seLlegaACadaBoton(1f)
    @Test @Config(qualifiers = "w1280dp-h800dp-land-mdpi") fun `en una tablet, con la letra al maximo`() = seLlegaACadaBoton(2f)
    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi") fun `en un celular acostado se llega a cada boton`() = seLlegaACadaBoton(1f)
    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi") fun `en un celular acostado, con la letra al maximo`() = seLlegaACadaBoton(2f)
}
