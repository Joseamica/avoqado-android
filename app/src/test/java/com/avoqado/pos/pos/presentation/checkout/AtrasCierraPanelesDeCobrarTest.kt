package com.avoqado.pos.pos.presentation.checkout

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.product.WeightCapturePanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:94a235df:D2: con la ventana de pesar, el detalle de un renglón, el carrito del teléfono o «Clientes», «atrás» minimizaba el POS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasCierraPanelesDeCobrarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var abierto by mutableStateOf(true)
    private var alFondo = 0

    private fun montar(panel: @Composable () -> Unit) {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en el aparato lo hace `atrasNoCierraLaCaja`
            })
        }
        rule.setContent { AvoqadoTheme { if (abierto) panel() } }
        rule.waitForIdle()
    }

    private fun atras() {
        rule.waitForIdle()   // el «atrás» de la nota se prende al recomponer
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun cerroSinSalir() {
        atras()
        assertFalse(abierto)
        assertEquals(0, alFondo)
    }

    private fun pesar(tableta: Boolean) = montar {
        WeightCapturePanel(
            product = Product(id = "p1", name = "Queso", priceValue = 200.0, soldByWeight = true),
            isTablet = tableta,
            onAdd = {},
            onDismiss = { abierto = false },
        )
    }

    private fun renglon(tableta: Boolean = true) = montar {
        CartItemDetailPanel(
            item = CartItem(type = CartItemType.CustomAmount, name = "Agua", unitPrice = 2000),
            isTablet = tableta,
            tipoDeLaVenta = null,
            onUpdateQuantity = {},
            onUpdateNote = {},
            onToggleCortesia = { _, _ -> },
            onUpdatePriceAdjustment = {},
            onDelete = {},
            onDismiss = { abierto = false },
        )
    }

    @Test fun `en tableta atras cierra la ventana de pesar`() {
        pesar(tableta = true)
        cerroSinSalir()
    }

    @Test fun `en telefono atras cierra la ventana de pesar`() {
        pesar(tableta = false)
        cerroSinSalir()
    }

    @Test fun `atras cierra el detalle de un renglon`() {
        renglon()
        cerroSinSalir()
    }

    @Test fun `en la nota del renglon sin cambios atras regresa al detalle`() {
        renglon()
        rule.onNodeWithText("Nota del producto").performClick()
        atras()
        assertTrue("sigue el detalle", abierto)
        rule.onNodeWithText("Quitar producto").assertExists()
        cerroSinSalir()
    }

    /** Como la ficha del producto (hz:310453f8:D12): la nota sin guardar no se pierde por un «atrás». */
    @Test fun `con la nota del renglon a medio escribir atras no la borra`() {
        renglon()
        rule.onNodeWithText("Nota del producto").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("sin hielo")
        atras()
        assertTrue(abierto)
        rule.onNodeWithText("sin hielo").assertExists()
        assertEquals(0, alFondo)
    }

    @Test fun `atras cierra el carrito del telefono`() {
        montar {
            IPhoneCartSheet(
                cartState = CartState(),
                buscandoCliente = false,
                saldoSinConfirmar = null,
                onItemTap = {},
                onCharge = {},
                onClearCart = {},
                onSaveCart = {},
                onAddCustomAmount = {},
                onTarjetaDeRegalo = null,
                onUsarPuntos = null,
                onRemoveItem = {},
                deshacerVales = null,
                onDeshacerVales = {},
                onDiscountTap = {},
                staffName = "Caja",
                onStaffTap = {},
                sucursal = null,
                conTipoSinProductos = false,
                onSplitPayment = {},
                onRemoveStampReward = {},
                premioEditable = true,
                avisoDescuentoDelCliente = null,
                onQuitarDescuentoDelCliente = {},
                onAccionDescuentoDelCliente = {},
                anticiposDelCliente = {},
                onCustomerRemove = {},
                clienteQuitable = true,
                premioPorVer = null,
                onDismiss = { abierto = false },
            )
        }
        cerroSinSalir()
    }

    /** «Clientes» vive suelto dentro de `CheckoutScreen`, que no se puede montar aquí: se vigila que atienda su «atrás». */
    @Test fun `Clientes de Cobrar atiende su atras y el alta regresa a la lista`() {
        val panel = File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
            .substringAfter("if (showCustomersSheet) {\n        val cerrarClientes")
            .substringBefore("CreateCustomerView(")
        assertTrue("BackHandler" in panel)
        assertTrue("if (showCreateCustomer) showCreateCustomer = false else cerrarClientes()" in panel)
    }

    /** hz:94a235df:D8: el carrito de teléfono es opaco; el detalle de un renglón se tiene que componer después para verse. */
    @Test fun `el detalle de un renglon se dibuja encima del carrito del telefono`() {
        val pantalla = File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
        val carrito = pantalla.indexOf("        IPhoneCartSheet(\n")
        val detalle = pantalla.indexOf("        CartItemDetailPanel(\n")
        assertTrue(carrito > 0 && detalle > carrito)
    }
}
