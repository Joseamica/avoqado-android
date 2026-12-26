package com.avoqado.pos.bloqueo

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:f240839f:D3 (auditoría r3): bloqueada, la caja no enseña ni deja tocar la venta, tampoco la de una ventana que ya estaba abierta. */
@OptIn(ExperimentalTestApi::class)
class CubiertaDeLaCajaEnLaEscenaTest {
    private val rojo = Color(0xFFFF0000)
    private var clics = 0
    private var bloqueada by mutableStateOf(false)
    private var ventana by mutableStateOf(false)

    @BeforeTest @AfterTest fun limpiar() { PantallaDelPos.ventanasAbiertas.value = 0 }

    // Sin indicación: con el ratón encima se teñiría y la venta parecería tapada.
    @Composable private fun Venta(tag: String) =
        Box(Modifier.fillMaxSize().background(rojo).clickable(interactionSource = null, indication = null) { clics++ }.testTag(tag))

    private fun ComposeUiTest.caja(cuentaComoVentana: Boolean) = setContent {
        MaterialTheme {
            Column {
                Box(Modifier.height(40.dp)) // la banda «La PC tarda en dibujar» baja la pantalla: la cubierta igual tapa toda la ventana
                Box(Modifier.weight(1f)) {
                    Venta("pantalla")
                    if (bloqueada) CubiertaDeLaCaja()
                    if (ventana) Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                        if (cuentaComoVentana) BarreraDeAtajos()
                        Venta("ventana")
                    }
                }
            }
        }
    }

    /** ¿Se ve la venta, y le llega un clic, en las esquinas o en el centro de [tag]? */
    private fun ComposeUiTest.alcanza(tag: String): Pair<Boolean, Boolean> {
        val antes = clics
        val pixeles = onNodeWithTag(tag).captureToImage().toPixelMap()
        onNodeWithTag(tag).performMouseInput { listOf(topLeft, center, bottomRight - Offset(1f, 1f)).forEach { click(it) } }
        waitForIdle()
        val seVe = (0 until pixeles.width step 7).any { x -> (0 until pixeles.height step 7).any { y -> pixeles[x, y] == rojo } }
        return seVe to (clics > antes)
    }

    @Test fun `tapa la pantalla y al quitarse sigue igual`() = runComposeUiTest {
        caja(cuentaComoVentana = false)
        assertEquals(true to true, alcanza("pantalla"))
        bloqueada = true
        waitForIdle()
        assertEquals(false to false, alcanza("pantalla"))
        bloqueada = false
        waitForIdle()
        assertEquals(true to true, alcanza("pantalla"))
    }

    // La cuenta de «Usar puntos» o aceptar un pedido en línea no detienen el reloj del bloqueo.
    @Test fun `tapa la ventana que ya estaba abierta`() = runComposeUiTest {
        caja(cuentaComoVentana = false)
        ventana = true
        waitForIdle()
        assertEquals(true to true, alcanza("ventana"))
        bloqueada = true
        waitForIdle()
        assertEquals(false to false, alcanza("ventana"))
    }

    // «Recompensas» se abre sola al volver la red.
    @Test fun `tapa la ventana que se abre ya bloqueada`() = runComposeUiTest {
        caja(cuentaComoVentana = true)
        bloqueada = true
        waitForIdle()
        ventana = true
        waitForIdle()
        assertEquals(false to false, alcanza("ventana"))
    }
}
