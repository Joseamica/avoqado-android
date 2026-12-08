package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.NO_SUPIMOS_SIN_RECARGA
import com.avoqado.pos.inventory.data.NO_SUPIMOS_SI_SE_GUARDO
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionYaResuelta
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:b269897f:D1, Codex r15 #2 y #6 — tras «No supimos si se guardó» (o «La orden cambió») con la orden releída, la ficha se queda en
 * ELLA, al día, y el aviso queda puesto para la ventana de la ficha. Antes la pantalla volvía a la lista y el aviso salía como snackbar:
 * podía llegar con la orden ya reabierta, o el buscador de Compras podía esconderla.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecepcionEnLaFichaTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository = mockk<InventoryRepository>(relaxed = true)

    private fun orden(recibido: Int) = PurchaseOrder(
        id = "po-1",
        venueId = "venue-a",
        supplierName = "Proveedor",
        status = if (recibido > 0) "PARTIAL" else "SENT",
        items = listOf(PurchaseOrderItem(id = "item-1", orderedQuantity = 10, receivedQuantity = recibido)),
        createdAt = "2026-12-08",
        createdByName = "",
    )

    private val lista = MutableStateFlow(listOf(orden(0)))
    private val dos = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2, quantityReceivedBefore = 0))

    private fun viewModel(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.purchaseOrders } returns lista
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.venueIdActual() } returns "venue-a"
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

    @Test
    fun `r15 con la orden releida la ficha se queda en ella al dia, la hoja se cierra y el aviso queda puesto`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(orden(0))
        coEvery { repository.receivePurchaseOrder("po-1", dos) } coAnswers {
            lista.value = listOf(orden(2)) // la relectura trae las 2 que sí entraron
            Result.failure(RecepcionYaResuelta(NO_SUPIMOS_SI_SE_GUARDO, releida = true))
        }
        var hojaCerrada = false

        vm.receivePurchaseOrder("po-1", dos, onResuelta = { hojaCerrada = true })

        assertEquals(2, vm.selectedPurchaseOrder.value!!.items.single().receivedQuantity)
        assertTrue(hojaCerrada)
        assertEquals(NO_SUPIMOS_SI_SE_GUARDO, vm.errorMessage.value)
    }

    @Test
    fun `r15 sin poder releerla sale a la lista con el aviso de actualizarla`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(orden(0))
        vm.updatePOSearch("otro proveedor")
        coEvery { repository.receivePurchaseOrder("po-1", dos) } returns
            Result.failure(RecepcionYaResuelta(NO_SUPIMOS_SIN_RECARGA, releida = false))

        vm.receivePurchaseOrder("po-1", dos)

        assertNull(vm.selectedPurchaseOrder.value)
        assertEquals(NO_SUPIMOS_SIN_RECARGA, vm.errorMessage.value)
        assertEquals("", vm.poSearchQuery.value)
    }
}
