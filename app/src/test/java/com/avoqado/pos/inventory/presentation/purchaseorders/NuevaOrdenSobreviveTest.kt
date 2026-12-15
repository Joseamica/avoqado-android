package com.avoqado.pos.inventory.presentation.purchaseorders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.DesenlaceDeAlta
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.NuevaOrdenDeCompra
import com.avoqado.pos.inventory.data.RenglonNuevo
import com.avoqado.pos.inventory.data.model.PurchaseOrder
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
    private val leche = RenglonDeLaHoja(id = "cart0000000000000000000001", nombre = "Leche entera", esInsumo = false, cantidad = "4", costoTecleado = "18.50")

    private val orden = PurchaseOrder(id = "po-1", venueId = "venue-a", supplierName = "Lácteos del Valle", status = "DRAFT", createdAt = "", createdByName = "")

    private fun InventoryViewModel.crear(onCreada: () -> Unit = {}) = crearOrdenDeCompra(
        NuevaOrdenDeCompra(
            operationId = "7d0c1c8e-0f6b-4d38-9a43-2f1c4b9e0a11",
            supplierId = proveedor.id,
            orderDate = "2026-12-15T18:00:00Z",
            items = listOf(RenglonNuevo(productId = leche.id, quantity = 4, unitCost = 18.5, unit = "PIECE", ivaCompra = "IVA_0")),
        ),
        proveedorNombre = proveedor.name,
        captura = nuevaOrden.value!!.id,
        onCreada = onCreada,
    )

    /** La respuesta del SERVIDOR al alta, cuando la prueba quiera. */
    private fun respuestaPendiente() = CompletableDeferred<DesenlaceDeAlta>().also { r ->
        coEvery { repository.crearOrden(any(), any()) } coAnswers { r.await() }
    }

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
        val respuesta = respuestaPendiente()
        val vm = vm()
        vm.capturar()
        vm.crear()
        // Mientras viaja, la pantalla se recrea: la hoja sigue (con «Creando...»), sin perder nada.
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(DesenlaceDeAlta.Creada(orden))
        scheduler.advanceUntilIdle()
        assertNull(vm.nuevaOrden.value) // no queda una hoja con «Crear orden» de una orden ya guardada
    }

    @Test
    fun `P1 la respuesta de una orden ya enviada no cierra la captura que se abrio despues`() = runTest(scheduler) {
        val respuesta = respuestaPendiente()
        val vm = vm()
        vm.capturar()
        vm.crear()
        vm.cerrarNuevaOrden() // la cierra con Atrás mientras viaja
        vm.capturar() // y empieza otra: se llena aunque la primera siga viajando (Codex D12 r4 #1)
        val segunda = vm.nuevaOrden.value!!.id
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(DesenlaceDeAlta.Creada(orden))
        scheduler.advanceUntilIdle()
        assertEquals(segunda, vm.nuevaOrden.value?.id)
    }

    @Test
    fun `con Creando la captura no se edita, asi no se pierde algo que no viajo`() = runTest(scheduler) {
        val respuesta = respuestaPendiente()
        val vm = vm()
        vm.capturar()
        vm.crear()
        vm.cambiarNuevaOrden { b -> b.copy(articulos = b.articulos.map { it.copy(cantidad = "5") }) }
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        respuesta.complete(DesenlaceDeAlta.Rechazada("El proveedor está inactivo."))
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
    fun `si crear falla la captura se queda para corregirla`() = runTest(scheduler) {
        coEvery { repository.crearOrden(any(), any()) } returns DesenlaceDeAlta.NoSalio
        val vm = vm()
        vm.capturar()
        vm.crear()
        assertEquals(listOf(leche), vm.nuevaOrden.value?.articulos)
        assertEquals("Sin conexión: la orden no se creó", vm.avisoDeAlta.value)
    }

    @Test
    fun `P1 en duda la hoja restaurada conserva su Reintentar y la captura no se edita`() = runTest(scheduler) {
        coEvery { repository.crearOrden(any(), any()) } returns DesenlaceDeAlta.EnDuda
        val vm = vm()
        vm.capturar()
        vm.crear()
        vm.abrirNuevaOrden() // la pantalla recreada al volver de Inicio
        vm.cambiarNuevaOrden { it.copy(notas = "otra cosa") }
        assertEquals("Entregar temprano", vm.nuevaOrden.value?.notas)
        assertEquals(true, vm.hayReintento.value)
        assertEquals("No pudimos confirmar la orden. Toca «Reintentar»: no se va a repetir", vm.avisoDeAlta.value)
    }

    @Test
    fun `P1 cerrar la hoja mientras viaja no calla lo que paso con la orden`() = runTest(scheduler) {
        val casos = listOf(
            DesenlaceDeAlta.NoSalio to "Sin conexión: la orden de Lácteos del Valle no se creó",
            DesenlaceDeAlta.EnDuda to "No pudimos confirmar la orden de Lácteos del Valle. Revisa la lista antes de crearla otra vez",
            DesenlaceDeAlta.Rechazada("El proveedor está inactivo.") to "La orden de Lácteos del Valle no se creó. El proveedor está inactivo.",
        )
        casos.forEach { (desenlace, texto) ->
            val respuesta = respuestaPendiente()
            val vm = vm()
            vm.capturar()
            vm.crear()
            vm.cerrarNuevaOrden()
            respuesta.complete(desenlace)
            scheduler.advanceUntilIdle()
            assertEquals(texto, vm.errorMessage.value)
            vm.abrirNuevaOrden()
            assertNull(vm.errorMessage.value) // la siguiente hoja empieza limpia
            assertEquals(false, vm.hayReintento.value)
        }
    }
}
