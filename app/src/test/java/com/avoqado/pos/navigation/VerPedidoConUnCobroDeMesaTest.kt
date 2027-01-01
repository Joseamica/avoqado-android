package com.avoqado.pos.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.presentation.BannerDePedidoEnLinea
import com.avoqado.pos.payment.domain.PaymentOverlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * hz:d4b40380:D3: «Ver» de un pedido en línea con el cobro de una mesa a la vista, y girar la tablet mientras espera.
 * La franja, la puerta y la navegación son las de la app; la mesa, una de mentiras.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = android.app.Application::class)
class VerPedidoConUnCobroDeMesaTest {

    /** El cobro vive en el ViewModel de la mesa (D61): sobrevive al giro. */
    class Mesa : ViewModel() {
        var cobrando by mutableStateOf(false)
    }

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val alcance = CoroutineScope(SupervisorJob())
    private val vigilante = VigilanteDePedidosEnLinea(
        consultar = { _, _ -> Result.failure(IOException("sin red")) },
        puedeLeer = { true }, tienePlan = { true }, sonar = {}, scope = alcance, venueActual = { "v1" }, seVe = { true },
    )
    private lateinit var nav: NavHostController
    private lateinit var mesa: Mesa

    @After fun soltar() {
        alcance.cancel()
        PaymentOverlayState.setPaying(false)
    }

