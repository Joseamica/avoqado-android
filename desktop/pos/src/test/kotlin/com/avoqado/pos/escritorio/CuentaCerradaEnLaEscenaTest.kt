package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentFlowState.LeyendoLaCuenta
import com.avoqado.pos.payment.presentation.LecturaDeCuentaDeMesa
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:52819893:D6 (CPad, WARN 1): tras el 400 «ya está pagada», la relectura confirmaba la cuenta pagada en un error rojo con un
 * «Reintentar» que no hacía nada. Ahora la cuenta cerrada dice el texto largo y su salida se ve: «Volver a la cuenta» (su destino real), sin «Reintentar».
 */
@OptIn(ExperimentalTestApi::class)
class CuentaCerradaEnLaEscenaTest {
    private val carpeta = Files.createTempDirectory("cuenta-cerrada")
    private val contexto = ContextoDeEscritorio(carpeta)
    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    @Test fun `la cuenta ya pagada dice el texto largo y Volver a la cuenta sale del cobro`() = runDesktopComposeUiTest(1280, 800) {
        var salidas = 0
        setContent {
            CompositionLocalProvider(LocalContext provides contexto, LocalConfiguration provides contexto.resources.configuration,
                LocalView provides View(contexto)) {
                AvoqadoTheme {
                    LecturaDeCuentaDeMesa(
                        lectura = LeyendoLaCuenta(LeyendoLaCuenta.Paso.CERRADA, aviso = ServerErrorText.CUENTA_YA_PAGADA),
                        onRetry = {}, onClose = { salidas++ }, comprobantes = emptyList(), onImprimir = {},
                        impresionHabilitada = false, mensajeDeImpresion = null,
                    )
                }
            }
        }
        onNodeWithText(ServerErrorText.CUENTA_YA_PAGADA).assertExists()
        onAllNodesWithText("Reintentar").assertCountEquals(0)
        onNodeWithText("Volver a la cuenta").performClick()
        assertEquals(1, salidas)
    }
}
