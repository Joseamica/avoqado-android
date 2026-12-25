package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import com.avoqado.pos.payment.presentation.PaymentResultScreen
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 30-nov (founder: «este UI también está horrible»): en el recibo de una mesa pagada con dos efectivos, el cambio salía debajo
 * de los pagos, cada fila lo repetía («Recibido $100.00 · Cambio $40.00») y cada bloque tenía su propio ancho. Ahora el aviso
 * va primero y las filas no repiten el cambio. Con `AVQ_CAPTURAS=1` imprime la captura en base64 para revisarla a ojo.
 */
@OptIn(ExperimentalTestApi::class)
class ReciboDeMesaMixtaEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("recibo-mesa-mixta")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private val cuenta = EstadoDeLaCuenta(
        10_000, 10_000, 0, 0, true,
        listOf(
            PagoDeLaCuenta("p-1", "Efectivo", 6_000, 0, recibidoCents = 10_000, cambioCents = 4_000),
            PagoDeLaCuenta("p-2", "Efectivo", 4_000, 0, recibidoCents = 5_000, cambioCents = 1_000),
        ),
    )
    private val cambios = listOf(CambioDeMesa("p-1", 4_000, 6_000, 10_000), CambioDeMesa("p-2", 1_000, 4_000, 5_000))

    private fun ComposeUiTest.recibo(
        oscuro: Boolean,
        laCuenta: EstadoDeLaCuenta = cuenta,
        enElAviso: List<CambioDeMesa> = cambios,
        aviso: MutableState<List<CambioDeMesa>> = mutableStateOf(enElAviso),
        cuentaViva: MutableState<EstadoDeLaCuenta> = mutableStateOf(laCuenta),
    ) = setContent {
        CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
            LocalView provides View(contexto)) {
            AvoqadoTheme(darkTheme = oscuro) {
                PaymentResultScreen(
                    totalCents = 10_000, method = PaymentMethod.CASH, paymentId = "p-2", cuentaMixta = cuentaViva.value,
                    // Igual que la pantalla de cobro: el aviso no pinta nada si está vacío.
                    avisoDeCambioDeMesa = {
                        if (aviso.value.isNotEmpty()) {
                            CambioConfirmadoDeMesa(aviso.value, pagosDeLaCuenta = laCuenta.pagos.size) { aviso.value = emptyList() }
                        }
                    },
                    cambiosDelAviso = aviso.value,
                    hayImpresoraDeRecibos = false, onConfigurarImpresora = {},
                    onSendWhatsApp = {}, onSendEmail = {}, onDone = {},
                )
            }
        }
    }

    @Test fun `el cambio va arriba de los pagos y las filas no lo repiten`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = true)
        val aviso = onNodeWithText("Entrega el cambio de cada pago").getUnclippedBoundsInRoot().top
        val pagos = onNodeWithText("Pagos").getUnclippedBoundsInRoot().top
        assertTrue(aviso < pagos, "el aviso ($aviso) debe ir arriba de «Pagos» ($pagos)")
        onAllNodesWithText("Cambio", substring = true).assertCountEquals(0)
        onNodeWithText("Recibido $100.00").assertExists()
        onNodeWithText("a quien pagó $60.00 con $100.00").assertExists()
        capturar("oscuro-760x660")
    }

    @Test fun `en claro y ancho se ve igual de ordenado`() = runDesktopComposeUiTest(1280, 800) {
        recibo(oscuro = false)
        onNodeWithText("Listo").assertExists()
        capturar("claro-1280x800")
    }

    /** hz:0e9fdf20:D1, visto en la tablet: «Efectivo $500.00 · Ajustes $300.00» en vez de decir que ya había pagado en línea. */
    @Test fun `P1 el anticipo pagado en linea sale con su nombre y no como ajuste`() = runDesktopComposeUiTest(760, 660) {
        fun conAnticipo(totalCents: Int, enLinea: Int) = EstadoDeLaCuenta(
            totalCents, totalCents, 0, 0, true, listOf(PagoDeLaCuenta("p-2", "Efectivo", 50_000, 0)), pagadoEnLineaCents = enLinea,
        )
        val laCuenta = mutableStateOf(conAnticipo(80_000, enLinea = 30_000))
        recibo(oscuro = false, cuentaViva = laCuenta, enElAviso = emptyList())
        onNodeWithText("Pagado en línea").assertExists()
        onNodeWithText("$300.00").assertExists()
        onNodeWithText("$500.00").assertExists()
        onAllNodesWithText("Ajustes").assertCountEquals(0)

        laCuenta.value = conAnticipo(85_000, enLinea = 30_000)
        waitForIdle()
        onNodeWithText("Pagado en línea").assertExists()
        onNodeWithText("Ajustes").assertExists()
        onNodeWithText("$50.00").assertExists()   // sólo lo que de verdad no se explica

        laCuenta.value = conAnticipo(80_000, enLinea = 0)
        waitForIdle()
        onAllNodesWithText("Pagado en línea").assertCountEquals(0)
        onNodeWithText("Ajustes").assertExists()
        onNodeWithText("$300.00").assertExists()
    }

    // Codex recibo r1 #1: la app se reinició antes de entregar el cambio del abono anterior (el aviso vive en memoria). Lo
    // único que lo dice es la fila: no se puede esconder.
    @Test fun `sin aviso la fila conserva su cambio`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = false, enElAviso = emptyList())
        onNodeWithText("Recibido $100.00 · Cambio $40.00").assertExists()
        onNodeWithText("Recibido $50.00 · Cambio $10.00").assertExists()
    }

    // Codex recibo r1 #2: dos efectivos, uno exacto y otro con cambio. El aviso dice a quién le toca aunque sea un solo cambio.
    @Test fun `dos efectivos y un solo cambio dicen a quien le toca`() = runDesktopComposeUiTest(760, 660) {
        val exactoYConCambio = EstadoDeLaCuenta(
            10_000, 10_000, 0, 0, true,
            listOf(
                PagoDeLaCuenta("p-1", "Efectivo", 5_000, 0, recibidoCents = 5_000, cambioCents = 0),
                PagoDeLaCuenta("p-2", "Efectivo", 5_000, 0, recibidoCents = 10_000, cambioCents = 5_000),
            ),
        )
        recibo(oscuro = false, laCuenta = exactoYConCambio, enElAviso = listOf(CambioDeMesa("p-2", 5_000, 5_000, 10_000)))
        onNodeWithText("Entrega el cambio").assertExists()
        onNodeWithText("a quien pagó $50.00 con $100.00").assertExists()
        onAllNodesWithText("Cambio", substring = true).assertCountEquals(0)
    }

    // Codex recibo r2 #1: el efectivo se cobró en cola y el aviso trae la llave del cajón, no el id del SERVIDOR. Igual no se repite.
    @Test fun `el aviso de un efectivo en cola tampoco se repite en su fila`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = false, enElAviso = listOf(CambioDeMesa("cajon-1", 4_000, 6_000, 10_000), CambioDeMesa("cajon-2", 1_000, 4_000, 5_000)))
        onAllNodesWithText("Cambio", substring = true).assertCountEquals(0)
    }

    // Codex recibo r2 #2: tras «Listo» el cambio ya se entregó: no reaparece en la fila.
    @Test fun `tras Listo el cambio no reaparece en las filas`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = false)
        onNodeWithText("Listo").performClick()
        waitForIdle()
        onAllNodesWithText("Entrega el cambio", substring = true).assertCountEquals(0)
        onAllNodesWithText("Cambio", substring = true).assertCountEquals(0)
        onNodeWithText("Recibido $100.00").assertExists()
    }

    // Codex recibo r3: dos clientes pagaron $50 con $100. El aviso de A se perdió al reiniciar; el de B sí está. La fila de A
    // sigue diciendo su cambio y la de B no lo repite.
    private val dosIguales = EstadoDeLaCuenta(
        10_000, 10_000, 0, 0, true,
        listOf(
            PagoDeLaCuenta("p-a", "Efectivo", 5_000, 0, recibidoCents = 10_000, cambioCents = 5_000),
            PagoDeLaCuenta("p-b", "Efectivo", 5_000, 0, recibidoCents = 10_000, cambioCents = 5_000),
        ),
    )

    @Test fun `dos pagos iguales y un solo aviso esconden el cambio sólo de su fila`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = false, laCuenta = dosIguales, enElAviso = listOf(CambioDeMesa("p-b", 5_000, 5_000, 10_000)))
        onAllNodesWithText("Recibido $100.00 · Cambio $50.00").assertCountEquals(1)
    }

    // Igual, pero el aviso de B trae la llave del cajón (cobro en cola): no se sabe qué fila es, así que las dos lo repiten.
    @Test fun `ante la duda las dos filas repiten el cambio`() = runDesktopComposeUiTest(760, 660) {
        recibo(oscuro = false, laCuenta = dosIguales, enElAviso = listOf(CambioDeMesa("cajon-b", 5_000, 5_000, 10_000)))
        onAllNodesWithText("Recibido $100.00 · Cambio $50.00").assertCountEquals(2)
    }

    private fun ComposeUiTest.capturar(nombre: String) {
        if (System.getenv("AVQ_CAPTURAS") != "1") return
        val png = ByteArrayOutputStream().also { ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", it) }.toByteArray()
        println("AVQ-CAPTURA-INICIO $nombre")
        Base64.getEncoder().encodeToString(png).chunked(4_000).forEach(::println)
        println("AVQ-CAPTURA-FIN $nombre")
    }
}
