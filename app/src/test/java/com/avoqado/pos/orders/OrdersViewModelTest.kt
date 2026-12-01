package com.avoqado.pos.orders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OrdersViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = mockk<OrdersRepository>(relaxed = true)

    @Before
    fun setup() {
        every { repository.orders } returns MutableStateFlow(emptyList())
        every { repository.avisoDeLaLista } returns kotlinx.coroutines.flow.MutableStateFlow<String?>(null) // D6: la lista que se pinta los combina
        every { repository.copiaVistaA } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.lecturaDelServidorEn } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.listaSinRed } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        every { repository.selectedOrder } returns MutableStateFlow(null)
        every { repository.isLoading } returns MutableStateFlow(false)
        every { repository.isLoadingMore } returns MutableStateFlow(false)
        every { repository.isLoadingDetail } returns MutableStateFlow(false)
        every { repository.errorMessage } returns MutableStateFlow(null)
        every { repository.hasMore } returns MutableStateFlow(false)
        every { repository.currentPage } returns MutableStateFlow(1)
    }

    private fun createViewModel(): OrdersViewModel {
        val refreshGateFactory = mockk<com.avoqado.pos.core.domain.refresh.RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns
            com.avoqado.pos.core.domain.refresh.RefreshGate(clock = { kotlin.time.Duration.ZERO })
        // Task 6 (reimprimir comanda): ninguna prueba de este archivo la ejercita — mocks
        // relajados que no interfieren con nada de lo de arriba.
        return OrdersViewModel(
            repository,
            refreshGateFactory,
            mockk<ComandaDispatcher>(relaxed = true),
            mockk<SecureStorage>(relaxed = true) { every { generacionDeSesion } returns kotlinx.coroutines.flow.MutableStateFlow(0L) },
            mockk<ProductsRepository>(relaxed = true),
        )
    }

    // MARK: - Initial State

    @Test
    fun `initial state has empty search and no filter`() {
        val viewModel = createViewModel()
        assertEquals("", viewModel.searchText.value)
        assertNull(viewModel.statusFilter.value)
    }

    @Test
    fun `initial selectedOrderId is null`() {
        val viewModel = createViewModel()
        assertNull(viewModel.selectedOrderId.value)
    }

    @Test
    fun `init NO fetchea - la carga inicial la dispara la UI via el gate`() = runTest {
        val viewModel = createViewModel()
        coVerify(exactly = 0) {
            repository.loadOrders(any(), any(), any(), any())
        }
        // El primer autoRefresh (LaunchedEffect de la pantalla) sí pide.
        viewModel.autoRefresh()
        coVerify(exactly = 1) {
            repository.loadOrders(page = 1, search = null, status = null, append = false)
        }
    }

    // MARK: - D39 C1: la cuenta del atajo tiene su propia libreta

    @Test
    fun `con libreta propia la cuenta se carga en ella y no en la de Pedidos`() = runTest {
        val propia = mockk<OrdersRepository.LectorDeCuenta>(relaxed = true)
        every { repository.lectorPropio() } returns propia
        every { propia.selectedOrder } returns MutableStateFlow(null)
        val viewModel = createViewModel()
        viewModel.usarLibretaPropia()
        viewModel.selectOrder("B")
        coVerify(exactly = 1) { propia.loadOrderDetail("B", any(), any()) }
        coVerify(exactly = 0) { repository.loadOrderDetail(any(), any(), any()) }
        assertEquals(propia.selectedOrder, viewModel.selectedOrder)
        viewModel.clearSelection()
        io.mockk.verify(exactly = 1) { propia.clearSelectedOrder() }
        io.mockk.verify(exactly = 0) { repository.clearSelectedOrder() }
    }

    // MARK: - Search

    @Test
    fun `updateSearch changes searchText`() {
        val viewModel = createViewModel()
        viewModel.updateSearch("burger")
        assertEquals("burger", viewModel.searchText.value)
    }

    @Test
    fun `updateSearch clears searchText when empty`() {
        val viewModel = createViewModel()
        viewModel.updateSearch("burger")
        viewModel.updateSearch("")
        assertEquals("", viewModel.searchText.value)
    }

    // MARK: - Status Filter

    @Test
    fun `setStatusFilter changes filter`() {
        val viewModel = createViewModel()
        viewModel.setStatusFilter("COMPLETED")
        assertEquals("COMPLETED", viewModel.statusFilter.value)
    }

    @Test
    fun `setStatusFilter with null clears filter`() {
        val viewModel = createViewModel()
        viewModel.setStatusFilter("PENDING")
        viewModel.setStatusFilter(null)
        assertNull(viewModel.statusFilter.value)
    }

    @Test
    fun `setStatusFilter changes filter and triggers refresh`() = runTest {
        val viewModel = createViewModel()
        viewModel.setStatusFilter("CANCELLED")

        coVerify(atLeast = 1) {
            repository.loadOrders(page = 1, search = any(), status = "CANCELLED", append = false)
        }
    }

    // MARK: - Select Order

    @Test
    fun `selectOrder sets selectedOrderId`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("order-001")
        assertEquals("order-001", viewModel.selectedOrderId.value)
    }

    @Test
    fun `selectOrder calls repository loadOrderDetail`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("order-001")
        coVerify { repository.loadOrderDetail("order-001") }
    }

    @Test
    fun `selectOrder with different id updates selectedOrderId`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("order-001")
        viewModel.selectOrder("order-002")
        assertEquals("order-002", viewModel.selectedOrderId.value)
    }

    // MARK: - Clear Selection

    @Test
    fun `clearSelection clears selectedOrderId`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("order-001")
        viewModel.clearSelection()
        assertNull(viewModel.selectedOrderId.value)
    }

    @Test
    fun `clearSelection calls repository clearSelectedOrder`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectOrder("order-001")
        viewModel.clearSelection()
        verify { repository.clearSelectedOrder() }
    }

    // MARK: - Load More

    @Test
    fun `loadMore does nothing when hasMore is false`() = runTest {
        every { repository.hasMore } returns MutableStateFlow(false)
        every { repository.currentPage } returns MutableStateFlow(1)
        every { repository.isLoadingMore } returns MutableStateFlow(false)

        val viewModel = createViewModel()
        viewModel.loadMore()

        coVerify(exactly = 0) {
            repository.loadOrders(page = 2, search = any(), status = any(), append = true)
        }
    }

    @Test
    fun `loadMore calls repository with next page when hasMore is true`() = runTest {
        every { repository.hasMore } returns MutableStateFlow(true)
        every { repository.currentPage } returns MutableStateFlow(1)
        every { repository.isLoadingMore } returns MutableStateFlow(false)

        val viewModel = createViewModel()
        viewModel.loadMore()

        coVerify {
            repository.loadOrders(page = 2, search = null, status = null, append = true)
        }
    }

    @Test
    fun `loadMore does nothing when already loading more`() = runTest {
        every { repository.hasMore } returns MutableStateFlow(true)
        every { repository.currentPage } returns MutableStateFlow(1)
        every { repository.isLoadingMore } returns MutableStateFlow(true)

        val viewModel = createViewModel()
        viewModel.loadMore()

        coVerify(exactly = 0) {
            repository.loadOrders(page = 2, search = any(), status = any(), append = true)
        }
    }

    // MARK: - Group Orders by Date

    @Test
    fun `groupOrdersByDate groups orders correctly`() {
        val viewModel = createViewModel()
        val ordersWithSameDate = listOf(
            OrderSummary(id = "1", createdAt = "2024-01-15T10:00:00.000Z"),
            OrderSummary(id = "2", createdAt = "2024-01-15T12:00:00.000Z"),
            OrderSummary(id = "3", createdAt = "2024-01-16T09:00:00.000Z"),
        )

        val grouped = viewModel.groupOrdersByDate(ordersWithSameDate)

        // Should have 2 groups: one for Jan 15, one for Jan 16
        assertEquals(2, grouped.size)
    }

    @Test
    fun `groupOrdersByDate returns empty list for empty input`() {
        val viewModel = createViewModel()
        val grouped = viewModel.groupOrdersByDate(emptyList())
        assertEquals(0, grouped.size)
    }

    @Test
    fun `groupOrdersByDate single order returns single group`() {
        val viewModel = createViewModel()
        val orders = listOf(OrderSummary(id = "1", createdAt = "2024-01-15T10:00:00.000Z"))
        val grouped = viewModel.groupOrdersByDate(orders)
        assertEquals(1, grouped.size)
        assertEquals(1, grouped.first().second.size)
    }

    @Test
    fun `groupOrdersByDate groups same-day orders together`() {
        val viewModel = createViewModel()
        val orders = listOf(
            OrderSummary(id = "1", createdAt = "2024-03-10T08:00:00.000Z"),
            OrderSummary(id = "2", createdAt = "2024-03-10T14:30:00.000Z"),
            OrderSummary(id = "3", createdAt = "2024-03-10T20:00:00.000Z"),
        )

        val grouped = viewModel.groupOrdersByDate(orders)
        assertEquals(1, grouped.size)
        assertEquals(3, grouped.first().second.size)
    }

    @Test
    fun `groupOrdersByDate result is sorted descending by date`() {
        val viewModel = createViewModel()
        val orders = listOf(
            OrderSummary(id = "1", createdAt = "2024-01-10T10:00:00.000Z"),
            OrderSummary(id = "2", createdAt = "2024-01-12T10:00:00.000Z"),
            OrderSummary(id = "3", createdAt = "2024-01-11T10:00:00.000Z"),
        )

        val grouped = viewModel.groupOrdersByDate(orders)
        // Most recent date should come first
        val firstGroupOrder = grouped.first().second.first()
        assertEquals("2024-01-12T10:00:00.000Z", firstGroupOrder.createdAt)
    }

    // MARK: - Refresh

    @Test
    fun `refresh loads page 1 with current search and filter`() = runTest {
        val viewModel = createViewModel()
        viewModel.updateSearch("taco")
        // setStatusFilter ya invalida y re-pide vía el gate (identidad nueva);
        // autoRefresh posterior queda dentro del TTL y el single-flight/TTL lo absorbe.
        viewModel.setStatusFilter("PENDING")
        viewModel.autoRefresh()

        coVerify(atLeast = 1) {
            repository.loadOrders(page = 1, search = "taco", status = "PENDING", append = false)
        }
    }

    // MARK: - D12 (Tarea 5)

    /** Codex r3 H4: al perder la red con «Pedidos» a la vista, la copia se activa una vez; volver la red no la llama. */
    @Test
    fun `D12 al perder la red con Pedidos a la vista se llama alPerderLaRed una vez`() = runTest {
        val conectado = MutableStateFlow(true)
        val alcanzable = MutableStateFlow(true)
        val red = mockk<com.avoqado.pos.core.util.ConnectivityMonitor> {
            every { isConnected } returns conectado
            every { isServerReachable } returns alcanzable
            io.mockk.coEvery { nadieContesta() } returns true // final fix (F3): se fue la red de verdad, no un 5xx
            every { sinRespuesta } returns MutableStateFlow(false)
        }
        val refreshGateFactory = mockk<com.avoqado.pos.core.domain.refresh.RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns
            com.avoqado.pos.core.domain.refresh.RefreshGate(clock = { kotlin.time.Duration.ZERO })
        val viewModel = OrdersViewModel(repository, refreshGateFactory, mockk(relaxed = true), mockk<SecureStorage>(relaxed = true) { every { generacionDeSesion } returns kotlinx.coroutines.flow.MutableStateFlow(0L) },
            mockk(relaxed = true), red)

        backgroundScope.launch { viewModel.copiaAlPerderLaRed() }
        runCurrent()
        coVerify(exactly = 0) { repository.alPerderLaRed() }
        alcanzable.value = false; runCurrent()
        coVerify(exactly = 1) { repository.alPerderLaRed() }
        alcanzable.value = true; runCurrent()
        coVerify(exactly = 1) { repository.alPerderLaRed() }
    }
}
