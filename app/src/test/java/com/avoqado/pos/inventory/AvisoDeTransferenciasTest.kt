package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.RechazoYaAvisado
import com.avoqado.pos.inventory.data.model.InventoryTransfer
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.AvisoDeExito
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/** hz:8a5afd58:D1 y D4 — crear o cambiar de estado una transferencia festeja (si falla, no) y dos toques no crean dos. */
@OptIn(ExperimentalCoroutinesApi::class)
class AvisoDeTransferenciasTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository = mockk<InventoryRepository>(relaxed = true) {
        coEvery { fetchTransfers() } returns Result.success(Unit)
    }

    private val transferencia = InventoryTransfer(
        id = "tr-1",
        venueId = "venue-a",
        fromLocationName = "Almacén",
        toLocationName = "Barra",
        status = "DRAFT",
        createdAt = "2026-12-08",
        createdByName = "",
    )

    private val lista = MutableStateFlow(listOf(transferencia))

    private fun viewModel(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.transfers } returns lista
        every { repository.purchaseOrders } returns MutableStateFlow(emptyList())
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
    fun `al crear la transferencia sale el aviso con el origen y el destino`() = runTest(scheduler) {
        coEvery { repository.createTransfer(any(), any(), any(), any()) } returns Result.success(transferencia)
        val vm = viewModel()

        vm.createTransfer("Almacén", "Barra")

        assertEquals(AvisoDeExito("¡Transferencia creada!", "Almacén → Barra"), vm.avisoDeExito.value)
    }

    @Test
    fun `enviar, completar y cancelar dicen cada uno lo suyo`() = runTest(scheduler) {
        coEvery { repository.updateTransferStatus(any(), any(), any()) } returns Result.success(Unit)
        val vm = viewModel()
        val dicho = listOf("IN_TRANSIT", "COMPLETED", "CANCELLED").map { estado ->
            vm.updateTransferStatus("tr-1", estado, "DRAFT")
            vm.avisoDeExito.value
        }

        assertEquals(
            listOf("¡Transferencia enviada!", "¡Transferencia completada!", "Transferencia cancelada")
                .map { AvisoDeExito(it, "Almacén → Barra") },
            dicho,
        )
    }

    @Test
    fun `con una transferencia en camino otro toque no manda otra`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<Result<InventoryTransfer>>()
        coEvery { repository.createTransfer(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()

        vm.createTransfer("Almacén", "Barra")
        vm.createTransfer("Almacén", "Barra")
        respuesta.complete(Result.success(transferencia))

        coVerify(exactly = 1) { repository.createTransfer(any(), any(), any(), any()) }
    }

    @Test
    fun `si el servidor no la guarda no se festeja`() = runTest(scheduler) {
        coEvery { repository.createTransfer(any(), any(), any(), any()) } returns Result.failure(Exception("sin red"))
        coEvery { repository.updateTransferStatus(any(), any(), any()) } returns Result.failure(Exception("sin red"))
        val vm = viewModel()

        vm.createTransfer("Almacén", "Barra")
        vm.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT")

        assertNull(vm.avisoDeExito.value)
    }

    // hz:8a5afd58:D5 — el aviso de abajo (4 s) se llevaba el motivo, y en el detalle ni se veía.
    @Test
    fun `P2 D5 la falla queda en su propio aviso hasta que alguien lo cierra`() = runTest(scheduler) {
        coEvery { repository.createTransfer(any(), any(), any(), any()) } returns Result.failure(Exception("Sin conexión"))
        val vm = viewModel()

        vm.createTransfer("Almacén", "Barra")

        assertEquals("Sin conexión", vm.errorDeTransferencia.value)
        assertNull(vm.errorMessage.value)

        vm.errorDeTransferenciaVisto()
        assertNull(vm.errorDeTransferencia.value)
        // Una al fallar y otra al cerrar el aviso: la primera puede haber caído con el servidor mudo.
        coVerify(exactly = 2) { repository.fetchTransfers() }
    }

    @Test
    fun `P2 D5 tras un rechazo la ficha abierta dice lo que dice la lista recien leida y no se cierra`() = runTest(scheduler) {
        coEvery { repository.updateTransferStatus(any(), any(), any()) } returns Result.failure(Exception("ya está «Cancelado»"))
        coEvery { repository.fetchTransfers() } coAnswers {
            lista.value = listOf(transferencia.copy(status = "CANCELLED"))
            Result.success(Unit)
        }
        val vm = viewModel()
        vm.selectTransfer(transferencia)
        var cerrado = false

        vm.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT") { cerrado = true }

        assertEquals("CANCELLED", vm.selectedTransfer.value?.status)
        assertEquals("ya está «Cancelado»", vm.errorDeTransferencia.value)
        assertFalse(cerrado)
    }

    @Test
    fun `P2 D5 si tras fallar la transferencia ya no viene en la pagina se cierra su ficha y solo la suya`() = runTest(scheduler) {
        coEvery { repository.updateTransferStatus(any(), any(), any()) } returns Result.failure(Exception("ya está «Completado»"))
        coEvery { repository.fetchTransfers() } coAnswers {
            lista.value = emptyList()
            Result.success(Unit)
        }
        val vm = viewModel()

        vm.selectTransfer(transferencia)
        vm.updateTransferStatus("tr-1", "COMPLETED", "IN_TRANSIT")
        assertNull(vm.selectedTransfer.value)

        // La falla de una no cierra la ficha de otra.
        vm.selectTransfer(transferencia.copy(id = "tr-2"))
        vm.updateTransferStatus("tr-1", "COMPLETED", "IN_TRANSIT")
        assertEquals("tr-2", vm.selectedTransfer.value?.id)
    }

    @Test
    fun `P2 D5 una ficha abierta mientras la lista cargaba se pone al dia cuando llega`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectTransfer(transferencia)
        assertEquals("DRAFT", vm.selectedTransfer.value?.status)

        lista.value = listOf(transferencia.copy(status = "CANCELLED"))
        assertEquals("CANCELLED", vm.selectedTransfer.value?.status)

        // Si ya no sale en la primera página, la ficha se queda con lo que se abrió.
        lista.value = emptyList()
        assertEquals("DRAFT", vm.selectedTransfer.value?.status)

        vm.selectTransfer(null)
        assertNull(vm.selectedTransfer.value)
    }

    @Test
    fun `P2 D5 si el aviso de permiso ya salio no se pone otro ni se vuelve a leer`() = runTest(scheduler) {
        coEvery { repository.updateTransferStatus(any(), any(), any()) } returns Result.failure(RechazoYaAvisado())
        val vm = viewModel()

        vm.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT")

        assertNull(vm.errorDeTransferencia.value)
        assertNull(vm.avisoDeExito.value)
        // Releer sin permiso volvería a pedir el PIN que la persona acaba de cerrar.
        coVerify(exactly = 0) { repository.fetchTransfers() }
    }

    @Test
    fun `P2 D5 con un cambio en camino otro toque no manda otro`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<Result<Unit>>()
        coEvery { repository.updateTransferStatus(any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()

        vm.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT")
        vm.updateTransferStatus("tr-1", "IN_TRANSIT", "DRAFT")
        respuesta.complete(Result.success(Unit))

        coVerify(exactly = 1) { repository.updateTransferStatus(any(), any(), any()) }
    }
}
