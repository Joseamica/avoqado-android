package com.avoqado.pos.payment

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.SincronizacionDelCobro
import com.avoqado.pos.payment.domain.textoDeTicketSinEnviar
import com.avoqado.pos.payment.presentation.PaymentResultScreen
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:20bf198f:D6: con internet malo, «Cobro exitoso» no decía nada mientras mandaba el ticket (la ventana se cierra al enviar). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h900dp-land")
class EnvioDelTicketTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var correo by mutableStateOf(false)
    private var whatsApp by mutableStateOf(false)

    private fun montar() = rule.setContent {
        AvoqadoTheme {
            PaymentResultScreen(
                totalCents = 5_000, method = PaymentMethod.CASH, paymentId = "pago",
                isSendingEmail = correo, onSendEmail = {}, isSendingWhatsApp = whatsApp, onSendWhatsApp = {}, onDone = {},
            )
        }
    }

    @Test
    fun `mientras manda el ticket su renglon lo dice y no se puede tocar otra vez`() {
        montar()
        rule.onNodeWithText("Enviar por correo").performScrollTo().assertHasClickAction().assertIsEnabled()

        correo = true
        rule.onNodeWithText("Enviando ticket por correo...").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        rule.onAllNodesWithText("Enviar por correo").assertCountEquals(0)
        rule.onNodeWithText("Enviar por WhatsApp").performScrollTo().assertIsEnabled()

        correo = false
        whatsApp = true
        rule.onNodeWithText("Enviando ticket por WhatsApp...").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithText("Enviar por correo").performScrollTo().assertIsEnabled()

        whatsApp = false
        rule.onNodeWithText("Enviar por WhatsApp").performScrollTo().assertIsEnabled()
    }

    /** hz:2d85d6fc:D5: cobro sin conexión. En gris dice por qué; al sincronizar se prende sin salir de la pantalla. */
    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun `en cola dice que espera a sincronizar, y con su pago se prende`() {
        var sincronizacion by mutableStateOf(SincronizacionDelCobro.PENDIENTE)
        var pago by mutableStateOf<String?>(null)
        rule.setContent {
            AvoqadoTheme {
                PaymentResultScreen(
                    totalCents = 5_000, method = PaymentMethod.CASH, isQueued = true, sincronizacion = sincronizacion,
                    canSendReceipt = pago != null, onSendEmail = {}, onSendWhatsApp = {}, onDone = {},
                )
            }
        }
        fun renglones(detalle: String?, prendidos: Boolean) = listOf("Enviar por correo", "Enviar por WhatsApp").forEach { titulo ->
            rule.onNode(hasText(titulo) and hasClickAction()).performScrollTo().run { if (prendidos) assertIsEnabled() else assertIsNotEnabled() }
            for (d in listOf("Al sincronizar", "Desde Ventas")) {
                rule.onAllNodes(hasText(titulo) and hasText(d)).assertCountEquals(if (d == detalle) 1 else 0)
            }
        }
        renglones("Al sincronizar", prendidos = false)
        sincronizacion = SincronizacionDelCobro.REGISTRANDO
        renglones("Al sincronizar", prendidos = false)
        sincronizacion = SincronizacionDelCobro.SINCRONIZADA
        renglones("Desde Ventas", prendidos = false)
        pago = "pago"
        renglones(null, prendidos = true)
        pago = null
        sincronizacion = SincronizacionDelCobro.RECHAZADA
        renglones(null, prendidos = false)
    }

    @Test
    fun `el error dice que fue el ticket y que hacer, sin ingles ni codigos sueltos`() {
        // Sin internet no salió nada; si salió y no contestaron, el ticket pudo llegar: no se afirma que no.
        assertEquals("No se pudo enviar el ticket: no hay internet. Intenta de nuevo cuando vuelva.", textoDeTicketSinEnviar(UnknownHostException("host")))
        for (sinRespuesta in listOf(SocketTimeoutException("timeout"), java.io.IOException("unexpected end of stream"))) {
            assertEquals("No pudimos confirmar el envío del ticket. Revisa el internet e intenta de nuevo.", textoDeTicketSinEnviar(sinRespuesta))
        }
        assertEquals(
            "No se pudo enviar el ticket (error 400). Revisa el correo o el número e intenta de nuevo.",
            textoDeTicketSinEnviar(OrderRepository.ServerException(400, "x")),
        )
        // hz:e255fb63:D1: «al del cliente» lo explica el SERVIDOR.
        assertEquals("Este cliente no tiene correo guardado.", textoDeTicketSinEnviar(Exception("Este cliente no tiene correo guardado.")))
        // `receiptSendFrom` decide la pantalla del cliente por la palabra «enviado»: un error nunca la lleva.
        for (e in listOf(UnknownHostException(), SocketTimeoutException(), OrderRepository.ServerException(400, "x"), OrderRepository.ServerException(500, "x"), Exception())) {
            assertFalse(textoDeTicketSinEnviar(e).contains("enviado", ignoreCase = true))
        }
    }
}
