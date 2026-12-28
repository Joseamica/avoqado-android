package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:0dc01bdd:D3: en la cuenta de una mesa se lee siempre cómo se entrega, junto a su nombre, y tocándolo se cambia. En un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class TipoEnLaBarraDeLaMesaTest {
    @get:Rule val compose = createComposeRule()

    private var tipo by mutableStateOf<String?>("TAKEOUT")
    private var toques = 0
    private val tiposDePedido = listOf("En el local", "Para llevar", "Entrega", "Recoger")

    private fun barra(nombre: String = "Mesa 5 · Terraza", cuentas: Int = 1, comensales: Int = 2) = compose.setContent {
        AvoqadoTheme {
            TableContextBar(nombre, covers = comensales, openedAt = null, onBack = {}, checkIndex = 0, checkCount = cuentas, tipo = tipo, onTipo = { toques++ })
        }
    }
    private fun lugarDe(texto: String): DpRect = compose.onNodeWithText(texto).getBoundsInRoot()
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto, substring = true).assertCountEquals(0)

    @Test fun `la barra dice el tipo y al tocarlo se cambia`() {
        barra()
        compose.onNodeWithText("Para llevar").assertHasClickAction().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, toques)
        tipo = "DINE_IN"
        compose.onNodeWithText("En el local").assertHasClickAction()
        noSeLee("Para llevar")
    }

    /** «Ana · Recoger» abre sin comensales: decía «0 personas». */
    @Test fun `sin comensales no dice 0 personas`() {
        barra("Ana", comensales = 0)
        noSeLee("persona")
    }

    /** Decir «En el local» sin haber leído la cuenta sería mentir. */
    @Test fun `mientras no se sabe el tipo la barra no dice ninguno`() {
        tipo = null
        barra()
        tiposDePedido.forEach(::noSeLee)
        tipo = "PICKUP"
        compose.onNodeWithText("Recoger").assertExists()
    }

    @Test fun `con dos cuentas y un nombre largo las dos pastillas y el nombre caben sin encimarse`() {
        val nombre = "Mesa 12 · Terraza del jardín de atrás"
        barra(nombre, cuentas = 2)
        val (mesa, entrega, cuenta) = Triple(lugarDe(nombre), lugarDe("Para llevar"), lugarDe("Cuenta 1 de 2"))
        listOf(entrega, cuenta).forEach {
            assertTrue("«$it» se encima con el nombre $mesa", it.left >= mesa.right)
            assertTrue("«$it» se sale de la pantalla", it.right <= 360.dp && it.left >= 0.dp)
        }
        assertTrue("la cuenta va debajo del tipo: $entrega · $cuenta", cuenta.top >= entrega.bottom)
        assertTrue("el nombre se lee", mesa.right - mesa.left > 80.dp)
    }

    // MARK: - Acciones

    private val avisos = mutableListOf<String>()
    private fun acciones(conocido: Boolean, sinLeer: Boolean = false) = compose.setContent {
        AvoqadoTheme {
            TableActionsPanel(hasPending = false, hasSent = true, cuentaSinLeer = sinLeer, onBlocked = { avisos += it }, onClearPending = {}, onAnular = {},
                onPrintPreBill = {}, onReprintComandas = {}, onCustomAmount = {}, onTipoDePedido = { toques++ }, tipoConocido = conocido)
        }
    }

    @Test fun `en Acciones el boton se llama Tipo de pedido`() {
        acciones(conocido = true)
        noSeLee("Cumplimiento")
        compose.onNodeWithText("Tipo de pedido").performScrollTo().performClick()
        assertEquals(1, toques)
    }

    /** Codex r1 #4: abierta antes de tiempo, la ventana marcaba «En el local» y «Guardar» le quitaba el «Recoger». */
    @Test fun `mientras la cuenta se lee el boton esta en gris y dice por que`() {
        acciones(conocido = false)
        compose.onNodeWithText("Tipo de pedido").performScrollTo().performClick()
        assertEquals(0, toques)
        assertEquals(listOf(CUENTA_SE_ACTUALIZA), avisos)
    }

    @Test fun `si la cuenta no se pudo leer el motivo es ese`() {
        acciones(conocido = false, sinLeer = true)
        compose.onNodeWithText("Tipo de pedido").performScrollTo().performClick()
        assertEquals(listOf(CUENTA_SIN_LEER_ESPERA), avisos)
    }

    // MARK: - La ventana

    private val guardados = mutableListOf<String>()

    @Test fun `la ventana empieza en el tipo que tiene y guarda el elegido`() {
        tipo = "PICKUP"
        compose.setContent { AvoqadoTheme { VentanaDeTipo(tipo, onDismiss = {}, onGuardar = { guardados += it }) } }
        compose.onNodeWithText("Tipo de pedido").assertExists()
        compose.onNodeWithText("Guardar").performClick()
        compose.onNodeWithText("Entrega").performClick()
        compose.onNodeWithText("Guardar").performClick()
        assertEquals(listOf("PICKUP", "DELIVERY"), guardados)
    }

    /** Codex r2 #3: con la ventana abierta la cuenta cambió (se leyó la cola, o fue otra caja). «Guardar» sin tocar nada la regresaba. */
    @Test fun `la ventana abierta sigue a la cuenta mientras no se elija otro`() {
        tipo = "DINE_IN"
        compose.setContent { AvoqadoTheme { VentanaDeTipo(tipo, onDismiss = {}, onGuardar = { guardados += it }) } }
        tipo = "PICKUP"
        compose.onNodeWithText("Guardar").performClick()
        compose.onNodeWithText("Entrega").performClick()
        tipo = "TAKEOUT"
        compose.onNodeWithText("Guardar").performClick()
        assertEquals("lo que el MESERO ya tocó no se mueve", listOf("PICKUP", "DELIVERY"), guardados)
    }

    @Test fun `sin saber el tipo la ventana no se abre ni propone En el local`() {
        tipo = null
        compose.setContent { AvoqadoTheme { VentanaDeTipo(tipo, onDismiss = {}, onGuardar = { guardados += it }) } }
        noSeLee("Tipo de pedido"); noSeLee("Guardar")
    }
}
