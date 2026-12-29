package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.domain.AvisoDeCocina
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.ImpresionReparto
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.kds.domain.Repartidor
import com.avoqado.pos.kds.presentation.BarraDeAviso
import com.avoqado.pos.kds.presentation.DialogoCancelarPedido
import com.avoqado.pos.kds.presentation.DialogoNoTengo
import com.avoqado.pos.kds.presentation.DialogoRepartidor
import com.avoqado.pos.kds.presentation.KDSOrderCard
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pedido de reparto en la pantalla de cocina (la misma en WINDOWS y ANDROID): «Repartidor» y «No tengo este producto». */
@OptIn(ExperimentalTestApi::class)
class PedidoDeRepartoEnLaEscenaTest {
    private val folder = Files.createTempDirectory("pedido-de-reparto")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }
    @Composable private fun theme(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1024.dp, 768.dp, 1f),
            LocalEsEscritorio provides true, LocalView provides View(context)) { AvoqadoTheme(content = content) }
    }

    private val papas = KDSOrderItem(id = "papas", productName = "Papas", quantity = 2, canReportOutOfStock = true)
    private fun pedido(vararg items: KDSOrderItem, proveedor: String? = "UBER_EATS") = KDSOrder(id = "ticket", orderNumber = "8",
        orderType = "A domicilio", items = items.toList(), createdAt = System.currentTimeMillis(), status = KDSOrderStatus.NEW,
        impresionReparto = proveedor?.let { ImpresionReparto(it) })

    @Test fun `un pedido de Uber ofrece las dos cosas y dice que renglon se toco`() = runComposeUiTest {
        val tocados = mutableListOf<Pair<String, Int?>>()
        var preguntas = 0
        val enDuda = KDSOrderItem(id = "agua", productName = "Agua", quantity = 1, lineActionState = "UNCERTAIN", lineActionAttempts = 2, canRetryAt = 0)
        val noAceptado = KDSOrderItem(id = "flan", productName = "Flan", quantity = 1, lineActionState = "REJECTED")
        setContent { theme { Box(Modifier.width(320.dp)) {
            KDSOrderCard(pedido(papas, enDuda, noAceptado), elapsedText = "00:30", isLargeFont = false, etiqueta = null, onListo = {},
                onRepartidor = { preguntas++ }, onNoTengo = { item, intento -> tocados += item.id to intento })
        } } }
        onNodeWithTag("kds-repartidor-ticket").assertIsDisplayed().performClick()
        onNodeWithTag("kds-no-tengo-papas").assertIsDisplayed().performClick()
        onNodeWithText("Uber Eats no confirmó").assertIsDisplayed()
        onNodeWithTag("kds-reintentar-agua").performClick()
        onNodeWithText("Uber Eats no aceptó quitarlo").assertIsDisplayed()
        onNodeWithTag("kds-no-tengo-flan").assertDoesNotExist()
        onNodeWithTag("kds-listo-ticket").assertIsDisplayed()
        assertEquals(1, preguntas)
        assertEquals(listOf<Pair<String, Int?>>("papas" to null, "agua" to 2), tocados)
    }

    @Test fun `mientras avisa lo dice y ya no se puede tocar`() = runComposeUiTest {
        setContent { theme { Box(Modifier.width(320.dp)) {
            KDSOrderCard(pedido(papas), elapsedText = "00:30", isLargeFont = false, etiqueta = null, onListo = {}, avisando = setOf("papas"))
        } } }
        onNodeWithText("Avisándole a Uber Eats…").assertIsDisplayed()
        onNodeWithTag("kds-no-tengo-papas").assertDoesNotExist()
    }

    @Test fun `una venta normal se ve igual que siempre`() = runComposeUiTest {
        setContent { theme { Box(Modifier.width(320.dp)) {
            KDSOrderCard(pedido(papas.copy(canReportOutOfStock = false), proveedor = null), elapsedText = "00:30", isLargeFont = false, etiqueta = null, onListo = {})
        } } }
        onNodeWithTag("kds-repartidor-ticket").assertDoesNotExist()
        onNodeWithTag("kds-no-tengo-papas").assertDoesNotExist()
        onNodeWithText("2x Papas").assertIsDisplayed()
    }

    @Test fun `el dialogo dice que se van los dos, y sin conexion no deja`() = runComposeUiTest {
        setContent { theme { DialogoNoTengo(pedido(papas), papas, esReintento = false, sinConexion = true, onConfirmar = {}, onDismiss = {}) } }
        onNodeWithText("quitará los 2 del pedido", substring = true).assertIsDisplayed()
        onNodeWithText("Sin conexión: Uber Eats tiene que enterarse ahora", substring = true).assertIsDisplayed()
        onNodeWithTag("kds-no-tengo-confirmar").assertIsNotEnabled()
    }

    @Test fun `el repartidor ensena solo los datos que hay`() = runComposeUiTest {
        setContent { theme { DialogoRepartidor(pedido(papas), EstadoRepartidor.Asignado(Repartidor(nombre = "Juan", telefono = "55 0000 0000", pin = "123 45")), {}, {}) } }
        onNodeWithText("Juan").assertIsDisplayed()
        onNodeWithText("123 45").assertIsDisplayed()
        onNodeWithText("Placas").assertDoesNotExist()
        onNodeWithTag("kds-repartidor-preguntar").assertIsDisplayed()
    }

    @Test fun `la comanda dice de quien es y ofrece cancelar, y mientras cancela no se toca nada`() = runComposeUiTest {
        val uber = pedido(papas.copy(canReportOutOfStock = false)).copy(customerName = "Ana", customerContact = "+52 55 0000 0000 · PIN 123", canCancelDelivery = true)
        var pedidas = 0
        val avisando = mutableStateOf(emptySet<String>())
        setContent { theme { Box(Modifier.width(320.dp)) {
            KDSOrderCard(uber, elapsedText = "00:30", isLargeFont = false, etiqueta = null, onListo = {}, avisando = avisando.value, onCancelar = { pedidas++ })
        } } }
        onNodeWithText("Ana", substring = true).assertIsDisplayed()
        onNodeWithText("PIN 123", substring = true).assertIsDisplayed()
        onNodeWithTag("kds-cancelar-ticket").assertIsDisplayed().performClick()
        assertEquals(1, pedidas)
        avisando.value = setOf("ticket")
        onNodeWithText("Cancelando…").assertIsDisplayed()
        onNodeWithTag("kds-cancelar-ticket").assertIsNotEnabled()
        onNodeWithTag("kds-listo-ticket").assertIsNotEnabled()
    }

    @Test fun `cancelar pide el motivo antes de dejar confirmar`() = runComposeUiTest {
        val motivos = mutableListOf<String>()
        setContent { theme { DialogoCancelarPedido(pedido(papas), sinConexion = false, onConfirmar = { motivos += it }, onDismiss = {}) } }
        onNodeWithText("¿Cancelar el pedido #8?").assertIsDisplayed()
        onNodeWithTag("kds-cancelar-confirmar").assertIsNotEnabled()
        onNodeWithTag("kds-motivo-STORE_CLOSED").performClick()
        onNodeWithTag("kds-cancelar-confirmar").performClick()
        assertEquals(listOf("STORE_CLOSED"), motivos)
    }

    @Test fun `cancelar sin conexion no deja y lo dice`() = runComposeUiTest {
        setContent { theme { DialogoCancelarPedido(pedido(papas), sinConexion = true, onConfirmar = {}, onDismiss = {}) } }
        onNodeWithTag("kds-motivo-OTHER").performClick()
        onNodeWithTag("kds-cancelar-confirmar").assertIsNotEnabled()
        onNodeWithText("Sin conexión: Uber Eats tiene que enterarse ahora", substring = true).assertIsDisplayed()
    }

    @Test fun `los avisos de la barra se leen de uno en uno, y un doble toque no se lleva el siguiente`() = runComposeUiTest {
        val avisos = mutableStateOf(listOf(AvisoDeCocina("#8. El plazo venció.", esError = true), AvisoDeCocina("#9. Revisa el tablero.", esError = false)))
        setContent { theme { avisos.value.firstOrNull()?.let { BarraDeAviso(it, detras = avisos.value.size - 1, onCerrar = { avisos.value -= it }) } } }
        onNodeWithText("#8. El plazo venció.").assertIsDisplayed()
        onNodeWithText("Hay 1 aviso más").assertIsDisplayed()
        onNodeWithText("#9. Revisa el tablero.").assertDoesNotExist()
        mainClock.advanceTimeBy(600)
        mainClock.autoAdvance = false
        repeat(2) { onNodeWithText("Entendido").performClick(); mainClock.advanceTimeBy(100) }
        onNodeWithText("#9. Revisa el tablero.").assertIsDisplayed()
        onNodeWithText("Hay 1 aviso más").assertDoesNotExist()
        mainClock.advanceTimeBy(600); onNodeWithText("Entendido").performClick(); mainClock.advanceTimeBy(100)
        assertEquals(emptyList(), avisos.value)
    }
}
