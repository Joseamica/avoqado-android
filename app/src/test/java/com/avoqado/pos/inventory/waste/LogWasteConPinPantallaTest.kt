package com.avoqado.pos.inventory.waste

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.inventory.waste.data.WasteCatalogEntity
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import com.avoqado.pos.inventory.waste.domain.WasteReason
import com.avoqado.pos.inventory.waste.presentation.AccesoDeMerma
import com.avoqado.pos.inventory.waste.presentation.EstadoDeCaptura
import com.avoqado.pos.inventory.waste.presentation.LogWasteScreen
import com.avoqado.pos.inventory.waste.presentation.LogWasteViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Permisos 4e-4 (hz:1c2e2347:D7): lo que pinta «Registrar merma» según su acceso y el permiso de quien la abre. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LogWasteConPinPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val captura = MutableStateFlow(EstadoDeCaptura())
    private var conPermiso = false
    private val vm = mockk<LogWasteViewModel>(relaxed = true) {
        every { estado } returns captura
        every { tienePermiso } answers { conPermiso }
        every { renglonSinRed } returns "lo que diga la regla"
    }
    private var cierres = 0

    private fun pintar(apertura: Long) = rule.setContent { LogWasteScreen(onDismiss = { cierres++ }, idApertura = apertura, viewModel = vm) }

    private fun cambia(acceso: AccesoDeMerma) {
        captura.value = captura.value.copy(acceso = acceso)
        rule.waitForIdle()
    }

    /** Aunque quedara una captura completa: sin el PIN no se ve ni se puede registrar. */
    @Test
    fun `mientras se pide el PIN solo se ve el encabezado, con Registrar apagado`() {
        captura.value = EstadoDeCaptura(
            acceso = AccesoDeMerma.PidiendoPin,
            articulo = WasteCatalogEntity("v", "RAW_MATERIAL", "rm-1", "Aguacate", "AGU-01", "KILOGRAM", 0L),
            cantidad = "1",
            motivo = WasteReason.SPOILED,
        )
        pintar(apertura = 1)

        rule.onNodeWithText(TextosMerma.TITULO).assertExists()
        rule.onNode(hasText(TextosMerma.REGISTRAR) and hasClickAction()).assertIsNotEnabled()
        rule.onNodeWithText("Aguacate").assertDoesNotExist()

        cambia(AccesoDeMerma.Abierto)
        rule.onNodeWithText("Aguacate").assertExists()
    }

    /** 🔴 Review Focus 3: el cierre de la apertura anterior sigue en el estado cuando se abre la nueva. */
    @Test
    fun `si el gerente cancelo se cierra sola, y el cierre de otra apertura no la cierra`() {
        captura.value = EstadoDeCaptura(acceso = AccesoDeMerma.Cerrado(apertura = 1, motivo = null))
        pintar(apertura = 2)
        rule.waitForIdle()
        assertEquals(0, cierres)

        cambia(AccesoDeMerma.Cerrado(apertura = 2, motivo = null))
        assertEquals(1, cierres)
    }

    @Test
    fun `si no se pudo pedir el PIN lo dice y se cierra con Entendido, y el aviso de otra apertura no sale`() {
        val motivo = "Necesitas conexión para pedir autorización"
        captura.value = EstadoDeCaptura(acceso = AccesoDeMerma.Cerrado(apertura = 1, motivo = motivo))
        pintar(apertura = 2)
        rule.onNodeWithText(motivo).assertDoesNotExist()

        cambia(AccesoDeMerma.Cerrado(apertura = 2, motivo = motivo))
        rule.onNodeWithText(motivo).assertExists()
        assertEquals("no se cierra sola: primero lo lee", 0, cierres)
        rule.onNode(hasText(TextosMerma.ENTENDIDO) and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(1, cierres)
    }

    /** Sin el permiso, el historial contestaría «No se pudo cargar el historial», que no es verdad. */
    @Test
    fun `sin el permiso no sale Ver historial, y sin red el renglon es el de la regla`() {
        captura.value = EstadoDeCaptura(sinRed = true)
        pintar(apertura = 1)
        rule.onNodeWithText("lo que diga la regla").assertExists()
        rule.onNodeWithText(TextosMerma.HISTORIAL).assertDoesNotExist()

        conPermiso = true
        captura.value = EstadoDeCaptura()
        rule.waitForIdle()
        rule.onNodeWithText(TextosMerma.HISTORIAL).assertExists()
    }

    /** En tableta, 22-dic: la segunda merma sin red decía «Necesitas conexión para pedir autorización» dos veces, en gris y en rojo. */
    @Test
    fun `sin red, si Confirmar contesta lo mismo que el renglon se lee una sola vez`() {
        captura.value = EstadoDeCaptura(sinRed = true, error = "lo que diga la regla")
        pintar(apertura = 1)
        rule.onAllNodesWithText("lo que diga la regla").assertCountEquals(1)
    }
}
