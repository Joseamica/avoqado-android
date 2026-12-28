package com.avoqado.pos.escritorio

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.HojaQueEnvia
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import java.nio.file.Files
import java.util.function.LongSupplier
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:0e9fdf20:D22 en WINDOWS: los clics de afuera también renuevan la espera. El reloj lo pone la prueba: con el de la
 * computadora, si el CI iba lento pasaba más de un segundo entre dos toques y ya no eran una ráfaga.
 */
@OptIn(ExperimentalTestApi::class)
class CalmaDeLaVentanaEnLaEscenaTest {
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado POS calma")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    private val elDeVerdad = SystemClock.reloj
    private var ahora = 10_000L
    @BeforeTest fun ponerElReloj() { SystemClock.reloj = LongSupplier { ahora } }
    @AfterTest fun regresarlo() { SystemClock.reloj = elDeVerdad }

    private var elegidas = 0
    private var cierres = 0

    /** [cierraAfuera]: como «Quitar», «Sí, llegó» y «Cancelar sesión»; las de inscribir, no. */
    private fun ComposeUiTest.abrir(cierraAfuera: Boolean = false) = setContent {
        CompositionLocalProvider(LocalEsEscritorio provides true, LocalConfiguration provides configuracionDeAndroid(1024.dp, 768.dp, 1f)) {
            MaterialTheme {
                val calma = rememberCalmaDeLaVentana("Ana ya estaba", remember { mutableStateOf(false) })
                AvoqadoDialog("Ana ya estaba", { cierres++ }, dismissOnClickOutside = cierraAfuera, enLaVentana = calma.modifier, actionButton = {
                    Column { TextButton({ elegidas++ }, enabled = calma.quieta) { Text("Agregar otro lugar") } }
                }) {}
            }
        }
    }

    private fun ComposeUiTest.espera(ms: Long) {
        waitForIdle()
        ahora += ms
        mainClock.advanceTimeBy(ms)
        waitForIdle()
    }

    private fun ComposeUiTest.rafagaDeAfuera(toca: ComposeUiTest.(Offset) -> Unit) {
        abrir()
        val boton = onNodeWithText("Agregar otro lugar").fetchSemanticsNode().boundsInWindow.center
        assertTrue(boton.x > 100, "la ventana sí tiene tamaño: $boton")
        repeat(6) { toca(Offset(5f, 5f)); espera(300) }
        toca(boton)
        waitForIdle()
        assertEquals(0 to 0, elegidas to cierres)
        espera(1_100)
        toca(boton)
        waitForIdle()
        assertEquals(1 to 0, elegidas to cierres)
    }

    @Test fun `P1 clics de afuera con el raton`() = runComposeUiTest { rafagaDeAfuera { donde -> onNode(isDialog()).performMouseInput { click(donde) } } }

    @Test fun `P1 toques de afuera en pantalla tactil`() = runComposeUiTest { rafagaDeAfuera { donde -> onNode(isDialog()).performTouchInput { click(donde) } } }

    @Test fun `P1 un doble clic no cierra Quitar sin leerse, y despues un clic afuera si`() = runComposeUiTest {
        abrir(cierraAfuera = true)
        onNodeWithText("Agregar otro lugar").assertExists()
        repeat(4) { espera(300); onAllNodes(isRoot()).onLast().performMouseInput { click(Offset(5f, 5f)) } }
        waitForIdle()
        assertEquals(0 to 0, elegidas to cierres)
        espera(1_100)
        onAllNodes(isRoot()).onLast().performMouseInput { click(Offset(5f, 5f)) }
        waitForIdle()
        assertEquals(0 to 1, elegidas to cierres)
    }

    @Test fun `P1 la X espera y luego cierra`() = runComposeUiTest {
        abrir()
        val equis = onNodeWithContentDescription("Cerrar").fetchSemanticsNode().boundsInWindow.center
        assertTrue(equis.x > 100, "la ventana sí tiene tamaño: $equis")
        repeat(5) { onNode(isDialog()).performMouseInput { click(equis) }; espera(300) }
        assertEquals(0, cierres)
        espera(1_100)
        onNode(isDialog()).performMouseInput { click(equis) }
        waitForIdle()
        assertEquals(1, cierres)
    }

    /** hz:0e9fdf20:D4: la franja de la X es de la hoja y no de su contenido, y ahí el clic no contaba. */
    @Test fun `P1 un clic en la franja de la X de una hoja vuelve a empezar la espera`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true, LocalConfiguration provides configuracionDeAndroid(1024.dp, 768.dp, 1f)) {
                MaterialTheme {
                    val calma = rememberCalmaDeLaVentana("Ana", remember { mutableStateOf(false) }, hastaConfirmar = true)
                    HojaQueEnvia(enviando = false, onCerrar = { cierres++ }, enLaHoja = calma.modifier.fillMaxWidth()) {
                        TextButton({ elegidas++ }, enabled = calma.quieta, modifier = calma.delBoton) { Text("Cancelar reserva") }
                    }
                }
            }
        }
        espera(1_100)
        val equis = onNodeWithContentDescription("Cerrar").fetchSemanticsNode().boundsInRoot
        val boton = onNodeWithText("Cancelar reserva").fetchSemanticsNode().boundsInRoot.center
        fun clic(donde: Offset) { onAllNodes(isRoot()).onLast().performMouseInput { click(donde) }; waitForIdle() }
        clic(Offset(equis.left - 60f, equis.center.y))
        clic(boton)
        assertEquals(0 to 0, elegidas to cierres)
        espera(1_100)
        clic(boton)
        assertEquals(1 to 0, elegidas to cierres)
    }
}
