package com.avoqado.pos.onlineorders

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.ComandaIncompleta
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.presentation.FranjaDeComandaIncompleta
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    /**
     * hz:a5bfc2b4:D1: puede ser la tablet de un negocio sin impresora ni cocina: lo prepara quien la lee. Sin «Reimprimir»: el SERVIDOR la sigue
     * pidiendo y sale sola en cuanto una caja pueda; reimprimirla sacaría dos.
     */
    @Test
    fun `P1 si no salio ningun papel dice que lo prepare o avise y solo trae Entendido`() {
        var cerrado: String? = null
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17"), aviso("p2", "W-18", "Barra")), true, {}, { cerrado = it }) }
        rule.onNodeWithText("La comanda del pedido W-17 no salió en esta caja: prepáralo o avísale a quien lo prepara (1 de 2)").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals("p1", cerrado)
    }

    /** hz:a5bfc2b4:D1: los de una clase salen juntos: una franja y un toque, no ocho. Lo que faltó en UNA impresora va aparte, con su «Reimprimir». */
    @Test
    fun `P1 las que no salieron van juntas en una franja con un solo Entendido, y la que falto en una impresora aparte`() {
        val enBarra = aviso("b1", "W-20", "Barra")
        var avisos by mutableStateOf((1..8).map { aviso("p$it", "W-$it") } + enBarra)
        val cerrados = mutableListOf<String>()
        rule.setContent { FranjaDeComandaIncompleta(avisos, true, {}, { id -> cerrados += id; avisos = avisos.filterNot { it.pedido.orderId == id } }) }
        rule.onNodeWithText("8 comandas no salieron en esta caja: prepáralas o avísale a quien las prepara (1 de 2)").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
        rule.onNodeWithText("Entendido").performClick()
        assertEquals((1..8).map { "p$it" }, cerrados)
        rule.onNodeWithText("El pedido #W-20 no salió en Barra. Revisa la impresora.").assertExists()

        rule.runOnIdle { avisos = listOf(enBarra, aviso("p1", "W-1"), aviso("p2", "W-2")) }
        rule.onNodeWithText("El pedido #W-20 no salió en Barra. Revisa la impresora. (1 de 2)").assertExists()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("2 comandas no salieron en esta caja: prepáralas o avísale a quien las prepara").assertExists()
    }

    /** La franja tiene tope de 4 renglones y qué hacer va al final: con la letra grande de Android (1.3) no se corta. */
    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `P2 en un telefono con letra grande se lee completo`() {
        val enBarra = aviso("b1", "W8MMW", "Barra")
        var avisos by mutableStateOf(listOf(aviso("p1", "W4K7M"), enBarra))
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f)) {
                AvoqadoTheme { FranjaDeComandaIncompleta(avisos, true, {}, {}) }
            }
        }
        for (principio in listOf("La comanda del pedido W4K7M", "12 comandas no salieron")) {
            val texto = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText(principio, substring = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(texto) }
            assertFalse("$principio: ${texto.single().lineCount} renglones", texto.single().hasVisualOverflow)
            rule.runOnIdle { avisos = (1..12).map { aviso("p$it", "W$it") } + enBarra }
        }
    }

    @Test
    fun `sin permiso se ve el aviso pero no Reimprimir`() {
        rule.setContent { FranjaDeComandaIncompleta(listOf(aviso("p1", "W-17", "Barra")), false, {}, {}) }
        rule.onNodeWithText("El pedido #W-17 no salió en Barra. Revisa la impresora.").assertExists()
        rule.onNodeWithText("Reimprimir").assertDoesNotExist()
    }
}
