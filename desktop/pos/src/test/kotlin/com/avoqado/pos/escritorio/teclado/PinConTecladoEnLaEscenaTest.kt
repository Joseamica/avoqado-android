package com.avoqado.pos.escritorio.teclado

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.timeclock.presentation.PinPadView
import java.awt.event.KeyEvent
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:6ee38407:D3 (WINDOWS): el PIN con el teclado de la PC en «Cambiar usuario», la autorización de gerente y el checador.
 * 1. Las teclas que llegan juntas (antes de que la pantalla se pinte otra vez) cuentan todas: en ráfaga, «1234» dejaba «4».
 * 2. Enter justo después del cuarto dígito confirma con los cuatro.
 * 3. Con Tab en «Borrar», Enter borra (es de ese botón) y NO confirma.
 */
@OptIn(ExperimentalTestApi::class, androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
class PinConTecladoEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("pin-teclado")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    // Como los tres diálogos: el PIN vive en un estado del padre y el botón de confirmar lo lee al momento.
    private val pin = mutableStateOf("")
    private val confirmados = mutableListOf<String>()

    private fun ComposeUiTest.teclado() = setContent {
        CompositionLocalProvider(
            LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
            LocalView provides View(contexto),
        ) {
            AvoqadoTheme(darkTheme = false) {
                PinPadView(pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value }, onConfirmar = { confirmados += pin.value })
            }
        }
    }

    // Sin pintar entre tecla y tecla, como en WINDOWS: el lector de pistola suelta de golpe lo que retuvo (`redispatchEvent` en
    // fila) y la ventana sólo se vuelve a componer en el siguiente cuadro. `runComposeUiTest` compone entre tecla y tecla y no lo
    // reproduce; la escena de imagen sólo compone en `render`.
    private var reloj = 1_000L
    private fun ImageComposeScene.cuadros(n: Int = 1) = repeat(n) { reloj += 16; render(reloj * 1_000_000) }
    private val origen = object : java.awt.Component() {}
    private fun ImageComposeScene.teclaSinPintar(codigo: Int, caracter: Char) {
        val awt = java.awt.event.KeyEvent(origen, java.awt.event.KeyEvent.KEY_PRESSED, reloj, 0, codigo, caracter)
        Snapshot.withMutableSnapshot { sendKeyEvent(teclaDeCompose(awt)) }
    }

    private fun enEscena(prueba: ImageComposeScene.() -> Unit) {
        val escena = ImageComposeScene(600, 900, Density(1f)) {
            CompositionLocalProvider(
                LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto),
            ) {
                AvoqadoTheme(darkTheme = false) {
                    PinPadView(pin = pin.value, onPinChange = { pin.value = it }, leerPin = { pin.value }, onConfirmar = { confirmados += pin.value })
                }
            }
        }
        try { escena.cuadros(5); escena.prueba() } finally { escena.close() }
    }

    private val digitos = listOf(KeyEvent.VK_1 to '1', KeyEvent.VK_2 to '2', KeyEvent.VK_3 to '3', KeyEvent.VK_4 to '4')

    @Test fun `cuatro digitos en rafaga entran los cuatro`() = enEscena {
        digitos.forEach { (k, c) -> teclaSinPintar(k, c) }
        cuadros(3)
        assertEquals("1234", pin.value)
        assertEquals(emptyList(), confirmados)
    }

    @Test fun `Enter justo despues del cuarto digito confirma con los cuatro`() = enEscena {
        digitos.forEach { (k, c) -> teclaSinPintar(k, c) }
        teclaSinPintar(KeyEvent.VK_ENTER, '\n')
        cuadros(3)
        assertEquals(listOf("1234"), confirmados, "pin=${pin.value}")
    }

    // Codex r2 #4: el diálogo borra el PIN tras un rechazo (en su corrutina) entre dos teclas, sin repintar en medio. La cifra
    // de antes del borrado no revive.
    @Test fun `un PIN que el dialogo borro no revive con la siguiente tecla`() = enEscena {
        teclaSinPintar(KeyEvent.VK_1, '1')
        Snapshot.withMutableSnapshot { pin.value = "" }
        teclaSinPintar(KeyEvent.VK_2, '2')
        cuadros(3)
        assertEquals("2", pin.value)
    }

    @Test fun `el Enter del teclado numerico confirma`() = runComposeUiTest {
        teclado()
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.One); pressKey(Key.Two); pressKey(Key.Three); pressKey(Key.Four) }
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.NumPadEnter) }
        waitForIdle()
        assertEquals(listOf("1234"), confirmados, "pin=${pin.value}")
    }

    @Test fun `con el foco en Borrar Enter borra y no confirma`() = runComposeUiTest {
        teclado()
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.One); pressKey(Key.Two); pressKey(Key.Three); pressKey(Key.Four) }
        waitForIdle()
        onNodeWithContentDescription("Borrar").performSemanticsAction(SemanticsActions.RequestFocus)
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("123", pin.value)
        assertEquals(emptyList(), confirmados, "pin=${pin.value}")
    }
}
