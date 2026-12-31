package com.avoqado.pos.cashdrawer.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PapelDeApertura.Aviso
import com.avoqado.pos.cashdrawer.data.PapelDeApertura.Falla
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:308c6202:D1 — lo que ve y toca quien abre la caja: el interruptor, la franja si el papel no salió y el botón para sacarlo otra vez. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class PapelAlAbrirPantallaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val caja = com.avoqado.pos.cashdrawer.sesionLocal("local-1", openedAt = 0, startingAmountCents = 50_000).copy(venueId = "v1")
    private val pedidos = mutableListOf<Pair<Int, PedidoDelPapel>>()

    private fun tocar(texto: String) {
        rule.onNode(hasText(texto) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(700) // medio segundo sin contestar (doble toque)
    }
    private fun interruptor() = rule.onNode(isToggleable())

    @androidx.compose.runtime.Composable
    private fun Hoja(imprimir: Boolean, abriendo: Boolean = false) = AvoqadoTheme {
        OpenDrawerSheet(
            onConfirm = { cents, pedido -> pedidos += cents to pedido }, onDismiss = {}, antes = null, revisando = false,
            imprimir = imprimir, abriendo = abriendo,
        )
    }

    // MARK: - La hoja

    @Test
    fun `la hoja trae el interruptor como lo dejo el aparato y confirma con lo que se ve y lo contado`() {
        rule.setContent { Hoja(imprimir = true) }
        interruptor().assertIsOn()
        tocar(CONTAR_BILLETES)
        rule.onNodeWithContentDescription("Agregar uno: Billetes de \$500").performSemanticsAction(SemanticsActions.OnClick)
        tocar(USAR_ESTE_TOTAL)
        tocar("Abrir caja")
        rule.runOnIdle {
            assertEquals(listOf(50_000 to PedidoDelPapel(true, ConteoDeEfectivo().con(PiezaDeEfectivo.BILLETE_500, 1))), pedidos)
        }
    }

    @Test
    fun `se prende con un toque, sobrevive a girar la pantalla y mientras abre no se mueve`() {
        val giro = StateRestorationTester(rule)
        var abriendo by mutableStateOf(false)
        giro.setContent { Hoja(imprimir = false, abriendo = abriendo) }
        interruptor().assertIsOff().performSemanticsAction(SemanticsActions.OnClick)
        interruptor().assertIsOn()
        giro.emulateSavedInstanceStateRestore()
        interruptor().assertIsOn()
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("500")
        rule.mainClock.advanceTimeBy(700)
        tocar("Abrir caja")
        rule.runOnIdle { assertEquals(true, pedidos.single().second.imprimir); abriendo = true }
        interruptor().assertIsNotEnabled()
    }

    // MARK: - La franja

    @Test
    fun `la franja dice por que no salio y sus dos botones`() {
        var aviso by mutableStateOf<Aviso?>(null)
        var imprimiendo by mutableStateOf(false)
        val tocados = mutableListOf<String>()
        rule.setContent {
            AvoqadoTheme { FranjaDelPapelDeApertura(aviso, "v1", puedeOperar = { true }, imprimiendo, { tocados += "volver" }, { tocados += "entendido" }) }
        }
        rule.onNodeWithText("Entendido").assertDoesNotExist()

        rule.runOnIdle { aviso = Aviso(caja, Falla.NO_SALIO) }
        rule.onNodeWithText("No salió el comprobante del monto inicial. Revisa la impresora.").assertExists()
        rule.mainClock.advanceTimeBy(700)
        rule.onNodeWithText("Volver a imprimir").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Entendido").performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle { assertEquals(listOf("volver", "entendido"), tocados); imprimiendo = true }
        rule.onNodeWithText("Imprimiendo…").assertIsNotEnabled()

        rule.runOnIdle { aviso = Aviso(caja, Falla.SIN_IMPRESORA); imprimiendo = false }
        rule.onNodeWithText("No hay impresora de tickets para el comprobante del monto inicial.").assertExists()
    }

    @Test
    fun `la franja no sale en otra sucursal ni a quien no opera la caja`() {
        var negocio by mutableStateOf("v2")
        var puede by mutableStateOf(true)
        rule.setContent { AvoqadoTheme { FranjaDelPapelDeApertura(Aviso(caja, Falla.NO_SALIO), negocio, { puede }, false, {}, {}) } }
        rule.onNodeWithText("Entendido").assertDoesNotExist()
        rule.runOnIdle { negocio = "v1"; puede = false }
        rule.onNodeWithText("Entendido").assertDoesNotExist()
        rule.runOnIdle { puede = true }
        rule.onNodeWithText("Entendido").assertExists()
    }

    /** Codex código r1 #2: el DUEÑO le quita la caja a quien tiene la franja enfrente; nada la vuelve a pintar, pero el toque ya no imprime. */
    @Test
    fun `si le quitaron la caja con la franja a la vista, tocar no imprime y la quita`() {
        var puede = true // a propósito no es estado de Compose: el permiso cambia sin avisarle a la pantalla
        val tocados = mutableListOf<String>()
        rule.setContent {
            AvoqadoTheme { FranjaDelPapelDeApertura(Aviso(caja, Falla.NO_SALIO), "v1", { puede }, false, { tocados += "volver" }, { tocados += "entendido" }) }
        }
        rule.mainClock.advanceTimeBy(700)
        puede = false
        rule.onNodeWithText("Volver a imprimir").performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle { assertEquals(listOf("entendido"), tocados) }
    }

    // MARK: - La caja abierta

    @Test
    fun `junto a quien abrio hay un boton para sacar el papel, apagado mientras imprime`() {
        var imprimiendo by mutableStateOf(false)
        var toques = 0
        rule.setContent { AvoqadoTheme { RenglonDeApertura("Abierta 30 dic, 10:00 por Ana", imprimiendo) { toques++ } } }
        val boton = rule.onNodeWithContentDescription("Imprimir comprobante de apertura")
        boton.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle { assertEquals(1, toques); imprimiendo = true }
        boton.assertIsNotEnabled()
    }
}
