package com.avoqado.pos.escritorio.ajustes

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.settings.domain.AVISO_SIN_PERMISO_CAMBIAR_MODO
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.settings.domain.ResultadoDelCambio
import com.avoqado.pos.settings.presentation.ChangeModeContent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Tanda B del bloque Rápido (hz:66afeac5): la página del modo pasa por el candado y dice por qué no cambia. */
@OptIn(ExperimentalTestApi::class)
class PaginaDelModoTest {
    private val banco = BancoDeEscritorio("Avoqado POS pagina del modo")
    @AfterTest fun soltar() = banco.soltar()

    @Test fun `sin permiso, tocar Mesas dice a quien pedirselo y el modo no cambia`() = runComposeUiTest {
        banco.preparar()
        val modos = Escritorio.inyector.getInstance(PosModeManager::class.java)
        val antes = modos.currentMode.value
        val pedidos = mutableListOf<PosMode>()
        setContent {
            AvoqadoTheme(darkTheme = false) {
                ChangeModeContent(
                    posModeManager = modos,
                    cambiarModo = { pedidos += it; ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO) },
                    onListo = {},
                )
            }
        }
        onNodeWithTag("modo-aviso").assertDoesNotExist()
        onNodeWithText(PosMode.RESTAURANT.displayName).performClick()
        onNodeWithTag("modo-aviso").assertTextEquals(AVISO_SIN_PERMISO_CAMBIAR_MODO)
        assertEquals(listOf(PosMode.RESTAURANT), pedidos)
        assertEquals(antes, modos.currentMode.value)
    }

    @Test fun `tocar el modo que ya está no hace nada ni se traga el siguiente toque`() = runComposeUiTest {
        banco.preparar()
        val modos = Escritorio.inyector.getInstance(PosModeManager::class.java)
        val actual = modos.currentMode.value
        val otro = PosMode.entries.first { it != actual && it != PosMode.RESERVATIONS }
        val pedidos = mutableListOf<PosMode>()
        setContent {
            AvoqadoTheme(darkTheme = false) {
                ChangeModeContent(posModeManager = modos, cambiarModo = { pedidos += it; ResultadoDelCambio.Cambiado }, onListo = {})
            }
        }
        onNodeWithText(actual.displayName).performClick()
        onNodeWithText(otro.displayName).performClick()
        assertEquals(listOf(otro), pedidos)
    }

    @Test fun `el aviso se quita en el siguiente toque`() = runComposeUiTest {
        banco.preparar()
        val modos = Escritorio.inyector.getInstance(PosModeManager::class.java)
        var respuesta: ResultadoDelCambio = ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO)
        setContent {
            AvoqadoTheme(darkTheme = false) {
                ChangeModeContent(posModeManager = modos, cambiarModo = { respuesta }, onListo = {})
            }
        }
        onNodeWithText(PosMode.RESTAURANT.displayName).performClick()
        onNodeWithTag("modo-aviso").assertExists()
        respuesta = ResultadoDelCambio.Cancelado
        onNodeWithText(PosMode.RESTAURANT.displayName).performClick()
        onNodeWithTag("modo-aviso").assertDoesNotExist()
    }
}
