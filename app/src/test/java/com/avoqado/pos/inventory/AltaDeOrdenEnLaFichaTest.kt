package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.CostoSugerido
import com.avoqado.pos.inventory.data.DesenlaceDeAlta
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.NuevaOrdenDeCompra
import com.avoqado.pos.inventory.data.RenglonNuevo
import com.avoqado.pos.inventory.data.model.PurchaseOrder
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:99a60f18:D1 — la ficha de Compras crea la orden con llave. «Reintentar» manda el MISMO texto con el MISMO sello: si la primera sí
 * entró, el SERVIDOR devuelve la misma orden. Lo que llega de una hoja ya cerrada, de otra sucursal o de otra persona no toca la pantalla.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AltaDeOrdenEnLaFichaTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository = mockk<InventoryRepository>(relaxed = true)
    private var venue = "venue-a"
    private var persona = "staff-1"
    private var sello = 7L

    private val peticion = NuevaOrdenDeCompra(
        operationId = "7d0c1c8e-0f6b-4d38-9a43-2f1c4b9e0a11",
        supplierId = "clproveedor00000000000001",
        orderDate = "2026-12-09T18:00:00Z",
        items = listOf(RenglonNuevo(rawMaterialId = "clinsumo000000000000000001", quantity = 6, unitCost = 12.5, unit = "KILOGRAM", ivaCompra = "IVA_0")),
    )
    private val orden = PurchaseOrder(id = "po-1", venueId = "venue-a", supplierName = "Proveedor", status = "DRAFT", createdAt = "", createdByName = "")
    private val cuerpos = mutableListOf<String>()
    private val sellos = mutableListOf<Long>()

    private fun responde(vararg desenlaces: DesenlaceDeAlta) {
        val fila = ArrayDeque(desenlaces.toList())
        coEvery { repository.crearOrden(any(), any()) } coAnswers {
            cuerpos += firstArg<String>()
            sellos += secondArg<Long>()
            fila.removeFirst()
        }
    }

    private fun viewModel(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.purchaseOrders } returns MutableStateFlow(emptyList())
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.venueIdActual() } answers { venue }
        every { repository.personaEnSesion() } answers { persona }
        every { repository.selloDeSesion() } answers { sello }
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

    private fun InventoryViewModel.crear(onCreada: () -> Unit = {}) {
        abrirNuevaOrden()
        crearOrdenDeCompra(peticion, "Proveedor", captura = nuevaOrden.value!!.id, onCreada = onCreada)
    }

    @Test
    fun `creada - palomita, se guarda y la hoja se cierra`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.Creada(orden))
        val vm = viewModel()
        var avisada = false

        vm.crear { avisada = true }

        assertEquals(AvisoDeExito("¡Orden creada!", "Proveedor"), vm.avisoDeExito.value)
        assertTrue(avisada)
        assertNull("la hoja se cierra", vm.nuevaOrden.value)
        assertFalse(vm.hayReintento.value)
        coVerify(exactly = 1) { repository.guardarOrdenCreada(orden) }
        assertTrue(cuerpos.single().contains("\"operationId\":\"7d0c1c8e-0f6b-4d38-9a43-2f1c4b9e0a11\""))
        assertFalse("sin nulls en el cuerpo", cuerpos.single().contains("null"))
        assertEquals(7L, sellos.single())
    }

    @Test
    fun `no salio en el primer intento - no se creo y no hay reintento`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.NoSalio)
        val vm = viewModel()

        vm.crear()
        vm.reintentarOrden()

        assertEquals("Sin conexión: la orden no se creó", vm.avisoDeAlta.value)
        assertFalse(vm.hayReintento.value)
        assertEquals(1, cuerpos.size)
    }

    @Test
    fun `en duda y luego sin red - el aviso dice cuando vuelva la red y el tercero manda el mismo cuerpo`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.EnDuda, DesenlaceDeAlta.NoSalio, DesenlaceDeAlta.Creada(orden))
        val vm = viewModel()

        vm.crear()
        assertEquals("No pudimos confirmar la orden. Toca «Reintentar»: no se va a repetir", vm.avisoDeAlta.value)
        assertTrue(vm.hayReintento.value)

        vm.reintentarOrden()
        assertEquals("Sin conexión. Toca «Reintentar» cuando vuelva la red: no se va a repetir", vm.avisoDeAlta.value)
        assertTrue(vm.hayReintento.value)

        vm.reintentarOrden()
        assertEquals(3, cuerpos.size)
        assertEquals(1, cuerpos.toSet().size)
        assertEquals(listOf(7L, 7L, 7L), sellos)
        assertEquals(AvisoDeExito("¡Orden creada!", "Proveedor"), vm.avisoDeExito.value)
        assertFalse(vm.hayReintento.value)
    }

    @Test
    fun `rechazada en el primer intento - su texto y se olvida`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.Rechazada("El proveedor está inactivo."))
        val vm = viewModel()

        vm.crear()
        vm.reintentarOrden()

        assertEquals("El proveedor está inactivo.", vm.avisoDeAlta.value)
        assertFalse(vm.hayReintento.value)
        assertEquals(1, cuerpos.size)
    }

    @Test
    fun `rechazada despues de una duda - la respuesta del servidor es final y no ofrece reintentar`() = runTest(scheduler) {
        // hz:99a60f18:D1 (Codex r7 #13): con la misma llave y el mismo cuerpo, otro intento recibe la misma respuesta.
        responde(DesenlaceDeAlta.EnDuda, DesenlaceDeAlta.Rechazada("La orden que guardaste se eliminó después. Revisa la lista."))
        val vm = viewModel()

        vm.crear()
        vm.reintentarOrden()
        assertEquals("La orden que guardaste se eliminó después. Revisa la lista.", vm.avisoDeAlta.value)
        assertFalse(vm.hayReintento.value)

        vm.reintentarOrden()
        assertEquals(2, cuerpos.size)
    }

    @Test
    fun `P1 Codex r16 6 - sin permiso despues de una duda - sigue en duda y el siguiente reintento manda el mismo cuerpo`() = runTest(scheduler) {
        val sinPermiso = DesenlaceDeAlta.Rechazada("No tienes permiso para esta acción.", enLaPuerta = true)
        responde(DesenlaceDeAlta.EnDuda, sinPermiso, DesenlaceDeAlta.Creada(orden))
        val vm = viewModel()

        vm.crear()
        vm.reintentarOrden()
        assertEquals("No pudimos confirmar tu primer intento. No tienes permiso para esta acción.", vm.avisoDeAlta.value)
        assertTrue(vm.hayReintento.value)

        vm.reintentarOrden()
        assertEquals(1, cuerpos.toSet().size)
        assertEquals(3, cuerpos.size)
        assertEquals(AvisoDeExito("¡Orden creada!", "Proveedor"), vm.avisoDeExito.value)
    }

    @Test
    fun `sin permiso en el primer intento - no se creo, sin reintentar`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.Rechazada("No tienes permiso para esta acción.", enLaPuerta = true))
        val vm = viewModel()

        vm.crear()

        assertEquals("No tienes permiso para esta acción.", vm.avisoDeAlta.value)
        assertFalse(vm.hayReintento.value)
    }

    @Test
    fun `doble toque llama una sola vez`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDeAlta>()
        coEvery { repository.crearOrden(any(), any()) } coAnswers { cuerpos += firstArg<String>(); respuesta.await() }
        val vm = viewModel()

        vm.crear()
        vm.crear()
        vm.reintentarOrden()
        respuesta.complete(DesenlaceDeAlta.Creada(orden))

        assertEquals(1, cuerpos.size)
    }

    @Test
    fun `la respuesta de una hoja ya cerrada no toca la pantalla`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDeAlta>()
        coEvery { repository.crearOrden(any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()

        vm.crear()
        vm.cerrarNuevaOrden()
        vm.abrirNuevaOrden()
        respuesta.complete(DesenlaceDeAlta.EnDuda)

        assertNull(vm.avisoDeAlta.value)
        assertFalse(vm.hayReintento.value)
    }

    @Test
    fun `P1 Codex r17 4 - rechazada tras una duda con la hoja ya cerrada - no dice que no se creo`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDeAlta>()
        val seElimino = "La orden que guardaste se eliminó después. Revisa la lista."
        responde(DesenlaceDeAlta.EnDuda)
        val vm = viewModel()
        vm.crear()
        coEvery { repository.crearOrden(any(), any()) } coAnswers { respuesta.await() }

        vm.reintentarOrden()
        vm.cerrarNuevaOrden()
        respuesta.complete(DesenlaceDeAlta.Rechazada(seElimino))

        assertEquals("Orden de Proveedor: $seElimino", vm.errorMessage.value)
    }

    @Test
    fun `la respuesta que llega con otra sucursal no toca la pantalla`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDeAlta>()
        coEvery { repository.crearOrden(any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()

        vm.crear()
        venue = "venue-b"
        respuesta.complete(DesenlaceDeAlta.Rechazada("x"))

        assertNull(vm.avisoDeAlta.value)
    }

    @Test
    fun `creada con otra persona en sesion no se guarda ni avisa`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDeAlta>()
        coEvery { repository.crearOrden(any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()
        var avisada = false

        vm.crear { avisada = true }
        persona = "staff-2"
        respuesta.complete(DesenlaceDeAlta.Creada(orden))

        coVerify(exactly = 0) { repository.guardarOrdenCreada(any()) }
        assertNull(vm.avisoDeExito.value)
        assertFalse(avisada)
    }

    @Test
    fun `creada - la palomita y el cierre salen antes de guardar, con la persona que toco`() = runTest(scheduler) {
        // Codex r7 #14: guardar recarga la lista por la red; si alguien entra mientras, el aviso ya no debe salirle a esa persona.
        responde(DesenlaceDeAlta.Creada(orden))
        val guardado = CompletableDeferred<Unit>()
        coEvery { repository.guardarOrdenCreada(any()) } coAnswers { guardado.await() }
        val vm = viewModel()
        var avisada = false

        vm.crear { avisada = true }

        assertEquals(AvisoDeExito("¡Orden creada!", "Proveedor"), vm.avisoDeExito.value)
        assertTrue(avisada)
        assertNull("la hoja se cierra", vm.nuevaOrden.value)
        guardado.complete(Unit)
    }

    @Test
    fun `enviar orden sale con el sello de quien toco y no pinta si entro otra persona`() = runTest(scheduler) {
        // Codex r7 #14: el cambio de estado sale con la sesión de quien tocó «Enviar orden», nunca con la de quien entró después.
        val respuesta = CompletableDeferred<Result<PurchaseOrder?>>()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", 7L, any()) } coAnswers { respuesta.await() }
        val vm = viewModel()
        vm.selectPurchaseOrder(orden)
        var listo = false

        vm.updatePurchaseOrderStatus("po-1", "SENT") { listo = true }
        persona = "staff-2"
        respuesta.complete(Result.success(orden.copy(status = "SENT")))

        assertEquals("DRAFT", vm.selectedPurchaseOrder.value?.status)
        assertFalse(listo)
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `reintentar con otra persona en sesion no llama al repositorio y olvida el cuerpo`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.EnDuda)
        val vm = viewModel()

        vm.crear()
        persona = "staff-2"
        vm.reintentarOrden()

        assertEquals(1, cuerpos.size)
        assertFalse(vm.hayReintento.value)
    }

    @Test
    fun `la misma persona que volvio a entrar reintenta con su sello nuevo`() = runTest(scheduler) {
        responde(DesenlaceDeAlta.EnDuda, DesenlaceDeAlta.Creada(orden))
        val vm = viewModel()

        vm.crear()
        sello = 9L
        vm.reintentarOrden()

        assertEquals(listOf(7L, 9L), sellos)
        assertEquals(1, cuerpos.toSet().size)
    }

    private fun sugerido(id: String, costo: Double) = CostoSugerido(id = id, tipo = "RAW_MATERIAL", nombre = id, costo = costo, ivaCompra = "IVA_0", comprable = true)

    @Test
    fun `las sugerencias del proveedor A que llegan despues de pedir las de B se descartan`() = runTest(scheduler) {
        val deA = CompletableDeferred<Result<List<CostoSugerido>>>()
        coEvery { repository.costosSugeridos("A", listOf("x")) } coAnswers { deA.await() }
        coEvery { repository.costosSugeridos("B", listOf("x")) } returns Result.success(listOf(sugerido("x", 20.0)))
        val vm = viewModel()

        vm.costosSugeridos("A", listOf("x"))
        assertTrue(vm.calculandoSugerencias.value)
        vm.costosSugeridos("B", listOf("x"))
        deA.complete(Result.success(listOf(sugerido("x", 10.0))))

        assertEquals(20.0, vm.sugerencias.value["x"]!!.costo!!, 0.0)
        assertFalse(vm.calculandoSugerencias.value)
    }

    @Test
    fun `pedir las de B vacia las de A y si fallan se dice`() = runTest(scheduler) {
        coEvery { repository.costosSugeridos("A", any()) } returns Result.success(listOf(sugerido("x", 10.0)))
        coEvery { repository.costosSugeridos("B", any()) } returns Result.failure(java.io.IOException("sin red"))
        val vm = viewModel()

        vm.costosSugeridos("A", listOf("x"))
        assertEquals(1, vm.sugerencias.value.size)
        vm.costosSugeridos("B", listOf("x"))

        assertTrue(vm.sugerencias.value.isEmpty())
        assertTrue(vm.sugerenciasFallaron.value)
        assertFalse(vm.calculandoSugerencias.value)
    }
}
