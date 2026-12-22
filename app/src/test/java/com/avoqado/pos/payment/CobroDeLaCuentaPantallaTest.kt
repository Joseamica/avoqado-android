package com.avoqado.pos.payment

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SecondaryButton
import com.avoqado.pos.giftcards.domain.OfertaDeLaCuenta
import com.avoqado.pos.payment.domain.DineroConocido
import com.avoqado.pos.payment.presentation.AccionesDeCuentaAbierta
import com.avoqado.pos.payment.presentation.AccionesDeDosEnDos
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel
import com.avoqado.pos.payment.presentation.CobroDeCuentaScreen
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import com.avoqado.pos.payment.presentation.SIN_SALDO_PENDIENTE
import com.avoqado.pos.payment.presentation.abreDirectoElCobro
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Los botones de una cuenta por cobrar y el paso de «Cobrar $X» a las formas de pago (founder, 22-dic; como «Pagar» en Square). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class CobroDeLaCuentaPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val cuenta = OrderDetail(id = "o1", orderNumber = "G-1", esCuentaDeTarjetas = true, preBillBalance = PreBillBalance(129_500, 0, 129_500))
    private val oferta = MutableStateFlow(OfertaDeLaCuenta.OFRECER)
    private val detalle = MutableStateFlow<OrderDetail?>(cuenta)
    private val mensaje = MutableStateFlow<String?>(null)
    private val vm = mockk<CobroDeCuentaViewModel>(relaxed = true) {
        every { conectado } returns MutableStateFlow(true)
        every { servidor } returns MutableStateFlow(true)
        every { detalle } returns this@CobroDeLaCuentaPantallaTest.detalle
        every { oferta } returns this@CobroDeLaCuentaPantallaTest.oferta
        every { mensaje } returns this@CobroDeLaCuentaPantallaTest.mensaje
        every { consultasEnCurso } returns MutableStateFlow(0)
        every { canjeEnVuelo } returns MutableStateFlow(false)
        every { canjeEnDuda } returns MutableStateFlow(null)
        every { pinDeGerentePrendido } returns MutableStateFlow(false)
        every { puedeCobrar } returns true
        every { muestraCancelar } returns true
        every { cobroBloqueadoPorCanje(any()) } returns false
        every { cuentaParaCobrar(any()) } answers { this@CobroDeLaCuentaPantallaTest.detalle.value?.let { it to DineroConocido.NADA } }
    }

    private fun caja(texto: String) = rule.onNode(hasText(texto) and hasClickAction()).getUnclippedBoundsInRoot()

    @Test fun `el toque de Cobrar abre directo las formas de pago solo si la cuenta sigue debiendo lo mismo`() {
        assertTrue(abreDirectoElCobro(vm, "o1", 129_500))
        assertFalse("lo que cambió se enseña primero", abreDirectoElCobro(vm, "o1", 125_000))
        assertFalse("sin toque previo se enseña lo que falta", abreDirectoElCobro(vm, "o1", null))
        assertFalse("lo leído es de otra cuenta", abreDirectoElCobro(vm, "o2", 129_500))
        detalle.value = cuenta.copy(preBillBalance = PreBillBalance(129_500, 129_500, 0))
        assertFalse("cerrar en cero se confirma aparte", abreDirectoElCobro(vm, "o1", 0))
        detalle.value = cuenta
        oferta.value = OfertaDeLaCuenta.COBRO_SIN_SINCRONIZAR
        assertFalse(abreDirectoElCobro(vm, "o1", 129_500))
        oferta.value = OfertaDeLaCuenta.OFRECER
        every { vm.cobroBloqueadoPorCanje("o1") } returns true
        assertFalse("con un canje en vuelo o en duda", abreDirectoElCobro(vm, "o1", 129_500))
        every { vm.cobroBloqueadoPorCanje("o1") } returns false
        every { vm.puedeCobrar } returns false
        assertFalse(abreDirectoElCobro(vm, "o1", 129_500))
    }

    @Test fun `lo que falta sale en una ventana chica y Volver a consultar solo cuando sirve`() {
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) }
        rule.onNodeWithText("Falta $1,295.00").assertExists()
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).assertIsEnabled()
        assertTrue("una ventana, no la pantalla entera", caja("Cobrar $1,295.00").width <= 480.dp)
        rule.onNodeWithText("Volver a consultar").assertDoesNotExist()
        mensaje.value = "No se pudo consultar la cuenta."
        rule.onNodeWithText("Volver a consultar").assertExists()
    }

    // Codex botones r1 #2: «Cobrar $1,295.00» no puede abrir un cobro de $1,250.00.
    @Test fun `si la cuenta cambio entre ver el boton y tocarlo no se abre el cobro y se dice`() {
        coEvery { vm.ofertaParaCobrar(any(), any()) } coAnswers {
            detalle.value = cuenta.copy(preBillBalance = PreBillBalance(129_500, 4_500, 125_000)); OfertaDeLaCuenta.OFRECER
        }
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) }
        detalle.value = cuenta
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("La cuenta cambió: antes faltaban $1,295.00.").assertExists()
        rule.onNode(hasText("Cobrar $1,250.00") and hasClickAction()).assertIsEnabled()
    }

    // Codex botones r1 #1: la relectura del segundo toque vaciaba la foto del cobro que abrió el primero.
    @Test fun `dos toques en Cobrar mientras consulta son uno solo`() {
        val respuesta = CompletableDeferred<OfertaDeLaCuenta>()
        // De tarjetas de regalo: la ordinaria monta «Regresar el saldo», que pide otro ViewModel a Hilt.
        val order = com.avoqado.pos.orders.data.model.OrderDetail(id = "o1", esCuentaDeTarjetas = true, status = "PENDING", paymentStatus = "PENDING", total = 1295.0)
        every { vm.solicitudes } returns MutableStateFlow(emptyList())
        coEvery { vm.noConfirmoEnLinea(any()) } returns null
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(AgregarProductosViewModel.Estado())
            every { agregado } returns MutableStateFlow(null)
        }
        rule.setContent { androidx.compose.foundation.layout.Column { AccionesDeCuentaAbierta(order, {}, {}, {}, viewModel = vm, agregar = agregar) } }
        rule.waitForIdle()
        clearMocks(vm, answers = false, recordedCalls = true)
        coEvery { vm.ofertaParaCobrar(any(), any()) } coAnswers { respuesta.await() }
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { vm.ofertaParaCobrar(any(), any()) }
    }

    @Test fun `en la ventana chica dos toques tambien son uno`() {
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) }
        rule.waitForIdle()
        clearMocks(vm, answers = false, recordedCalls = true)
        val respuesta = CompletableDeferred<OfertaDeLaCuenta>()
        coEvery { vm.ofertaParaCobrar(any(), any()) } coAnswers { respuesta.await() }
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { vm.ofertaParaCobrar(any(), any()) }
    }

    // Codex botones r2 #3: otra caja la terminó de pagar mientras se leía «La cuenta cambió…».
    @Test fun `el aviso del importe viejo no tapa que ya no se debe nada`() {
        coEvery { vm.ofertaParaCobrar(any(), any()) } coAnswers { detalle.value = null; mensaje.value = SIN_SALDO_PENDIENTE; OfertaDeLaCuenta.NADA }
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm, saldoYaTocado = 130_000) }
        rule.waitForIdle()
        rule.onNodeWithText("La cuenta cambió: antes faltaban $1,300.00.").assertExists()
        rule.onNodeWithText(SIN_SALDO_PENDIENTE).assertExists()
    }

    // Codex botones r3 #1: la pantalla se restaura con el cobro abierto, pero la app es otra y no sabe qué se tocó.
    @Test fun `si el sistema mato la app a medio cobro se vuelve a lo que falta hoy`() {
        every { vm.cobroTocado } returns null
        every { vm.cobroTocado = any() } returns Unit
        detalle.value = cuenta.copy(preBillBalance = PreBillBalance(129_500, 4_500, 125_000))
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm, saldoYaTocado = 125_000) }
        rule.waitForIdle()
        rule.onNode(hasText("Cobrar $1,250.00") and hasClickAction()).assertIsEnabled()
    }

    @Test fun `en la tablet las acciones van de dos en dos, del alto y la letra de Cobrar, y la que sobra ocupa el renglon`() {
        rule.setContent {
            androidx.compose.foundation.layout.Column {
                PrimaryButton("Cobrar $1,295.00", onClick = {}, fullWidth = true)
                AccionesDeDosEnDos { celda -> for (t in listOf("Agregar productos", "Reimprimir comanda", "Recompensas")) SecondaryButton(t, onClick = {}, modifier = celda) }
            }
        }
        val (cobrar, agregar, reimprimir, recompensas) = listOf("Cobrar $1,295.00", "Agregar productos", "Reimprimir comanda", "Recompensas").map(::caja)
        assertEquals(agregar.top, reimprimir.top)
        assertEquals(agregar.width.value, reimprimir.width.value, 1f)
        assertEquals(cobrar.height.value, agregar.height.value, 1f)
        assertTrue(recompensas.top > agregar.top)
        assertEquals(cobrar.width.value, recompensas.width.value, 1f)
    }

    @Test @Config(qualifiers = "w360dp-h740dp") fun `en un telefono va una por renglon`() {
        rule.setContent { AccionesDeDosEnDos { celda -> for (t in listOf("Agregar productos", "Reimprimir comanda")) SecondaryButton(t, onClick = {}, modifier = celda) } }
        assertTrue(caja("Reimprimir comanda").top > caja("Agregar productos").top)
        assertEquals(360f, caja("Agregar productos").width.value, 1f)
    }
}
