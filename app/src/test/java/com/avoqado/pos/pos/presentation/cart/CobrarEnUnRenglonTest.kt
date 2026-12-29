package com.avoqado.pos.pos.presentation.cart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.PANEL_DE_DOS_MITADES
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

    @Test fun `con un importe grande los dos botones del carrito se leen en un renglon`() = losDosEnUnRenglon()

    /** hz:2eb4740a:D12: con la tableta parada el carrito mide la mitad de la pantalla (300 dp) y «Cobrar $254.15» se partía, a la izquierda. */
    @Test
    @Config(qualifiers = "w600dp-h1005dp-port-tvdpi")
    fun `con la tableta parada tambien, y Cobrar se queda abajo`() = losDosEnUnRenglon(ancho = 300.dp, apilados = true)

    /** El panel más angosto que conserva los botones a la mitad (PANEL_DE_DOS_MITADES). */
    @Test
    @Config(qualifiers = "w960dp-h600dp-land-mdpi")
    fun `en la tableta acostada siguen a la mitad y en un renglon`() {
        losDosEnUnRenglon(ancho = PANEL_DE_DOS_MITADES)
        val (guardar, cobrar) = listOf("Guardar carrito", "Cobrar \$12,850.00").map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        assertEquals((cobrar.right - cobrar.left).value, (guardar.right - guardar.left).value, 1f)
    }

    private fun losDosEnUnRenglon(ancho: Dp = Dp.Unspecified, apilados: Boolean = false) {
        val venta = CartState(items = listOf(CartItem(type = CartItemType.ProductItem("p"), name = "Paquete", unitPrice = 1_285_000)))
        compose.setContent {
            AvoqadoTheme {
                Box(Modifier.width(ancho)) {
                    CartPanelView(
                        cartState = venta, onCharge = {}, onClearCart = {}, deshacerVales = null, onDeshacerVales = {}, onDiscountTap = {}, onCustomerRemove = {},
                        sucursal = null, onSplitPayment = {}, onRemoveStampReward = {}, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                        onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null, conTipoSinProductos = false,
                    )
                }
            }
        }
        enUnRenglonCompleto("Cobrar ${venta.totalDisplay}")
        enUnRenglonCompleto("Guardar carrito")
        val guardar = compose.onNodeWithText("Guardar carrito").getUnclippedBoundsInRoot()
        val cobrar = compose.onNodeWithText("Cobrar ${venta.totalDisplay}").getUnclippedBoundsInRoot()
        if (apilados) {
            assertTrue("«Cobrar» se queda abajo", guardar.bottom <= cobrar.top)
            assertEquals("los dos toman todo el ancho", (cobrar.right - cobrar.left).value, (guardar.right - guardar.left).value, 1f)
            return
        }
        // Los dos a la misma altura: uno tenía alto fijo y el otro alto mínimo, y quedaban 2 dp desfasados (visto en la N86).
        assertEquals("los dos botones empiezan a la misma altura", cobrar.top.value, guardar.top.value, 0.1f)
        assertEquals("los dos botones acaban a la misma altura", cobrar.bottom.value, guardar.bottom.value, 0.1f)
    }
}
