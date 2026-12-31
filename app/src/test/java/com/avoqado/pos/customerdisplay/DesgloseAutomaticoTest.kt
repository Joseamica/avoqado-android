package com.avoqado.pos.customerdisplay

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tables.presentation.tresConDiezMenos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:3d4be3d8:D3: el cliente lee en su pantalla el nombre del descuento que puso la caja, no un «Descuento» suelto. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w853dp-h533dp-land")
class DesgloseAutomaticoTest {
    @get:Rule val compose = createComposeRule()

    private val cafe = CartItem(
        id = "cafe", type = CartItemType.ProductItem("p"), name = "Café", unitPrice = 5_000,
        automatico = AutomaticoDelRenglon("regla", "Hora feliz", 20.0, "firma", "2026-12-29T00:30:00Z"),
    )

    @Test
    fun `mientras la caja agrega y al cobrar se lee su nombre bajo el producto`() {
        val pantalla = CustomerDisplayState().apply { setPresenting(true) }
        compose.setContent { AvoqadoTheme { CustomerDisplayScreen(pantalla, onTip = {}) } }
        val venta = CartState(items = listOf(cafe))

        compose.runOnIdle { pantalla.showCart(venta) }
        compose.onNodeWithText("Hora feliz −$10.00").assertIsDisplayed()
        compose.onNodeWithText("$40.00").assertIsDisplayed()

        compose.runOnIdle { pantalla.show(desgloseDelCobro(venta, tipCents = 0, premioCents = 0, esPagoCompleto = true, montoACobrarCents = 4_000)) }
        compose.onNodeWithText("Hora feliz −$10.00").assertIsDisplayed()
    }

    /** hz:2eb4740a:D14 */
    @Test
    fun `P1 un monto en 3 piezas se lee como 30 pesos menos y un total de 120`() {
        val pantalla = CustomerDisplayState().apply { setPresenting(true) }
        compose.setContent { AvoqadoTheme { CustomerDisplayScreen(pantalla, onTip = {}) } }
        val venta = CartState(items = listOf(tresConDiezMenos))

        compose.runOnIdle { pantalla.showCart(venta) }
        listOf("Promo de la tarde −$30.00", "$120.00").forEach { compose.onNodeWithText(it).assertIsDisplayed() }

        compose.runOnIdle { pantalla.show(desgloseDelCobro(venta, tipCents = 0, premioCents = 0, esPagoCompleto = true, montoACobrarCents = 12_000)) }
        compose.onNodeWithText("Promo de la tarde −$30.00").assertIsDisplayed()
    }

    @Test
    fun `quitado o en cero no se nombra, y con cortesia solo se lee la cortesia`() {
        assertNull(detalleDeLinea(cafe.copy(automaticoQuitado = true)))
        assertNull(detalleDeLinea(cafe.copy(unitPrice = 1)))
        assertEquals("Cortesía", detalleDeLinea(cafe.copy(isCortesia = true)))
    }
}
