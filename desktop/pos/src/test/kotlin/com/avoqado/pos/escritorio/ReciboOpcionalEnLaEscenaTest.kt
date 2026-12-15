package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayScreen
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.customerdisplay.money
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentResultScreen
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * «Ofrecer recibo» (`showReceiptScreen`) apagado esconde SÓLO el envío. En la caja: «Enviar por correo» y «Enviar por
 * WhatsApp» (igual que iOS); «Imprimir recibo» y «Venta nueva» siguen. En la pantalla del cliente: sólo el gracias y el
 * total, sin QR ni opciones. El ticket impreso no cambia.
 */
@OptIn(ExperimentalTestApi::class)
class ReciboOpcionalEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("recibo-opcional")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    @Composable private fun superficie(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
            LocalView provides View(contexto)) { AvoqadoTheme(darkTheme = false, content = content) }
    }

    private fun ComposeUiTest.caja(offerReceipt: Boolean) = setContent {
        superficie {
            PaymentResultScreen(
                totalCents = 12_345, method = PaymentMethod.CASH, paymentId = "pago-1",
                onSendWhatsApp = {}, onSendEmail = {}, onPrintReceipt = {},
                offerReceipt = offerReceipt, onDone = {},
            )
        }
    }

    @Test fun `recibo apagado oculta correo y WhatsApp`() = runComposeUiTest {
        caja(offerReceipt = false)
        onNodeWithText("Imprimir ticket").assertExists()
        onNodeWithText("Venta nueva").assertExists()
        onAllNodesWithText("Enviar por correo").assertCountEquals(0)
        onAllNodesWithText("Enviar por WhatsApp").assertCountEquals(0)
    }

    @Test fun `recibo prendido los muestra`() = runComposeUiTest {
        caja(offerReceipt = true)
        onNodeWithText("Imprimir ticket").assertExists()
        onNodeWithText("Enviar por correo").assertExists()
        onNodeWithText("Enviar por WhatsApp").assertExists()
    }

    @Test fun `cliente con recibo apagado no ve QR ni opciones`() = runComposeUiTest {
        // Pantalla física táctil con captura: con «Ofrecer recibo» prendido aquí saldrían «¿Cómo quieres tu recibo?» y el QR.
        val state = CustomerDisplayState().apply { setPresenting(true); setCustomerCaptureEnabled(true); setTouchCapable(true) }
        state.show(CustomerContent.Done(totalCents = 12_345, receiptUrl = "https://x", offerReceipt = false))
        // Reloj a mano, como en PantallaDelClienteEnLaEscenaTest: la pantalla tiene animaciones infinitas.
        mainClock.autoAdvance = false
        setContent { superficie { CustomerDisplayScreen(state = state, onRating = {}, onTip = {}) } }

        fun soloGraciasYTotal() {
            mainClock.advanceTimeBy(1_000)
            onNodeWithText("¡Gracias por tu compra!").assertIsDisplayed()
            onNodeWithText(money(12_345)).assertIsDisplayed()
            listOf("¿Cómo quieres tu ticket?", "Escanea tu ticket", "o escanéalo con tu teléfono", "WhatsApp", "Correo")
                .forEach { onAllNodesWithText(it, substring = true).assertCountEquals(0) }
        }
        soloGraciasYTotal()
        // Sin pantalla táctil (el camino del QR) tampoco.
        state.setTouchCapable(false)
        soloGraciasYTotal()
    }

    private fun tactil() = CustomerDisplayState().apply { setPresenting(true); setCustomerCaptureEnabled(true); setTouchCapable(true) }

    /** hz:7fab3d27:D1 (Codex r4 #1): otra venta cambia el «Gracias» mientras el cliente teclea su número: no se queda para ese ticket. */
    @Test fun `el numero que teclea el cliente no se queda para el ticket de otra venta`() = runComposeUiTest {
        val state = tactil()
        state.show(CustomerContent.Done(totalCents = 15_000, receiptUrl = "https://b"))
        mainClock.autoAdvance = false
        setContent { superficie { CustomerDisplayScreen(state = state, onRating = {}, onTip = {}) } }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("WhatsApp").performClick()
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Tu WhatsApp").assertExists()

        state.show(CustomerContent.Done(totalCents = 10_000, receiptUrl = "https://a"))
        mainClock.advanceTimeBy(1_000)
        onAllNodesWithText("Tu WhatsApp").assertCountEquals(0)
        onNodeWithText("¿Cómo quieres tu ticket?").assertExists()
    }

    /** hz:7fab3d27:D1: cerrada la mesa, el cobro que mandaba el ticket ya no existe: queda el QR, sin opciones que no responden. */
    @Test fun `sin cobro que lo mande queda el QR sin las opciones de envio`() = runComposeUiTest {
        val state = tactil()
        val mesa = object : com.avoqado.pos.customerdisplay.CobroALaVista { override fun volverALaVista() = Unit }
        state.show(CustomerContent.Done(totalCents = 12_345, receiptUrl = "https://x"), de = mesa)
        mainClock.autoAdvance = false
        setContent { superficie { CustomerDisplayScreen(state = state, onRating = {}, onTip = {}) } }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("WhatsApp").assertExists()
        state.olvidar(mesa)
        mainClock.advanceTimeBy(1_000)
        onAllNodesWithText("WhatsApp").assertCountEquals(0)
        onNodeWithText("Escanea tu ticket", substring = true).assertExists()
    }

    /** hz:7fab3d27:D1 (Codex r3 #3, r4 #2): el toque que llega cuando la caja ya cambió de paso o de venta no cuenta. */
    @Test fun `un toque sobre lo que ya no esta en pantalla no cuenta`() = runComposeUiTest {
        val state = tactil()
        val opciones = listOf(com.avoqado.pos.customerdisplay.TipOption(10, 1_000), com.avoqado.pos.customerdisplay.TipOption(15, 1_500))
        state.show(CustomerContent.Tip(10_000, opciones, selectedTipCents = null))
        var propinas = 0
        mainClock.autoAdvance = false
        setContent { superficie { CustomerDisplayScreen(state = state, onRating = {}, onTip = { propinas++ }) } }
        mainClock.advanceTimeBy(1_000)
        val sinPropina = onNodeWithText("Sin propina").fetchSemanticsNode().let { nodo ->
            generateSequence(nodo) { it.parent }.firstNotNullOf { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick) }.action!!
        }
        state.show(CustomerContent.Tip(20_000, opciones, selectedTipCents = null)) // otra venta, y todavía no se vuelve a dibujar
        sinPropina()
        kotlin.test.assertEquals(0, propinas)
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Sin propina").performClick() // ya dibujada: sí cuenta
        mainClock.advanceTimeBy(1_000)
        kotlin.test.assertEquals(1, propinas)
    }

    /** hz:7fab3d27:D1 (Codex r6 #1): el dedo baja en la propina de B, la caja vuelve a A, y el cliente suelta: no es la propina de A. */
    @Test fun `un dedo que ya estaba abajo no toca la propina de otra venta al soltar`() = runComposeUiTest {
        fun cobro() = object : com.avoqado.pos.customerdisplay.CobroALaVista { override fun volverALaVista() = Unit }
        val state = tactil()
        val opciones = listOf(com.avoqado.pos.customerdisplay.TipOption(10, 1_000))
        state.show(CustomerContent.Tip(10_000, opciones, selectedTipCents = null, de = cobro()))
        var propinas = 0
        mainClock.autoAdvance = false
        setContent { superficie { CustomerDisplayScreen(state = state, onRating = {}, onTip = { propinas++ }) } }
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Sin propina").performTouchInput { down(center) }
        mainClock.advanceTimeBy(100)
        state.show(CustomerContent.Tip(10_000, opciones, selectedTipCents = null, de = cobro()))
        mainClock.advanceTimeBy(500)
        onNodeWithText("Sin propina").performTouchInput { up() }
        mainClock.advanceTimeBy(500)
        kotlin.test.assertEquals(0, propinas)
        onNodeWithText("Sin propina").performClick()
        mainClock.advanceTimeBy(500)
        kotlin.test.assertEquals(1, propinas)
    }
}
