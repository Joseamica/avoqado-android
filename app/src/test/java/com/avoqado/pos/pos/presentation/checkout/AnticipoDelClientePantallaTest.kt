package com.avoqado.pos.pos.presentation.checkout

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:0e9fdf20:D1: el aviso del anticipo en el carrito, montado en el del teléfono, que es el que ya olvidó pasar parámetros. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h1600dp")
class AnticipoDelClientePantallaTest {
    @get:Rule val rule = createComposeRule()

    private val abiertas = mutableListOf<String>()

    private fun montar(puede: Boolean, yaSeAtendio: String? = null) {
        val vm = mockk<AnticipoDelClienteViewModel> {
            every { anticipos } returns MutableStateFlow(
                if (yaSeAtendio != null) emptyList()
                else listOf("cita-1", "cita-2").map { AnticipoSinUsar(it, startsAt = "2026-12-28T22:00:00.000Z", amount = "300") },
            )
            every { this@mockk.yaSeAtendio } returns MutableStateFlow(yaSeAtendio)
            every { puedeAbrir } returns puede
            every { texto(any()) } answers { "aviso de ${firstArg<AnticipoSinUsar>().reservationId}" }
        }
        rule.setContent {
            AvoqadoTheme {
                IPhoneCartSheet(
                    cartState = CartState(items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Corte", unitPrice = 50000))),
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
                    onSplitPayment = {},
                    onRemoveStampReward = {},
                    premioEditable = true,
                    avisoDescuentoDelCliente = null,
                    onQuitarDescuentoDelCliente = {},
                    onAccionDescuentoDelCliente = {},
                    anticiposDelCliente = { AnticiposDelClienteRows(vm) { abiertas += it } },
                    onCustomerRemove = {},
                    clienteQuitable = true,
                    premioPorVer = null,
                    onDismiss = {},
                )
            }
        }
    }

    @Test fun `un renglon por anticipo y cada boton abre su propia cita`() {
        montar(puede = true)
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText("aviso de cita-2").assertExists()
        rule.onAllNodesWithText("Abrir su cita").assertCountEquals(2)
        rule.onAllNodesWithText("Abrir su cita")[1].performScrollTo().performClick()
        assertEquals(listOf("cita-2"), abiertas)
    }

    @Test fun `ya atendido en su cita sale sin boton`() {
        montar(puede = true, yaSeAtendio = "El anticipo de Ana ya se atendió")
        rule.onNodeWithText("El anticipo de Ana ya se atendió").assertExists()
        rule.onNodeWithText("Abrir su cita").assertDoesNotExist()
    }

    @Test fun `sin permiso para ver reservaciones no hay boton`() {
        montar(puede = false)
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText("Abrir su cita").assertDoesNotExist()
    }
}
