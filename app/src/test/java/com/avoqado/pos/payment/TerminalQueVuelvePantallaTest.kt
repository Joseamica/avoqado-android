package com.avoqado.pos.payment

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.presentation.AvisoDeOtroCobro
import com.avoqado.pos.payment.presentation.PaymentMethodSelectionScreen
import com.avoqado.pos.payment.presentation.SIN_TERMINALES_CONECTADAS
import com.avoqado.pos.payment.presentation.TerminalSelectionScreen
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:9934d7f6:D2: la búsqueda de una terminal que vuelve la corre el aviso «No hay terminales conectadas», y muere con él. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class TerminalQueVuelvePantallaTest {
    @get:Rule val rule = createComposeRule()

    private var buscando = 0
    private suspend fun buscar() { buscando++; try { awaitCancellation() } finally { buscando-- } }

    private var abierto by mutableStateOf(true)
    private var sinTerminales by mutableStateOf(true)
    private var soloEfectivo by mutableStateOf(false)
    private var motivo by mutableStateOf<String?>(null)
    private var habilitados by mutableStateOf(true)

    private fun debeBuscar(cuando: String, si: Boolean) { rule.waitForIdle(); assertEquals(cuando, if (si) 1 else 0, buscando) }

    @Test fun `en las formas de pago busca sólo mientras lo único que falta es la terminal`() {
        rule.setContent {
            if (abierto) PaymentMethodSelectionScreen(
                paymentContext = PaymentContext(subtotalCents = 4_500, discountCents = 0, taxCents = 0, totalCents = 4_500),
                onMethodSelected = {}, onCancel = {}, terminalsUnavailable = sinTerminales, saldoSinActualizar = soloEfectivo,
                motivoSinTarjeta = motivo, metodosHabilitados = habilitados, alFaltarTerminal = ::buscar,
            )
        }
        debeBuscar("se ve el aviso", true)
        sinTerminales = false; debeBuscar("ya hay terminal", false)
        sinTerminales = true; debeBuscar("«Reintentar» volvió a decir que no hay", true)
        soloEfectivo = true; debeBuscar("esta venta sólo va en efectivo", false)
        soloEfectivo = false; motivo = "no se puede"; debeBuscar("la tarjeta está en gris por otra cosa", false)
        motivo = null; habilitados = false; debeBuscar("nada se puede tocar", false)
        habilitados = true; debeBuscar("otra vez sólo falta la terminal", true)
        abierto = false; debeBuscar("CAJERA cerró el cobro", false)
    }

    @Test fun `en «Seleccionar terminal» busca mientras se ve el aviso y no con un error`() {
        var aviso by mutableStateOf<String?>(SIN_TERMINALES_CONECTADAS)
        rule.setContent {
            if (abierto) TerminalSelectionScreen(
                terminals = emptyList(), onTerminalSelected = {}, onCancel = {}, avisoDeOtroCobro = null, onRevisarAviso = {},
                onEntendidoAviso = {}, sinLista = aviso, alFaltarTerminal = ::buscar.takeIf { aviso == SIN_TERMINALES_CONECTADAS },
            )
        }
        debeBuscar("se ve el aviso", true)
        aviso = "Error al buscar terminales (429)"; debeBuscar("es un error, no una lista vacía", false)
        aviso = SIN_TERMINALES_CONECTADAS; debeBuscar("volvió a decir que no hay", true)
        abierto = false; debeBuscar("CAJERA salió", false)
    }

    /** Visto en la N86 (360×598 dp útiles): las líneas de otros cobros empujaban «Reintentar», «Cancelar» y las terminales fuera de la pantalla. */
    @Test @Config(qualifiers = "w360dp-h598dp-xhdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // medidas de texto reales
    fun `P1 D10 - en un aparato chico, con dos lineas de otros cobros, Cancelar se ve y todo lo demas se alcanza`() {
        var cancelado = 0; var reintentos = 0; val elegidas = mutableListOf<String>()
        var sinLista by mutableStateOf<String?>("Sin conexión: el cobro con tarjeta necesita internet. Cobra en efectivo o espera a que vuelva la red.")
        rule.setContent {
            com.avoqado.pos.designsystem.theme.AvoqadoTheme {
                TerminalSelectionScreen(
                    terminals = List(3) { OnlineTerminal(terminalId = "t$it", name = "Caja $it") }, onTerminalSelected = { elegidas += it },
                    onCancel = { cancelado++ }, onRevisarAviso = {}, onEntendidoAviso = {}, onReintentar = { reintentos++ }, sinLista = sinLista,
                    avisoDeOtroCobro = AvisoDeOtroCobro("req-2", "El cobro de \$50.00 de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.", yaCobrado = true),
                    avisoDeLoRevisado = AvisoDeOtroCobro("req-1", "Quedó un cobro sin confirmar en otra venta. Si es esta misma venta, no la cobres otra vez.", yaCobrado = false),
                )
            }
        }
        rule.onNodeWithText("Cancelar").assertIsDisplayed().assertHeightIsAtLeast(40.dp).performClick()
        rule.onNodeWithText("Reintentar").performScrollTo().assertIsDisplayed().performClick()
        rule.runOnIdle { sinLista = null }
        rule.onNodeWithText("Cancelar").assertIsDisplayed().assertHeightIsAtLeast(40.dp).performClick()
        rule.onNodeWithText("Caja 2").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Triple(2, 1, listOf("t2")), Triple(cancelado, reintentos, elegidas.toList()))
    }

    /** Con lugar de sobra, el aviso de sin red sigue a media pantalla, como antes. */
    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `en una tableta el aviso de sin red sigue centrado`() {
        rule.setContent {
            TerminalSelectionScreen(
                terminals = emptyList(), onTerminalSelected = {}, onCancel = {}, avisoDeOtroCobro = null, onRevisarAviso = null,
                onEntendidoAviso = {}, sinLista = "Sin conexión",
            )
        }
        val y = rule.onNodeWithText("Sin conexión").getUnclippedBoundsInRoot().top.value
        org.junit.Assert.assertTrue("quedó pegado arriba: $y dp", y > 380f)
    }
}
