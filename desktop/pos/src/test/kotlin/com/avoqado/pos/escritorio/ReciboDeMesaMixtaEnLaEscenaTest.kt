package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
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

    private fun ComposeUiTest.recibo(oscuro: Boolean) = setContent {
        CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
            LocalView provides View(contexto)) {
            AvoqadoTheme(darkTheme = oscuro) {
                PaymentResultScreen(
                    totalCents = 10_000, method = PaymentMethod.CASH, paymentId = "p-2", cuentaMixta = cuenta,
                    avisoDeCambioDeMesa = { CambioConfirmadoDeMesa(cambios) {} },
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

    private fun ComposeUiTest.capturar(nombre: String) {
        if (System.getenv("AVQ_CAPTURAS") != "1") return
        val png = ByteArrayOutputStream().also { ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", it) }.toByteArray()
        println("AVQ-CAPTURA-INICIO $nombre")
        Base64.getEncoder().encodeToString(png).chunked(4_000).forEach(::println)
        println("AVQ-CAPTURA-FIN $nombre")
    }
}
