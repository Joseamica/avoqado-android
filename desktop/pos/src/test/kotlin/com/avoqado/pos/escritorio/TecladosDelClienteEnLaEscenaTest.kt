package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayScreen
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * hz:7fab3d27:D2: en la pantalla del cliente de la D3 (1280×800 px a densidad 1.5 = 853×533 dp) los teclados «Tu WhatsApp» y
 * «Tu correo» medían más que la pantalla: «Atrás» y «Enviar» quedaban fuera, sin poder deslizar, y el cliente no podía mandarse el ticket.
 */
@OptIn(ExperimentalTestApi::class)
class TecladosDelClienteEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("teclados-del-cliente")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private var correo: String? = null
    private var whatsApp: String? = null

    private fun enPantalla(ancho: Int, alto: Int, conFormulario: Boolean = true, redondeo: Int = 0, prueba: ComposeUiTest.(CustomerDisplayState) -> Unit) =
        runDesktopComposeUiTest(ancho, alto) {
            val state = CustomerDisplayState()
            state.setPresenting(true); state.setCustomerCaptureEnabled(true); state.setTouchCapable(true)
            state.show(CustomerContent.Done(11_500, "https://avoqado.io/r/abc123", roundingCents = redondeo, conFormulario = conFormulario))
            setContent {
                CompositionLocalProvider(
                    LocalContext provides contexto, LocalView provides View(contexto),
                    LocalConfiguration provides configuracionDeAndroid(ancho.dp, alto.dp, 1f),
                ) { AvoqadoTheme(darkTheme = false) { CustomerDisplayScreen(state, onRating = {}, onTip = {}, onWhatsApp = { whatsApp = it }, onEmail = { correo = it }) } }
            }
            waitForIdle()
            prueba(state)
        }

    private fun ComposeUiTest.altoDe(texto: String) = onNodeWithText(texto).getUnclippedBoundsInRoot().let { it.bottom.value - it.top.value }

    /**
     * Los botones miden sus 84 dp y la última fila ([deAbajo]) lo mismo que las otras ([deArriba]). Se mide el alto: lo que no cabe en una
     * columna no se sale de la pantalla, se aplasta (a cero, «Enviar»).
     */
    private fun ComposeUiTest.seVeEntero(deArriba: String, deAbajo: String, alto: Int, tecla: Float) {
        listOf("Atrás", "Enviar").forEach {
            assertEquals(84f, altoDe(it), 0.5f, "alto de «$it»")
            assertTrue(onNodeWithText(it).getUnclippedBoundsInRoot().bottom.value <= alto, "«$it» dentro de la pantalla")
        }
        assertEquals(altoDe(deArriba), altoDe(deAbajo), 0.1f, "«$deAbajo» no sale a medias")
        assertTrue(altoDe(deAbajo) >= tecla, "la tecla se puede tocar: ${altoDe(deAbajo)}")
    }

    private fun ComposeUiTest.fallaElEnvio(state: CustomerDisplayState) {
        state.setReceiptSend(CustomerDisplayState.ReceiptSend.Error)
        waitForIdle()
        onNodeWithText("No se pudo enviar. Revisa e intenta de nuevo.").assertExists()
    }

    @Test fun `en la D3 el teclado de WhatsApp deja ver el 0, Atras y Enviar`() = enPantalla(853, 533) { state ->
        onNodeWithText("WhatsApp").performClick()
        seVeEntero("5", "0", 533, tecla = 44f)
        fallaElEnvio(state)
        seVeEntero("5", "0", 533, tecla = 36f)
    }

    @Test fun `en la D3 el teclado de correo deja ver su ultima fila, Atras y Enviar, y manda`() = enPantalla(853, 533) { state ->
        onNodeWithText("Correo").performClick()
        seVeEntero("g", "@", 533, tecla = 44f)
        fallaElEnvio(state)
        seVeEntero("g", "@", 533, tecla = 36f)
        listOf("a", "@", "b", ".", "m", "x").forEach { onNodeWithText(it).performClick() }
        onNodeWithText("Enviar").performClick()
        assertEquals("a@b.mx", correo)
    }

    /** hz:nube0000:nae727f6: el aviso de cuántos dígitos faltan sale y se quita mientras teclea; las teclas no se mueven bajo su dedo. */
    @Test fun `en la D3 las teclas no se mueven mientras el cliente teclea, y Enviar espera el numero completo`() = enPantalla(853, 533) { state ->
        onNodeWithText("WhatsApp").performClick()
        fun lugar() = listOf("1", "0", "Atrás", "Enviar").map { onNodeWithText(it).getUnclippedBoundsInRoot() }
        val alAbrir = lugar()
        "787878787".forEach { onNodeWithText("$it").performClick(); assertEquals(alAbrir, lugar(), "tras teclear $it") }
        onNodeWithText("Falta 1 dígito: un número de México lleva 10").assertExists()
        onNodeWithText("Enviar").performClick()
        assertEquals(null, whatsApp, "con 9 dígitos no sale")
        onNodeWithText("8").performClick()
        onNodeWithText("dígito", substring = true).assertDoesNotExist()
        assertEquals(alAbrir, lugar(), "con el número completo")
        fallaElEnvio(state)
        assertEquals(alAbrir, lugar(), "cuando el envío falla")
        onNodeWithText("Enviar").performClick()
        assertEquals("+527878787878", whatsApp)
    }

    @Test fun `en una pantalla grande las teclas miden lo de siempre`() = enPantalla(1280, 1000) {
        onNodeWithText("WhatsApp").performClick()
        assertEquals(96f, altoDe("5"), 0.5f)
        onNodeWithText("Atrás").performClick()
        onNodeWithText("Correo").performClick()
        assertEquals(72f, altoDe("g"), 0.5f)
    }

    @Test fun `en la D3 el Gracias con QR ensena entero su ultimo renglon, tambien con redondeo`() {
        listOf(0, 8).forEach { redondeo ->
            enPantalla(853, 533, conFormulario = false, redondeo = redondeo) {
                val renglones = mutableListOf<TextLayoutResult>()
                onNodeWithText("Recíbelo por WhatsApp o correo,\ncalifícanos y factura").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(renglones) }
                assertFalse(renglones.single().didOverflowHeight, "el último renglón sale cortado")
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithContentDescription("Código QR").assertExists() }.isSuccess }
                val qr = onNodeWithContentDescription("Código QR").getUnclippedBoundsInRoot()
                assertTrue(qr.bottom.value - qr.top.value >= 150f, "el QR se puede escanear: ${qr.bottom - qr.top}")
            }
        }
    }
}
