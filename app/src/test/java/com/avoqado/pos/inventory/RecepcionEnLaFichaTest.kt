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
import com.avoqado.pos.inventory.data.RecepcionRepetida
import com.avoqado.pos.inventory.data.RecepcionYaResuelta
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.AvisoDeExito
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.purchaseorders.capturaDe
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
        items = listOf(PurchaseOrderItem(id = "item-1", orderedQuantity = 10.0, receivedQuantity = recibido.toDouble())),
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

        assertEquals(2.0, vm.selectedPurchaseOrder.value!!.items.single().receivedQuantity, 0.0)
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

    // Datos que el SERVIDOR sí puede contestar con «¿Son otras?» (primero compara lo que se vio; Codex r20 #4, r21 #4): la orden trae
    // Harina con 2 recibidos y Azúcar sin recibir, y la captura sale de la hoja con el «Ya recibidos» de cada renglón.
    private val harina = PurchaseOrderItem(id = "item-1", orderedQuantity = 10.0, receivedQuantity = 2.0)
    private val azucar = PurchaseOrderItem(id = "item-2", orderedQuantity = 10.0, receivedQuantity = 0.0)
    private val ordenDeDos = orden(2).copy(items = listOf(harina, azucar))
    private val otrasDos = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2, quantityReceivedBefore = 2))
    private val tresDeAzucar = ReceiveItemRequest(purchaseOrderItemId = "item-2", receivedQuantity = 3, quantityReceivedBefore = 0)

    @Test
    fun `D1 la captura de la hoja lleva lo que se vio en cada renglon, topa a lo que falta y omite los ceros`() {
        assertEquals(otrasDos + tresDeAzucar, capturaDe(ordenDeDos.items, mapOf("item-1" to "2", "item-2" to "3")))
        assertEquals(listOf(tresDeAzucar.copy(receivedQuantity = 10)), capturaDe(ordenDeDos.items, mapOf("item-1" to "", "item-2" to "99")))
    }

    @Test
    fun `D1 Son otras deja la hoja abierta y Si llegaron otras manda lo que la hoja tiene en ese momento con la confirmacion`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(ordenDeDos)
        // Lo tecleado en la hoja: la única captura que existe (Codex r21 #1).
        val hoja = mutableMapOf("item-1" to "2", "item-2" to "3")
        coEvery { repository.receivePurchaseOrder("po-1", otrasDos + tresDeAzucar, false) } returns
            Result.failure(RecepcionRepetida("Hace 3 min…"))
        coEvery { repository.receivePurchaseOrder("po-1", any(), true) } returns Result.success(Unit)
        var cerrada = false

        vm.receivePurchaseOrder("po-1", capturaDe(ordenDeDos.items, hoja), onSuccess = { cerrada = true }, onResuelta = { cerrada = true })
        assertEquals("Hace 3 min…", vm.recepcionRepetida.value!!.texto)
        assertTrue(!cerrada)
        assertNull(vm.errorMessage.value)

        // «Sí, llegaron otras», como lo hace la hoja: cierra la pregunta y manda su captura de AHORA.
        hoja["item-2"] = "1"
        vm.cerrarRepetida()
        vm.receivePurchaseOrder(
            "po-1", capturaDe(ordenDeDos.items, hoja), onSuccess = { cerrada = true }, onResuelta = { cerrada = true }, confirmarRepetida = true,
        )
        coVerify(exactly = 1) { repository.receivePurchaseOrder("po-1", otrasDos + tresDeAzucar.copy(receivedQuantity = 1), true) }
        assertNull(vm.recepcionRepetida.value)
        assertTrue(cerrada)
    }

    @Test
    fun `D1 Volver cierra la pregunta sin tocar la captura ni mandar nada y el encargado pone en cero lo repetido`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(ordenDeDos)
        val hoja = mutableMapOf("item-1" to "2", "item-2" to "3")
        coEvery { repository.receivePurchaseOrder("po-1", otrasDos + tresDeAzucar, false) } returns Result.failure(RecepcionRepetida("Hace 3 min…"))
        var cerrada = false

        vm.receivePurchaseOrder("po-1", capturaDe(ordenDeDos.items, hoja), onSuccess = { cerrada = true }, onResuelta = { cerrada = true })
        // «Volver», como lo hace la hoja: sólo cierra la pregunta.
        vm.cerrarRepetida()

        assertNull(vm.recepcionRepetida.value)
        assertTrue(!cerrada)
        assertEquals(ordenDeDos, vm.selectedPurchaseOrder.value)
        // La captura sigue entera y nada viajó solo (Codex r17 a r21).
        assertEquals(otrasDos + tresDeAzucar, capturaDe(ordenDeDos.items, hoja))
        coVerify(exactly = 1) { repository.receivePurchaseOrder(any(), any(), any()) }
        // ENCARGADO pone la Harina en 0: la siguiente «Confirmar recepcion» manda sólo el Azúcar.
        hoja["item-1"] = "0"
        assertEquals(listOf(tresDeAzucar), capturaDe(ordenDeDos.items, hoja))
    }

    @Test
    fun `r20 con una recepcion en camino la hoja sigue bloqueada y no se abre otra aunque otra operacion termine de guardar`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(ordenDeDos)
        val respuesta = CompletableDeferred<Result<Unit>>()
        coEvery { repository.receivePurchaseOrder("po-1", otrasDos, false) } coAnswers { respuesta.await() }
        coEvery { repository.updatePurchaseOrderStatus("po-2", "SENT", any(), any()) } returns Result.success(null)

        vm.receivePurchaseOrder("po-1", otrasDos)
        assertTrue(vm.recibiendo.value)
        // Otra operación termina y apaga el «Guardando» general: la recepción sigue en camino; la hoja y «Recibir mercancía» siguen apagados.
        vm.updatePurchaseOrderStatus("po-2", "SENT")
        assertTrue(!vm.isSaving.value)
        assertTrue(vm.recibiendo.value)

        respuesta.complete(Result.failure(RecepcionRepetida("Hace 3 min…")))
        assertTrue(!vm.recibiendo.value)
        assertEquals("Hace 3 min…", vm.recepcionRepetida.value!!.texto)
    }

    @Test
    fun `D14 al entrar la recepcion queda puesto el aviso de Stock recibido con el proveedor hasta que se ve`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(orden(0))
        coEvery { repository.receivePurchaseOrder("po-1", dos, false) } returns Result.success(Unit)

        vm.receivePurchaseOrder("po-1", dos)

        assertEquals(AvisoDeExito("¡Stock recibido!", "Proveedor"), vm.avisoDeExito.value)
        assertNull(vm.selectedPurchaseOrder.value)
        vm.avisoDeExitoVisto()
        assertNull(vm.avisoDeExito.value)
    }

    @Test
    fun `D14 sin saber si entro, repetida o rechazada no se festeja`() = runTest(scheduler) {
        listOf(
            RecepcionRepetida("Hace 3 min…"),
            RecepcionYaResuelta(NO_SUPIMOS_SI_SE_GUARDO, releida = true),
            Exception("La orden está cancelada"),
        ).forEach { fallo ->
            val vm = viewModel()
            coEvery { repository.receivePurchaseOrder("po-1", dos, false) } returns Result.failure(fallo)

            vm.receivePurchaseOrder("po-1", dos)

            assertNull(vm.avisoDeExito.value)
        }
    }
}
