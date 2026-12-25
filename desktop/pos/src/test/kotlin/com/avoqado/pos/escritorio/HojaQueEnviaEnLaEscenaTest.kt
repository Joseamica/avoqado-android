package com.avoqado.pos.escritorio

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.components.HojaQueEnvia
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:94a235df:D15: en WINDOWS la hoja lleva X, y Esc y tocar fuera los atiende su ventana, no el fondo que prueba ANDROID
 * (`NoSeCierraMientrasGuardaTest`). Es la hoja de «Nueva transferencia», «Recibir mercancía» y «Cancelar reserva».
 */
@OptIn(ExperimentalTestApi::class)
class HojaQueEnviaEnLaEscenaTest {
    /** La hoja llama `ImmersiveWindow`, que pide el contexto de escritorio, como en Main. */
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("hoja-que-envia")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    @AfterTest fun soltar() { PantallaDelPos.guardandoAlta.value = false }

    @Test fun `la hoja no se cierra mientras envia y despues si`() = runDesktopComposeUiTest(1280, 800) {
        var enviando by mutableStateOf(false)
        var abierta by mutableStateOf(false)
        var cierres = 0
        setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            ) {
                AvoqadoTheme { if (abierta) HojaQueEnvia(enviando = enviando, onCerrar = { cierres++ }) { Text("Enviando algo") } }
            }
        }
        val salidas = listOf<Pair<String, ComposeUiTest.() -> Unit>>(
            "Esc" to { onNodeWithText("Enviando algo").performKeyInput { pressKey(Key.Escape) } },
            "arrastrar" to { onNodeWithText("Enviando algo").performTouchInput { swipeDown(startY = 0f, endY = 500f, durationMillis = 100) } },
            "la X" to { onNodeWithContentDescription("Cerrar").performClick() },
            "tocar fuera" to { onNodeWithText("Enviando algo").performTouchInput { click(Offset(-300f, 10f)) } },
        )
        /** Cada salida con una hoja recién abierta: la que sí cerró deja la suya escondida. */
        fun probar(ocupada: Boolean) = salidas.associate { (nombre, salir) ->
            runOnIdle { abierta = false }
            waitForIdle()
            runOnIdle { enviando = ocupada; abierta = true }
            waitForIdle()
            cierres = 0
            salir()
            waitForIdle()
            if (ocupada) onNodeWithText("Enviando algo").assertIsDisplayed()
            nombre to cierres
        }

        assertEquals(mapOf("Esc" to 0, "arrastrar" to 0, "la X" to 0, "tocar fuera" to 0), probar(true), "mientras envia")
        assertEquals(mapOf("Esc" to 1, "arrastrar" to 1, "la X" to 1, "tocar fuera" to 1), probar(false), "sin enviar")
    }

    /** hz:94a235df:D20: los formularios de pantalla completa («Artículos»); en WINDOWS, Esc lo atiende su ventana. */
    @Test fun `el formulario de pantalla completa no se cierra con Esc ni con la X mientras envia`() = runDesktopComposeUiTest(1280, 800) {
        var enviando by mutableStateOf(true)
        var cierres = 0
        setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            ) {
                AvoqadoTheme { AvoqadoFullScreenModal(title = "Nuevo cupón", onDismiss = { cierres++ }, enviando = enviando) { Text("Enviando algo") } }
            }
        }
        fun salir() {
            onNodeWithText("Enviando algo").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithContentDescription("Cerrar").performClick()
            waitForIdle()
        }

        salir()
        assertEquals(0, cierres, "mientras envia")
        runOnIdle { enviando = false }
        waitForIdle()
        salir()
        assertEquals(2, cierres, "sin enviar")
    }
}
