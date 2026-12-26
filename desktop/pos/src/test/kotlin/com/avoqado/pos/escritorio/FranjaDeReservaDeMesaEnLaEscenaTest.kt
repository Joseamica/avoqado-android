package com.avoqado.pos.escritorio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.notifications.presentation.FranjaDeReservaDeMesa
import kotlin.test.Test
import kotlin.test.assertEquals

/** hz:9a208117:D1 · la franja de una reserva de mesa, pintada: cuándo sale y qué hacen sus botones. */
@OptIn(ExperimentalTestApi::class)
class FranjaDeReservaDeMesaEnLaEscenaTest {
    private val titulo = "Nueva reserva de mesa: 3 personas, lunes 28 de diciembre a las 14:00"
    private var aviso by mutableStateOf<AppNotification?>(AppNotification(id = "m1", title = titulo))
    private var libre by mutableStateOf(true)
    private var cobrando by mutableStateOf(false)
    private var quieta = true
    private val vistos = mutableListOf<String>()

    private fun ComposeUiTest.franja() {
        // Reloj a mano: mientras alguien toca la caja la franja vuelve a mirar cada 250 ms, y con `autoAdvance` la prueba no acaba nunca.
        mainClock.autoAdvance = false
        setContent { AvoqadoTheme {
            FranjaDeReservaDeMesa(aviso, libre, cobrando, quieta = { quieta }, onVer = { vistos += it.id }, onEntendido = { aviso = null })
        } }
    }

    @Test fun `espera a que suelten la pantalla y Ver abre ese aviso`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        quieta = false
        franja()
        mainClock.advanceTimeBy(2_000)
        onNodeWithText(titulo).assertDoesNotExist()
        quieta = true
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertExists()
        onNodeWithText("Ver").performClick()
        assertEquals(listOf("m1"), vistos)
    }

    @Test fun `no sale a media venta, un cobro la esconde y Entendido la quita`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        libre = false
        franja()
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertDoesNotExist()
        libre = true
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertExists()
        libre = false // ya puesta, no brinca
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertExists()
        cobrando = true
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertDoesNotExist()
        cobrando = false
        libre = true
        mainClock.advanceTimeBy(1_500)
        onNodeWithText("Entendido").performClick()
        mainClock.advanceTimeBy(1_500)
        onNodeWithText(titulo).assertDoesNotExist()
    }
}
