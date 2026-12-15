package com.avoqado.pos.inventory.presentation.purchaseorders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.Supplier
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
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

/**
 * hz:e0204fcf:D12 — la captura de «Nueva orden de compra» vive en el ViewModel, que sobrevive cuando Android recrea la
 * pantalla al volver de Inicio. La hoja restaurada la lee de ahí, y el ViewModel la cierra al crear la orden.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NuevaOrdenSobreviveTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository: InventoryRepository = mockk(relaxed = true)
    private val proveedor = Supplier(id = "cprov000000000000000000001", name = "Lácteos del Valle")
    private val leche = SelectedPOItem(productId = "cart0000000000000000000001", productName = "Leche entera", quantity = 4)

    private fun vm(): InventoryViewModel {
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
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
        )
    }

    private fun InventoryViewModel.capturar() {
        abrirNuevaOrden()
        cambiarNuevaOrden { it.copy(proveedor = proveedor, notas = "Entregar temprano", fechaEsperada = "15122026", articulos = listOf(leche)) }
    }

    @Test
    fun `P1 la hoja vuelve con lo capturado aunque se pida abrir otra vez`() {
        val vm = vm()
        assertNull(vm.nuevaOrden.value)
        vm.capturar()
        vm.abrirNuevaOrden() // la pantalla recreada / el «+» no borran lo capturado
        assertEquals(BorradorDeOrden(1, proveedor, "15122026", "Entregar temprano", listOf(leche)), vm.nuevaOrden.value)
    }

    @Test
    fun `cerrar la hoja tira la captura y la siguiente empieza vacia`() {
        val vm = vm()
        vm.capturar()
        vm.cerrarNuevaOrden()
        assertNull(vm.nuevaOrden.value)
        vm.abrirNuevaOrden()
        assertEquals(BorradorDeOrden(id = 2), vm.nuevaOrden.value)
    }

    @Test
    fun `cambiar con la hoja cerrada no la abre`() {
        val vm = vm()
        vm.cambiarNuevaOrden { it.copy(notas = "x") }
        assertNull(vm.nuevaOrden.value)
    }

    @Test
    fun `P1 al crearse la orden la cierra el ViewModel aunque la pantalla que la pidio ya no exista`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<Result<com.avoqado.pos.inventory.data.model.PurchaseOrder>>()
        coEvery { repository.createPurchaseOrder(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = vm()
        vm.capturar()
        val id = vm.nuevaOrden.value!!.id
        vm.createPurchaseOrder(supplierName = proveedor.name, captura = id, onSuccess = { vm.cerrarNuevaOrden(soloSi = id) })
        // Mientras viaja, la pantalla se recrea: la hoja sigue (con «Creando...»), sin perder nada.
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(Result.success(mockk(relaxed = true)))
        scheduler.advanceUntilIdle()
        assertNull(vm.nuevaOrden.value) // no queda una hoja con «Crear orden» de una orden ya guardada
    }

    @Test
    fun `P1 la respuesta de una orden ya enviada no cierra la captura que se abrio despues`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<Result<com.avoqado.pos.inventory.data.model.PurchaseOrder>>()
        coEvery { repository.createPurchaseOrder(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = vm()
        vm.capturar()
        val primera = vm.nuevaOrden.value!!.id
        vm.createPurchaseOrder(supplierName = proveedor.name, captura = primera, onSuccess = { vm.cerrarNuevaOrden(soloSi = primera) })
        vm.cerrarNuevaOrden() // la cierra con Atrás mientras viaja
        vm.capturar() // y empieza otra: se llena aunque la primera siga viajando (Codex D12 r4 #1)
        val segunda = vm.nuevaOrden.value!!.id
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(Result.success(mockk(relaxed = true)))
        scheduler.advanceUntilIdle()
        assertEquals(segunda, vm.nuevaOrden.value?.id)
    }

    @Test
    fun `con Creando la captura no se edita, asi no se pierde algo que no viajo`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<Result<com.avoqado.pos.inventory.data.model.PurchaseOrder>>()
        coEvery { repository.createPurchaseOrder(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = vm()
        vm.capturar()
        vm.createPurchaseOrder(supplierName = proveedor.name, captura = vm.nuevaOrden.value!!.id, onSuccess = {})
        vm.cambiarNuevaOrden { b -> b.copy(articulos = b.articulos.map { it.copy(quantity = 5) }) }
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(Result.failure(Exception("rechazo")))
        scheduler.advanceUntilIdle()
        vm.cambiarNuevaOrden { b -> b.copy(notas = "otra vez") } // al fallar ya se puede corregir
        assertEquals("otra vez", vm.nuevaOrden.value?.notas)
    }

    @Test
    fun `abrir limpia el error viejo y pide el catalogo una vez, reabrir la misma captura no`() {
        var pedidas = 0
        coEvery { repository.fetchStockOverview() } coAnswers { pedidas++; Result.success(Unit) }
        val vm = vm()
        val alArrancar = pedidas
        vm.abrirNuevaOrden()
        assertEquals("abrir pide el catálogo que falta", alArrancar + 1, pedidas)
        vm.abrirNuevaOrden() // la hoja restaurada o montada otra vez por el cargador
        vm.abrirNuevaOrden()
        assertEquals("reabrir la misma captura no vuelve a pedir", alArrancar + 1, pedidas)
    }

    @Test
    fun `si crear falla la captura se queda para reintentar`() = runTest(scheduler) {
        coEvery { repository.createPurchaseOrder(any(), any(), any(), any()) } returns Result.failure(Exception("sin red"))
        val vm = vm()
        vm.capturar()
        vm.createPurchaseOrder(supplierName = proveedor.name, onSuccess = { vm.cerrarNuevaOrden() })
        scheduler.advanceUntilIdle()
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
    }
}
