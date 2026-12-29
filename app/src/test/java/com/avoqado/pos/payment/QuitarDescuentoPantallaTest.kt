package com.avoqado.pos.payment

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.orders.presentation.OrderItemsSection
import com.avoqado.pos.payment.presentation.QuitarDescuentoEncima
import com.avoqado.pos.payment.presentation.QuitarDescuentoViewModel
import com.avoqado.pos.payment.presentation.QuitarDescuentoViewModel.Estado
import com.avoqado.pos.payment.presentation.TextosDeQuitarDescuento
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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

/** hz:2eb4740a:D15 · Más › Cuentas dice qué descuento entró solo en la cita, bajo su producto, y lo deja quitar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class QuitarDescuentoPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val martes = AppliedOrderDiscount(id = "d-1", name = "Martes de corte", amount = 60.0, itemId = "i-1", isAutomatic = true)
    private val conEl = OrderDetail(id = "o1", aceptaProductos = true, discounts = listOf(martes),
        items = listOf(OrderDetailItem(id = "i-1", productName = "Corte", total = 300.0), OrderDetailItem(id = "i-2", productName = "Shampoo", total = 100.0)))
    private var cuenta by mutableStateOf(conEl)
    private val estado = MutableStateFlow<Estado?>(null)
    private val quitado = MutableStateFlow<QuitarDescuentoViewModel.Quitado?>(null)
    private var porQueNo: String? = null
    private val vm = mockk<QuitarDescuentoViewModel>(relaxed = true).also {
        every { it.estado } returns estado
        every { it.quitado } returns quitado
        every { it.conectado } returns MutableStateFlow(true)
        every { it.servidor } returns MutableStateFlow(true)
        every { it.porQueNo(any()) } answers { porQueNo }
    }
    private var vueltas = 0
    private fun pintar() = rule.setContent {
        Column {
            OrderItemsSection(cuenta, quitar = vm)
            QuitarDescuentoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm)
        }
    }

    @Test fun `dice el nombre y cuanto baja, y el boton abre ese descuento`() {
        pintar()
        rule.onNodeWithText("Martes de corte").assertExists()
        rule.onNodeWithText("60.00", substring = true).assertExists()
        rule.onNodeWithText("Quitar descuento").assertIsEnabled().performClick() // uno solo: el shampoo no trae
        verify(exactly = 1) { vm.abrir("o1", martes) }
    }

    @Test fun `en gris dice por que`() {
        porQueNo = TextosDeQuitarDescuento.SIN_RED
        pintar()
        rule.onNodeWithText("Quitar descuento").assertIsNotEnabled()
        rule.onNodeWithText(TextosDeQuitarDescuento.SIN_RED).assertExists()
    }

    @Test fun `ya cobrada no enseña nada nuevo`() {
        cuenta = conEl.copy(aceptaProductos = false)
        pintar()
        rule.onNodeWithText("Martes de corte").assertDoesNotExist()
        rule.onNodeWithText("Quitar descuento").assertDoesNotExist()
    }

    @Test fun `pregunta diciendo cuanto sube, y mientras viaja no se toca`() {
        estado.value = Estado("o1", martes)
        rule.setContent { QuitarDescuentoEncima(cuenta, alCerrar = { vueltas++ }, viewModel = vm) }
        rule.onNodeWithText("¿Quitar «Martes de corte»?").assertExists()
        rule.onNodeWithText("Se quitan $60.00 de descuento y la cuenta sube. Aquí no se puede volver a poner.").assertExists()
        rule.onNodeWithText("Quitar descuento").performClick()
        verify(exactly = 1) { vm.quitar() }
        estado.value = Estado("o1", martes, enviando = true)
        rule.onNodeWithText("Quitando…").assertIsNotEnabled()
        rule.onNodeWithText("Dejarlo").assertIsNotEnabled()
        estado.value = Estado("o1", martes, aviso = TextosDeQuitarDescuento.EN_DUDA)
        rule.onNodeWithText(TextosDeQuitarDescuento.EN_DUDA).assertExists()
        rule.onNodeWithText("Quitar descuento").assertIsEnabled()
    }

    @Test fun `ya quitado vuelve a leer la cuenta una vez y avisa cuando se ve al dia`() {
        pintar()
        estado.value = Estado("o1", martes, enviando = true, hecho = true)
        rule.waitForIdle()
        assertEquals(1, vueltas)
        verify(exactly = 0) { vm.cuentaAlDia() }
        cuenta = conEl.copy(discounts = emptyList())
        rule.waitForIdle()
        assertEquals(1, vueltas)
        verify(exactly = 1) { vm.cuentaAlDia() }
        estado.value = null
        quitado.value = QuitarDescuentoViewModel.Quitado("o1", alDia = true)
        rule.onNodeWithText("Descuento quitado").assertExists()
        rule.onNodeWithText(TextosDeQuitarDescuento.SIN_TOTAL_NUEVO).assertDoesNotExist()
    }

    @Test fun `ya quitado y sin poder leer la cuenta, avisa que el total de atras es el de antes`() {
        pintar()
        quitado.value = QuitarDescuentoViewModel.Quitado("o1", alDia = false)
        rule.onNodeWithText("Descuento quitado").assertExists()
        rule.onNodeWithText("Vuelve a abrir la cuenta para ver el total nuevo.").assertExists()
    }
}
