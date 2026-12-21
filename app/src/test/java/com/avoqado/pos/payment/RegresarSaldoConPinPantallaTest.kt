package com.avoqado.pos.payment

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.payment.presentation.DialogoDeRegresoDeSaldo
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.lecturaDelRegresoAlDia
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Permisos 4e-2 (hz:1c2e2347:D7): la ventana de «Regresar el saldo y cancelar». El tope del PIN es el saldo más nuevo que tiene la
 * pantalla al tocar, y mientras la cuenta se vuelve a leer el botón no se puede tocar (si no, saldría con el tope de antes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RegresarSaldoConPinPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val pin = MutableStateFlow(true)
    private val topes = mutableListOf<Long?>()
    private var lecturas = 0
    private var respuestaYaNoSirve = false
    private val vm = mockk<PaymentFlowViewModel>(relaxed = true) {
        every { conexionDelSaldo } returns MutableStateFlow(true)
        every { servidorDelSaldo } returns MutableStateFlow(true)
        every { cancelFailure } returns MutableStateFlow(null)
        every { prepararRegresoDeSaldo(any(), any(), any(), any()) } returns true
        every { pinDeGerentePrendido } returns pin
        coEvery { regresarSaldoYCancelar(any(), any()) } coAnswers {
            topes += firstArg<Long?>()
            if (respuestaYaNoSirve) secondArg<suspend () -> Unit>().invoke()
            false
        }
    }
    private var saldo by mutableStateOf<Long?>(15000L)
    private var alDia by mutableStateOf(true)
    private var cerrada by mutableStateOf(false)

    private fun pintar() = rule.setContent {
        DialogoDeRegresoDeSaldo("o", 1, saldoCents = saldo, pagada = cerrada, lecturaAlDia = alDia, onReleer = { lecturas++ },
            onDismiss = {}, onCancelada = {}, viewModel = vm)
    }
    private fun boton() = rule.onNode(hasText(TextosDeTarjetas.REGRESAR_SALDO_Y_CANCELAR) and hasClickAction())

    @Test fun `mientras la cuenta se vuelve a leer no se puede tocar Regresar`() {
        alDia = false
        pintar()
        boton().assertIsNotEnabled()
        alDia = true
        boton().assertIsEnabled()
    }

    // Codex código 4e-2 r1 #3: si la relectura falla, «Regresar» sigue apagado y hay cómo volver a leer.
    @Test fun `sin la lectura al dia se puede volver a consultar`() {
        alDia = false
        pintar()
        rule.onNode(hasText("Volver a consultar") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(1, lecturas)
        boton().assertIsNotEnabled()
    }

    // Codex código 4e-2 r2 #2: si la lectura dice que otra caja ya cerró la cuenta, no se ofrece leerla otra vez: se dice.
    @Test fun `cuenta cerrada por otra caja - dice que no hay saldo y no ofrece volver a consultar`() {
        pintar()
        alDia = false
        cerrada = true
        rule.waitForIdle()
        rule.onNode(hasText("Esta cuenta no tiene saldo pendiente.")).assertExists()
        rule.onNode(hasText("Volver a consultar")).assertDoesNotExist()
        boton().assertIsNotEnabled()
    }

    @Test fun `la cuenta de Pedidos esta al dia solo con su detalle leido`() {
        assertTrue(lecturaDelRegresoAlDia(0, "o", "o"))
        assertFalse("La relectura falló: queda la fila vieja de la lista", lecturaDelRegresoAlDia(0, null, "o"))
        assertFalse(lecturaDelRegresoAlDia(1, "o", "o"))
        assertFalse(lecturaDelRegresoAlDia(0, "otra", "o"))
    }

    // Codex código 4e-2 r1 #4: si apagan el PIN de gerente con la ventana abierta, el botón no se queda prendido sin hacer nada.
    @Test fun `PIN apagado con la ventana abierta y sin permiso - Regresar se apaga y dice por que`() {
        pintar()
        boton().assertIsEnabled()
        pin.value = false
        rule.waitForIdle()
        boton().assertIsNotEnabled()
        rule.onNode(hasText("No tienes permiso para regresar el saldo. Pídeselo a tu gerente.")).assertExists()
    }

    @Test fun `con el permiso la lectura pendiente no apaga Regresar`() {
        every { vm.puedeRegresarSinPin } returns true
        alDia = false
        pintar()
        boton().assertIsEnabled()
    }

    @Test fun `el tope es el saldo mas nuevo al tocar`() {
        pintar()
        saldo = 20000L
        rule.waitForIdle()
        boton().performClick()
        rule.waitForIdle()
        assertEquals(listOf<Long?>(20000L), topes)
    }

    @Test fun `una autorizacion que ya no sirve relee la cuenta`() {
        respuestaYaNoSirve = true
        pintar()
        boton().performClick()
        rule.waitForIdle()
        assertEquals(1, lecturas)
    }
}
