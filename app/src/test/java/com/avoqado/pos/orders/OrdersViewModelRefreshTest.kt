package com.avoqado.pos.orders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class OrdersViewModelRefreshTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private var now: Duration = Duration.ZERO
    private val repository: OrdersRepository = mockk(relaxed = true)
    private val factory: RefreshGateFactory = mockk()

    private val conectado = kotlinx.coroutines.flow.MutableStateFlow(true)
    private val red: com.avoqado.pos.core.util.ConnectivityMonitor = mockk(relaxed = true) {
        every { isConnected } returns conectado
    }

    private fun buildViewModel(): OrdersViewModel {
        every { factory.create(any(), any()) } returns RefreshGate(clock = { now }, random = { 0.5 })
        coEvery { repository.loadOrders(any(), any(), any(), any()) } returns Result.success(Unit)
        every { repository.orders } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        every { repository.avisoDeLaLista } returns kotlinx.coroutines.flow.MutableStateFlow<String?>(null) // D6: la lista que se pinta los combina
        every { repository.copiaVistaA } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.lecturaDelServidorEn } returns kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        every { repository.listaSinRed } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        return OrdersViewModel(
            repository = repository,
            refreshGateFactory = factory,
            comandaDispatcher = mockk(relaxed = true),
            secureStorage = mockk(relaxed = true),
            productsRepository = mockk(relaxed = true),
            red = red,
        )
    }

    @Test
    fun `autoRefresh dentro del TTL no vuelve a pedir`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.autoRefresh()
        now += 10.seconds
        vm.autoRefresh()
        coVerify(exactly = 1) {
            repository.loadOrders(page = 1, search = null, status = null, append = false)
        }
    }

    @Test
    fun `buscar rapido tras abrir invalida y pide con el termino`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.autoRefresh()
        vm.updateSearch("mesa 4") // inmediato: ejercita la ventana del drop(1)
        scheduler.advanceTimeBy(500)
        scheduler.runCurrent()
        coVerify(exactly = 1) {
            repository.loadOrders(page = 1, search = "mesa 4", status = null, append = false)
        }
    }

    @Test
    fun `cambiar el filtro de estado invalida el TTL y re-pide`() = runTest(scheduler) {
        val vm = buildViewModel()
        vm.autoRefresh()
        vm.setStatusFilter("OPEN") // dentro del TTL, pero es identidad nueva
        coVerify(exactly = 1) {
            repository.loadOrders(page = 1, search = null, status = "OPEN", append = false)
        }
    }

    // hz:85cc037f:D2: tras un error del SERVIDOR, el toque de la persona (filtro o búsqueda) pide aunque la compuerta esté en su espera.
    private fun fallaLaPrimera() {
        coEvery { repository.loadOrders(any(), any(), any(), any()) } returnsMany
            listOf(Result.failure(RuntimeException("500")), Result.success(Unit))
    }

    @Test
    fun `tras un 500 tocar Abiertas pide las abiertas sin esperar`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        vm.autoRefresh()
        vm.setStatusFilter("OPEN", porLaPersona = true) // el reloj no avanzó: la compuerta sigue en su espera
        coVerify(exactly = 1) { repository.loadOrders(page = 1, search = null, status = "OPEN", append = false) }
    }

    @Test
    fun `tras un 500 buscar pide la busqueda sin esperar`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        vm.autoRefresh()
        vm.updateSearch("mesa 4")
        scheduler.advanceTimeBy(500)
        scheduler.runCurrent()
        coVerify(exactly = 1) { repository.loadOrders(page = 1, search = "mesa 4", status = null, append = false) }
    }

    @Test
    fun `tras un 500 la recarga automatica sigue esperando`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        vm.autoRefresh()
        vm.autoRefresh()
        coVerify(exactly = 1) { repository.loadOrders(page = 1, search = null, status = null, append = false) }
    }

    @Test
    fun `sin red tocar Abiertas tras el fallo no pide como hoy`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        every { repository.listaEsperaLaRed } returns true
        vm.autoRefresh()
        vm.setStatusFilter("OPEN", porLaPersona = true)
        coVerify(exactly = 0) { repository.loadOrders(page = 1, search = null, status = "OPEN", append = false) }
    }

    @Test
    fun `tras un 500 y sin WiFi tocar Todos no pide aunque la lista no lo marque`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        vm.autoRefresh()
        conectado.value = false // Codex r1 #2: lista filtrada y vacía, listaEsperaLaRed sigue en false
        vm.setStatusFilter("OPEN", porLaPersona = true)
        coVerify(exactly = 0) { repository.loadOrders(page = 1, search = null, status = "OPEN", append = false) }
    }

    @Test
    fun `tras un 500 reabrir Cuentas con su filtro sigue esperando`() = runTest(scheduler) {
        val vm = buildViewModel()
        fallaLaPrimera()
        vm.autoRefresh()
        vm.setStatusFilter("OPEN") // Codex r1 #1: applyInitialStatusFilter, no un toque
        coVerify(exactly = 0) { repository.loadOrders(page = 1, search = null, status = "OPEN", append = false) }
    }
}
