package com.avoqado.pos.pos.presentation.checkout

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:94a235df:D9: dentro de Cobrar › Atajos › Descuentos (y las demás), «atrás» minimizaba el POS en vez de volver a los atajos. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasRegresaALosAtajosTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var encima by mutableStateOf(false)
    private var alFondo = 0

    private val vm = mockk<CartViewModel>(relaxed = true) {
        every { cartState } returns MutableStateFlow(
            CartState(items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Agua", unitPrice = 2000))),
        )
        every { enVenta } returns MutableStateFlow(emptyList())
        every { pagarDespuesEnCurso } returns MutableStateFlow(null)
        every { avisoDeDescuento } returns MutableStateFlow(null)
        every { selectedCustomer } returns MutableStateFlow(null)
        every { savedCarts } returns MutableStateFlow(emptyList())
        every { revisionDeTarjetas } returns MutableStateFlow(0)
    }
    private val descuentos = mockk<DiscountsRepository>(relaxed = true) {
        every { discounts } returns MutableStateFlow(emptyList())
    }

    private fun montar() {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en el aparato lo hace `atrasNoCierraLaCaja`
            })
        }
        rule.setContent {
            AvoqadoTheme {
                ShortcutsGridView(cartViewModel = vm, discountsRepository = descuentos)
                if (encima) BackHandler { encima = false }   // «Crear producto», «Clientes» o el cobro abiertos sobre el atajo
            }
        }
        rule.waitForIdle()
    }

    private fun entrar(atajo: String, seVe: String) {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(atajo))
        rule.onNodeWithText(atajo).performClick()
        rule.onNodeWithText(seVe).assertExists()
    }

    private fun atras() {
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test fun `atras regresa a los atajos desde cada uno, y ya en los atajos sale como siempre`() {
        montar()
        listOf(
            "Descuentos" to "Descuento manual",
            "Cupones" to "Validar cupón",
            "Cancelar productos" to "Selecciona los productos a cancelar",
            "Cortesía" to "Se aplicará un descuento del 100% a la cuenta actual",
            "Carritos guardados" to "No hay carritos guardados",
            "Crear producto" to "Elegir opción",
        ).forEach { (atajo, seVe) ->
            entrar(atajo, seVe)
            atras()
            rule.onNodeWithText(seVe).assertDoesNotExist()
            assertEquals("«atrás» en $atajo no saca del POS", 0, alFondo)
        }

        atras()
        assertEquals(1, alFondo)
    }

    @Test fun `lo que se abra encima del atajo se cierra primero`() {
        montar()
        entrar("Descuentos", "Descuento manual")
        rule.runOnIdle { encima = true }
        atras()
        rule.onNodeWithText("Descuento manual").assertExists()

        atras()
        rule.onNodeWithText("Descuento manual").assertDoesNotExist()
        assertEquals(0, alFondo)
    }

    /** hz:2d85d6fc:D14: con el cliente ya elegido, «Pagar después» se volvía a abrir sola cada vez que se regresaba a «Atajos». */
    @Test fun `Pagar despues se reabre una vez tras elegir al cliente, no cada vez que se vuelve a Atajos`() {
        var enAtajos by mutableStateOf(false)
        var reabrir by mutableStateOf(false)
        rule.setContent {
            AvoqadoTheme {
                if (enAtajos) {
                    ShortcutsGridView(
                        cartViewModel = vm,
                        discountsRepository = descuentos,
                        selectedPayLaterCustomerName = "Lupita",
                        reabrirPagarDespues = reabrir,
                        onPagarDespuesReabierto = { reabrir = false },
                    )
                }
            }
        }
        val ventana = { rule.onNodeWithText("Vincula esta cuenta a un cliente para que pueda pagarla más tarde") }

        rule.runOnIdle { enAtajos = true; reabrir = true }   // eligió al cliente: vuelve a «Atajos» con la ventana abierta
        ventana().assertExists()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        ventana().assertDoesNotExist()

        rule.runOnIdle { enAtajos = false }                  // «Catálogo»
        rule.runOnIdle { enAtajos = true }                   // y de regreso
        ventana().assertDoesNotExist()

        rule.runOnIdle { reabrir = true }                    // elegir a otro cliente la vuelve a abrir
        ventana().assertExists()
    }
}
