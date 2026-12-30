package com.avoqado.pos.payment

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SecondaryButton
import com.avoqado.pos.giftcards.domain.OfertaDeLaCuenta
import com.avoqado.pos.payment.presentation.AccionesDeCuentaAbierta
import com.avoqado.pos.payment.presentation.AccionesDeDosEnDos
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel
import com.avoqado.pos.payment.presentation.BotonAgregarProductos
import com.avoqado.pos.payment.presentation.CobroDeCuentaScreen
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.SIN_SALDO_PENDIENTE
import com.avoqado.pos.payment.presentation.avisoDeSaldoDistinto
import com.avoqado.pos.payment.presentation.ultimaQueAceptaProductos
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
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
        every { cobroAbierto } returns MutableStateFlow(null)
        every { abriendoCobro } returns MutableStateFlow(false)
    }

    private fun caja(texto: String) = rule.onNode(hasText(texto) and hasClickAction()).getUnclippedBoundsInRoot()

    @Test fun `lo que falta sale en una ventana chica y Volver a consultar solo cuando sirve`() {
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) }
        rule.onNodeWithText("Falta $1,295.00").assertExists()
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).assertIsEnabled()
        assertTrue("una ventana, no la pantalla entera", caja("Cobrar $1,295.00").width <= 480.dp)
        rule.onNodeWithText("Volver a consultar").assertDoesNotExist()
        mensaje.value = "No se pudo consultar la cuenta."
        rule.onNodeWithText("Volver a consultar").assertExists()
    }

    // Codex botones r1 #2: «Cobrar $1,295.00» no puede abrir un cobro de $1,250.00 (la regla, en TocarCobrarTest).
    @Test fun `si la cuenta cambio entre ver el boton y tocarlo se dice`() {
        coEvery { vm.tocarCobrar("o1", 129_500, false) } coAnswers {
            detalle.value = cuenta.copy(preBillBalance = PreBillBalance(129_500, 4_500, 125_000)); CobroDeCuentaViewModel.ToqueDeCobrar(avisoDeSaldoDistinto(129_500, 125_000))
        }
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) }
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("La cuenta cambió: antes faltaban $1,295.00.").assertExists()
        rule.onNode(hasText("Cobrar $1,250.00") and hasClickAction()).assertIsEnabled()
    }

    @Test fun `en la cuenta el toque manda el importe que decia el boton, y si cambio sale la ventana con el aviso`() {
        // De tarjetas de regalo: la ordinaria monta «Regresar el saldo», que pide otro ViewModel a Hilt.
        val order = com.avoqado.pos.orders.data.model.OrderDetail(id = "o1", esCuentaDeTarjetas = true, status = "PENDING", paymentStatus = "PENDING", total = 1295.0)
        every { vm.solicitudes } returns MutableStateFlow(emptyList())
        coEvery { vm.noConfirmoEnLinea(any()) } returns null
        coEvery { vm.tocarCobrar("o1", 129_500, false) } returns CobroDeCuentaViewModel.ToqueDeCobrar("La cuenta cambió: antes faltaban $1,300.00.")
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(AgregarProductosViewModel.Estado())
            every { agregado } returns MutableStateFlow(null)
        }
        rule.setContent { Column { AccionesDeCuentaAbierta(order, {}, {}, {}, viewModel = vm, agregar = agregar) } }
        rule.waitForIdle()
        rule.onNode(hasText("Cobrar $1,295.00") and hasClickAction()).performClick()
        rule.waitForIdle()
        coVerify(exactly = 1) { vm.tocarCobrar("o1", 129_500, false) }
        rule.onNodeWithText("La cuenta cambió: antes faltaban $1,300.00.").assertExists()
    }

    // hz:15ec4b14:D22: la cita que su paquete ya pagó ofrecía «Cerrar cuenta ($0.00)», con propina y forma de pago por cero pesos.
    @Test fun `la que su paquete ya pago no pide cerrarla, y si le agregan algo se cobra`() {
        val order = com.avoqado.pos.orders.data.model.OrderDetail(id = "o1", esCuentaDeTarjetas = true, status = "PENDING", paymentStatus = "PENDING", pagadaConPaquete = true)
        val enCero = OrderDetail(id = "o1", orderNumber = "RES-1", preBillBalance = PreBillBalance(0, 0, 0), pagadaConPaquete = true,
            items = listOf(com.avoqado.pos.tables.data.OrderDetailItem("i1", productName = "Masaje", quantity = 1, unitPrice = 0.0, total = 0.0)))
        detalle.value = enCero
        every { vm.solicitudes } returns MutableStateFlow(emptyList())
        coEvery { vm.noConfirmoEnLinea(any()) } returns null
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(AgregarProductosViewModel.Estado())
            every { agregado } returns MutableStateFlow(null)
        }
        rule.setContent { Column { AccionesDeCuentaAbierta(order, {}, {}, {}, viewModel = vm, agregar = agregar) } }
        rule.waitForIdle()
        rule.onNodeWithText("Cerrar cuenta ($0.00)").assertDoesNotExist()
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertExists()

        detalle.value = enCero.copy(preBillBalance = PreBillBalance(5_000, 0, 5_000), pagadaConPaquete = null)
        rule.waitForIdle()
        rule.onNode(hasText("Cobrar $50.00") and hasClickAction()).assertIsEnabled()
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertDoesNotExist()
    }

    // Codex r4 #1: otra caja quitó la crema de $280 después de abrir la ficha: arriba seguía «Sin pagar» y su total.
    @Test fun `si otra caja la deja pagada con paquete, o le agrega algo, se vuelve a leer la ficha entera, una vez`() {
        val abierta = com.avoqado.pos.orders.data.model.OrderDetail(id = "o1", esCuentaDeTarjetas = true, status = "PENDING", paymentStatus = "PENDING", total = 280.0)
        val debe = OrderDetail(id = "o1", orderNumber = "RES-1", preBillBalance = PreBillBalance(28_000, 0, 28_000))
        val pagada = debe.copy(preBillBalance = PreBillBalance(0, 0, 0), pagadaConPaquete = true)
        val arriba = MutableStateFlow(abierta)
        var relecturas = 0
        detalle.value = debe
        every { vm.solicitudes } returns MutableStateFlow(emptyList())
        coEvery { vm.noConfirmoEnLinea(any()) } returns null
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(AgregarProductosViewModel.Estado())
            every { agregado } returns MutableStateFlow(null)
        }
        rule.setContent { Column { AccionesDeCuentaAbierta(arriba.collectAsState().value, {}, {}, { relecturas++ }, viewModel = vm, agregar = agregar) } }
        rule.waitForIdle()
        assertEquals(0, relecturas)

        detalle.value = pagada // lo que trae el toque de «Cobrar $280.00»
        rule.waitForIdle()
        assertEquals(1, relecturas)
        // Codex r5 #1: esa relectura falló (500, WiFi malo) y arriba sigue lo de antes: no se contradice y se puede volver a pedir.
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertDoesNotExist()
        rule.onNodeWithText("La cuenta cambió. Actualizar").performClick()
        rule.waitForIdle()
        assertEquals(2, relecturas)
        arriba.value = abierta.copy(total = 0.0, pagadaConPaquete = true) // ya se releyó
        rule.waitForIdle()
        assertEquals(2, relecturas)
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertExists()

        detalle.value = debe // y al revés: le agregan algo
        rule.waitForIdle()
        assertEquals(3, relecturas)
    }

    // hz:15ec4b14:D22 (Codex r3 #9): desde la ficha de la cita se tocó «Cobrar $25.00» y otra caja acababa de quitar ese producto.
    @Test fun `en la ventana del cobro la que su paquete ya pago tampoco se cierra, y la que quedo gratis si`() {
        val conPaquete = OrderDetail(id = "o1", orderNumber = "RES-1", preBillBalance = PreBillBalance(0, 0, 0), pagadaConPaquete = true,
            items = listOf(com.avoqado.pos.tables.data.OrderDetailItem("i1", productName = "Masaje", quantity = 1, unitPrice = 0.0, total = 0.0)))
        detalle.value = conPaquete
        // La ordinaria monta «Regresar el saldo», que pide su ViewModel a Hilt: aquí ya está puesto.
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = mockk<PaymentFlowViewModel>(relaxed = true) {
                every { conexionDelSaldo } returns MutableStateFlow(true)
                every { servidorDelSaldo } returns MutableStateFlow(true)
                every { pinDeGerentePrendido } returns MutableStateFlow(false)
                every { ofreceRegresarSaldo(any(), any(), any()) } returns false
            } as T
        })["regreso-o1", PaymentFlowViewModel::class.java]
        rule.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm) } }
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertExists()
        rule.onNodeWithText("Cerrar cuenta ($0.00)").assertDoesNotExist()

        detalle.value = conPaquete.copy(pagadaConPaquete = null) // con un producto gratis: hay que cerrarla para que salga del inventario
        rule.waitForIdle()
        rule.onNodeWithText("Cerrar cuenta ($0.00)").assertExists()
    }

    // Codex botones r2 #3: otra caja la terminó de pagar mientras se leía «La cuenta cambió…».
    @Test fun `el aviso del importe viejo no tapa que ya no se debe nada`() {
        coEvery { vm.ofertaParaCobrar(any(), any()) } coAnswers { detalle.value = null; mensaje.value = SIN_SALDO_PENDIENTE; OfertaDeLaCuenta.NADA }
        rule.setContent { CobroDeCuentaScreen("o1", onSalir = {}, viewModel = vm, avisoDelToque = "La cuenta cambió: antes faltaban $1,300.00.") }
        rule.waitForIdle()
        rule.onNodeWithText("La cuenta cambió: antes faltaban $1,300.00.").assertExists()
        rule.onNodeWithText(SIN_SALDO_PENDIENTE).assertExists()
    }

    @Test fun `en la tablet las acciones van de dos en dos, del alto y la letra de Cobrar, y la que sobra ocupa el renglon`() {
        rule.setContent {
            Column {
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

    // Visto en la D3 con internet lento: al tocar «Cobrar» se quitaba «Agregar productos» y «Reimprimir comanda» se estiraba.
    @Test fun `mientras se consulta la cuenta Agregar productos se queda en su lugar en gris`() {
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) { every { porQueNo(any()) } returns null }
        detalle.value = cuenta.copy(aceptaProductos = true)
        rule.setContent {
            val leida by detalle.collectAsState()
            AccionesDeDosEnDos { celda ->
                ultimaQueAceptaProductos("o1", leida)?.let { BotonAgregarProductos(it, enLinea = true, agregar, celda, leyendo = leida == null) }
                SecondaryButton("Reimprimir comanda", onClick = {}, modifier = celda)
            }
        }
        val (antes, vecino) = caja("Agregar productos") to caja("Reimprimir comanda")
        rule.onNodeWithText("Agregar productos").assertIsEnabled()

        detalle.value = null
        rule.waitForIdle()
        rule.onNodeWithText("Agregar productos").assertIsNotEnabled()
        assertEquals(antes, caja("Agregar productos"))
        assertEquals(vecino, caja("Reimprimir comanda"))

        detalle.value = cuenta.copy(aceptaProductos = false) // la lectura nueva dice que ya no
        rule.waitForIdle()
        rule.onNodeWithText("Agregar productos").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "w360dp-h740dp") fun `en un telefono va una por renglon`() {
        rule.setContent { AccionesDeDosEnDos { celda -> for (t in listOf("Agregar productos", "Reimprimir comanda")) SecondaryButton(t, onClick = {}, modifier = celda) } }
        assertTrue(caja("Reimprimir comanda").top > caja("Agregar productos").top)
        assertEquals(360f, caja("Agregar productos").width.value, 1f)
    }
}
