package com.avoqado.pos.designsystem.components

import android.app.Application
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:f28a005c:D8 (Sunmi D3, 15-dic): con «Elige cómo se paga la diferencia» abierta, un disparo de la pistola apretó «Efectivo» con su
 * Enter y registró el cobro sin que nadie lo tocara.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class VentanaSinDisparosDeLaPistolaTest {
    @get:Rule val rule = createComposeRule()

    private var efectivo = 0

    private fun abrir() {
        rule.setContent {
            AvoqadoTheme {
                AvoqadoDialog(title = "Elige cómo se paga la diferencia", onDismiss = {}) {
                    PrimaryButton(text = "Efectivo", onClick = { efectivo++ }, fullWidth = true)
                }
            }
        }
        rule.onNodeWithText("Efectivo").assertIsDisplayed()
    }

    private fun teclas(codigo: String, pausaMs: Long): List<KeyEvent> {
        var ms = SystemClock.uptimeMillis()
        val letras = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(codigo.toCharArray()).orEmpty().toList()
        val enter = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(it, KeyEvent.KEYCODE_ENTER) }
        return (letras + enter).map { ms += pausaMs; KeyEvent(ms, ms, it.action, it.keyCode, 0, it.metaState, 7, it.scanCode) }
    }

    private fun mandar(eventos: List<KeyEvent>) {
        // El foco inicial de una ventana lo pone la primera tecla: se baja al botón como lo deja Android al salir del modo táctil.
        eventos.forEach { e -> rule.runOnIdle { ShadowDialog.getLatestDialog().dispatchKeyEvent(e) } }
        rule.waitForIdle()
    }

    private fun enfocarElBoton() = mandar(
        listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(0L, 0L, it, KeyEvent.KEYCODE_TAB, 0, 0, 3, 0) } +
            listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(0L, 0L, it, KeyEvent.KEYCODE_TAB, 0, 0, 3, 0) },
    )

    @Test fun `un disparo no aprieta el boton de la ventana`() {
        abrir()
        enfocarElBoton()
        repeat(3) { mandar(teclas("BEBIDAS-001", pausaMs = 3)) }
        assertEquals(0, efectivo)
    }

    /** Codex r3 #1: el ritmo no basta para reconocerla. */
    @Test fun `tampoco lo aprieta un codigo de 3 letras ni una pistola lenta`() {
        abrir()
        enfocarElBoton()
        mandar(teclas("A-1", pausaMs = 3))
        mandar(teclas("BEBIDAS-001", pausaMs = 300))
        assertEquals(0, efectivo)
    }

    @Test fun `el Enter de una persona si lo aprieta`() {
        abrir()
        enfocarElBoton()
        mandar(teclas("", pausaMs = 200))
        assertEquals(1, efectivo)
        // Y también después de un disparo, cuando ya pasó un momento.
        mandar(teclas("BEBIDAS-001", pausaMs = 3))
        mandar(teclas("", pausaMs = 1_500))
        assertEquals(2, efectivo)
    }

    private fun tecla(codigo: Int, ms: Long, accion: Int = KeyEvent.ACTION_DOWN) = KeyEvent(ms, ms, accion, codigo, 0, 0, 7, 0)

    @Test fun `el Enter de la pistola se ignora aunque tarde, y tambien si manda dos`() {
        val filtro = com.avoqado.pos.giftcards.presentation.EnterDeLaPistola()
        assertEquals(false, filtro.ignorar(tecla(KeyEvent.KEYCODE_A, 1_000), hayDondeEscribir = false))
        assertEquals(true, filtro.ignorar(tecla(KeyEvent.KEYCODE_ENTER, 4_000), hayDondeEscribir = false))
        assertEquals(true, filtro.ignorar(tecla(KeyEvent.KEYCODE_ENTER, 4_005, KeyEvent.ACTION_UP), hayDondeEscribir = false))
        assertEquals(true, filtro.ignorar(tecla(KeyEvent.KEYCODE_ENTER, 4_010), hayDondeEscribir = false))
        // El de una persona, un momento después, ya pasa.
        assertEquals(false, filtro.ignorar(tecla(KeyEvent.KEYCODE_ENTER, 6_000), hayDondeEscribir = false))
    }

    /** Codex r4 #2: escribe el teléfono en el campo, Tab a «Guardar teléfono» y Enter, todo en menos de un segundo. */
    @Test fun `lo escrito en un campo no le quita el Enter al boton`() {
        val filtro = com.avoqado.pos.giftcards.presentation.EnterDeLaPistola()
        assertEquals(false, filtro.ignorar(tecla(KeyEvent.KEYCODE_5, 1_000), hayDondeEscribir = true))
        assertEquals(false, filtro.ignorar(tecla(KeyEvent.KEYCODE_TAB, 1_100), hayDondeEscribir = true))
        assertEquals(false, filtro.ignorar(tecla(KeyEvent.KEYCODE_ENTER, 1_300), hayDondeEscribir = false))
    }

    /** Codex r3 #2: en un teclado físico, un PIN tecleado muy rápido parece una pistola; su Enter tiene que confirmar. */
    @Test fun `un PIN tecleado rapido se confirma con Enter`() {
        var pin by androidx.compose.runtime.mutableStateOf("")
        var confirmados = 0
        rule.setContent {
            AvoqadoTheme {
                AvoqadoDialog(title = "Cambiar usuario", onDismiss = {}) {
                    com.avoqado.pos.timeclock.presentation.PinPadView(pin = pin, onPinChange = { pin = it }, leerPin = { pin }, compact = true,
                        onConfirmar = { confirmados++ })
                }
            }
        }
        rule.waitForIdle()
        mandar(teclas("1234", pausaMs = 40))
        assertEquals("1234", pin)
        assertEquals(1, confirmados)
    }
}
