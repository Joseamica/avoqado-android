package com.avoqado.pos.pos.presentation.cart

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.presentation.giroSinComida
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:0dc01bdd:D3: en Cobrar el tipo se ve como botón, y en un negocio de comida se elige antes del primer producto. En un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class SelectorDeTipoTest {
    @get:Rule val compose = createComposeRule()

    private var venta by mutableStateOf(CartState())
    private var giro by mutableStateOf<String?>("CAFE")
    private val latte = CartItem(type = CartItemType.ProductItem("latte"), name = "Latte", unitPrice = 6500)
    private val elegir: (String) -> Unit = { venta = venta.copy(orderType = it) }

    private fun carrito() = compose.setContent {
        AvoqadoTheme {
            CartPanelView(
                cartState = venta, onCharge = {}, onClearCart = {}, deshacerVales = null, onDeshacerVales = {}, onDiscountTap = {}, onCustomerRemove = {},
                sucursal = null, onSplitPayment = {}, onRemoveStampReward = {}, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null, onOrderTypeChange = elegir,
                conTipoSinProductos = !giroSinComida(giro),
            )
        }
    }
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto).assertCountEquals(0)

    @Test fun `vacio se ofrece en una cafeteria y en un negocio sin giro, y no en una tienda de ropa ni en una estetica`() {
        carrito()
        listOf("CAFE", "OTHER", null).forEach {
            giro = it
            compose.onNodeWithText("En el local").assertHasClickAction().assertHeightIsAtLeast(48.dp)
        }
        listOf("CLOTHING", "SALON").forEach { giro = it; noSeLee("En el local") }
    }

    @Test fun `con productos sale en todos los giros`() {
        venta = CartState(items = listOf(latte))
        carrito()
        listOf("CAFE", "OTHER", "CLOTHING", "SALON").forEach { giro = it; compose.onNodeWithText("En el local").assertHasClickAction() }
    }

    @Test fun `el menu trae los cuatro y el boton dice el elegido`() {
        venta = CartState(items = listOf(latte))
        carrito()
        compose.onNodeWithText("En el local").performClick()
        listOf("Para llevar", "Entrega", "Recoger").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Para llevar").performClick()
        assertEquals("TAKEOUT", venta.orderType)
        compose.onNodeWithText("Para llevar").assertHasClickAction()
        noSeLee("En el local")
    }

    // MARK: - En el teléfono el carrito vacío no se puede abrir (Codex r1 #5): va en la pantalla de Cobrar

    /** Visto en la N86 (26-dic): al meter el primer producto se quitaba, la lista brincaba hacia arriba y el segundo toque caía en otro producto. */
    @Test fun `en el telefono se elige antes de agregar nada, y con productos no se mueve de su lugar`() {
        compose.setContent { AvoqadoTheme { TipoDeLaVenta(venta.orderType, seOfrece = !giroSinComida(giro), onOrderTypeChange = elegir) } }
        compose.onNodeWithText("En el local").performClick()
        compose.onNodeWithText("Para llevar").performClick()
        assertEquals("TAKEOUT", venta.orderType)
        venta = venta.copy(items = listOf(latte))
        compose.onNodeWithText("Para llevar").assertHasClickAction()
        giro = "SALON"
        noSeLee("Para llevar")
    }

    /** `CheckoutScreen` no se puede montar aquí (pide todos sus ViewModels): se vigila que su parte de teléfono lo pinte, antes de las pestañas. */
    @Test fun `la pantalla de Cobrar del telefono lo pone arriba de las pestanas`() {
        val telefono = File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
            .substringAfter("// iPhone-style: full-screen with bottom cart bar").substringBefore("IPhoneCartBar(")
        val selector = telefono.indexOf("TipoDeLaVenta(cartState.orderType, vendeComida")
        assertTrue(selector > 0 && selector < telefono.indexOf("tabs = pestanasTelefono"))
    }
}