    private fun pintar() {
        rule.runOnUiThread {
            rule.activity.setContent {
                nav = rememberNavController()
                val solicitada by vigilante.bandejaSolicitada.collectAsState()
                val cobrando by PaymentOverlayState.isPaying.collectAsState()
                val entrada by nav.currentBackStackEntryAsState()
                val rutaConocida = entrada != null
                // Como en `AvoqadoNavGraph`: sin `rutaConocida`, girar con un «Ver» en espera tronaba («You must call setGraph()…»).
                LaunchedEffect(solicitada, cobrando, rutaConocida) { if (solicitada && rutaConocida) nav.irAPestana("more", aSuRaiz = true) }
                AvoqadoTheme {
                    Scaffold(topBar = { BannerDePedidoEnLinea(vigilante) }) { margen ->
                        NavHostDelPos(navController = nav, startDestination = "mesas", modifier = Modifier.padding(margen)) {
                            pestana(nav, "mesas") { Text("Plano") }
                            composable("table-order") {
                                mesa = viewModel()
                                if (mesa.cobrando) {
                                    DisposableEffect(Unit) {
                                        PaymentOverlayState.setPaying(true)
                                        onDispose { PaymentOverlayState.setPaying(false) }
                                    }
                                    Text("Cobro de la mesa 5")
                                }
                            }
                            pestana(nav, "more") {
                                LaunchedEffect(Unit) { vigilante.bandejaAtendida() }
                                Text("Bandeja")
                            }
                            composable("waitlist") { Text("Lista de espera") }
                            composable("reservations/create") { Text("Crear cita") }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun cobrarLaMesaConUnPedidoNuevo() {
        pintar()
        rule.runOnUiThread { nav.navigate("table-order") }
        rule.waitForIdle()
        rule.runOnIdle { mesa.cobrando = true }
        @Suppress("UNCHECKED_CAST")
        (VigilanteDePedidosEnLinea::class.java.getDeclaredField("_pendientes").apply { isAccessible = true }
            .get(vigilante) as MutableStateFlow<List<OnlineOrder>>).value = listOf(
            OnlineOrder(
                orderId = "o12", onlineOrderId = "w12", orderNumber = "12", status = OnlineOrderStatus.PENDING_ACCEPTANCE,
                paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING", customerName = null, customerPhone = null, note = null,
                createdAt = Instant.parse("2026-10-22T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
                totalCents = 10000, remainingCents = 10000, needsPrint = false, items = emptyList(),
            ),
        )
        rule.waitForIdle()
    }

    private fun sigueElCobroYLaFranjaLoDice() {
        assertEquals("table-order", rule.runOnIdle { nav.currentDestination?.route })
        rule.onNodeWithText("Cobro de la mesa 5").assertExists()
        rule.onNodeWithText("Nuevo pedido en línea #12 · Se abre al terminar el cobro").assertExists()
        rule.onNodeWithText("Ver").assertDoesNotExist()
    }

    @Test
    fun `P1 Ver con el cobro de una mesa a la vista espera, lo dice, y la bandeja se abre al terminar`() {
        cobrarLaMesaConUnPedidoNuevo()
        rule.onNodeWithText("Ver").performClick()
        sigueElCobroYLaFranjaLoDice()

        rule.runOnIdle { mesa.cobrando = false }

        rule.onNodeWithText("Bandeja").assertExists()
        rule.onNodeWithText("Nuevo pedido en línea #12").assertExists()
        rule.onNodeWithText("Ver").assertExists()
        assertFalse(vigilante.bandejaSolicitada.value)
    }

    @Test
    fun `P1 girar la tablet con un Ver en espera no saca del cobro`() {
        cobrarLaMesaConUnPedidoNuevo()
        rule.onNodeWithText("Ver").performClick()

        rule.activityRule.scenario.recreate()
        pintar()
        sigueElCobroYLaFranjaLoDice()

        rule.runOnIdle { mesa.cobrando = false }
        rule.onNodeWithText("Bandeja").assertExists()
    }

    @Test
    fun `sin un cobro a la vista Ver abre la bandeja como siempre`() {
        cobrarLaMesaConUnPedidoNuevo()
        rule.runOnIdle { mesa.cobrando = false }

        rule.onNodeWithText("Ver").performClick()

        rule.onNodeWithText("Bandeja").assertExists()
    }

    /** Antes de cobrar, la mesera dejó esa pantalla abierta en «Más» y volvió a su mesa por la barra. */
    private fun cobrarConOtraPantallaEnMas(ruta: String, titulo: String) {
        cobrarLaMesaConUnPedidoNuevo()
        rule.runOnIdle { mesa.cobrando = false }
        rule.waitForIdle() // hasta que el cobro se va, la puerta no deja cambiar de pestaña
        rule.runOnUiThread { nav.irAPestana("more"); nav.navigate(ruta) }
        rule.onNodeWithText(titulo).assertExists()
        rule.runOnUiThread { nav.irAPestana("mesas") }
        rule.waitForIdle()
        rule.runOnUiThread { nav.navigate("table-order") }
        rule.waitForIdle()
        rule.runOnIdle { mesa.cobrando = true }

        rule.onNodeWithText("Ver").performClick()
        sigueElCobroYLaFranjaLoDice()
        rule.runOnIdle { mesa.cobrando = false }
        rule.waitForIdle()
    }

    @Test
    fun `P1 la bandeja se abre aunque en Mas hubiera quedado Lista de espera encima`() {
        cobrarConOtraPantallaEnMas("waitlist", "Lista de espera")

        rule.onNodeWithText("Bandeja").assertExists()
        assertFalse(vigilante.bandejaSolicitada.value)
    }

    @Test
    fun `P1 una cita a medio capturar no se cierra, y la bandeja se abre al terminarla`() {
        cobrarConOtraPantallaEnMas("reservations/create", "Crear cita")
        rule.onNodeWithText("Crear cita").assertExists()

        rule.runOnUiThread { nav.popBackStack() }

        rule.onNodeWithText("Bandeja").assertExists()
        assertFalse(vigilante.bandejaSolicitada.value)
    }

    /** Lo que esta prueba pinta con piezas de mentiras, tal como está en la app. */
    @Test
    fun `la app usa las mismas guardas que estas pruebas`() {
        fun fuente(ruta: String) = File("src/main/java/com/avoqado/pos/$ruta").readText()
        val grafo = fuente("navigation/AvoqadoNavGraph.kt")
        assertTrue("bandejaSolicitada && rutaConocida && pestanaDeLaRuta != MainTab.MORE) navigateToTab(MainTab.MORE, aSuRaiz = true)" in grafo)
        assertTrue("navController.irAPestana(tab.route, aSuRaiz)" in grafo)
        assertTrue("salesNotices.opensPendingSales && !isPaying" in grafo)
        // Otra ventana de cobro encima apagaría la señal al cerrarse, con el cobro de la mesa todavía a la vista.
        assertTrue("cuentaConSaldoDeArranque != null || isPaying || cobrandoEnCobrar)" in grafo)
        // Desde que toca «Pagar» hasta que cierra el último aviso del cobro.
        assertTrue("if (preparandoPago || showPayment || showSplitImporte || previousChargeNotice != null) DisposableEffect(Unit) {"
            in fuente("tables/presentation/TableOrderScreen.kt"))
    }
}
