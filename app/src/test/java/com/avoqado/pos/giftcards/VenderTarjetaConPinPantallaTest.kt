package com.avoqado.pos.giftcards

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.giftcards.data.AjustesDeTarjetas
import com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore
import com.avoqado.pos.giftcards.data.VentaPermitida
import com.avoqado.pos.giftcards.domain.FormularioDeVenta
import com.avoqado.pos.giftcards.domain.SobreEnFormulario
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.AGREGAR_OTRA
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.ENVIANDO
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas.REINTENTAR
import com.avoqado.pos.giftcards.presentation.VenderTarjetaScreen
import com.avoqado.pos.giftcards.presentation.VenderTarjetaViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Permisos 4e-3 (hz:1c2e2347:D7): «Vender tarjeta» vista detrás del teclado del gerente, cuando todavía no ha salido nada. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VenderTarjetaConPinPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val ajustes = AjustesDeTarjetas(true, listOf(500.0), 100.0, 10000.0,
        topePorOperacion = 70000.0, sale = VentaPermitida(true), capacidades = setOf("ENTREGA"))
    private val almacen = SolicitudesDeTarjetaTest.Preferencias().apply { values["venueId"] = "a" }.almacen()
    private val gerente = CompletableDeferred<Boolean>()
    private val vm = VenderTarjetaViewModel(
        repo = mockk {
            every { ajustesParaEntrada(any()) } returns ajustes
            every { cambiosDeAjustes } returns MutableStateFlow(emptyMap())
        },
        store = SolicitudesDeTarjetaStore(almacen),
        almacen = almacen,
        red = mockk { every { isConnected } returns MutableStateFlow(true); every { isServerReachable } returns MutableStateFlow(true) },
        roles = mockk { every { canSellGiftCards } returns false },
        tpvSettings = mockk { every { managerPinOverrideEnabled } returns MutableStateFlow(true) },
        coordinador = mockk { coEvery { preauthorize(any(), any(), any()) } coAnswers { gerente.await() } },
    )
    private fun cobrar() = rule.onNode(hasText("Cobrar $1,500.00") and hasClickAction())

    @Test fun `mientras el gerente teclea - el formulario se queda, «Cobrar» se apaga y nada dice que ya se envió`() {
        rule.setContent {
            AvoqadoTheme {
                VenderTarjetaScreen("a", ajustes, "apertura", onSalir = {}, onResultadoPendiente = {}, onCuentaCancelada = {}, viewModel = vm)
            }
        }
        rule.runOnIdle { vm.cambiar(FormularioDeVenta(listOf(SobreEnFormulario(150000, "PRINTED", "", "", "", "")), "")) }
        cobrar().assertIsEnabled().performClick()
        rule.waitForIdle()
        cobrar().assertIsNotEnabled()
        rule.onNode(hasText(AGREGAR_OTRA)).assertExists()
        rule.onNode(hasText(ENVIANDO)).assertDoesNotExist()
        rule.onNode(hasText(REINTENTAR)).assertDoesNotExist()
        // El gerente cancela: todo queda como antes de tocar.
        rule.runOnIdle { gerente.complete(false) }
        cobrar().assertIsEnabled()
        rule.onNode(hasText(AGREGAR_OTRA)).assertExists()
    }
}
