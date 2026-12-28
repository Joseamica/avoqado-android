package com.avoqado.pos.escritorio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.designsystem.components.AperturaSinToques
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:01434b10:D2: aquí los clics sí llegan dentro de la hoja (en las pruebas de ANDROID, no). El botón ocupa la ventana y la hoja, el centro. */
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class)
class AperturaSinToquesEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS apertura")
    @BeforeTest fun preparar() = banco.preparar()
    @AfterTest fun soltar() = banco.soltar()

    private val enLaHoja = Offset(640f, 600f)
    private val alLado = Offset(60f, 600f)
    private var elegidas = 0
    private var cierres = 0

    private fun ComposeUiTest.hojas() = onAllNodesWithText("La hoja").fetchSemanticsNodes().size
    private fun ComposeUiTest.pasan(ms: Long) {
        waitForIdle()
        mainClock.advanceTimeBy(ms)
        waitForIdle()
    }

    private fun rafaga(donde: Offset, toca: ComposeUiTest.(Offset) -> Unit) = runDesktopComposeUiTest(1280, 800) {
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true, LocalLifecycleOwner provides RaizDeEscritorio) {
                MaterialTheme {
                    var abierta by remember { mutableStateOf(false) }
                    val apertura = remember { AperturaSinToques() }
                    apertura.Vigila()
                    Box(apertura.modifier.fillMaxSize().clickable(enabled = !apertura.enCamino) { apertura.pide { abierta = true } }) { Text("Abrir") }
                    if (abierta) {
                        AvoqadoModalBottomSheet({ cierres++; abierta = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                            Box(Modifier.fillMaxWidth().height(600.dp).clickable { elegidas++ }) { Text("La hoja") }
                        }
                    }
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false // si no, la onda del clic adelanta el reloj por su cuenta
        repeat(7) {
            toca(donde)
            pasan(300)
            assertEquals(0, hojas(), "toque ${it + 1}, a los ${mainClock.currentTime} ms")
        }
        pasan(1_000)
        mainClock.autoAdvance = true
        pasan(1_000)
        assertEquals(1, hojas())
        assertEquals(0 to 0, elegidas to cierres)

        toca(enLaHoja) // y ya abierta, el primero cuenta
        waitForIdle()
        assertEquals(1 to 0, elegidas to cierres, "la hoja está en ${onNodeWithText("La hoja").fetchSemanticsNode().boundsInWindow}")
    }

    private val conRaton: ComposeUiTest.(Offset) -> Unit = { donde -> onAllNodes(isRoot()).onLast().performMouseInput { click(donde) } }
    private val conElDedo: ComposeUiTest.(Offset) -> Unit = { donde -> onAllNodes(isRoot()).onLast().performTouchInput { click(donde) } }

    @Test fun `P1 picar con el raton donde sale la hoja no elige nada`() = rafaga(enLaHoja, conRaton)
    @Test fun `P1 picar con el dedo donde sale la hoja no elige nada`() = rafaga(enLaHoja, conElDedo)
    @Test fun `P1 picar a un lado no la cierra`() = rafaga(alLado, conRaton)
    @Test fun `P1 picar a un lado con el dedo no la cierra`() = rafaga(alLado, conElDedo)
}
