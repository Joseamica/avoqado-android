package com.avoqado.pos.payment

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.orders.presentation.OrderItemsSection
import com.avoqado.pos.payment.presentation.CancelarProductoEncima
import com.avoqado.pos.payment.presentation.CancelarProductoViewModel
import com.avoqado.pos.payment.presentation.CancelarProductoViewModel.Estado
import com.avoqado.pos.payment.presentation.TextosDeCancelarProducto
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:97e5caff:D4 · «Cancelar producto» en la cuenta de una cita: en qué renglón sale, qué se deja tocar y qué se dice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class CancelarProductoPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val corte = OrderDetailItem(id = "i-1", productName = "Corte", total = 350.0, sePuedeCancelar = false)
    private val shampoo = OrderDetailItem(id = "i-2", productName = "Shampoo", total = 250.0, sePuedeCancelar = true)
    private val cuenta = OrderDetail(id = "o1", version = 4, aceptaProductos = true, items = listOf(corte, shampoo))
    private val estado = MutableStateFlow<Estado?>(null)
    private val cancelado = MutableStateFlow<String?>(null)
    private var porQueNo: String? = null
    private val vm = mockk<CancelarProductoViewModel>(relaxed = true).also {
        every { it.estado } returns estado
        every { it.cancelado } returns cancelado
        every { it.conectado } returns MutableStateFlow(true)
        every { it.servidor } returns MutableStateFlow(true)
        every { it.porQueNo(any(), any()) } answers { porQueNo }
        every { it.cerrar() } answers { estado.value = null }
        every { it.cancelacionDicha() } answers { cancelado.value = null }
    }
    private var vueltas = 0
    private fun pintar(order: OrderDetail = cuenta) = rule.setContent {
        Column {
            OrderItemsSection(order, vm)
            CancelarProductoEncima(order, alCerrar = { vueltas++ }, viewModel = vm)
        }
    }
    private val abierta = Estado(orderId = "o1", version = 4, itemId = "i-2", nombre = "Shampoo")

    @Test fun `sale solo en lo que el SERVIDOR deja cancelar, y abre la ventana de ese renglon`() {
        pintar()
        rule.onAllNodesWithText("Cancelar producto").fetchSemanticsNodes().let { assertEquals(1, it.size) }
        rule.onNodeWithText("Cancelar producto").assertIsEnabled().performClick()
        verify(exactly = 1) { vm.abrir(cuenta, shampoo) }
    }

    @Test fun `con un SERVIDOR anterior o en otra venta no sale nada`() {
        pintar(OrderDetail(id = "o1", items = listOf(corte.copy(sePuedeCancelar = null), shampoo.copy(sePuedeCancelar = null))))
        rule.onNodeWithText("Cancelar producto").assertDoesNotExist()
    }

    @Test fun `en gris dice por que una sola vez, aunque haya varios`() {
        porQueNo = TextosDeCancelarProducto.SIN_RED
        pintar(cuenta.copy(items = listOf(corte, shampoo, shampoo.copy(id = "i-3", productName = "Cera"))))
        val botones = rule.onAllNodesWithText("Cancelar producto")
        assertEquals(2, botones.fetchSemanticsNodes().size)
        for (i in 0..1) botones[i].assertIsNotEnabled()
        assertEquals(1, rule.onAllNodesWithText(TextosDeCancelarProducto.SIN_RED).fetchSemanticsNodes().size)
    }

    @Test fun `la ventana pide el motivo, no ofrece cortesia y manda el motivo`() {
        estado.value = abierta
        rule.setContent { CancelarProductoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm) }
        rule.onNodeWithText("Shampoo").assertExists()
        rule.onNodeWithText("Dar de cortesía").assertDoesNotExist()
        rule.onNodeWithText("cortesía", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Cancelar producto").assertIsNotEnabled()
        rule.onNodeWithText("Error de entrada").performClick()
        rule.onNodeWithText("Cancelar producto").assertIsEnabled().performClick()
        verify(exactly = 1) { vm.cancelar("Error de entrada") }
    }

    @Test fun `mientras viaja dice Cancelando y no se toca, en duda se puede repetir con el mismo motivo`() {
        estado.value = abierta
        rule.setContent { CancelarProductoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm) }
        rule.onNodeWithText("Error de entrada").performClick()
        estado.value = abierta.copy(enviando = true)
        rule.onNodeWithText("Cancelando…").assertIsNotEnabled()
        estado.value = abierta.copy(aviso = TextosDeCancelarProducto.EN_DUDA)
        rule.onNodeWithText(TextosDeCancelarProducto.EN_DUDA).assertExists()
        rule.onNodeWithText("Cancelar producto").assertIsEnabled().performClick()
        verify(exactly = 1) { vm.cancelar("Error de entrada") }
    }

    @Test fun `cuando ya no hay nada que hacer el boton se apaga, y al cerrar se vuelve a leer la cuenta una vez`() {
        estado.value = abierta
        rule.setContent { CancelarProductoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm) }
        rule.onNodeWithText("Error de entrada").performClick()
        estado.value = abierta.copy(aviso = TextosDeCancelarProducto.YA_NO_ESTA, terminado = true)
        rule.onNodeWithText("Ese producto ya no está en la cuenta.").assertExists()
        rule.onNodeWithText("Cancelar producto").assertIsNotEnabled()
        assertEquals(0, vueltas)
        estado.value = null
        rule.waitForIdle()
        assertEquals(1, vueltas)
    }

    @Test fun `ya cancelado, vuelve a leer la cuenta una vez y avisa cuando ya se ve al dia`() {
        var aLaVista by mutableStateOf(cuenta)
        every { vm.cuentaAlDia() } answers { estado.value = null }
        estado.value = abierta.copy(enviando = true)
        rule.setContent { CancelarProductoEncima(aLaVista, alCerrar = { vueltas++ }, viewModel = vm) }
        estado.value = abierta.copy(enviando = true, hecho = true)
        rule.waitForIdle()
        assertEquals(1, vueltas)
        rule.onNodeWithText("Cancelando…").assertIsNotEnabled()
        verify(exactly = 0) { vm.cuentaAlDia() }
        aLaVista = cuenta.copy(version = 5, items = listOf(corte))
        rule.waitForIdle()
        verify(exactly = 1) { vm.cuentaAlDia() }
        assertEquals("no se lee otra vez al cerrar", 1, vueltas)
    }

    @Test fun `al confirmarse lo dice`() {
        cancelado.value = "o1"
        rule.setContent { CancelarProductoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm) }
        rule.onNodeWithText("Producto cancelado").assertExists()
    }
}
