package com.avoqado.pos.inventory.presentation.purchaseorders

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.CorreoAlProveedor
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration

/**
 * hz:e255fb63:D1: quien no ve costos recibe mercancía por cantidades. La orden trae sus importes a propósito: es la copia que la tablet guardó
 * cuando la abrió un gerente, y sin red es la que se enseña.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class ComprasSinCostosTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun orden(status: String) = PurchaseOrder(
        id = "po-1", venueId = "v1", supplierName = "Lácteos del Valle", status = status, createdAt = "2026-12-30T18:00:00Z", createdByName = "Ana",
        updatedAt = "2026-12-30T18:00:00Z", subtotal = 13579, taxAmount = 2173, total = 15752,
        correoAlProveedor = CorreoAlProveedor(puedeMandar = true),
        items = listOf(PurchaseOrderItem(id = "r1", productName = "Leche", orderedQuantity = 10.0, receivedQuantity = 4.0, unitCost = 13.579)),
    )

    private fun viewModel(sinCostos: Boolean, ordenes: List<PurchaseOrder>) = InventoryViewModel(
        repository = mockk<InventoryRepository>(relaxed = true) {
            every { purchaseOrders } returns MutableStateFlow(ordenes)
            every { purchaseOrdersLoadFailed } returns MutableStateFlow(false)
            every { suppliers } returns MutableStateFlow(emptyList())
            every { stockCounts } returns MutableStateFlow(emptyList())
            every { stockItems } returns MutableStateFlow(emptyList())
            every { countableRawMaterials } returns MutableStateFlow(emptyList())
        },
        planManager = mockk(relaxed = true) { every { hasFeature(any()) } returns true },
        scaleSettingsRepository = mockk(relaxed = true),
        stockRefresher = mockk(relaxed = true),
        refreshGateFactory = mockk<RefreshGateFactory> {
            every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        },
        borradores = mockk<BorradorDeConteoStore>(relaxed = true) {
            every { leer() } returns null
            every { cancelacionesPendientes() } returns emptyList()
        },
        connectivityMonitor = mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        },
        inventoryCountSyncCoordinator = null,
        roleManager = mockk<RoleManager>(relaxed = true) {
            every { hasVenuePermission(any(), any()) } returns true
            every { ocultaCostos } returns sinCostos
        },
    )

    private fun pintar(contenido: @Composable () -> Unit) = rule.setContent { AvoqadoTheme { contenido() } }
    private fun sinPesos() = assertEquals(0, rule.onAllNodesWithText("$", substring = true).fetchSemanticsNodes().size)

    @Test fun `la lista va sin importe y sin crear orden`() {
        val vm = viewModel(sinCostos = true, listOf(orden("SENT")))
        pintar { PurchaseOrdersView(vm) }
        rule.onNodeWithText("Lácteos del Valle").assertIsDisplayed()
        rule.onNodeWithContentDescription("Crear orden").assertDoesNotExist()
        sinPesos()
    }

    @Test fun `con la casilla, la lista sigue igual`() {
        val vm = viewModel(sinCostos = false, listOf(orden("SENT")))
        pintar { PurchaseOrdersView(vm) }
        rule.onNodeWithContentDescription("Crear orden").assertIsDisplayed()
        rule.onNodeWithText("$157.52", substring = true).assertIsDisplayed()
    }

    @Test fun `sin ordenes no invita a crear una`() {
        val vm = viewModel(sinCostos = true, emptyList())
        pintar { PurchaseOrdersView(vm) }
        rule.onNodeWithText("Cuando se le pida mercancía a un proveedor, aquí la recibes").assertIsDisplayed()
        rule.onNodeWithText("Crear orden de compra").assertDoesNotExist()
    }

    /** La captura que un gerente dejó abierta no se le pinta a quien entra después. */
    @Test fun `la hoja de nueva orden no se abre`() {
        val vm = viewModel(sinCostos = true, emptyList())
        vm.abrirNuevaOrden()
        pintar { PurchaseOrdersView(vm) }
        rule.onNodeWithText("Nueva orden de compra").assertDoesNotExist()
    }

    @Test fun `el detalle va por cantidades y se puede recibir`() {
        val vm = viewModel(sinCostos = true, emptyList())
        pintar { PurchaseOrderDetailView(orden("SENT"), vm, onBack = {}) }
        rule.onNodeWithText("Leche").assertIsDisplayed()
        rule.onNodeWithText("Recibir mercancía").assertIsDisplayed()
        rule.onNodeWithText("Costo").assertDoesNotExist()
        rule.onNodeWithText("Subtotal").assertDoesNotExist()
        rule.onNodeWithText("Mandar por correo").assertDoesNotExist()
        sinPesos()
    }

    @Test fun `un borrador dice quien lo envia`() {
        val vm = viewModel(sinCostos = true, emptyList())
        pintar { PurchaseOrderDetailView(orden("DRAFT"), vm, onBack = {}) }
        rule.onNodeWithText("La envía quien ve los costos.").assertIsDisplayed()
        rule.onNodeWithText("Enviar orden").assertDoesNotExist()
        sinPesos()
    }

    @Test fun `con la casilla, el detalle sigue igual`() {
        val vm = viewModel(sinCostos = false, emptyList())
        pintar { PurchaseOrderDetailView(orden("DRAFT"), vm, onBack = {}) }
        rule.onNodeWithText("Costo").assertIsDisplayed()
        rule.onNodeWithText("Subtotal").assertIsDisplayed()
        rule.onNodeWithText("Enviar orden").assertIsDisplayed()
    }
}
