package com.avoqado.pos.inventory

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionRepetida
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.purchaseorders.PurchaseOrderDetailView
import com.avoqado.pos.inventory.presentation.purchaseorders.ReceiveStockContenido
import com.avoqado.pos.inventory.presentation.purchaseorders.SI_SON_LAS_MISMAS
import com.avoqado.pos.inventory.presentation.purchaseorders.SI_SON_OTRAS_CAPTURA_DE_NUEVO
import com.avoqado.pos.inventory.presentation.purchaseorders.cantidadTecleada
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration

/**
 * hz:b269897f:D1, Codex r22 #2 y #3 — «¿Son otras?» en la pantalla, tocando los botones de verdad: la hoja de «Recibir mercancía» con su
 * ViewModel real y el SERVIDOR fingido. «Volver» sólo cierra la ventana (la captura sigue y nada viaja); «Sí, llegaron otras» manda lo
 * que la hoja tiene, con lo que se vio en cada renglón y la confirmación. Y si la pregunta llega con la hoja ya cerrada, la ficha dice
 * que la entrega no se registró.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RecepcionBotonesDeLaHojaTest {

    @get:Rule val rule = createComposeRule()

    private val repository = mockk<InventoryRepository>(relaxed = true)

    // Lo que el SERVIDOR sí puede contestar (Codex r23 #4): de 20 de Harina ya entraron 8 hace 3 min (la última entrada, de 8), y Azúcar
    // sin recibir. La hoja propone lo que falta (12 y 10); ENCARGADO teclea otras 8 de Harina, la misma cantidad que acaba de entrar.
    private val orden = PurchaseOrder(
        id = "po-1",
        venueId = "venue-a",
        supplierName = "Proveedor",
        status = "PARTIAL",
        items = listOf(
            PurchaseOrderItem(id = "item-1", productName = "Harina", orderedQuantity = 20.0, receivedQuantity = 8.0),
            PurchaseOrderItem(id = "item-2", productName = "Azúcar", orderedQuantity = 10.0, receivedQuantity = 0.0),
        ),
        createdAt = "2026-12-08",
        createdByName = "",
    )
    private val ochoDeHarina = ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 8, quantityReceivedBefore = 8)
    private val diezDeAzucar = ReceiveItemRequest(purchaseOrderItemId = "item-2", receivedQuantity = 10, quantityReceivedBefore = 0)
    private val pregunta = "Hace 3 min ya se registraron 8 de Harina, por Ana."

    private fun viewModel(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.purchaseOrders } returns MutableStateFlow(listOf(orden))
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.venueIdActual() } returns "venue-a"
        // Como el SERVIDOR (Codex r24 #3): sólo pregunta si el envío trae otras 8 de Harina, lo mismo que entró hace 3 min. Un envío
        // sin ese renglón entra sin pregunta.
        coEvery { repository.receivePurchaseOrder("po-1", any(), false) } returns Result.success(Unit)
        coEvery {
            repository.receivePurchaseOrder("po-1", match { envio -> envio.any { it.purchaseOrderItemId == "item-1" && it.receivedQuantity == 8 } }, false)
        } returns Result.failure(RecepcionRepetida(pregunta))
        coEvery { repository.receivePurchaseOrder("po-1", any(), true) } returns Result.success(Unit)
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
            refreshGateFactory = factory,
            borradores = mockk<BorradorDeConteoStore>(relaxed = true) {
                every { leer() } returns null
                every { cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor>().also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
            },
            inventoryCountSyncCoordinator = null,
        )
    }

    private fun teclear(renglon: Int, cantidad: String) {
        rule.onAllNodes(hasSetTextAction())[renglon].performTextReplacement(cantidad)
        rule.waitForIdle()
    }

    private fun confirmar() {
        rule.onNodeWithText("Confirmar recepcion").performClick()
        rule.waitForIdle()
    }

    @Test
    fun volverSoloCierraLaVentanaYElEncargadoQuitaLoRepetidoEnLaHoja() {
        val vm = viewModel()
        var cerrada = false
        rule.setContent { ReceiveStockContenido(order = orden, viewModel = vm, onDismiss = { cerrada = true }) }

        teclear(0, "8")
        confirmar()
        rule.onNodeWithText("¿Son otras?").assertExists()
        rule.onNodeWithText(pregunta, substring = true).assertTextContains(SI_SON_LAS_MISMAS, substring = true)

        rule.onNodeWithText("Volver").performClick()
        rule.waitForIdle()

        // La ventana se fue, la hoja sigue abierta con lo capturado y nada más viajó.
        rule.onNodeWithText("¿Son otras?").assertDoesNotExist()
        assertFalse(cerrada)
        assertNull(vm.recepcionRepetida.value)
        coVerify(exactly = 1) { repository.receivePurchaseOrder(any(), any(), any()) }
        coVerify(exactly = 1) { repository.receivePurchaseOrder("po-1", listOf(ochoDeHarina, diezDeAzucar), false) }

        // «Volver» no tocó la captura: la Harina sigue en 8 y el Azúcar en 10 (si la ventana las borrara, aquí truena).
        rule.onAllNodes(hasSetTextAction())[0].assertTextContains("8")
        rule.onAllNodes(hasSetTextAction())[1].assertTextContains("10")

        // ENCARGADO pone la Harina en 0 y confirma: viaja sólo el Azúcar, sin confirmación, y entra sin otra pregunta.
        teclear(0, "0")
        confirmar()
        coVerify(exactly = 1) { repository.receivePurchaseOrder("po-1", listOf(diezDeAzucar), false) }
        coVerify(exactly = 2) { repository.receivePurchaseOrder(any(), any(), any()) }
        rule.onNodeWithText("¿Son otras?").assertDoesNotExist()
        assertTrue(cerrada)
    }

    @Test
    fun siLlegaronOtrasMandaLoQueLaHojaTieneConLoQueSeVioYLaConfirmacion() {
        val vm = viewModel()
        var cerrada = false
        rule.setContent { ReceiveStockContenido(order = orden, viewModel = vm, onDismiss = { cerrada = true }) }

        // Lo que ENCARGADO tecleó antes de confirmar: 3 de Azúcar.
        teclear(0, "8")
        teclear(1, "3")
        confirmar()
        coVerify(exactly = 1) {
            repository.receivePurchaseOrder("po-1", listOf(ochoDeHarina, diezDeAzucar.copy(receivedQuantity = 3)), false)
        }

        // Candado contra «mandar una copia del primer envío» (Codex r25 #2): con la ventana abierta un dedo no alcanza la hoja, pero
        // la prueba sí le cambia el Azúcar a 1. El botón tiene que mandar lo que la hoja tiene AL TOCARLO, no lo que viajó antes.
        teclear(1, "1")
        rule.onNodeWithText("Sí, llegaron otras").performClick()
        rule.waitForIdle()

        coVerify(exactly = 1) {
            repository.receivePurchaseOrder("po-1", listOf(ochoDeHarina, diezDeAzucar.copy(receivedQuantity = 1)), true)
        }
        coVerify(exactly = 0) { repository.receivePurchaseOrder("po-1", listOf(ochoDeHarina, diezDeAzucar.copy(receivedQuantity = 3)), true) }
        rule.onNodeWithText("¿Son otras?").assertDoesNotExist()
        assertTrue(cerrada)
    }

    @Test
    fun siLaRespuestaLlegaConLaHojaYaCerradaLaFichaDiceQueLaEntregaNoSeRegistro() {
        val respuesta = CompletableDeferred<Result<Unit>>()
        val vm = viewModel()
        coEvery { repository.receivePurchaseOrder("po-1", any(), false) } coAnswers { respuesta.await() }
        vm.selectPurchaseOrder(orden)
        // La hoja mandó y ENCARGADO la cerró con Atrás: en pantalla queda la ficha, con el envío todavía en camino.
        vm.receivePurchaseOrder("po-1", listOf(ochoDeHarina))
        rule.setContent { PurchaseOrderDetailView(order = orden, viewModel = vm, onBack = {}) }
        rule.waitForIdle()
        assertTrue(vm.recibiendo.value)
        rule.onNodeWithText("No se registró la entrega").assertDoesNotExist()

        // Llega «¿Son otras?» sin hoja que la pregunte.
        respuesta.complete(Result.failure(RecepcionRepetida(pregunta)))
        rule.waitForIdle()

        rule.onNodeWithText("No se registró la entrega").assertExists()
        rule.onNodeWithText(pregunta, substring = true).assertTextContains(SI_SON_OTRAS_CAPTURA_DE_NUEVO, substring = true)

        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("No se registró la entrega").assertDoesNotExist()
        assertNull(vm.recepcionRepetida.value)
    }

    // hz:b269897f:D12 (visto en aparato): al borrar el campo volvía a «0» con el cursor delante, y teclear «2» daba «20» o el máximo.
    @Test
    fun borrarElCampoYTeclearDosDejaDos() {
        val vm = viewModel()
        rule.setContent { ReceiveStockContenido(order = orden, viewModel = vm, onDismiss = {}) }

        val harina = rule.onAllNodes(hasSetTextAction())[0]
        harina.performTextClearance()
        rule.waitForIdle()
        harina.performTextInput("2")
        rule.waitForIdle()
        harina.assertTextEquals("2")

        // Con el campo de Harina vacío viaja sólo el Azúcar: vacío cuenta como 0.
        harina.performTextClearance()
        confirmar()
        coVerify(exactly = 1) { repository.receivePurchaseOrder("po-1", listOf(diezDeAzucar), false) }
    }

    @Test
    fun loTecleadoSonSoloDigitosConTopeEnLoQueFalta() {
        assertEquals("", cantidadTecleada("", 12))
        assertEquals("2", cantidadTecleada("2", 12))
        assertEquals("2", cantidadTecleada("02", 12))
        assertEquals("12", cantidadTecleada("20", 12))
        assertEquals("3", cantidadTecleada("3,", 12))
        assertEquals("12", cantidadTecleada("99999999999999", 12))
    }
}
