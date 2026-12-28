package com.avoqado.pos.pos.presentation.cart

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:0dc01bdd:D13: en un aparato de 360 dp de ancho (N86 o celular) «Cobrar $800.00» salía en dos renglones, pegado a las orillas. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales: con el modo viejo nada se parte
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class CobrarEnUnRenglonTest {
    @get:Rule val compose = createComposeRule()

    private fun enUnRenglonCompleto(texto: String) {
        val medidas = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(texto, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medidas) }
        val medida = medidas.single()
        assertEquals(texto, 1, medida.lineCount)
        assertTrue("«$texto» sale cortado", medida.size.width >= medida.multiParagraph.maxIntrinsicWidth.toInt())
    }

    @Test fun `con un importe grande los dos botones del carrito se leen en un renglon`() {
        val venta = CartState(items = listOf(CartItem(type = CartItemType.ProductItem("p"), name = "Paquete", unitPrice = 1_285_000)))
        compose.setContent {
            AvoqadoTheme {
                CartPanelView(
                    cartState = venta, onCharge = {}, onClearCart = {}, deshacerVales = null, onDeshacerVales = {}, onDiscountTap = {}, onCustomerRemove = {},
                    sucursal = null, onSplitPayment = {}, onRemoveStampReward = {}, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                    onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null, conTipoSinProductos = false,
                )
            }
        }
        enUnRenglonCompleto("Cobrar ${venta.totalDisplay}")
        enUnRenglonCompleto("Guardar carrito")
        // Los dos a la misma altura: uno tenía alto fijo y el otro alto mínimo, y quedaban 2 dp desfasados (visto en la N86).
        val guardar = compose.onNodeWithText("Guardar carrito").getUnclippedBoundsInRoot()
        val cobrar = compose.onNodeWithText("Cobrar ${venta.totalDisplay}").getUnclippedBoundsInRoot()
        assertEquals("los dos botones empiezan a la misma altura", cobrar.top.value, guardar.top.value, 0.1f)
        assertEquals("los dos botones acaban a la misma altura", cobrar.bottom.value, guardar.bottom.value, 0.1f)
    }
}
