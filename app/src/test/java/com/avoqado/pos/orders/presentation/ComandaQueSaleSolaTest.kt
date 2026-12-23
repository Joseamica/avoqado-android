package com.avoqado.pos.orders.presentation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:a5bfc2b4:D1: en «Cuentas», la de un pedido pagado que espera a que termine su clase no ofrece imprimir su comanda: lo explica. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h540dp-land")
class ComandaQueSaleSolaTest {

    @get:Rule val rule = createComposeRule()

    private val json = Json { ignoreUnknownKeys = true }
    private fun cuenta(extra: String = "") = json.decodeFromString<OrderDetail>(
        """{"id":"e1","orderNumber":"W4K7","status":"CONFIRMED","paymentStatus":"PAID","total":84.0$extra}""",
    )
    private val esperando = cuenta(""","retenidaHastaLlegada":true""")

    private var pedido by mutableStateOf(esperando)
    private var conCocina by mutableStateOf(true)
    private var conTicket by mutableStateOf(false)
    private var resultado by mutableStateOf<String?>(null)

    private fun pintar() {
        val cobro = mockk<CobroDeCuentaViewModel>(relaxed = true) {
            every { conectado } returns MutableStateFlow(true)
            every { servidor } returns MutableStateFlow(true)
        }
        val agregar = mockk<AgregarProductosViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(AgregarProductosViewModel.Estado())
            every { agregado } returns MutableStateFlow(null)
        }
        // El detalle pide las acciones de la cuenta con hiltViewModel(): aquí ya están puestas, sin Hilt.
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val puestos = ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = (if (modelClass == AgregarProductosViewModel::class.java) agregar else cobro) as T
        })
        puestos["cuenta-e1", CobroDeCuentaViewModel::class.java]
        puestos[AgregarProductosViewModel::class.java]
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                AvoqadoTheme(darkTheme = true) {
                    OrderDetailView(
                        order = pedido, onBack = null, onCuentaActualizada = {}, onSalioSinCobrar = {}, onCuentaCancelada = {},
                        mensajeDeReimpresion = resultado,
                        onReimprimirComanda = {}.takeIf { conCocina },
                        ticket = TicketDelPedido(cobros = emptyList(), imprimiendo = false, aviso = null, onImprimir = {}, onImprimirVenta = {}).takeIf { conTicket },
                    )
                }
            }
        }
    }

    private fun dice(texto: String) = rule.onNodeWithText(texto).performScrollTo().assertExists()
    private fun noDice(texto: String) = rule.onNodeWithText(texto).assertDoesNotExist()

    private val saleSola = "Su comanda sale sola a su hora"
    private val boton = "Reimprimir comanda"

    @Test
    fun `P1 mientras espera su hora dice que sale sola en lugar del boton`() {
        pintar()
        for (ticket in listOf(false, true)) {
            conTicket = ticket
            pedido = esperando
            rule.waitForIdle()
            dice(saleSola)
            noDice(boton)

            // Ya salió (o el SERVIDOR es viejo y no lo dice): el botón de siempre.
            for (c in listOf(cuenta(), cuenta(""","retenidaHastaLlegada":false"""))) {
                pedido = c
                rule.waitForIdle()
                dice(boton)
                noDice(saleSola)
            }
        }
    }

    @Test
    fun `sin cocina no dice nada y el resultado de una comanda anterior se sigue diciendo`() {
        conCocina = false
        pintar()
        noDice(saleSola)
        noDice(boton)

        val noSalio = "No salió la comanda de: Barra · sin conexion"
        resultado = noSalio
        rule.waitForIdle()
        dice(noSalio)
        noDice(saleSola)

        conCocina = true
        rule.waitForIdle()
        dice(saleSola)
        dice(noSalio)
    }

    @Test
    fun `el SERVIDOR lo manda como retenidaHastaLlegada y uno viejo no lo trae`() {
        assertEquals(true, esperando.retenidaHastaLlegada)
        assertNull(cuenta().retenidaHastaLlegada)
        assertNull(cuenta(""","retenidaHastaLlegada":null""").retenidaHastaLlegada)
    }
}
