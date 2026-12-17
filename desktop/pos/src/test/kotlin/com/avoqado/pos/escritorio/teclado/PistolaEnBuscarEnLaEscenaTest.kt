package com.avoqado.pos.escritorio.teclado

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.Density
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.pos.presentation.scanner.BuscadorConElCursor
import com.avoqado.pos.pos.presentation.scanner.avisaAlLectorDeWindows
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** «Buscar» REAL de Compose con el lector delante, como en la ventana de la caja (hz:bddf63f4:D1). */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class PistolaEnBuscarEnLaEscenaTest {
    private var consulta by mutableStateOf("")
    private var abierto by mutableStateOf(true)
    private val codigos = mutableListOf<String>()
    private val origen = object : java.awt.Component() {}
    private val buscador = FocusRequester()
    private val otro = FocusRequester()
    private var ms = 1_000L

    private fun conBuscar(prueba: ImageComposeScene.(LectorDePistola) -> Unit) {
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Column {
                        if (abierto) SearchPillField(
                            query = consulta, onQueryChange = { consulta = it }, placeholder = "Buscar productos...",
                            textFieldModifier = Modifier.focusRequester(buscador).avisaAlLectorDeWindows({ consulta }, { consulta = it }),
                        )
                        SearchPillField(query = "", onQueryChange = {}, placeholder = "Buscar cliente", textFieldModifier = Modifier.focusRequester(otro))
                    }
                }
            }
        }
        val lector = LectorDePistola(
            reenviar = { escena.sendKeyEvent(teclaDeCompose(it)) },
            emitir = { codigos += it },
            programar = { _, _ -> },
        )
        try {
            escena.cuadro(); buscador.requestFocus(); escena.cuadro()
            escena.prueba(lector)
        } finally { escena.close() }
    }

    private fun ImageComposeScene.cuadro() { ms += 16; render(ms * 1_000_000) }

    /** Como llega a la ventana: primero el lector y, si no se la queda, Compose. [cadaCuantas] teclas se vuelve a pintar (0 = PC lenta). */
    private fun ImageComposeScene.teclear(lector: LectorDePistola, texto: String, cadaMs: Long, cadaCuantas: Int = 1) {
        texto.forEachIndexed { i, c ->
            val vk = if (c == '\n') KeyEvent.VK_ENTER else KeyEvent.getExtendedKeyCodeForChar(c.code)
            listOf(
                KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, 0, vk, c),
                KeyEvent(origen, KeyEvent.KEY_TYPED, ms, 0, KeyEvent.VK_UNDEFINED, c),
                KeyEvent(origen, KeyEvent.KEY_RELEASED, ms + 1, 0, vk, c),
            ).forEach { if (!lector.procesar(it, true, BuscadorConElCursor.actual)) sendKeyEvent(teclaDeCompose(it)) }
            ms += cadaMs
            if (cadaCuantas > 0 && (i + 1) % cadaCuantas == 0) render(ms * 1_000_000)
        }
    }

    @Test fun `P1 la persona busca, dispara tres veces y sigue escribiendo`() = listOf(1, 4, 0).forEach { cadaCuantas ->
        consulta = ""; codigos.clear()
        conBuscar { lector ->
            teclear(lector, "agua", cadaMs = 120)
            assertEquals("agua", consulta)
            repeat(3) { teclear(lector, "bebidas003\n", cadaMs = 8, cadaCuantas = cadaCuantas); ms += 400 }
            cuadro(); cuadro()
            assertEquals(List(3) { "bebidas003" }, codigos, "pintando cada $cadaCuantas")
            assertEquals("agua", consulta)
            teclear(lector, " mineral", cadaMs = 120)   // el campo de verdad volvió a «agua» y su cursor sigue al final
            assertEquals("agua mineral", consulta)
        }
    }

    @Test fun `P1 el campo avisa solo mientras tiene el cursor`() = conBuscar {
        assertNotNull(BuscadorConElCursor.actual)
        otro.requestFocus(); cuadro()
        assertNull(BuscadorConElCursor.actual, "«Buscar cliente»: ahí la pistola sigue tecleando")
        buscador.requestFocus(); cuadro()
        assertNotNull(BuscadorConElCursor.actual)
        abierto = false; cuadro(); cuadro()
        assertNull(BuscadorConElCursor.actual, "al cerrar «Buscar» no queda nadie")
    }
}
