package com.avoqado.pos.onlineorders

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.onlineorders.data.ComandaIncompleta
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.presentation.FranjaDeComandaIncompleta
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:d97109a2:D7: «El pedido #W-17 no salió en Barra», con sus dos botones del MISMO pedido. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FranjaDeComandaIncompletaTest {

    @get:Rule val rule = createComposeRule()

    private fun aviso(id: String, folio: String, vararg faltan: String) = ComandaIncompleta(
        mockk<OnlineOrder> { every { orderId } returns id; every { orderNumber } returns folio }, "v1", faltan.toList(),
    )

    @Test
    fun `P1 el texto y los botones son del mismo pedido, y dos toques mandan una sola reimpresion`() {
        var avisos by mutableStateOf(listOf(aviso("p1", "W-17", "Barra"), aviso("p2", "W-18", "Cocina", "Barra")))
        val mandados = mutableListOf<String>()
        val papel = CompletableDeferred<Unit>()
        rule.setContent {
            FranjaDeComandaIncompleta(avisos, true, { mandados += it.pedido.orderId; papel.await() }, { id -> avisos = avisos.filterNot { it.pedido.orderId == id } })
        }
        rule.onNodeWithText("El pedido #W-17 no salió en Barra. Revisa la impresora. (1 de 2)").assertExists()
        rule.onNodeWithText("Reimprimir").performClick()
        rule.onNodeWithText("Reimprimiendo…").assertIsNotEnabled().performClick()
        assertEquals(listOf("p1"), mandados)
        papel.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("El pedido #W-18 no salió en Cocina ni en Barra. Revisa la impresora.").assertExists()
    }

    /** hz:a5bfc2b4:D1: sin «Reimprimir»: el SERVIDOR la sigue pidiendo y sale sola en cuanto una caja pueda; reimprimirla sacaría dos. */
    @Test
    fun `P1 si no salio ningun papel dice que avise a cocina y solo trae Entendido`() {
        var cerrado: String? = null
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17"), aviso("p2", "W-18", "Barra")), true, {}, { cerrado = it }) }
        rule.onNodeWithText("La comanda del pedido W-17 no salió en esta caja: avísale a cocina (1 de 2)").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals("p1", cerrado)
    }

    @Test
    fun `sin permiso se ve el aviso pero no Reimprimir`() {
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17", "Barra")), false, {}, {}) }
        rule.onNodeWithText("El pedido #W-17 no salió en Barra. Revisa la impresora.").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
    }
}
