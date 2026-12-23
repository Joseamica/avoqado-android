package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import com.avoqado.pos.tables.presentation.AvisoDelCambioDeLaCuenta
import com.avoqado.pos.tables.presentation.PRIMERO_ENTREGA_EL_CAMBIO
import com.avoqado.pos.tables.presentation.TableActionsPanel
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:52819893:D7 · MESAS → PAGAR, pago mixto: la CAJERA cobra un abono de $40 con $50 («Entrega el cambio $10»), toca «Volver a
 * Mesas» sin «Listo» y abre la misma cuenta. Ahí ve el MISMO aviso con su «Listo», y «Acciones › Dividir la cuenta» queda gris con
 * el motivo: sus «partes iguales» cobraban el resto con un recibo sin el aviso y el cliente del abono podía irse sin sus $10.
 * Lo mismo corre en ANDROID (la pantalla de la mesa arma estas dos piezas igual).
 */
@OptIn(ExperimentalTestApi::class)
class CambioPorEntregarEnLaMesaEnLaEscenaTest {
    private val folder = Files.createTempDirectory("cambio-mesa-scene")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private val abono = CambioDeMesa("p-abono", cents = 1_000, pagadoCents = 4_000, recibidoCents = 5_000)

    /** La cuenta de la mesa: el aviso arriba y «Acciones» debajo, cableados como en `TableOrderScreen`. */
    @Composable
    private fun Cuenta(cambios: MutableState<List<CambioDeMesa>>, aviso: MutableState<String?>, alto: Int = 700, alDividir: () -> Unit) {
        CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides context.resources.configuration,
            LocalView provides View(context)) {
            AvoqadoTheme {
                Column(Modifier.size(width = 520.dp, height = alto.dp)) {
                    AvisoDelCambioDeLaCuenta(cambios.value) { entregados ->
                        cambios.value = cambios.value.filterNot { it in entregados }
                    }
                    TableActionsPanel(
                        hasPending = false,
                        hasSent = true,
                        cambioPorEntregar = cambios.value.isNotEmpty(),
                        onBlocked = { aviso.value = it },
                        blockedNotice = aviso.value,
                        onDismissNotice = { aviso.value = null },
                        onClearPending = {},
                        onAnular = {},
                        onPrintPreBill = {},
                        onReprintComandas = {},
                        onCustomAmount = {},
                        onDividir = alDividir,
                    )
                }
            }
        }
    }

    @Test fun `a - con el cambio pendiente se ve el aviso y Dividir la cuenta no cobra`() = runComposeUiTest {
        var dividio = 0
        val aviso = mutableStateOf<String?>(null)
        setContent { Cuenta(mutableStateOf(listOf(abono)), aviso) { dividio++ } }
        onNodeWithText("Entrega el cambio").assertIsDisplayed()
        onNodeWithText("$10.00").assertIsDisplayed()
        // Codex D7 r1 #1: fuera del cobro siempre dice a quién (sin red, la cuenta leída puede no traer los abonos).
        onNodeWithText("a quien pagó $40.00 con $50.00").assertIsDisplayed()
        onNodeWithText("Dividir la cuenta").performClick()
        waitForIdle()
        assertEquals(0, dividio)
        onNodeWithText(PRIMERO_ENTREGA_EL_CAMBIO).assertIsDisplayed()
    }

    @Test fun `b - tras Listo se va el aviso y vuelve Dividir la cuenta`() = runComposeUiTest {
        var dividio = 0
        val aviso = mutableStateOf<String?>(null)
        setContent { Cuenta(mutableStateOf(listOf(abono)), aviso) { dividio++ } }
        onNodeWithText("Listo").performClick()
        waitForIdle()
        onNodeWithText("Entrega el cambio").assertDoesNotExist()
        onNodeWithText("Dividir la cuenta").performClick()
        waitForIdle()
        assertEquals(1, dividio)
    }

    // Codex D7 r1 #2: varios cambios en una pantalla baja (la N86 en horizontal): el aviso no se come la cuenta y «Listo» se alcanza.
    @Test fun `d - varios cambios en pantalla baja - la cuenta sigue a la vista y Listo se alcanza`() = runComposeUiTest {
        var dividio = 0
        val aviso = mutableStateOf<String?>(null)
        val cuatro = (1..4).map { CambioDeMesa("p-$it", 1_000, 4_000, 5_000) }
        setContent { Cuenta(mutableStateOf(cuatro), aviso, alto = 400) { dividio++ } }
        onNodeWithText("Dividir la cuenta").assertIsDisplayed()
        onNodeWithText("Listo").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Entrega el cambio de cada pago").assertDoesNotExist()
        onNodeWithText("Dividir la cuenta").performClick()
        waitForIdle()
        assertEquals(1, dividio)
    }

    @Test fun `c - sin cambio pendiente nada cambia`() = runComposeUiTest {
        var dividio = 0
        val aviso = mutableStateOf<String?>(null)
        setContent { Cuenta(mutableStateOf(emptyList()), aviso) { dividio++ } }
        onNodeWithText("Entrega el cambio").assertDoesNotExist()
        onNodeWithText("Dividir la cuenta").performClick()
        waitForIdle()
        assertEquals(1, dividio)
        onNodeWithText(PRIMERO_ENTREGA_EL_CAMBIO).assertDoesNotExist()
    }
}
