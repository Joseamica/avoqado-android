package com.avoqado.pos.escritorio

import android.content.Context
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.auth.presentation.AppState
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.navigation.AvoqadoNavGraph
import com.avoqado.pos.navigation.MainTab
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * hz:d4b40380:D3, con la app entera: la mesera cobra la mesa 5, llega un pedido en línea y toca «Ver». Antes la app se iba a «Más» con la mesa
 * todavía «cobrando», y al entrar a «Cobrar» la venta a medias que había ahí se vaciaba y salía «Cuenta Mesa 5».
 */
@OptIn(ExperimentalTestApi::class)
class VerPedidoEnCobroDeMesaEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS ver pedido en cobro de mesa")
    private lateinit var app: AppState

    @AfterTest fun soltar() {
        PaymentOverlayState.setPaying(false)
        banco.soltar()
    }

    private inline fun <reified T : Any> pieza(): T = Escritorio.inyector.getInstance(T::class.java)
    private val sesion: TableSession get() = pieza()
    private val vigilante: VigilanteDePedidosEnLinea get() = pieza()

    private fun ComposeUiTest.hay(que: SemanticsMatcher) = onAllNodes(que).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.tocar(que: SemanticsMatcher) { onAllNodes(que).onFirst().performClick(); cuadros() }

    /** El reloj va a mano: el plano y la bandeja traen esperas sin fin (`AvisoDeComandaEnElPlanoRealTest`). */
    private fun ComposeUiTest.cuadros() { mainClock.advanceTimeBy(500); waitForIdle() }

    private fun ComposeUiTest.hasta(que: String, listo: () -> Boolean) {
        for (i in 1..800) { cuadros(); if (listo()) return; Thread.sleep(50) }
        fail("no llegó: $que")
    }

    /** El ViewModel de una pantalla de la navegación, el más nuevo. */
    private inline fun <reified T : ViewModel> modelo(): T? {
        val raiz = RaizDeEscritorio.viewModelStore
        val navegacion = raiz.keys().mapNotNull { raiz[it] }.firstOrNull { it.javaClass.simpleName == "NavControllerViewModel" } ?: return null
        @Suppress("UNCHECKED_CAST")
        val pilas = navegacion.javaClass.getDeclaredField("viewModelStores").apply { isAccessible = true }.get(navegacion) as Map<String, ViewModelStore>
        return pilas.values.flatMap { pila -> pila.keys().mapNotNull { pila[it] } }.filterIsInstance<T>().lastOrNull()
    }

    private fun <T> sembrar(dueno: Any, campo: String, valor: T) {
        @Suppress("UNCHECKED_CAST")
        val flujo = dueno.javaClass.getDeclaredField(campo).apply { isAccessible = true }.get(dueno) as MutableStateFlow<T>
        flujo.value = valor
    }

    private fun sembrarLaMesa() = sembrar(
        pieza<TableServiceRepository>(), "_tables",
        listOf(DiningTable("t5", "5", positionX = 0.3f, positionY = 0.3f, status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o5", "A5", total = 450.0)))),
    )

    private fun llegaUnPedido() = sembrar(
        vigilante, "_pendientes",
        listOf(
            OnlineOrder(
                orderId = "o12", onlineOrderId = "w12", orderNumber = "12", status = OnlineOrderStatus.PENDING_ACCEPTANCE,
                paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING", customerName = null, customerPhone = null, note = null,
                createdAt = Instant.parse("2026-10-22T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
                totalCents = 20000, remainingCents = 20000, needsPrint = false, items = emptyList(),
            ),
        ),
    )

    private val barra = hasContentDescription(MainTab.NOTIFICATIONS.label)
    private val pestanaCobrar = hasContentDescription("Cobrar")
    private val laVenta = hasText("Cobrar \$100.00")
    private val laMesaEnCobrar = hasText("Cuenta Mesa 5")
    private val bandeja = hasTestTag("cerrar-pedidos")

    /** Una venta de $100 sin cobrar en «Cobrar», y la cuenta de la mesa 5 abierta en «Mesas». */
    private fun ComposeUiTest.ventaAMediasYMesaAbierta(): TableOrderViewModel {
        mainClock.autoAdvance = false
        banco.preparar()
        val almacen = pieza<SecureStorage>()
        assertTrue(almacen.saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "CASHIER", "a", "r"))
        assertTrue(almacen.guardarPermisosDeLaSesionSi(almacen.generacion, "venue-a",
            listOf("orders:read", "orders:create", "orders:update", "payments:create", "payments:read", "tables:read", "tables:update")))
        Escritorio.contexto.getSharedPreferences("avoqado_pos_mode", Context.MODE_PRIVATE).edit().putString("posMode_venue-a", PosMode.RESTAURANT.key).commit()
        pieza<PosModeManager>().reloadForCurrentVenue()
        setContent {
            AppEscritorio { ventana ->
                val estado: AppState = hiltViewModel()
                SideEffect { app = estado }
                AvoqadoNavGraph(windowSizeClass = ventana, appState = estado)
            }
        }
        hasta("la barra") { hay(barra) && hay(pestanaCobrar) && hay(hasContentDescription("Mesas")) }
        hasta("el refresco del arranque") { app.consultaDelPapel.value.sesion > 0 } // sin servidor; después ya nada rehace la pantalla
        tocar(pestanaCobrar)
        hasta("el carrito") { modelo<CartViewModel>() != null }
        runOnIdle { modelo<CartViewModel>()!!.addCustomAmount("Refrescos", 10_000) }
        hasta("la venta de \$100") { hay(laVenta) }
        tocar(hasContentDescription("Mesas"))
        val mesa5 = hasContentDescription("Mesa 5", substring = true)
        hasta("la mesa 5") { runOnIdle { sembrarLaMesa() }; cuadros(); hay(mesa5) }
        tocar(mesa5)
        hasta("la cuenta de la mesa 5") { modelo<TableOrderViewModel>() != null && sesion.current()?.orderId == "o5" }
        return modelo<TableOrderViewModel>()!!
    }

    /** Lo que deja `preparePagar` (aquí no hay servidor que conteste el saldo): la mesa «cobrando» y su pantalla de cobro abierta. */
    private fun ComposeUiTest.abrirElCobro(mesa: TableOrderViewModel) {
        runOnIdle {
            sesion.start(sesion.current()!!.copy(mode = TableSession.Mode.PAYING, totalCents = 45_000))
            mesa.cobroDeLaMesa.semillaCents = 45_000
            mesa.cobroDeLaMesa.abrir()
        }
        hasta("el cobro") { PaymentOverlayState.isPaying.value }
        cuadros()
        assertFalse(hay(barra), "la barra se esconde durante el cobro")
    }

    private fun ComposeUiTest.verElPedido() {
        hasta("la franja del pedido") { runOnIdle { llegaUnPedido() }; cuadros(); hay(hasText("Nuevo pedido en línea #12")) && hay(hasText("Ver")) }
        tocar(hasText("Ver"))
        repeat(4) { cuadros() }
    }

    private fun ComposeUiTest.laVentaSigueEnCobrar() {
        hasta("la barra de vuelta") { hay(barra) }
        tocar(pestanaCobrar)
        repeat(4) { cuadros() }
        assertFalse(hay(laMesaEnCobrar), "«Cobrar» se quedó con la cuenta de la mesa")
        assertTrue(hay(laVenta), "la venta a medias de «Cobrar» se borró")
        assertEquals(TableSession.Mode.ORDERING, sesion.current()?.mode, "la mesa se quedó «cobrando»")
    }

    /** El recorrido del hallazgo tal cual. */
    @Test fun `P1 Ver un pedido a medio cobro de una mesa no borra la venta de Cobrar`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val mesa = ventaAMediasYMesaAbierta()
        abrirElCobro(mesa)
        verElPedido()
        if (!hay(barra)) runOnIdle { mesa.cerrarCobroDeMesa() } // la ✕ del cobro; si «Ver» ya la sacó, no hay cobro que cerrar
        laVentaSigueEnCobrar()
    }

    @Test fun `P1 la bandeja espera a que termine el cobro, tambien al pasar a Dividir importe, y se abre sola`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val mesa = ventaAMediasYMesaAbierta()
        abrirElCobro(mesa)
        verElPedido()
        assertTrue(hay(hasText("Nuevo pedido en línea #12 · Se abre al terminar el cobro")))
        assertFalse(hay(hasText("Ver")))
        assertTrue(PaymentOverlayState.isPaying.value)
        assertFalse(hay(bandeja))

        runOnIdle { mesa.cobroDeLaMesa.abierto = false; mesa.cobroDeLaMesa.dividiendo = true }
        repeat(4) { cuadros() }
        assertTrue(PaymentOverlayState.isPaying.value, "«Dividir importe» también es el cobro")
        assertFalse(hay(bandeja), "la bandeja se abrió al pasar a «Dividir importe»")

        runOnIdle { mesa.cerrarCobroDeMesa() }
        hasta("la bandeja") { hay(bandeja) }
        assertFalse(vigilante.bandejaSolicitada.value)
        assertTrue(hay(barra))
    }

    /** La pantalla de una mesa no es pestaña: la barra marca la última a la que se fue, y «Ver» no llegó a irse. */
    @Test fun `la barra no marca una pestana a la que el cobro no dejo ir`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val mesa = ventaAMediasYMesaAbierta()
        abrirElCobro(mesa)
        verElPedido()
        runOnIdle { vigilante.bandejaAtendida(); mesa.cerrarCobroDeMesa() }
        hasta("la barra de vuelta") { hay(barra) }
        onAllNodes(hasContentDescription("Mesas")).onFirst().assertIsSelected()
    }

    @Test fun `sin tocar Ver el cobro de una mesa abre y cierra como siempre`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val mesa = ventaAMediasYMesaAbierta()
        abrirElCobro(mesa)
        runOnIdle { mesa.cerrarCobroDeMesa() }
        hasta("la barra de vuelta") { hay(barra) }
        assertFalse(PaymentOverlayState.isPaying.value)
        assertFalse(hay(bandeja))
        assertEquals("o5", sesion.current()?.orderId)
        laVentaSigueEnCobrar()
    }
}
