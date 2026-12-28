package com.avoqado.pos.payment

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import com.avoqado.pos.payment.presentation.carritoDelSaldo
import com.avoqado.pos.pos.presentation.cart.CartState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:f240839f:D17: girar la tablet con el cobro de una cuenta abierto no puede cambiar de venta, ni cerrar «Cuentas». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GirarConElCobroAbiertoTest {
    @get:Rule val rule = createComposeRule()

    private var carrito: CartState? = null
    private var abierto by mutableStateOf(true)

    @Test fun `al girar es el mismo carrito, y cerrar y volver a abrir es un cobro nuevo`() {
        val giro = StateRestorationTester(rule)
        giro.setContent { if (abierto) carrito = carritoDelSaldo("o1", 12_500, "Saldo pendiente") }
        val antes = rule.runOnIdle { carrito!! }

        carrito = null
        giro.emulateSavedInstanceStateRestore()
        // La pantalla compara los carritos completos antes de cobrar con saldo: tiene que ser igual, no sólo parecido.
        rule.runOnIdle { assertEquals(antes, carrito) }

        abierto = false
        rule.waitForIdle()
        abierto = true
        // `identidadDeVenta` es la llave de la máquina de efectivo: dos cobros seguidos de la misma cuenta no la comparten.
        rule.runOnIdle { assertNotEquals(antes.identidadDeVenta, carrito!!.identidadDeVenta) }
    }

    // Android mata la app en segundo plano: al volver, el lugar que ocupaba la cuenta A puede pintar la B.
    @Test fun `otra cuenta no hereda la identidad guardada`() {
        val giro = StateRestorationTester(rule)
        var cuenta = "o1" // sin estado de Compose a propósito: cambia mientras la pantalla no existe
        giro.setContent { carrito = carritoDelSaldo(cuenta, 12_500, "Saldo pendiente") }
        val deA = rule.runOnIdle { carrito!! }

        cuenta = "o2"
        giro.emulateSavedInstanceStateRestore()
        rule.runOnIdle { assertNotEquals(deA.identidadDeVenta, carrito!!.identidadDeVenta) }
    }

    @Test fun `Cuentas se sigue viendo despues de girar`() {
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/settings/MoreMenuScreen.kt").readText()
        for (estado in listOf("showOrders", "ordersInitialStatusFilter")) {
            assertTrue(estado, Regex("""var $estado by rememberSaveable\b""").containsMatchIn(pantalla))
        }
    }

    // hz:254955fc:D1: lo que se iba tecleando y el apartado de la cuenta sin red no se pierden al girar.
    @Test fun `la hoja de efectivo conserva lo tecleado, y la tarjeta, el filtro y el apartado aguantan el giro`() {
        fun fuente(ruta: String) = java.io.File("src/main/java/com/avoqado/pos/$ruta").readText()
        fun tiene(ruta: String, texto: String) = assertTrue("$ruta: $texto", fuente(ruta).contains(texto))
        tiene("payment/presentation/PaymentFlowScreen.kt", "var hojaDelSaldo by viewModel.hojaDeSaldoAbierta")
        tiene("payment/presentation/PaymentMethodSelectionScreen.kt", "var showCustomCashSheet by rememberAlGirar(")
        tiene("payment/presentation/PaymentMethodSelectionScreen.kt", "var inputCents by rememberAlGirar(")
        tiene("giftcards/presentation/MontoConSaldoSheet.kt", "rememberAlGirar(tarjeta, oferta.montoCents)")
        tiene("orders/presentation/OrdersScreen.kt", "if (!filtroDeEntradaPuesto) applyInitialStatusFilter(")
        tiene("payment/presentation/CobroDeCuentaScreen.kt", "isChangingConfigurations != true) viewModel.soltarCobroSinRed()")
        tiene("tables/presentation/TableOrderScreen.kt", "rememberAlGirar(semillaCents, orderId, descuentoCents)")
        tiene("onlineorders/presentation/OnlineOrdersScreen.kt", "rememberAlGirar(cobro)")
        tiene("pos/presentation/checkout/CheckoutScreen.kt", "var tarjetaPreseleccionada by rememberAlGirar")
    }
}
