package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionRechazada
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:b269897f:D1, codex r5 #3 — tras «La orden cambió», la hoja «Recibir mercancía» sólo propone con una orden leída DESPUÉS
 * del 409. Si esa lectura falló, se vuelve a leer al abrir la hoja; si tampoco se puede, la hoja lo dice y no propone nada.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AbrirRecepcionTrasElCambioTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val repository: InventoryRepository = mockk(relaxed = true)

    private val vieja = PurchaseOrder(
        id = "po-1",
        venueId = "venue-1",
        supplierName = "Proveedor",
        status = "PARTIAL",
        items = listOf(PurchaseOrderItem(id = "a", productName = "A", orderedQuantity = 4, receivedQuantity = 0)),
        createdAt = "2026-12-07",
        createdByName = "",
    )
    private val fresca = vieja.copy(items = listOf(vieja.items.single().copy(receivedQuantity = 2)))
    private val captura = listOf(ReceiveItemRequest(purchaseOrderItemId = "a", receivedQuantity = 2, quantityReceivedBefore = 0))

    private var abierta: Pair<List<ReceiveItemRequest>?, Boolean>? = null

    private fun buildViewModel(): InventoryViewModel {
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        return InventoryViewModel(
            repository = repository,
            planManager = mockk(relaxed = true),
            scaleSettingsRepository = mockk(relaxed = true),
            stockRefresher = mockk(relaxed = true),
            refreshGateFactory = mockk<RefreshGateFactory>().also {
                every { it.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
            },
            borradores = mockk<BorradorDeConteoStore>(relaxed = true).also {
                every { it.leer() } returns null
                every { it.cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor>().also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
            },
        ).also { it.selectPurchaseOrder(vieja) }
    }

    private fun InventoryViewModel.abrir() = abrirRecepcion("po-1") { r, sinRecargar -> abierta = r to sinRecargar }

    @Test
    fun `sin captura o con la orden ya recargada abre la hoja sin volver a leer`() = runTest {
        val vm = buildViewModel()
        every { repository.recepcionRechazada("po-1") } returns null
        vm.abrir()
        assertEquals(null to false, abierta)

        every { repository.recepcionRechazada("po-1") } returns RecepcionRechazada(captura, ordenAlDia = true)
        vm.abrir()
        assertEquals(captura to false, abierta)
        coVerify(exactly = 0) { repository.recargarOrdenRechazada(any()) }
    }

    @Test
    fun `si la recarga tras el 409 fallo la vuelve a leer y la hoja propone con la orden nueva`() = runTest {
        val vm = buildViewModel()
        every { repository.recepcionRechazada("po-1") } returns RecepcionRechazada(captura, ordenAlDia = false)
        coEvery { repository.recargarOrdenRechazada("po-1") } returns fresca

        vm.abrir()

        assertEquals(fresca, vm.selectedPurchaseOrder.value)
        assertEquals(captura to false, abierta)
    }

    @Test
    fun `si tampoco se puede leer la hoja dice que no se pudo recargar`() = runTest {
        val vm = buildViewModel()
        every { repository.recepcionRechazada("po-1") } returns RecepcionRechazada(captura, ordenAlDia = false)
        coEvery { repository.recargarOrdenRechazada("po-1") } returns null

        vm.abrir()

        assertEquals(vieja, vm.selectedPurchaseOrder.value)
        assertEquals(captura to true, abierta)
    }

    @Test
    fun `si sale de la orden mientras se lee no la vuelve a abrir`() = runTest {
        val vm = buildViewModel()
        every { repository.recepcionRechazada("po-1") } returns RecepcionRechazada(captura, ordenAlDia = false)
        val lectura = CompletableDeferred<PurchaseOrder?>()
        coEvery { repository.recargarOrdenRechazada("po-1") } coAnswers { lectura.await() }

        vm.abrir()
        vm.selectPurchaseOrder(null)
        lectura.complete(fresca)

        assertNull(vm.selectedPurchaseOrder.value)
        assertNull(abierta)
    }
}
