package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.escritorio.enElHiloDeSwing
import com.avoqado.pos.pos.presentation.checkout.NumericKeypadView
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.nio.file.Files
import org.junit.Rule
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * WINDOWS (hz:15ec4b14:D13): en la pestaña «Teclado» de Cobrar el teclado de la computadora escribe el importe. Con las piezas de la ventana
 * real y en su orden: el lector de pistola, la pantalla y, con lo que nadie usó, los atajos.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class ImporteConTecladoFisicoTest {
    private var importe by mutableIntStateOf(0)
    private var activo by mutableStateOf(true)
    private var hoja by mutableStateOf(false)
    private var codigoDeReferido by mutableStateOf("")
    private val agregados = mutableListOf<Int>()
    private val codigos = mutableListOf<String>()
    private val campo = FocusRequester()
    private var escribiendo = false
    private var ms = 1_000L
    private val origen = object : java.awt.Component() {}
    private val pendientes = mutableListOf<() -> Unit>()

    @get:Rule val enSwing = enElHiloDeSwing

    /** El teclado pide el contexto de escritorio (`LocalConfiguration`), como en Main. */
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado POS importe")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    private inner class Caja(val escena: ImageComposeScene) {
        private val atajos = AtajosDeLaVentana(AtajosDeTeclado::atender, escribiendo = { escribiendo })
        private val lector = LectorDePistola(reenviar = ::aLaPantalla, emitir = { codigos += it }, programar = { _, f -> pendientes += f })

        private fun aLaPantalla(e: KeyEvent) {
            val tecla = teclaDeCompose(e)
            if (!atajos.antes(tecla) && !escena.sendKeyEvent(tecla)) atajos.despues(tecla)
        }

        private fun evento(e: KeyEvent) { if (!lector.procesar(e, escribiendo)) aLaPantalla(e) }

        /** [cadaMs] entre teclas; si pasa de los 100 ms del lector, su temporizador vence antes de la siguiente, como en la PC. */
        fun teclear(texto: String, cadaMs: Long = 150, bloqueNumerico: Boolean = false, pintar: Boolean = true) = texto.forEach { c ->
            val lugar = if (bloqueNumerico) KeyEvent.KEY_LOCATION_NUMPAD else KeyEvent.KEY_LOCATION_STANDARD
            val vk = when {
                c == '\n' -> KeyEvent.VK_ENTER
                c == '\b' -> KeyEvent.VK_BACK_SPACE
                c == '+' -> if (bloqueNumerico) KeyEvent.VK_ADD else KeyEvent.VK_PLUS
                c.isDigit() -> (if (bloqueNumerico) KeyEvent.VK_NUMPAD0 else KeyEvent.VK_0) + (c - '0')
                else -> KeyEvent.getExtendedKeyCodeForChar(c.code)
            }
            evento(KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, 0, vk, c, lugar))
            evento(KeyEvent(origen, KeyEvent.KEY_TYPED, ms, 0, KeyEvent.VK_UNDEFINED, c))
            evento(KeyEvent(origen, KeyEvent.KEY_RELEASED, ms + 2, 0, vk, c, lugar))
            ms += cadaMs
            if (cadaMs >= 100) venceElTemporizador()
            if (pintar) cuadro()
        }

        fun venceElTemporizador() { val l = pendientes.toList(); pendientes.clear(); l.forEach { it() } }

        fun sostener(vk: Int, c: Char, veces: Int) {
            // Windows repite cada ~30 ms: el temporizador del lector se reinicia con cada una y las suelta todas juntas al final.
            repeat(veces) {
                evento(KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, 0, vk, c)); evento(KeyEvent(origen, KeyEvent.KEY_TYPED, ms, 0, KeyEvent.VK_UNDEFINED, c))
                if (it == 0) { venceElTemporizador(); ms += 500 } else ms += 30
            }
            evento(KeyEvent(origen, KeyEvent.KEY_RELEASED, ms, 0, vk, c)); venceElTemporizador(); cuadro()
        }

        fun con(modificador: Int, vk: Int, c: Char) {
            evento(KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, modificador, vk, c))
            evento(KeyEvent(origen, KeyEvent.KEY_RELEASED, ms + 2, modificador, vk, c)); ms += 150; venceElTemporizador(); cuadro()
        }

        fun clic(x: Float, y: Float) = listOf(PointerEventType.Press, PointerEventType.Release).forEach {
            escena.sendPointerEvent(it, Offset(x, y), timeMillis = ms); ms += 50; cuadro()
        }

        fun cuadro() { ms += 1; Snapshot.sendApplyNotifications(); escena.render(ms * 1_000_000) }
    }

    private fun enCobrar(enWindows: Boolean = true, prueba: Caja.() -> Unit) {
        val escena = ImageComposeScene(400, 700, Density(1f)) {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                AvoqadoTheme {
                    Column {
                        BasicTextField(
                            codigoDeReferido, { codigoDeReferido = it },
                            Modifier.height(40.dp).focusRequester(campo).onFocusChanged { escribiendo = it.isFocused },
                        )
                        Box(Modifier.height(660.dp)) {
                            NumericKeypadView(
                                amountCents = importe, onAmountChange = { importe = it },
                                onAddToCart = { if (importe > 0) { agregados += importe; importe = 0 } },
                                useCompactSizing = true, conTecladoFisico = activo,
                            )
                        }
                        if (hoja) BarreraDeAtajos()
                    }
                }
            }
        }
        try { Caja(escena).apply { repeat(3) { cuadro() } }.prueba() } finally { escena.close() }
    }

    @Test fun `P1 los numeros de arriba y los del bloque numerico escriben el importe y mas lo agrega`() = listOf(false, true).forEach { bloque ->
        importe = 0; agregados.clear()
        enCobrar {
            teclear("8500", bloqueNumerico = bloque)
            assertEquals(8500, importe, "bloque numérico=$bloque")
            teclear("+", bloqueNumerico = bloque)
            assertEquals(listOf(8500) to 0, agregados.toList() to importe)
        }
    }

    @Test fun `Retroceso quita la ultima cifra y mas en cero no agrega`() = enCobrar {
        teclear("857\b0")
        assertEquals(850, importe)
        teclear("\b\b\b\b+")
        assertEquals(0 to 0, importe to agregados.size)
    }

    @Test fun `el mas del teclado en ingles, que es Mayus e igual, tambien agrega y en un campo no`() = enCobrar {
        teclear("85"); con(InputEvent.SHIFT_DOWN_MASK, KeyEvent.VK_EQUALS, '+')
        assertEquals(listOf(85) to 0, agregados.toList() to importe)
        teclear("85"); campo.requestFocus(); cuadro(); con(InputEvent.SHIFT_DOWN_MASK, KeyEvent.VK_EQUALS, '+')
        assertEquals(1 to 85, agregados.size to importe)
    }

    @Test fun `P1 dos teclas casi juntas no pierden ninguna`() = enCobrar {
        // El lector las junta y las entrega de golpe, sin que la pantalla se repinte en medio.
        teclear("85", cadaMs = 30, pintar = false); venceElTemporizador(); cuadro()
        ms += 200; teclear("00")
        assertEquals(8500, importe)
        teclear("5+", cadaMs = 30, pintar = false); venceElTemporizador(); cuadro()
        assertEquals(listOf(85005) to 0, agregados.toList() to importe)
    }

    @Test fun `el tope es el de la pantalla y sostener una tecla cuenta una vez`() = enCobrar {
        teclear("9999999999")
        assertEquals(99_999_999, importe)
        importe = 0; cuadro()
        sostener(KeyEvent.VK_5, '5', veces = 100)   // ~3.5 s
        assertEquals(5, importe)
    }

    @Test fun `P1 Enter y Espacio no agregan ni repiten el numero que se pico con el raton`() = enCobrar {
        clic(200f, 640f)   // una tecla del renglón de abajo
        clic(60f, 480f)
        val picado = importe
        assertEquals(true, picado > 0, "el clic escribe como siempre")
        teclear("5\n \n")
        assertEquals(picado * 10 + 5, importe)
        assertEquals(0, agregados.size)
    }

    @Test fun `P1 un codigo de la pistola nunca se queda como importe`() {
        enCobrar {
            teclear("12")
            ms += 500
            teclear("7501055300075\n", cadaMs = 8)
            assertEquals(listOf("7501055300075") to 12, codigos.toList() to importe, "con Enter: entra como código")
            ms += 500
            teclear("7501055300075", cadaMs = 8); venceElTemporizador(); cuadro()
            assertEquals(12, importe, "pistola sin Enter")
            ms += 500
            // La PC se traba: el temporizador suelta el inicio a media ráfaga y el resto pasa tal cual.
            teclear("75", cadaMs = 8); venceElTemporizador(); teclear("01055300075+\n", cadaMs = 8); venceElTemporizador(); cuadro()
            assertEquals(12 to 0, importe to agregados.size, "ráfaga partida")
            ms += 500
            teclear("AB1234", cadaMs = 8); venceElTemporizador(); cuadro()
            assertEquals(12, importe, "con letras")
            ms += 500
            teclear("5")
            assertEquals(125, importe, "después la persona sigue escribiendo")
        }
    }

    @Test fun `P1 con el cursor en otro campo el importe no cambia`() = enCobrar {
        campo.requestFocus(); cuadro()
        teclear("85\b")
        assertEquals("8" to 0, codigoDeReferido to importe)
    }

    @Test fun `P1 con algo encima, apagado, con Ctrl o fuera de Windows no escribe`() {
        enCobrar {
            hoja = true; cuadro(); teclear("85+")
            hoja = false; activo = false; cuadro(); teclear("85+")
            activo = true; cuadro(); con(InputEvent.CTRL_DOWN_MASK, KeyEvent.VK_5, '5')
            assertEquals(0 to 0, importe to agregados.size)
            teclear("8")
            assertEquals(8, importe, "al quitarse, escribe")
        }
        importe = 0
        enCobrar(enWindows = false) { teclear("85+"); assertEquals(0, importe) }
    }
}
