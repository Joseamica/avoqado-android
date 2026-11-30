package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.presentation.EditorDeMontoMixto
import com.avoqado.pos.payment.presentation.PagoMixtoVisible
import com.avoqado.pos.payment.presentation.PaymentMethodSelectionScreen
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PagoMixtoAtajosTest {
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado pago mixto atajos")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    private val cuenta = EstadoDeLaCuenta(
        totalCents = 100_000, pagadoCents = 0, faltaCents = 100_000, propinaPagadaCents = 0,
        pagada = false, pagos = emptyList(),
    )

    private fun selector(
        cuentaVisible: EstadoDeLaCuenta,
        recibido: Int?,
        onTarjeta: (Int) -> Unit,
        recibidoInicial: Int? = null,
        onEfectivo: (Int, Boolean) -> Unit,
    ) = PagoMixtoVisible(
        cuentaVisible, "sesion", "Mesa 4 · Cuenta", recibido, emptyMap(), {},
        onTarjeta, onEfectivo, { _, _ -> }, {}, false, null, recibidoInicialCents = recibidoInicial,
    )

    @Test fun `el aviso conserva fija la tecla cero en pantalla chica con letra grande`() = runComposeUiTest {
        val saldo = 123_456
        var monto by mutableStateOf(saldo)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                MaterialTheme {
                    Box(Modifier.width(240.dp)) {
                        EditorDeMontoMixto(monto, saldo, true, { monto = it.toInt() }, { monto = 0 })
                    }
                }
            }
        }
        val cero = onNodeWithText("0", useUnmergedTree = true)
        val posicionInicial = cero.getUnclippedBoundsInRoot().top
        onNodeWithText("4", useUnmergedTree = true).performClick()
        onNodeWithText("Quedarán $1,234.52 por pagar").assertExists()
        assertEquals(posicionInicial, cero.getUnclippedBoundsInRoot().top)
    }

    @Test fun `P1 F4 y Tarjeta usan monto vivo y la pistola nunca cobra`() = runComposeUiTest {
        val solicitudes = mutableListOf<Int>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Box(Modifier.onKeyEvent { it.type == KeyEventType.KeyDown && AtajosDeTeclado.atender(it.key) }) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 100_000),
                            onMethodSelected = {}, onCancel = {},
                            pagoMixto = selector(cuenta, null, { solicitudes += it }) { _, _ -> },
                        )
                    }
                }
            }
        }
        onNodeWithText("Monto", useUnmergedTree = true).assertExists()
        val teclaCero = onNodeWithText("0", useUnmergedTree = true)
        val posicionInicialDelCero = teclaCero.getUnclippedBoundsInRoot().top
        onNodeWithText("4", useUnmergedTree = true).performClick()
        assertEquals(posicionInicialDelCero, teclaCero.getUnclippedBoundsInRoot().top)
        repeat(4) { teclaCero.performClick() }
        onNodeWithText("Quedarán $600.00 por pagar").assertExists()
        onNodeWithText("Tarjeta").performClick()
        runOnIdle { assertEquals(listOf(40_000), solicitudes) }
        onNode(isFocused()).performKeyInput {
            pressKey(Key.Backspace)
            pressKey(Key.Four)
            pressKey(Key.Enter)
            pressKey(Key.Spacebar)
            pressKey(Key.F4)
        }
        runOnIdle { assertEquals(listOf(40_000, 40_004), solicitudes) }
    }

    @Test fun `P1 un toque de efectivo exacto registra el total y monto parcial retira las sugerencias directas`() = runComposeUiTest {
        val solicitudes = mutableListOf<Int>()
        val mixto = mutableStateOf(true)
        val saldo = cuenta.copy(pagadoCents = 40_000, faltaCents = 60_000)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 60_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashPresetSelected = { solicitudes += it },
                        pagoMixto = if (mixto.value) selector(saldo, null, {}) { _, _ -> } else null,
                    )
                }
            }
        }
        onNodeWithText("$600").performClick()
        onNodeWithText("Monto recibido").assertDoesNotExist()
        runOnIdle { assertEquals(listOf(60_000), solicitudes) }
        onNodeWithText("4", useUnmergedTree = true).performClick()
        onNodeWithText("$600").assertDoesNotExist()
        runOnIdle { mixto.value = false }
        onNodeWithText("Monto").assertDoesNotExist()
        onNodeWithText("$600").performClick()
        runOnIdle { assertEquals(listOf(60_000, 60_000), solicitudes) }
    }

    @Test fun `P1 F5 recibe el efectivo por encima del saldo y F4 y otros conservan su tope`() = runComposeUiTest {
        val recibidos = mutableListOf<Int>()
        val tarjetas = mutableListOf<Int>()
        val nominal = 6_008
        val redondeado = 6_050
        val saldo = cuenta.copy(faltaCents = nominal)
        setContent {
            var montoRecibido by remember { mutableStateOf<Int?>(null) }
            var recibidoInicial by remember { mutableStateOf<Int?>(null) }
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = nominal),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = { recibidos += it },
                        efectivoCents = redondeado,
                        lineaDeRedondeo = "Redondeo +$0.42 · hacia arriba",
                        pagoMixto = selector(saldo, montoRecibido, { tarjetas += it }, recibidoInicial) { monto, tecleado ->
                            montoRecibido = redondeado
                            recibidoInicial = monto.takeIf { tecleado }
                        },
                    )
                }
            }
        }

        listOf("7", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        onNodeWithText("Efectivo").assertIsEnabled()
        onNodeWithText("Tarjeta").assertIsNotEnabled()
        onNodeWithText("Otro método ▸").assertIsNotEnabled()
        runOnIdle {
            AtajosDeTeclado.atender(Key.F4)
            assertTrue(tarjetas.isEmpty())
            assertTrue(AtajosDeTeclado.atender(Key.F5))
        }
        onNodeWithText("Monto recibido").assertExists()
        // La escena no activa sola la ventana de la hoja. El punto le da el foco sin cambiar el efectivo.
        val puntoDeLaHoja = onNodeWithText(".", useUnmergedTree = true)
        puntoDeLaHoja.performClick()
        onNodeWithText("Cambio: $9.50").assertExists()
        runOnIdle { assertTrue(recibidos.isEmpty()) }
        puntoDeLaHoja.performKeyInput { pressKey(Key.F5) }
        runOnIdle { assertEquals(listOf(7_000), recibidos) }
    }

    @Test fun `P1 F5 abre el monto de la parte y otro F5 confirma solo lo recibido`() = runComposeUiTest {
        val solicitudes = mutableListOf<Pair<Int, Int>>()
        val cuentaConAbono = cuenta.copy(pagadoCents = 40_000, faltaCents = 60_000,
            pagos = listOf(PagoDeLaCuenta("anterior", "Transferencia", 40_000, 0)))
        setContent {
            var montoRecibido by remember { mutableStateOf<Int?>(null) }
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    PaymentMethodSelectionScreen(
                        paymentContext = PaymentContext(subtotalCents = 60_000),
                        onMethodSelected = {}, onCancel = {},
                        onCashCustomSelected = { solicitudes += checkNotNull(montoRecibido) to it },
                        pagoMixto = selector(cuentaConAbono, montoRecibido, {}) { monto, _ -> montoRecibido = monto },
                    )
                }
            }
        }
        onNodeWithText("Pagos").assertExists()
        onNodeWithText("✓ Transferencia").assertExists()
        listOf("4", "0", "0", "0", "0").forEach { onNodeWithText(it, useUnmergedTree = true).performClick() }
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F5)) }
        onNodeWithText("Monto recibido").assertExists()
        onNodeWithText(".", useUnmergedTree = true).performClick()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertTrue(solicitudes.isEmpty()) }
        onNode(isFocused()).performKeyInput { pressKey(Key.F5) }
        runOnIdle { assertEquals(listOf(40_000 to 40_000), solicitudes) }
    }
}
