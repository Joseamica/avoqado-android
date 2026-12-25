package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTypography
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.AjusteDeLaCuenta
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa
import com.avoqado.pos.payment.presentation.PagoMixtoVisible
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.PagosDelCobro
import com.avoqado.pos.payment.presentation.PaymentMethodSelectionScreen
import com.avoqado.pos.payment.presentation.RevisionDelUltimoPagoDeMesa
import com.avoqado.pos.payment.presentation.SaldoDeMesa
import com.avoqado.pos.payment.presentation.VistaDelPagoMixto
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PagoMixtoDisposicionTest {
    private val carpeta = Files.createTempDirectory("pago-mixto-disposicion")
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    @Composable
    private fun EnContenidoDePago(ancho: Dp) {
        MaterialTheme {
            Box(Modifier.width(ancho)) {
                VistaDelPagoMixto(
                    cabecera = { mostrarCuenta ->
                        if (mostrarCuenta) Box(Modifier.testTag("ResumenPagoMixto")) { Text("Ver cuenta") }
                        else Text("Dividir cuenta")
                    },
                    cuenta = { Text("Pagos", Modifier.fillMaxWidth()) },
                    saldo = {},
                    cobro = { Column(it) { Text("Monto", Modifier.fillMaxWidth()) } },
                    pie = {},
                )
            }
        }
    }

    @Test fun `un contenido de pago de 700 dp conserva la cuenta compacta encima del editor`() = runComposeUiTest {
        setContent { EnContenidoDePago(700.dp) }
        val resumen = onNodeWithTag("ResumenPagoMixto").getUnclippedBoundsInRoot()
        val monto = onNodeWithTag("EditorPagoMixto").getUnclippedBoundsInRoot()
        assertEquals(resumen.left, monto.left)
        assertTrue(resumen.bottom <= monto.top)
    }

    @Test fun `840 dp muestran total con propina una sola vez junto a cuenta pago y saldo`() = runComposeUiTest {
        val cuenta = EstadoDeLaCuenta(100_000, 40_000, 60_000, 0, false,
            listOf(PagoDeLaCuenta("pago-efectivo", "Efectivo", 40_000, 0)))
        setContent {
            MaterialTheme {
                Box(Modifier.width(840.dp)) {
                    VistaDelPagoMixto(
                        cabecera = { Text("Dividir cuenta") },
                        cuenta = { PagosDelCobro(cuenta, onPropina = {}, propinaPorCobrarCents = 10_000) },
                        saldo = { SaldoDeMesa(70_000, null) },
                        cobro = { Column(it) { Text("Monto") } },
                        pie = {},
                    )
                }
            }
        }
        onNodeWithText("$1,000.00").assertExists()
        onNodeWithText("$100.00").assertExists()
        onNodeWithText("$1,100.00").assertExists()
        onNodeWithText("$400.00").assertExists()
        onNodeWithText("$700.00").assertExists()
        onNodeWithText("Total").assertExists()
        onNodeWithText("Efectivo").assertExists()
        onNodeWithContentDescription("Pago registrado").assertExists()
    }

    /** hz:0e9fdf20:D1, visto en la tablet: con $300 pagados en línea decía «Aún no hay pagos.» y «Por pagar $500.00». */
    @Test fun `P1 el anticipo pagado en linea sale en Pagos, y sin el todo queda igual`() = runComposeUiTest {
        val sinAnticipo = EstadoDeLaCuenta(80_000, 30_000, 50_000, 0, false, emptyList())
        val cuenta = mutableStateOf(sinAnticipo.copy(pagadoEnLineaCents = 30_000))
        setContent { MaterialTheme { Box(Modifier.width(840.dp)) { PagosDelCobro(cuenta.value, onPropina = {}, onVerRegistrado = {}) } } }
        onNodeWithText("Pagado en línea").assertExists()
        onNodeWithText("$300.00").assertExists()
        onAllNodesWithText("Aún no hay pagos.").assertCountEquals(0)
        cuenta.value = sinAnticipo
        waitForIdle()
        onAllNodesWithText("Pagado en línea").assertCountEquals(0)
        onNodeWithText("Aún no hay pagos.").assertExists()
    }

    // hz:c17d3715:D2
    @Test fun `la tarjeta de la orden dice el descuento y el cargo entre los productos y Consumo`() = runComposeUiTest {
        val items = listOf(PaymentItem("Agua", 1, 4_000, 4_000), PaymentItem("Tacos", 1, 21_000, 21_000))
        val ajustes = mutableStateOf(listOf(AjusteDeLaCuenta("Descuentos", -4_000), AjusteDeLaCuenta("Cobros por servicio", 2_100)))
        setContent {
            MaterialTheme {
                Box(Modifier.width(840.dp)) {
                    PagosDelCobro(
                        EstadoDeLaCuenta(23_100, 0, 23_100, 0, false, emptyList(), renglones = items, ajustes = ajustes.value),
                        onPropina = {}, items = items,
                    )
                }
            }
        }
        onNodeWithText("-$40.00").assertExists()
        onNodeWithText("+$21.00").assertExists()
        val tacos = onNodeWithText("1 × Tacos").getUnclippedBoundsInRoot()
        val descuento = onNodeWithText("Descuentos").getUnclippedBoundsInRoot()
        val cargo = onNodeWithText("Cobros por servicio").getUnclippedBoundsInRoot()
        val consumo = onNodeWithText("Consumo").getUnclippedBoundsInRoot()
        assertTrue(tacos.bottom <= descuento.top && descuento.bottom <= cargo.top && cargo.bottom <= consumo.top)
        ajustes.value = emptyList()
        waitForIdle()
        onAllNodesWithText("Descuentos").assertCountEquals(0)
        onAllNodesWithText("Cobros por servicio").assertCountEquals(0)
    }

    // hz:c17d3715:D2 (auditoría r1 #1): la columna de una tableta chica con abonos que llenan «Pagos». Los renglones nuevos los cede Pagos.
    // Con 436 dp se ve el primer producto; con 400 dp la lista ya no cabía antes de ellos, y ahí manda el «Total».
    @Test fun `el descuento y el cargo no recortan el Total ni la lista en una tableta chica`() = runComposeUiTest {
        val pagos = (1..5).map { PagoDeLaCuenta("pago-$it", "Efectivo", 5_000, 500, recibidoCents = 10_000, cambioCents = 5_000, esEfectivo = true) }
        val ajustes = mutableStateOf(emptyList<AjusteDeLaCuenta>())
        val alto = mutableStateOf(436.dp)
        setContent {
            MaterialTheme {
                Box(Modifier.size(350.dp, alto.value)) {
                    PagosDelCobro(
                        EstadoDeLaCuenta(27_500, 25_000, 2_500, 2_500, false, pagos, ajustes = ajustes.value),
                        onPropina = {}, items = List(7) { PaymentItem("Taco $it", 1, 3_000, 3_000) }, acotada = true,
                    )
                }
            }
        }
        fun mide(texto: String) = onNodeWithText(texto).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        fun seVe(texto: String) = onNodeWithText(texto).getBoundsInRoot().let { it.bottom - it.top }
        for (dp in listOf(436.dp, 400.dp)) {
            ajustes.value = emptyList()
            alto.value = dp
            waitForIdle()
            val (total, producto) = mide("Total") to seVe("1 × Taco 0")
            assertEquals(mide("Consumo"), total)
            if (dp == 436.dp) onNodeWithText("1 × Taco 0").assertIsDisplayed()
            ajustes.value = listOf(AjusteDeLaCuenta("Descuentos", -4_000), AjusteDeLaCuenta("Cobros por servicio", 2_100))
            waitForIdle()
            assertEquals(total, mide("Total"), "«Total» con $dp")
            assertEquals(producto, seVe("1 × Taco 0"), "el primer producto con $dp")
            onNodeWithText("Total").assertIsDisplayed()
            onNodeWithText("Descuentos").assertIsDisplayed()
        }
    }

    @Test fun `B dos efectivos enseñan un cambio por pago con a quién le toca`() = runComposeUiTest {
        var listo = false
        setContent {
            MaterialTheme {
                CambioConfirmadoDeMesa(listOf(
                    PaymentFlowViewModel.CambioDeMesa("p-1", 1_000, 4_000, 5_000),
                    PaymentFlowViewModel.CambioDeMesa("p-2", 2_000, 8_000, 10_000),
                )) { listo = true }
            }
        }
        onNodeWithText("Entrega el cambio de cada pago").assertExists()
        onNodeWithText("$10.00").assertExists()
        onNodeWithText("a quien pagó $40.00 con $50.00").assertExists()
        onNodeWithText("$20.00").assertExists()
        onNodeWithText("a quien pagó $80.00 con $100.00").assertExists()
        onNodeWithText("Listo").performClick()
        assertTrue(listo)
    }

    @Test fun `B un solo efectivo dice Entrega el cambio sin a quién`() = runComposeUiTest {
        setContent { MaterialTheme { CambioConfirmadoDeMesa(listOf(PaymentFlowViewModel.CambioDeMesa("p-1", 3_000, 2_000, 5_000))) {} } }
        onNodeWithText("Entrega el cambio").assertExists()
        onNodeWithText("$30.00").assertExists()
        onAllNodesWithText("a quien pagó", substring = true).assertCountEquals(0)
    }

    @Test fun `desde 701 dp la cuenta queda a la izquierda del monto`() = runComposeUiTest {
        setContent { EnContenidoDePago(701.dp) }
        val resumen = onNodeWithTag("ResumenPagoMixto").getUnclippedBoundsInRoot()
        val monto = onNodeWithTag("EditorPagoMixto").getUnclippedBoundsInRoot()
        assertTrue(resumen.right <= monto.left)
        assertEquals(resumen.top, monto.top)
    }

    @Test fun `PANTALLA COMPLETA Volver a Mesas está arriba a la izquierda y durante el registro no sale`() = runComposeUiTest {
        val procesando = mutableStateOf(false)
        var cancelaciones = 0
        val saldo = EstadoDeLaCuenta(10_000, 0, 10_000, 0, false, emptyList())
        setContent {
            CompositionLocalProvider(
                LocalEsEscritorio provides true,
                LocalConfiguration provides configuracionDeAndroid(840.dp, 504.dp, 1f),
            ) {
                MaterialTheme {
                    Box(Modifier.size(840.dp, 504.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {},
                            onCancel = { cancelaciones++ },
                            pagoMixto = PagoMixtoVisible(
                                saldo, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null,
                                ultimoPago = UltimoPagoDeMesa(10_000, "Transferencia").takeIf { procesando.value },
                                registrando = procesando.value,
                            ),
                        )
                    }
                }
            }
        }
        val volver = onNodeWithText("Volver a Mesas").assertIsDisplayed().assertIsEnabled()
        val caja = volver.getUnclippedBoundsInRoot()
        val panelCuenta = onNodeWithTag("ResumenPagoMixto").getUnclippedBoundsInRoot()
        val panelEditor = onNodeWithTag("EditorPagoMixto").getUnclippedBoundsInRoot()
        assertTrue(caja.bottom - caja.top >= 44.dp)
        assertTrue(caja.bottom <= panelCuenta.top && caja.bottom <= panelEditor.top)
        assertTrue(caja.left < panelEditor.left)
        volver.performClick()
        runOnIdle {
            assertEquals(1, cancelaciones)
            procesando.value = true
        }
        volver.assertDoesNotExist()
        onNodeWithText("Cobrando…").assertIsDisplayed()
        runOnIdle { assertEquals(1, cancelaciones) }
    }

    @Test fun `la revisión de efectivo y método manual deja que el resultado indique el estado de la cuenta`() = runComposeUiTest {
        val pago = mutableStateOf(UltimoPagoDeMesa(10_000, "Efectivo", recibidoCents = 20_000))
        setContent {
            MaterialTheme { RevisionDelUltimoPagoDeMesa(pago.value, terminalDisponible = true, onCambiar = {}) }
        }
        repeat(2) { intento ->
            onNodeWithText("Al finalizar, el POS procesará este pago y te mostrará el estado de la cuenta.").assertIsDisplayed()
            onNodeWithText("se cerrará la cuenta", substring = true).assertDoesNotExist()
            if (intento == 0) runOnIdle { pago.value = UltimoPagoDeMesa(10_000, "Transferencia") }
        }
    }

    @Test fun `el saldo y su boton quedan visibles con los metodos al pie en CPad y en ancho`() = runComposeUiTest {
        val ancho = mutableStateOf(673.dp)
        val oscuro = mutableStateOf(false)
        val revision = mutableStateOf<UltimoPagoDeMesa?>(null)
        val cuenta = EstadoDeLaCuenta(
            30_000, 20_000, 10_000, 0, false,
            listOf(PagoDeLaCuenta("pago-transferencia", "Transferencia", 20_000, 0)),
        )
        val vista = View(ContextoDeEscritorio(carpeta))
        setContent {
            CompositionLocalProvider(
                LocalEsEscritorio provides oscuro.value,
                LocalConfiguration provides configuracionDeAndroid(ancho.value, 504.dp, 1f),
                LocalView provides vista,
            ) {
                MaterialTheme(colorScheme = if (oscuro.value) darkColorScheme() else lightColorScheme(), typography = AvoqadoTypography) {
                    Box(Modifier.size(ancho.value, 504.dp)) {
                        PaymentMethodSelectionScreen(
                            paymentContext = PaymentContext(subtotalCents = 10_000),
                            onMethodSelected = {},
                            onCancel = {},
                            pagoMixto = PagoMixtoVisible(
                                cuenta, "mesa", "Mesa 4 · Cuenta", null, emptyMap(), {},
                                {}, { _, _ -> }, { _, _ -> }, {}, false, null, ultimoPago = revision.value,
                            ),
                        )
                    }
                }
            }
        }

        repeat(2) {
            val falta = onNodeWithText("Por pagar").assertIsDisplayed().getUnclippedBoundsInRoot()
            val finalizar = onNodeWithText("Finalizar cobro").assertIsDisplayed().assertIsNotEnabled()
                .getUnclippedBoundsInRoot()
            val efectivo = onNodeWithText("Efectivo exacto").assertIsDisplayed().getUnclippedBoundsInRoot()
            val teclado = onNodeWithText("0", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
            onNodeWithText("Otro billete", substring = true).assertIsDisplayed()
            onNodeWithText("Tarjeta").assertIsDisplayed()
            onNodeWithText("Otra forma de pago", substring = true).assertIsDisplayed()
            assertTrue(finalizar.top >= falta.bottom)
            assertTrue(efectivo.top >= teclado.bottom)
            if (it == 0) {
                onNodeWithText("Mesa 4 · Cuenta").performClick()
                onNodeWithText("Transferencia").assertIsDisplayed()
                onNodeWithContentDescription("Pago registrado").assertIsDisplayed()
                onNodeWithContentDescription("Cerrar").performClick()
            } else {
                onNodeWithText("Transferencia").assertIsDisplayed()
            }
            runOnIdle { revision.value = UltimoPagoDeMesa(10_000, "Efectivo", recibidoCents = 20_000, cambioCents = 10_000) }
            onNodeWithText("Último pago por confirmar").assertIsDisplayed()
            onNodeWithText("Cambio a devolver").assertIsDisplayed()
            onAllNodesWithText("Finalizar cobro").assertCountEquals(1)
            onAllNodesWithContentDescription("Pago registrado").assertCountEquals(if (it == 0) 0 else 1)
            val habilitado = onNodeWithText("Finalizar cobro").assertIsEnabled().getUnclippedBoundsInRoot()
            assertEquals(finalizar, habilitado)
            runOnIdle { revision.value = null }
            runOnIdle { ancho.value = 840.dp; oscuro.value = true }
        }
    }
}
