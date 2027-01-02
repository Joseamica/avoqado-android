package com.avoqado.pos.escritorio

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.PAUSA_TRAS_MOVERSE_MS
import com.avoqado.pos.designsystem.components.ruedaDeLado
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** La rueda del mouse sobre una fila que se desliza de lado, en la escena REAL de Compose de escritorio (sin pantalla). */
@OptIn(ExperimentalComposeUiApi::class)
class RuedaDeLadoEnLaEscenaTest {
    @get:Rule val enSwing = enElHiloDeSwing

    private val hoja = ScrollState(0)
    private val mesas = LazyListState()
    private val filtros = ScrollState(0)
    private val cabe = ScrollState(0)
    private val deAntes = LazyListState()
    private var t = 1_000L

    /** Una hoja que baja, con sus filas de lado: mesas (y 0-100), filtros (100-200), una que cabe (200-300) y una sin el arreglo (300-400). */
    private fun escena(prueba: ImageComposeScene.() -> Unit) {
        val e = ImageComposeScene(400, 400, Density(1f)) {
            Column(Modifier.fillMaxWidth().verticalScroll(hoja)) {
                LazyRow(Modifier.fillMaxWidth().height(100.dp).ruedaDeLado(mesas), mesas) { items(40) { Box(Modifier.size(100.dp)) } }
                Row(Modifier.fillMaxWidth().ruedaDeLado(filtros).horizontalScroll(filtros)) { repeat(6) { Box(Modifier.size(100.dp)) } }
                Row(Modifier.fillMaxWidth().ruedaDeLado(cabe).horizontalScroll(cabe)) { repeat(2) { Box(Modifier.size(100.dp)) } }
                LazyRow(Modifier.fillMaxWidth().height(100.dp), deAntes) { items(40) { Box(Modifier.size(100.dp)) } }
                Box(Modifier.size(100.dp, 2_000.dp))
            }
        }
        try { e.cuadros(); reposo(); e.prueba() } finally { e.close() }
    }

    private fun ImageComposeScene.cuadros(n: Int = 30) = repeat(n) { t += 16; render(t * 1_000_000) }
    private fun reposo() = Thread.sleep(PAUSA_TRAS_MOVERSE_MS + 50)

    private fun ImageComposeScene.rueda(y: Float, vueltas: Float = 1f) {
        sendPointerEvent(PointerEventType.Move, Offset(200f, y), timeMillis = t, type = PointerType.Mouse)
        sendPointerEvent(PointerEventType.Scroll, Offset(200f, y), Offset(0f, vueltas), timeMillis = t, type = PointerType.Mouse)
        cuadros()
    }

    private fun LazyListState.corrido() = firstVisibleItemIndex * 100 + firstVisibleItemScrollOffset

    @Test fun `sin el arreglo la rueda no mueve la fila`() = escena {
        rueda(350f)
        assertEquals(0, deAntes.corrido())
    }

    @Test fun `la rueda mueve la fila de mesas, y de regreso, sin bajar la hoja`() = escena {
        rueda(50f)
        assertEquals(60, mesas.corrido())
        rueda(50f)   // sin pausa, como gira la rueda una persona: cada vuelta cuenta
        assertEquals(120, mesas.corrido())
        rueda(50f, -1f)
        assertEquals(60, mesas.corrido())
        assertEquals(0, hoja.value)
    }

    @Test fun `tambien mueve las filas de filtros que no son lista`() = escena {
        rueda(150f); rueda(150f)
        assertEquals(120, filtros.value)
        assertEquals(0, hoja.value)
    }

    @Test fun `al llegar al final de la fila, la rueda baja la hoja`() = escena {
        rueda(150f, 10f)
        assertEquals(filtros.maxValue, filtros.value)
        assertEquals(0, hoja.value)
        rueda(150f)
        assertTrue(hoja.value > 0, "la hoja no bajó")
    }

    @Test fun `al principio de la fila, la rueda hacia arriba es de la hoja`() = escena {
        rueda(250f); reposo()
        val antes = hoja.value
        rueda(50f, -1f)
        assertEquals(0, mesas.corrido())
        assertTrue(hoja.value < antes, "la hoja no subió")
    }

    @Test fun `una fila que cabe entera no se queda con la rueda`() = escena {
        rueda(250f)
        assertTrue(hoja.value > 0, "la hoja no bajó")
    }

    @Test fun `si la hoja viene bajando y la fila pasa bajo el mouse, la hoja sigue`() = escena {
        rueda(250f)
        val bajo = hoja.value
        rueda(190f - hoja.value)   // sin pausa: los filtros (100-200) se acaban de mover con la hoja
        assertEquals(0, filtros.value)
        assertTrue(hoja.value > bajo, "la fila le quitó la rueda a la hoja")
        reposo()
        rueda(190f - hoja.value)
        assertEquals(60, filtros.value)
    }
}
