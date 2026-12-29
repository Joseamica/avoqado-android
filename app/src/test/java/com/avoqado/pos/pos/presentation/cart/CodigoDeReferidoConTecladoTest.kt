package com.avoqado.pos.pos.presentation.cart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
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

/**
 * hz:6944c202:D2: con la tablet acostada, al escribir el código de quien recomendó el teclado dejaba el carrito sin alto y la cajera
 * tecleaba a ciegas. El alto es el del panel: la pantalla menos el teclado, la barra de pestañas y una franja de aviso.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1007dp-h601dp-land-tvdpi")
class CodigoDeReferidoConTecladoTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var alto by mutableStateOf(520.dp)
    private var codigo by mutableStateOf("")

    private fun abrir() {
        compose.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(compose.activity.window, false) }
        val venta = CartState(items = List(4) { CartItem(type = CartItemType.ProductItem("p$it"), name = "Corte $it", unitPrice = 10_000) })
        compose.setContent {
            AvoqadoTheme {
                Box(Modifier.height(alto)) {
                    CartPanelView(
                        cartState = venta, onCharge = {}, onClearCart = {}, deshacerVales = null, onDeshacerVales = {}, onDiscountTap = {}, onCustomerRemove = {},
                        customerName = "Luz", sucursal = "Norte", onSplitPayment = {}, onRemoveStampReward = {}, avisoDescuentoDelCliente = null,
                        onQuitarDescuentoDelCliente = {}, onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null,
                        conTipoSinProductos = false, referralCode = codigo, onReferralCodeChange = { codigo = it },
                    )
                }
            }
        }
    }

    private fun teclado(px: Int, altoDelPanel: Dp) {
        compose.runOnIdle {
            alto = altoDelPanel
            ViewCompat.dispatchApplyWindowInsets(
                compose.activity.window.decorView,
                WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px))
                    .setVisible(WindowInsetsCompat.Type.ime(), px > 0).build(),
            )
        }
        compose.waitForIdle()
    }

    private fun seVeEntero(donde: String) {
        val entero = compose.onNode(hasSetTextAction()).getUnclippedBoundsInRoot()
        val visto = compose.onNode(hasSetTextAction()).getBoundsInRoot()
        assertEquals("$donde: el campo del código sale recortado (entero $entero, visto $visto)", (entero.bottom - entero.top).value, (visto.bottom - visto.top).value, 0.5f)
        assertTrue("$donde: el campo mide $visto", visto.bottom - visto.top > 40.dp)
    }

    private fun recorrer(donde: String, conTeclado: Dp) {
        abrir()
        compose.onNode(hasSetTextAction()).performScrollTo().performClick()
        // Android 11 en adelante lo sube en varios cuadros.
        val pasos = 4
        repeat(pasos) { i ->
            teclado(100 * (i + 1), 520.dp - (520.dp - conTeclado) * ((i + 1) / pasos.toFloat()))
        }
        seVeEntero("$donde, sin escribir todavía")
        compose.onNodeWithText("Luz").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("ANA")
        compose.waitForIdle()
        seVeEntero(donde)
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNodeWithText("Cobrar \$400.00").assertExists()

        teclado(0, 520.dp)
        compose.onNodeWithText("Luz").assertExists()
        assertEquals("ANA", codigo)
    }

    @Test fun `en la SAMSUNG acostada se ve lo que se escribe`() = recorrer("SAMSUNG", conTeclado = 211.dp)

    @Test
    @Config(qualifiers = "w853dp-h533dp-land-hdpi")
    fun `en la D3 acostada, con una franja de aviso, tambien`() = recorrer("D3", conTeclado = 164.dp)
}
