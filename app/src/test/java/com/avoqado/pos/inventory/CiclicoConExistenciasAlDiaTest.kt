package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.data.model.StockItem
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
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:a66e7173:D7 — «En mano» de un conteo cíclico salía de la lista que la app tenía en memoria. Si otro aparato vendía o recibía
 * desde que se abrió Inventario, el encargado veía un número al contar y otro (el del servidor) al confirmar. Con red, la pantalla
 * del conteo pide que se vuelvan a bajar las existencias al entrar a un cíclico y al abrir «Agregar artículos», y cada artículo
 * que se agrega sale entero (número y unidad) de la lista vigente.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CiclicoConExistenciasAlDiaTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository: InventoryRepository = mockk(relaxed = true)
    private val conectado = MutableStateFlow(true)
    private val existencias = MutableStateFlow(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0)))
    private val insumos = MutableStateFlow(listOf(StockItem(id = "r1", name = "Harina", onHand = 3.0)))
    private var pedidasExistencias = 0
    private var pedidosInsumos = 0

    /** Lo que el servidor contesta cuando se le vuelve a preguntar. */
    private var existenciasDelServidor = listOf(StockItem(id = "p1", name = "Galleta", onHand = 12.0))
    private var insumosDelServidor = listOf(StockItem(id = "r1", name = "Harina", onHand = 2.5))

    private fun buildViewModel(): InventoryViewModel {
        val factory: RefreshGateFactory = mockk()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        val monitor = mockk<ConnectivityMonitor>()
        every { monitor.isConnected } returns conectado
        every { monitor.isServerReachable } returns MutableStateFlow(true)
        every { repository.venueIdActual() } returns "v"
        every { repository.venueNameActual() } returns "Sucursal"
        coEvery { repository.fetchStockCounts() } returns Result.success(Unit)
        coEvery { repository.fetchStockOverview() } coAnswers { pedidasExistencias++; existencias.value = existenciasDelServidor; Result.success(Unit) }
        coEvery { repository.fetchRawMaterials() } coAnswers { pedidosInsumos++; insumos.value = insumosDelServidor; Result.success(Unit) }
        every { repository.stockCounts } returns MutableStateFlow(emptyList<StockCount>())
        every { repository.stockItems } returns existencias
        every { repository.countableRawMaterials } returns insumos
        every { repository.isRawMaterial(any()) } answers { firstArg<String>() == "r1" }
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
            refreshGateFactory = factory,
            borradores = InventoryViewModelConteoTest.StoreFalso(mutableListOf()),
            connectivityMonitor = monitor,
            inventoryCountSyncCoordinator = null,
        )
    }

    @Test
    fun `al entrar a un ciclico con red se vuelven a pedir existencias e insumos aunque el catalogo ya este cargado`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.startCycleCount()
        val antes = pedidasExistencias to pedidosInsumos

        vm.existenciasAlDiaParaElCiclico() // lo llama la pantalla del conteo al entrar

        assertEquals(antes.first + 1, pedidasExistencias)
        assertEquals(antes.second + 1, pedidosInsumos)
    }

    /** Codex r1: un cíclico retomado o un selector abierto a media captura también leen de nuevo, no sólo el conteo nuevo. */
    @Test
    fun `cada vez que se abre el selector se vuelven a pedir`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.startCycleCount()
        val antes = pedidasExistencias to pedidosInsumos

        vm.existenciasAlDiaParaElCiclico()
        vm.existenciasAlDiaParaElCiclico()

        assertEquals(antes.first + 2, pedidasExistencias)
        assertEquals(antes.second + 2, pedidosInsumos)
    }

    @Test
    fun `sin un ciclico abierto no se relee nada con el catalogo cargado`() = runTest(scheduler) {
        val vm = buildViewModel()
        val antes = pedidasExistencias to pedidosInsumos

        vm.existenciasAlDiaParaElCiclico()

        assertEquals(antes, pedidasExistencias to pedidosInsumos)
    }

    @Test
    fun `En mano de lo que se agrega es el de la lista releida y no el que traia la pantalla`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.startCycleCount()
        vm.existenciasAlDiaParaElCiclico()

        // La pantalla del selector manda el artículo como lo tenía al elegirlo: 7 piezas y 3 de harina.
        vm.addItemsToCycleCount(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0), StockItem(id = "r1", name = "Harina", onHand = 3.0)))

        assertEquals(listOf(12.0, 2.5), vm.countItems.value.map { it.expected })
    }

    /** Codex r1: el número nuevo salía con la unidad anterior. El artículo entero sale de la lista vigente. */
    @Test
    fun `la unidad viaja con su numero - un insumo que cambio de kilos a gramos`() = runTest(scheduler) {
        insumosDelServidor = listOf(StockItem(id = "r1", name = "Harina", onHand = 2500.0, unit = "GRAM"))
        val vm = buildViewModel()
        vm.startCycleCount()
        vm.existenciasAlDiaParaElCiclico()

        vm.addItemsToCycleCount(listOf(StockItem(id = "r1", name = "Harina", onHand = 3.0, unit = "KILOGRAM")))

        assertEquals(listOf(2500.0 to "GRAM"), vm.countItems.value.map { it.expected to it.unit })
    }

    /** Codex r1: la pantalla llegó a mandar dos copias del mismo artículo. Un artículo, un renglón. */
    @Test
    fun `el mismo articulo mandado dos veces agrega un solo renglon`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.startCycleCount()

        vm.addItemsToCycleCount(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0), StockItem(id = "p1", name = "Galleta", onHand = 12.0)))

        assertEquals(listOf("p1"), vm.countItems.value.map { it.productId })
    }

    /** El borrador no se toca (spec de refresco, §4.5): una relectura posterior no cambia el esperado de un renglón ya agregado. */
    @Test
    fun `una relectura que llega despues no cambia los renglones ya agregados`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.startCycleCount()
        vm.existenciasAlDiaParaElCiclico()
        vm.addItemsToCycleCount(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0)))
        vm.updateCountedText("5")

        existenciasDelServidor = listOf(StockItem(id = "p1", name = "Galleta", onHand = 20.0))
        vm.existenciasAlDiaParaElCiclico()

        assertEquals(20.0, existencias.value.single().onHand, 0.0)
        assertEquals(listOf(12.0), vm.countItems.value.map { it.expected })
        assertEquals("5", vm.countedText.value)
    }

    @Test
    fun `sin red no se pide nada y En mano es lo que hay en el aparato`() = runTest(scheduler) {
        conectado.value = false
        val vm = buildViewModel()
        val antes = pedidasExistencias to pedidosInsumos

        vm.startCycleCount()
        vm.existenciasAlDiaParaElCiclico()
        vm.addItemsToCycleCount(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0)))

        assertEquals(antes, pedidasExistencias to pedidosInsumos)
        assertEquals(listOf(7.0), vm.countItems.value.map { it.expected })
    }

    @Test
    fun `un articulo que ya no viene en la lista releida conserva el numero con que se eligio`() = runTest(scheduler) {
        existenciasDelServidor = emptyList()
        val vm = buildViewModel()
        vm.startCycleCount()
        vm.existenciasAlDiaParaElCiclico()

        vm.addItemsToCycleCount(listOf(StockItem(id = "p1", name = "Galleta", onHand = 7.0)))

        assertEquals(listOf(7.0), vm.countItems.value.map { it.expected })
    }
}
