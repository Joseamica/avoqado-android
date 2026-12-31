package com.avoqado.pos.transactions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.orders.data.model.OrderItemModifier
import com.avoqado.pos.payment.presentation.BotonQuitarDescuento
import com.avoqado.pos.payment.presentation.QuitarDescuentoViewModel
import com.avoqado.pos.payment.presentation.TextosDeQuitarDescuento
import com.avoqado.pos.pos.domain.lineaDeExtras
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.TableOrderItem
import com.avoqado.pos.tables.presentation.CortesiaDialog
import com.avoqado.pos.tables.presentation.RenglonEnviadoDialog
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionItem
import com.avoqado.pos.transactions.data.model.TransactionItemModifier
import com.avoqado.pos.transactions.presentation.ItemsBody
import com.avoqado.pos.transactions.presentation.exchange.ExchangeReturnedList
import com.avoqado.pos.transactions.presentation.exchange.ExchangeReturnedRow
import com.avoqado.pos.transactions.presentation.exchange.ExchangeUiState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:2d85d6fc:D3 · Dos cafés de $60, uno con leche de avena y otro con shot extra, se veían idénticos donde se elige cuál devolver, cambiar,
 * regalar, cancelar o dejar sin descuento.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h1200dp")
class ExtrasALaVistaTest {
    @get:Rule val rule = createComposeRule()

    private fun cafe(id: String, extra: String?) = TransactionItem(
        id = id, productName = "Café", amount = 60.0, trackInventory = true, remainingQty = 1,
        modifiers = listOfNotNull(extra?.let { TransactionItemModifier(name = it, price = 10.0) }),
    )
    private val cafes = listOf(cafe("i1", "Leche de avena"), cafe("i2", "Shot extra"))

    @Test fun `la linea junta los repetidos, dice la nota y no sale sin extras`() {
        assertEquals("2x Shot, Avena (Nota: poca)", lineaDeExtras(listOf("Shot" to null, "Avena" to "poca", "Shot" to null)))
        assertNull(lineaDeExtras(emptyList()))
        assertNull("un extra sin nombre no pinta nada", lineaDeExtras(listOf(null to null, " " to null)))
    }

    @Test fun `reembolso - se leen al elegir y al regresar al inventario`() {
        rule.setContent {
            AvoqadoTheme {
                Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                    ItemsBody(Transaction(id = "p1", items = cafes), setOf("i1"), emptyMap(), emptySet(), null, true, true, null, {}, { _, _ -> }, {})
                }
            }
        }
        rule.onAllNodesWithText("Leche de avena").assertCountEquals(2) // la lista y «Reabastecer existencias»
        rule.onAllNodesWithText("Shot extra").assertCountEquals(1)
    }

    @Test fun `cambio - se leen en lo que regresa`() {
        rule.setContent { AvoqadoTheme { Column { ExchangeReturnedList(ExchangeUiState(returned = cafes.map { ExchangeReturnedRow(it) }), mockk(relaxed = true)) } } }
        rule.onNodeWithText("Leche de avena").assertExists()
        rule.onNodeWithText("Shot extra").assertExists()
    }

    @Test fun `mesa - el SERVIDOR manda los extras y uno anterior no`() {
        val json = Json { ignoreUnknownKeys = true }
        val nuevo = json.decodeFromString<TableOrderItem>("""{"id":"i1","productName":"Café","modifiers":[{"name":"Leche de avena","price":10,"notes":"poca"}]}""")
        assertEquals("Leche de avena (Nota: poca)", nuevo.extras)
        assertNull(json.decodeFromString<TableOrderItem>("""{"id":"i1","productName":"Café"}""").extras)
        val enLaCuenta = """{"id":"i1","productName":"Café","modifiers":[{"id":"m1","name":"Leche de avena","price":10,"notes":"poca"}]}"""
        assertEquals("Leche de avena (Nota: poca)", json.decodeFromString<com.avoqado.pos.tables.data.OrderDetailItem>(enLaCuenta).extras)
    }

    @Test fun `mesa - la cortesia dice con que extras`() {
        rule.setContent { AvoqadoTheme { CortesiaDialog(productName = "Café", onDismiss = {}, onConfirm = {}, extras = "Leche de avena") } }
        rule.onNodeWithText("Con: Leche de avena.", substring = true).assertExists()
    }

    @Test fun `cancelar - la ventana dice con que extras`() {
        rule.setContent { AvoqadoTheme { RenglonEnviadoDialog("Café", null, {}, {}, null, extras = "Shot extra") } }
        rule.onNodeWithText("Con: Shot extra.", substring = true).assertExists()
    }

    @Test fun `quitar descuento - pregunta de cual producto`() {
        val descuento = AppliedOrderDiscount(id = "d1", name = "Martes", amount = 6.0, itemId = "i2", isAutomatic = true)
        val cuenta = OrderDetail(id = "o1", aceptaProductos = true, discounts = listOf(descuento), items = listOf(
            OrderDetailItem(id = "i1", productName = "Café", modifiers = listOf(OrderItemModifier("Leche de avena"))),
            OrderDetailItem(id = "i2", productName = "Café", modifiers = listOf(OrderItemModifier("Shot extra"))),
        ))
        val vm = mockk<QuitarDescuentoViewModel>(relaxed = true) {
            every { conectado } returns MutableStateFlow(true)
            every { servidor } returns MutableStateFlow(true)
            every { porQueNo(any()) } returns null
        }
        rule.setContent { AvoqadoTheme { BotonQuitarDescuento(cuenta, descuento, vm) } }
        rule.onNodeWithText("Quitar descuento").performClick()
        verify { vm.abrir("o1", descuento, "«Café» (Shot extra)") }
        assertTrue(TextosDeQuitarDescuento.pregunta(600, "«Café» (Shot extra)").startsWith("De «Café» (Shot extra).\nSe quitan $6.00"))
    }
}
