package com.avoqado.pos.escritorio.teclado

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.components.EnterDePersona
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.presentation.PaymentResultScreen
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:5e5cb690:D1: en WINDOWS, «Enviar ticket» se escribe sin dar clic en el campo, y Enter hace lo mismo que «Enviar». */
@OptIn(ExperimentalTestApi::class)
class MandarElTicketConTecladoTest {
    private val carpeta = Files.createTempDirectory("ticket-con-teclado")
    private val contexto = ContextoDeEscritorio(carpeta)
    private val correos = mutableListOf<String>()
    private val telefonos = mutableListOf<String>()
    private var salidas = 0

    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private fun ComposeUiTest.cobrado() = setContent {
        CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
            LocalView provides View(contexto), LocalEsEscritorio provides true) {
            AvoqadoTheme(darkTheme = false) {
                PaymentResultScreen(
                    totalCents = 12_345, method = PaymentMethod.CASH, paymentId = "pago-1",
                    onSendWhatsApp = { telefonos += it }, onSendEmail = { correos += it }, onPrintReceipt = {},
                    onDone = { salidas++ },
                )
            }
        }
    }

    private fun ComposeUiTest.enter() { onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }; waitForIdle() }

    @Test fun `el correo se escribe sin clic y Enter lo manda una sola vez`() = runComposeUiTest {
        cobrado()
        onNodeWithText("Enviar por correo").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).assertIsFocused()
        enter() // vacío: no manda nada ni cierra
        assertEquals(emptyList(), correos)
        onNode(hasSetTextAction()).performTextInput("ana@ejemplo")
        Thread.sleep(150)
        enter() // a medias: tampoco
        assertEquals(emptyList(), correos)
        onNode(hasSetTextAction()).performTextInput(".com")
        Thread.sleep(150) // a ritmo de persona: el Enter de arriba también es una tecla
        enter()
        assertEquals(listOf("ana@ejemplo.com"), correos)
        onAllNodesWithText("Enviar ticket por correo").assertCountEquals(0)
        assertEquals(0, salidas) // el Enter no cayó en «Venta nueva»
    }

    @Test fun `el WhatsApp entra al numero y no a la bandera, y a medias Enter no manda`() = runComposeUiTest {
        cobrado()
        onNodeWithText("Enviar por WhatsApp").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).assertIsFocused()
        onNode(hasSetTextAction()).performTextInput("550000")
        enter()
        assertEquals(emptyList(), telefonos)
        onNode(hasSetTextAction()).performTextInput("0000")
        Thread.sleep(150)
        enter()
        assertEquals(listOf("+525500000000"), telefonos)
        assertEquals(0, salidas)
    }

    @Test fun `el Enter de la pistola no manda el ticket a su codigo`() = runComposeUiTest {
        cobrado()
        onNodeWithText("Enviar por WhatsApp").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).performTextInput("5512345678")
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.ShiftLeft); pressKey(Key.Enter) } // la última tecla de la ráfaga y su Enter
        waitForIdle()
        assertEquals(emptyList(), telefonos)
        assertEquals(0, salidas)
    }

    @Test fun `el Enter de una persona manda al soltar y el pegado a otra tecla no`() {
        var ahora = 1_000L
        var mandados = 0
        val enter = EnterDePersona { ahora }
        fun baja(k: Key) = enter.tecla(k, KeyEventType.KeyDown) { mandados++ }
        fun sube(k: Key) = enter.tecla(k, KeyEventType.KeyUp) { mandados++ }

        sube(Key.Enter) // el soltar del Enter que abrió la ventana
        assertEquals(0, mandados)
        repeat(10) { ahora += 10; assertEquals(false, baja(Key.Five)); assertEquals(false, sube(Key.Five)) }
        ahora += 10
        assertEquals(true, baja(Key.Enter)); assertEquals(true, sube(Key.Enter))
        assertEquals(0, mandados)
        ahora += 100
        assertEquals(true, baja(Key.Enter))
        assertEquals(0, mandados)
        assertEquals(true, sube(Key.Enter))
        assertEquals(1, mandados)
        ahora += 100
        assertEquals(false, baja(Key.Tab)) // Tab sigue pasando al siguiente botón
        ahora += 100
        baja(Key.NumPadEnter); sube(Key.NumPadEnter)
        assertEquals(2, mandados)
    }
}
