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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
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

    private val topes = mutableListOf<Long?>()
    private var lecturas = 0
    private var respuestaYaNoSirve = false
    private val vm = mockk<PaymentFlowViewModel>(relaxed = true) {
        every { conexionDelSaldo } returns MutableStateFlow(true)
        every { servidorDelSaldo } returns MutableStateFlow(true)
        every { cancelFailure } returns MutableStateFlow(null)
        every { prepararRegresoDeSaldo(any(), any(), any(), any()) } returns true
        coEvery { regresarSaldoYCancelar(any(), any()) } coAnswers {
            topes += firstArg<Long?>()
            if (respuestaYaNoSirve) secondArg<suspend () -> Unit>().invoke()
            false
        }
    }
    private var saldo by mutableStateOf<Long?>(15000L)
    private var alDia by mutableStateOf(true)

    private fun pintar() = rule.setContent {
        DialogoDeRegresoDeSaldo("o", 1, saldoCents = saldo, pagada = false, lecturaAlDia = alDia, onReleer = { lecturas++ },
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
