package com.avoqado.pos.bloqueo

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.teclado.TeclasDelDestape
import com.avoqado.pos.escritorio.teclado.leTocaAlLector
import com.avoqado.pos.escritorio.teclado.teclaDeCompose
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * hz:4e87da3e:D12 (WINDOWS): la cajera de una PC sin pantalla táctil vuelve a la caja tapada y teclea su PIN. Antes el candado tiraba
 * TODO el teclado físico (para que la pistola de códigos no escribiera en el PIN) y sólo se podía destapar con el mouse. Ahora la
 * pistola se sigue tirando (el lector la reconoce por su ritmo) y lo que teclea una persona llega al PIN.
 */
@OptIn(ExperimentalTestApi::class, androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
class CandadoConTecladoTest {
    private val carpeta = Files.createTempDirectory("candado-teclado")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    @Test fun `P1 el PIN tecleado y Enter destapan`() = runComposeUiTest {
        val enviados = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(
                LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalEsEscritorio provides true,
            ) {
                AvoqadoTheme(darkTheme = false) {
                    PantallaDelCandado(
                        estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                        encabezado = "Pantalla bloqueada · Local", avisoDeSesion = null, onEntrar = { pin, _ -> enviados += pin },
                        onCerrarSesion = {}, onCerrarAviso = {}, venueId = null, escucha = null, dedoAPin = null,
                    )
                }
            }
        }
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.Zero); pressKey(Key.Zero); pressKey(Key.Six); pressKey(Key.Five) }
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf("0065"), enviados)
    }

    // Codex r1 #3: en WINDOWS el lector suelta el cuarto dígito retenido y el Enter en el mismo instante, sin repintar en medio. «Entrar»
    // decidía con lo pintado (tres dígitos) y no hacía nada: la cajera tenía que dar Enter otra vez.
    @Test fun `P1 Enter justo después del cuarto dígito entra con los cuatro`() {
        val enviados = mutableListOf<String>()
        var reloj = 1_000L
        val origen = object : java.awt.Component() {}
        val escena = ImageComposeScene(600, 900, Density(1f)) {
            CompositionLocalProvider(
                LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto), LocalEsEscritorio provides true,
            ) {
                AvoqadoTheme(darkTheme = false) {
                    PantallaDelCandado(
                        estado = EstadoDelCandado(armado = Armado.ARMADO, tapada = true, nombre = "Ana López"),
                        encabezado = "Pantalla bloqueada · Local", avisoDeSesion = null, onEntrar = { pin, _ -> enviados += pin },
                        onCerrarSesion = {}, onCerrarAviso = {}, venueId = null, escucha = null, dedoAPin = null,
                    )
                }
            }
        }
        fun cuadros(n: Int) = repeat(n) { reloj += 16; escena.render(reloj * 1_000_000) }
        fun tecla(codigo: Int, c: Char) {
            val awt = java.awt.event.KeyEvent(origen, java.awt.event.KeyEvent.KEY_PRESSED, reloj, 0, codigo, c)
            Snapshot.withMutableSnapshot { escena.sendKeyEvent(teclaDeCompose(awt)) }
        }
        try {
            cuadros(5)
            listOf(java.awt.event.KeyEvent.VK_0 to '0', java.awt.event.KeyEvent.VK_0 to '0', java.awt.event.KeyEvent.VK_6 to '6')
                .forEach { (k, c) -> tecla(k, c) }
            cuadros(3)
            tecla(java.awt.event.KeyEvent.VK_5, '5')
            tecla(java.awt.event.KeyEvent.VK_ENTER, '\n')
            cuadros(3)
            assertEquals(listOf("0065"), enviados)
        } finally {
            escena.close()
        }
    }

    @Test fun `con la caja tapada el teclado sólo le toca al candado`() {
        assertTrue(leTocaAlLector(tapada = true, deLaCaja = false, delCandado = true))
        assertFalse(leTocaAlLector(tapada = true, deLaCaja = true, delCandado = false), "la caja tapada no oye nada")
        assertFalse(leTocaAlLector(tapada = true, deLaCaja = false, delCandado = false), "sin candado abierto, nadie")
        assertTrue(leTocaAlLector(tapada = false, deLaCaja = true, delCandado = false))
        assertFalse(leTocaAlLector(tapada = false, deLaCaja = false, delCandado = true))
    }

    private val E = java.awt.event.KeyEvent.VK_ENTER
    private val P = java.awt.event.KeyEvent.KEY_PRESSED
    private val R = java.awt.event.KeyEvent.KEY_RELEASED
    private val T = java.awt.event.KeyEvent.KEY_TYPED
    private val U = java.awt.event.KeyEvent.CHAR_UNDEFINED

    // Codex r1 #4: la cajera destapa con Enter y lo deja apretado: la repetición de Windows (a los 250 ms-1 s, luego cada ~33 ms) no llega
    // a la caja, que activaría lo que tenga el foco; su «soltar» tampoco. Un Enter nuevo después sí pasa.
    @Test fun `P1 el Enter que destapa y sigue apretado no llega a la caja`() {
        val d = TeclasDelDestape(tapadaAntes = true)
        assertFalse(d.tragar(P, E, '\n', 1_000, tapada = true), "en el candado el Enter sí llega al PIN")
        assertTrue(d.cambio(tapada = false))
        assertTrue(d.tragar(P, E, '\n', 1_500, tapada = false), "la primera repetición")
        assertTrue(d.tragar(T, 0, '\n', 1_500, tapada = false))
        assertTrue(d.tragar(P, E, '\n', 1_533, tapada = false), "las siguientes")
        assertTrue(d.tragar(R, E, '\n', 1_600, tapada = false), "su soltar")
        assertFalse(d.tragar(P, E, '\n', 1_700, tapada = false), "un Enter nuevo ya es de la caja")
    }

    // Codex r2 #1: suelta el Enter en otra app y vuelve a escanear: el Enter de la pistola no se traga.
    @Test fun `un Enter que llega mucho después ya no se traga`() {
        val d = TeclasDelDestape(tapadaAntes = true)
        d.tragar(P, E, '\n', 1_000, tapada = true)
        d.cambio(tapada = false)
        assertFalse(d.tragar(P, E, '\n', 9_000, tapada = false))
        assertFalse(d.tragar(P, E, '\n', 9_010, tapada = false))
    }

    // Codex r2 #2: con Mayús apretada al destapar, la siguiente letra sí llega a «Buscar».
    @Test fun `sólo se traga el Enter y nunca otras teclas`() {
        val d = TeclasDelDestape(tapadaAntes = true)
        d.tragar(P, java.awt.event.KeyEvent.VK_SHIFT, U, 1_000, tapada = true)
        d.tragar(P, E, '\n', 1_000, tapada = true)
        d.cambio(tapada = false)
        assertFalse(d.tragar(P, java.awt.event.KeyEvent.VK_A, 'A', 1_100, tapada = false))
        assertFalse(d.tragar(T, 0, 'A', 1_100, tapada = false))
    }

    @Test fun `un Enter que ya se soltó antes de destapar no se traga después`() {
        val d = TeclasDelDestape(tapadaAntes = true)
        d.tragar(P, E, '\n', 1_000, tapada = true)
        d.tragar(R, E, '\n', 1_080, tapada = true)
        d.cambio(tapada = false)
        assertFalse(d.tragar(P, E, '\n', 1_200, tapada = false))
    }

    @Test fun `la ventana del candado deja que el PIN atienda las teclas y se traga las demás`() {
        val fuente = File("src/main/kotlin/com/avoqado/pos/bloqueo/VentanaDelCandado.kt").readText()
        val argumentos = fuente.substringAfter("    Window(").substringBefore(") {")
        assertFalse("onPreviewKeyEvent = { true }" in argumentos, "tragarse las teclas ANTES del PIN lo deja sordo")
        assertTrue("onKeyEvent = { true }" in argumentos, "lo que el PIN no atiende (Esc, atajos) no sale de la ventana")
        assertTrue("VentanaDelCandadoAbierta.actual = candado" in fuente, "el lector necesita saber cuál es la ventana del candado")
    }

    @Test fun `con la caja tapada un código de la pistola no llega a la caja`() {
        val fuente = File("src/main/kotlin/com/avoqado/pos/escritorio/teclado/LectorDePistola.kt").readText()
        val emitir = fuente.substringAfter("emitir = {").substringBefore("programar =")
        assertTrue("PantallaDelPos.tapada.value" in emitir, "un código leído con la caja tapada se tira")
    }
}
