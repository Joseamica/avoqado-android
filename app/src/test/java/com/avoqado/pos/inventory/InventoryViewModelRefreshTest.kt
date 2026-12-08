package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.InventorySection
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class InventoryViewModelRefreshTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private var now: Duration = Duration.ZERO
    private val repository: InventoryRepository = mockk(relaxed = true)
    private val factory: RefreshGateFactory = mockk()
    private val planManager: PlanManager = mockk(relaxed = true)

    private fun buildViewModel(
        catalogo: List<StockItem> = emptyList(),
        insumos: List<StockItem> = emptyList(),
    ): InventoryViewModel {
        every { factory.create(any(), any()) } returns RefreshGate(clock = { now }, random = { 0.5 })
        // Explícito y no relajado: `asegurarCatalogo` decide por las DOS listas del catálogo
        // (productos e insumos), y un mock relajado contesta ahí un Object que revienta al leerlo.
        every { repository.stockItems } returns MutableStateFlow(catalogo)
        every { repository.countableRawMaterials } returns MutableStateFlow(insumos)
        coEvery { repository.fetchStockOverview() } returns Result.success(Unit)
        coEvery { repository.fetchRawMaterials() } returns Result.success(Unit)
        coEvery { repository.fetchStockCounts() } returns Result.success(Unit)
        coEvery { repository.fetchPurchaseOrders() } returns Result.success(Unit)
        coEvery { repository.fetchSuppliers() } returns Result.success(Unit)
        coEvery { repository.fetchTransfers() } returns Result.success(Unit)
        return InventoryViewModel(
            repository = repository,
            planManager = planManager,
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
            refreshGateFactory = factory,
            borradores = mockk<BorradorDeConteoStore>(relaxed = true).also {
                every { it.leer() } returns null
                every { it.cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor>().also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
            },
        )
    }

    // hz:b269897f:D1, Codex r9 #4: un 403 vacía la lista de compras; la ficha abierta no se queda enseñando la copia del aparato.
    @Test
    fun `D1 r9 4 la orden abierta se cierra si la lista ya no la trae`() = runTest(scheduler) {
        val vm = buildViewModel()
        val orden = com.avoqado.pos.inventory.data.model.PurchaseOrder(
            id = "po-1", venueId = "v", supplierName = "Proveedor", status = "SENT", createdAt = "", createdByName = "",
        )
        vm.selectPurchaseOrder(orden)
        vm.cerrarOrdenQueYaNoEsta(listOf(orden))
        assertEquals(orden, vm.selectedPurchaseOrder.value)
        vm.cerrarOrdenQueYaNoEsta(emptyList())
        assertNull(vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `autoRefresh en OVERVIEW pide overview y materias primas y respeta el TTL`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.autoRefresh()
        now += 10.seconds
        vm.autoRefresh() // dentro del TTL: no re-pide
        coVerify(exactly = 1) { repository.fetchStockOverview() }
        coVerify(exactly = 1) { repository.fetchRawMaterials() }
        coVerify(exactly = 0) { repository.fetchStockCounts() }
    }

    @Test
    fun `con un conteo en curso ni el gesto manual refresca`() = runTest(scheduler) {
        // Con el catálogo YA cargado, que es la única forma de estar contando de verdad: la
        // recuperación de `asegurarCatalogo` sólo corre con la lista vacía, y lo que esta prueba
        // guarda es el GATE, no eso.
        val vm = buildViewModel(
            catalogo = listOf(StockItem(id = "p1", name = "Uno", onHand = 1.0)),
            insumos = listOf(StockItem(id = "r1", name = "Harina", onHand = 3.0)),
        )
        vm.startCycleCount() // showCounting = true → guard de stock (spec §4.5)
        vm.manualRefresh()
        coVerify(exactly = 0) { repository.fetchStockOverview() }
        coVerify(exactly = 0) { repository.fetchRawMaterials() }
    }

    /**
     * Founder, 23-sep: registrar una merma desde Inventario y volver a la lista dejaba la existencia vieja (96
     * cuando el servidor ya decía 94). Al cerrar el formulario se vuelve a pedir, aunque no haya pasado el TTL.
     */
    @Test
    fun `al cerrar la merma se vuelve a pedir la lista aunque no haya pasado el TTL`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.autoRefresh()
        vm.abrirMerma(null)
        now += 10.seconds

        vm.cerrarMerma()

        coVerify(exactly = 2) { repository.fetchStockOverview() }
    }

    /**
     * 🔴 Codex r8: si al cerrar ya venía en camino una consulta VIEJA (empezada antes de la merma), el refresco se
     * le unía y la lista quedaba con la existencia anterior. Se pide otra, que empieza después de la merma.
     */
    @Test
    fun `al cerrar la merma con una consulta vieja en camino se pide otra despues`() = runTest(scheduler) {
        val vm = buildViewModel()
        val vieja = CompletableDeferred<Unit>()
        var llamadas = 0
        coEvery { repository.fetchStockOverview() } coAnswers {
            llamadas++
            if (llamadas == 1) vieja.await()
            Result.success(Unit)
        }
        vm.autoRefresh()
        vm.abrirMerma(null)

        vm.cerrarMerma()
        vieja.complete(Unit)
        scheduler.advanceUntilIdle()

        assertEquals(2, llamadas)
    }

    @Test
    fun `el gesto despacha por la seccion activa`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.selectSection(InventorySection.COUNTS) // carga lazy: 1er fetch de counts
        vm.manualRefresh() // gesto en COUNTS: 2o fetch de counts, cero de overview
        coVerify(exactly = 2) { repository.fetchStockCounts() }
        coVerify(exactly = 0) { repository.fetchStockOverview() }
    }
}
