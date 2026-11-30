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
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentFlowState.LeyendoLaCuenta
import com.avoqado.pos.payment.presentation.CambioConfirmadoDeMesa
import com.avoqado.pos.payment.presentation.LecturaDeCuentaDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 30-nov (founder: «¿por qué el UI tan feo?», hz:3642d917:D3): si se pierde la respuesta de un efectivo de la mesa, la caja
 * espera a la cola con «Cobro guardado sin conexión». El aviso del cambio se estiraba de orilla a orilla y nada decía que
 * esperara ni que no lo volviera a cobrar. Ahora va al ancho del recibo, con el estado arriba y qué hacer.
 * Con `AVQ_CAPTURAS=1` imprime la captura en base64 para revisarla a ojo.
 */
@OptIn(ExperimentalTestApi::class)
class EsperaDelCobroEnColaEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("espera-cobro-en-cola")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private fun ComposeUiTest.espera(lectura: LeyendoLaCuenta, oscuro: Boolean = false) {
        mainClock.autoAdvance = false // el indicador de espera gira sin fin
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto)) {
                AvoqadoTheme(darkTheme = oscuro) {
                    LecturaDeCuentaDeMesa(
                        lectura = lectura, onRetry = {}, onClose = {}, comprobantes = emptyList(), onImprimir = {},
                        impresionHabilitada = false, mensajeDeImpresion = null,
                        avisoDeCambio = { CambioConfirmadoDeMesa(listOf(CambioDeMesa("cajon-1", 5_000, 5_000, 10_000))) {} },
                    )
                }
            }
        }
        mainClock.advanceTimeByFrame()
    }

    @Test fun `en pantalla ancha el aviso va al ancho del recibo y dice que espere sin volver a cobrar`() =
        runDesktopComposeUiTest(1280, 800) {
            espera(LeyendoLaCuenta(LeyendoLaCuenta.Paso.EN_COLA, 5_000), oscuro = true)
            val listo = onNodeWithText("Listo").getUnclippedBoundsInRoot()
            assertTrue(listo.right - listo.left <= 480.dp, "el aviso mide ${listo.right - listo.left}: debe ir al ancho del recibo")
            val titulo = onNodeWithText("Cobro guardado sin conexión").getUnclippedBoundsInRoot().top
            val aviso = onNodeWithText("Entrega el cambio").getUnclippedBoundsInRoot().top
            assertTrue(titulo < aviso, "el estado ($titulo) va arriba del aviso del cambio ($aviso)")
            onNodeWithText(QUE_HACER).assertExists()
            onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
            capturar("espera-oscuro-1280x800")
        }

    @Test fun `en claro se ve igual de ordenado`() = runDesktopComposeUiTest(1280, 800) {
        espera(LeyendoLaCuenta(LeyendoLaCuenta.Paso.EN_COLA, 5_000))
        val listo = onNodeWithText("Listo").getUnclippedBoundsInRoot()
        assertTrue(listo.right - listo.left <= 480.dp, "el aviso mide ${listo.right - listo.left}: debe ir al ancho del recibo")
        onNodeWithText(QUE_HACER).assertExists()
        capturar("espera-claro-1280x800")
    }

    // Si la cola rechaza el cobro ya no hay nada que esperar: el motivo, sin indicador ni «No lo vuelvas a cobrar». El aviso del
    // cambio sigue (el billete ya se recibió) hasta «Listo» (Codex D3 r1 #2: es a propósito).
    @Test fun `si la cola rechaza el cobro no dice que espere`() = runDesktopComposeUiTest(1280, 800) {
        espera(LeyendoLaCuenta(LeyendoLaCuenta.Paso.EN_COLA, 5_000, aviso = "No se pudo sincronizar este cobro. Revísalo en Pendientes."))
        onNodeWithText("No se pudo sincronizar este cobro. Revísalo en Pendientes.").assertExists()
        onAllNodesWithText("No lo vuelvas a cobrar", substring = true).assertCountEquals(0)
        onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(0)
        onNodeWithText("Entrega el cambio").assertExists()
    }

    private companion object {
        const val QUE_HACER = "Se confirma solo al llegar al servidor; si tarda, revísalo en Pendientes. No lo vuelvas a cobrar."
    }

    private fun ComposeUiTest.capturar(nombre: String) {
        if (System.getenv("AVQ_CAPTURAS") != "1") return
        val png = ByteArrayOutputStream().also { ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", it) }.toByteArray()
        println("AVQ-CAPTURA-INICIO $nombre")
        Base64.getEncoder().encodeToString(png).chunked(4_000).forEach(::println)
        println("AVQ-CAPTURA-FIN $nombre")
    }
}
