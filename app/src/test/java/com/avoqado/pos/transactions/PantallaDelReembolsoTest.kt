package com.avoqado.pos.transactions

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.transactions.data.AssociatedRefundData
import com.avoqado.pos.transactions.data.DesenlaceDeReembolso
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.PantallaDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.comoQuedo
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:801a9cf9:D2: como en Square, hasta saber cómo quedó el reembolso no se sale, y lo dice la misma pantalla hasta tocar «Listo». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class PantallaDelReembolsoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val quienEnvia = CoroutineScope(Dispatchers.Unconfined)

    @After fun soltar() {
        quienEnvia.cancel()
        ReembolsoEnPantalla.estado.value = null
        PantallaDelPos.guardandoAlta.value = false
    }

    private fun hecho(sesion: Long = 1) = EstadoDelReembolso.Termino(sesion, "Reembolso completado", "$300.00\nEfectivo", hecho = true)

    private fun enviar(sesion: Long = 1, comoQuedo: EstadoDelReembolso.Termino = hecho(sesion)): CompletableDeferred<Unit> {
        val contesta = CompletableDeferred<Unit>()
        quienEnvia.async(start = CoroutineStart.UNDISPATCHED) {
            ReembolsoEnPantalla.mientras(sesion, "Reembolsando $300.00…", { comoQuedo }) { contesta.await() }
        }
        rule.waitForIdle()
        return contesta
    }

    private fun atras() = rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }

    @Test fun `no se sale mientras va en camino, y la misma pantalla dice cómo quedó hasta tocar Listo`() {
        rule.setContent { AvoqadoTheme { PantallaDelReembolso(1) } }
        rule.waitForIdle()
        val contesta = enviar()
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        atras()
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        assertTrue("ni las pestañas ni la persona cambian", PantallaDelPos.guardandoAlta.value)

        rule.mainClock.autoAdvance = false
        contesta.complete(Unit)
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Reembolso completado").assertIsDisplayed()
        rule.onNodeWithText("$300.00\nEfectivo").assertIsDisplayed()
        rule.onNodeWithText("Reembolsando $300.00…").assertDoesNotExist()
        // El toque impaciente de la espera no lo contesta sin leer: ni «Listo», ni la X, ni Atrás (Codex r7 #5).
        rule.onNodeWithText("Listo").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        atras()
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("Reembolso completado").assertIsDisplayed()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertFalse(PantallaDelPos.guardandoAlta.value)
        rule.onNodeWithText("Listo").performClick()
        rule.onNodeWithText("Reembolso completado").assertDoesNotExist()
        assertNull(ReembolsoEnPantalla.estado.value)
    }

    /** Codex r7 #7: girar la tableta quitaba a quien esperaba y con él la pantalla: nadie decía si el dinero se había devuelto. */
    @Test fun `si se va quien lo pidió, el envío sigue y dice cómo quedó`() {
        rule.setContent { AvoqadoTheme { PantallaDelReembolso(1) } }
        rule.waitForIdle()
        val contesta = enviar()
        quienEnvia.cancel()
        rule.waitForIdle()
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        contesta.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Reembolso completado").assertIsDisplayed()
    }

    /** Codex r7 #2: sin tocar «Listo», la siguiente persona veía el reembolso de la anterior como si fuera suyo. */
    @Test fun `quien entra después no ve el de la persona anterior, y uno viejo no pisa el que va en camino`() {
        val sesion = mutableLongStateOf(1)
        rule.setContent { AvoqadoTheme { PantallaDelReembolso(sesion.longValue) } }
        rule.waitForIdle()
        val deAna = enviar(sesion = 1)
        sesion.longValue = 2
        rule.waitForIdle()
        rule.onNodeWithText("Reembolsando $300.00…").assertDoesNotExist()
        val deBeto = enviar(sesion = 2, EstadoDelReembolso.Termino(2, "El reembolso no se hizo", "Ya no queda nada por devolver", hecho = false))
        deAna.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Reembolsando $300.00…").assertIsDisplayed()
        deBeto.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("El reembolso no se hizo").assertIsDisplayed()
        rule.onNodeWithText("Entendido").assertIsDisplayed()
    }

    @Test fun `todo desenlace dice cómo quedó, y nunca completado si falta que alguien entregue el dinero`() {
        val pedido = PendingRefund("venue", "pago", "{}", "llave", importeCents = 30000, conQue = "Efectivo")
        val porFuera = pedido.copy(conQue = "Uber Eats\nLo devuelve Uber Eats, no tú.", porFuera = true)
        val si = DesenlaceDeReembolso.Hecho(AssociatedRefundData("r", 300.0, 0.0, "COMPLETED"))
        fun de(d: DesenlaceDeReembolso, p: PendingRefund = pedido, reenvio: Boolean = false) = comoQuedo(d, p, 1, reenvio).also { assertEquals(1L, it.sesion) }
        assertEquals(hecho(), de(si))
        assertEquals("Se confirmó el reembolso", de(si, reenvio = true).titulo)
        assertEquals(EstadoDelReembolso.Termino(1, "Reembolso registrado", "$300.00\nUber Eats\nLo devuelve Uber Eats, no tú.", hecho = true), de(si, porFuera))
        assertEquals("Reembolso registrado", de(si, porFuera, reenvio = true).titulo)
        mapOf(
            DesenlaceDeReembolso.Pendiente("x") to ("Reembolso sin confirmar" to "x"),
            DesenlaceDeReembolso.Rechazado("x", null) to ("El reembolso no se hizo" to "x"),
            DesenlaceDeReembolso.Rechazado("x", null, consta = false) to ("Reembolso sin confirmar" to "x"),
            DesenlaceDeReembolso.OtroPendiente to ("El reembolso no se hizo" to TextosCambio.REEMBOLSO_SIN_CONFIRMAR),
            DesenlaceDeReembolso.GuardadoFallido to ("El reembolso no se hizo" to TextosCambio.REEMBOLSO_GUARDADO_FALLIDO),
        ).forEach { (desenlace, dice) -> assertEquals(EstadoDelReembolso.Termino(1, dice.first, dice.second, hecho = false), de(desenlace)) }
    }
}
