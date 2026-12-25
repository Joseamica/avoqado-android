package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.MovimientoConTab
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.anilloDeFoco
import com.avoqado.pos.designsystem.components.sinTeclasDetrasDelCobro
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.Inyector
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** hz:24d26862:D7: con Tab, lo elegido lleva un borde; con el mouse, al escribir o en la tableta, no. */
@OptIn(ExperimentalTestApi::class)
class AnilloDeFocoEnLaEscenaTest {
    private var borde = 0
    private var cobroAbierto by mutableStateOf(false)
    private var hoja by mutableStateOf(false)

    @BeforeTest fun sinTab() {
        MovimientoConTab.alTocar()
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val actividad = ActividadDeEscritorio(Files.createTempDirectory("Avoqado POS anillo").also(Bitacora::iniciar))
        Escritorio.instalar(actividad, Inyector.crear(actividad)) // como en Main: lo pide ConfiguracionDeAndroid
    }

    private fun ComposeUiTest.pintar(enWindows: Boolean = true, tocado: () -> Unit = {}) {
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides enWindows) {
                ConfiguracionDeAndroid(600.dp, 400.dp) { AvoqadoTheme(darkTheme = true) { Ventana(tocado) } }
            }
        }
        waitForIdle()
    }

    @Composable
    private fun Ventana(tocado: () -> Unit) {
        borde = MaterialTheme.colorScheme.onSurface.toArgb()
        // Como la ventana de la caja: cada tecla pasa antes por MovimientoConTab.
        Box(Modifier.testTag("caja").size(400.dp, 300.dp).background(Color.Red).onPreviewKeyEvent { MovimientoConTab.alPresionar(it); false }
            .anilloDeFoco(MovimientoConTab::loTapaElCobro)) {
            Column(Modifier.fillMaxSize().sinTeclasDetrasDelCobro { cobroAbierto }.padding(40.dp)) {
                PrimaryButton(text = "Uno", onClick = tocado)
                Box(Modifier.size(40.dp))
                PrimaryButton(text = "Dos", onClick = tocado)
                Text("fin")
            }
            // Una hoja encima del cobro («Propina»): lo elegido de la venta sigue elegido atrás.
            if (hoja) Dialog(onDismissRequest = {}) {
                Box(Modifier.testTag("hoja").size(400.dp, 300.dp).background(Color.Red).onPreviewKeyEvent { MovimientoConTab.alPresionar(it); false }.anilloDeFoco()) {
                    Column(Modifier.padding(40.dp)) {
                        PrimaryButton(text = "Tres", onClick = tocado)
                        Box(Modifier.size(40.dp))
                        PrimaryButton(text = "Cuatro", onClick = tocado)
                    }
                }
            }
        }
    }

    /** Pixeles del color del borde a la izquierda de cada botón (ahí sólo hay fondo): arriba «Uno», abajo «Dos». */
    private fun ComposeUiTest.bordes(caja: String = "caja"): Pair<Boolean, Boolean> {
        waitForIdle()
        val img = onNodeWithTag(caja).captureToImage().toAwtImage()
        val inicio = 40 * img.width / 400
        val filas = (0 until img.height).filter { y -> (inicio - 5 until inicio - 1).any { x -> img.getRGB(x, y) == borde } }
        val mitad = 105 * img.height / 300
        return filas.any { it < mitad } to filas.any { it >= mitad }
    }

    private fun ComposeUiTest.tecla(k: Key) { onNodeWithTag("caja").performKeyInput { pressKey(k) }; waitForIdle() }

    /** La ventana de verdad ve cada tecla; aquí la caja sólo las ve si algo de adentro ya está elegido. */
    private fun ComposeUiTest.elegirUno() { onNodeWithText("Uno").requestFocus(); waitForIdle() }

    @Test fun `con Tab el borde sigue a lo elegido`() = runComposeUiTest {
        pintar()
        elegirUno()
        assertEquals(false to false, bordes())
        tecla(Key.Tab)
        assertEquals(false to true, bordes())
        onNodeWithTag("caja").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        assertEquals(true to false, bordes())
    }

    @Test fun `con el mouse no sale y al escribir se quita`() = runComposeUiTest {
        var toques = 0
        pintar { toques++ }
        onNodeWithText("Uno").performClick()
        assertEquals(false to false, bordes())
        tecla(Key.Tab)
        assertTrue(bordes() != (false to false))
        tecla(Key.A)
        assertEquals(false to false, bordes())
        tecla(Key.Tab)
        assertTrue(bordes() != (false to false))
        onNodeWithText("Dos").performClick()
        assertEquals(false to false, bordes())
        assertEquals(2, toques)
    }

    @Test fun `lo que tapa el cobro no lleva borde`() = runComposeUiTest {
        pintar()
        elegirUno()
        tecla(Key.Tab)
        assertEquals(false to true, bordes())
        cobroAbierto = true
        assertEquals(false to false, bordes())
        cobroAbierto = false
        assertEquals(false to true, bordes())
    }

    @Test fun `una hoja encima del cobro sí lleva borde aunque la venta de atrás conserve lo elegido`() = runComposeUiTest {
        pintar()
        elegirUno()
        cobroAbierto = true
        hoja = true
        waitForIdle()
        onNodeWithText("Tres").requestFocus()
        onNodeWithTag("hoja").performKeyInput { pressKey(Key.Tab) }
        assertEquals(false to true, bordes("hoja"))
        assertTrue(MovimientoConTab.loTapaElCobro(), "la venta de atrás ya no tenía nada elegido: la prueba no probaría nada")
    }

    @Test fun `en la tableta no cambia nada`() = runComposeUiTest {
        pintar(enWindows = false)
        elegirUno()
        tecla(Key.Tab)
        assertEquals(false to false, bordes())
    }
}
