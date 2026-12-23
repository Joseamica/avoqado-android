package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.presentation.OnlineOrderCard
import com.avoqado.pos.onlineorders.presentation.SeccionDePedido
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test

/** hz:a79a8778:D1: «Entregado» de un pedido «pagar al recoger» que debe sale apagado y dice «Falta cobrarlo» (igual que el DASHBOARD). */
@OptIn(ExperimentalTestApi::class)
class PedidoSinCobrarEnLaEscenaTest {
    private val folder = Files.createTempDirectory("pedido-sin-cobrar")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private fun pedido(pago: String, falta: Long) = OnlineOrder(
        orderId = "p1", onlineOrderId = "o-p1", orderNumber = "WQ972", status = OnlineOrderStatus.ACCEPTED, paymentMode = "PAY_AT_PICKUP",
        paymentStatus = pago, customerName = "Ana", customerPhone = null, note = null, createdAt = Instant.parse("2026-12-21T18:00:00Z"),
        acceptDeadlineAt = null, estimatedReadyAt = null, totalCents = 13400, remainingCents = falta, needsPrint = false, items = emptyList(),
    )

    @Composable private fun Tarjeta(pedido: OnlineOrder, seccion: SeccionDePedido, puede: Boolean = true, muestra: Boolean = true, sinConexion: Boolean = false) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) {
            AvoqadoTheme(darkTheme = false) {
                Box(Modifier.width(480.dp)) {
                    OnlineOrderCard(
                        pedido, seccion, puedeActualizar = puede, puedeCancelar = puede, puedeCobrar = puede, sinConexion = sinConexion, ocupado = false,
                        muestraAcciones = muestra, onPedirDialogo = {}, onListo = {}, onEntregado = {}, onCobrar = {},
                    )
                }
            }
        }
    }

    @Test fun `an unpaid order shows Entregado off, says why, and keeps Cobrar and Listo on`() = runComposeUiTest {
        setContent { Tarjeta(pedido("PENDING", 13400), SeccionDePedido.EN_PREPARACION) }
        onNodeWithTag("entregado-p1").assertIsNotEnabled()
        onNodeWithText("Falta cobrarlo").assertExists()
        onNodeWithTag("cobrar-p1").assertIsEnabled()
        onNodeWithTag("listo-p1").assertIsEnabled()
    }

    /** Con el PIN de gerente prendido y sin «actualizar pedidos»: no hay «Cobrar», y «Entregado» no puede pedir un PIN que no sirve. */
    @Test fun `without the permission but with the manager PIN on, Entregado of an unpaid order is off too`() = runComposeUiTest {
        setContent { Tarjeta(pedido("PARTIAL", 5000), SeccionDePedido.LISTOS, puede = false) }
        onNodeWithTag("cobrar-p1").assertDoesNotExist()
        onNodeWithTag("entregado-p1").assertIsNotEnabled()
        onNodeWithText("Falta cobrarlo").assertExists()
    }

    @Test fun `a paid order keeps Entregado on and says nothing else`() = runComposeUiTest {
        setContent { Tarjeta(pedido("PAID", 0), SeccionDePedido.EN_PREPARACION) }
        onNodeWithTag("entregado-p1").assertIsEnabled()
        onNodeWithText("Falta cobrarlo").assertDoesNotExist()
    }

    /** Sin red manda el aviso de siempre (el efectivo de «Cobrar» se guarda), y uno por aceptar no habla de cobrar. */
    @Test fun `offline keeps the retry text and an order to accept does not mention charging`() = runComposeUiTest {
        var seccion by mutableStateOf(SeccionDePedido.LISTOS)
        var sinRed by mutableStateOf(true)
        setContent { Tarjeta(pedido("PENDING", 13400), seccion, sinConexion = sinRed) }
        onNodeWithTag("cobrar-p1").assertIsEnabled()
        onNodeWithText("Reintenta cuando vuelva la conexión").assertExists()
        onNodeWithText("Falta cobrarlo").assertDoesNotExist()
        seccion = SeccionDePedido.POR_ACEPTAR
        sinRed = false
        waitForIdle()
        onNodeWithTag("aceptar-p1").assertIsEnabled()
        onNodeWithText("Falta cobrarlo").assertDoesNotExist()
    }
}
