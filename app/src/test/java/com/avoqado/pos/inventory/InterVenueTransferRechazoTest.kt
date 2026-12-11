package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferListItem
import com.avoqado.pos.inventory.data.transfers.estadoActualDelRechazo
import com.avoqado.pos.inventory.data.transfers.TransferRawMaterialRef
import com.avoqado.pos.inventory.data.transfers.TransferListPage
import com.avoqado.pos.inventory.data.transfers.TransferVenue
import com.avoqado.pos.inventory.data.transfers.TrasladoYaCambio
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.traslados.InterVenueTransfersViewModel
import com.avoqado.pos.inventory.presentation.traslados.TrasladosScreen
import com.avoqado.pos.pos.data.ProductsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * D2 (hz:385fe583): la tablet enseña un traslado «Aprobado», otro encargado lo cancela en el panel, y al tocar «Despachar»
 * el SERVIDOR dice que no (409 con su código y el estado actual). El texto salía, pero el detalle seguía en «Aprobado».
 * Ahora el estado del rechazo se pone en pantalla sin otra lectura; un 403, otro 409 (falta de existencia) o la falta de
 * red no prueban que el traslado cambió (Codex r1 y r2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InterVenueTransferRechazoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)
    private val venue = TransferVenue(id = "venue-1", name = "BAE Centro")
    private val rechazo = "No se puede despachar este traslado: ya está cancelado."

    private fun traslado(estado: String) = InterVenueTransferDetail(
        id = "tr-1",
        number = "TR-001",
        mode = "REQUEST",
        status = estado,
        sourceVenueId = "venue-2",
        destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "venue-2", name = "CEDIS"),
        destinationVenue = venue,
        items = listOf(
            InterVenueTransferItem(
                id = "item-1",
                unit = "KILOGRAM",
                quantityRequested = "10",
                quantityDispatched = "10",
                sourceRawMaterial = TransferRawMaterialRef(id = "rm-src", name = "Champiñones"),
                destinationRawMaterial = TransferRawMaterialRef(id = "rm-dst", name = "Champiñones"),
            ),
        ),
    )

    private fun viewModel(): InterVenueTransfersViewModel {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "venue-1"
        return InterVenueTransfersViewModel(
            api = api,
            secureStorage = storage,
            roleManager = mockk(relaxed = true),
            stockRefresher = StockRefresher(mockk<InventoryRepository>(relaxed = true), mockk<ProductsRepository>(relaxed = true)),
        )
    }

    private fun fila(estado: String) = InterVenueTransferListItem(
        id = "tr-1",
        number = "TR-001",
        mode = "REQUEST",
        status = estado,
        sourceVenueId = "venue-2",
        destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "venue-2", name = "CEDIS"),
        destinationVenue = venue,
    )

    @Test
    fun `409 al despachar - el estado que manda el servidor se pone en pantalla sin otra lectura`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo, "CANCELLED"))
        val vm = viewModel()
        vm.openDetail("tr-1")
        assertEquals("APPROVED", vm.detail.value?.status)

        vm.dispatchAll("tr-1")

        assertEquals("CANCELLED", vm.detail.value?.status)
        assertEquals(rechazo, vm.error.value)
        assertEquals(false, vm.isMutating.value)
        coVerify(exactly = 1) { api.get("tr-1") }
    }

    @Test
    fun `409 al recibir - sale del formulario y enseña el estado que dijo el servidor`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("IN_TRANSIT"))
        coEvery { api.receive(any(), any()) } returns
            Result.failure(TrasladoYaCambio("No se puede recibir este traslado: ya está recibido.", "COMPLETED"))
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.openReceive("tr-1")

        vm.submitReceive("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertEquals("COMPLETED", vm.detail.value?.status)
        coVerify(exactly = 1) { api.get("tr-1") }
    }

    @Test
    fun `409 - la fila de la lista tambien queda con el estado real`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage(items = listOf(fila("APPROVED"))))
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo, "CANCELLED"))
        val vm = viewModel()
        vm.refresh()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals("CANCELLED", vm.transfers.value.single().status)
    }

    @Test
    fun `una lectura vieja del mismo traslado no vuelve a poner el estado anterior`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.list() } returns Result.success(TransferListPage())
        var lecturas = 0
        coEvery { api.get("tr-1") } coAnswers {
            if (++lecturas == 1) Result.success(traslado("APPROVED")) else { puerta.await(); Result.success(traslado("APPROVED")) }
        }
        coEvery { api.dispatch(any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo, "CANCELLED"))
        val vm = viewModel()
        vm.openDetail("tr-1") // primera lectura: APPROVED
        vm.openDetail("tr-1") // segunda lectura queda esperando la puerta

        vm.dispatchAll("tr-1")
        puerta.complete(Unit) // llega tarde, con el estado de antes

        assertEquals("CANCELLED", vm.detail.value?.status)
    }

    @Test
    fun `un rechazo que no dice que el traslado cambio (permiso, falta de existencia) no toca el estado`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any()) } returns Result.failure(IllegalStateException("Existencia insuficiente para despachar"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals("APPROVED", vm.detail.value?.status)
        assertEquals("Existencia insuficiente para despachar", vm.error.value)
        coVerify(exactly = 1) { api.get("tr-1") }
    }

    @Test
    fun `sin red el estado no cambia y el aviso dice que mire como quedo`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any()) } returns Result.failure(IOException("Failed to connect"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals("APPROVED", vm.detail.value?.status)
        assertEquals("Sin conexión. Revisa la red y mira cómo quedó el traslado antes de repetir.", vm.error.value)
    }

    @Test
    fun `si ya saliste a otra pantalla, el rechazo tardio no pisa lo que estas viendo`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any()) } coAnswers { puerta.await(); Result.failure(TrasladoYaCambio(rechazo, "CANCELLED")) }
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.dispatchAll("tr-1") // el rechazo queda esperando la puerta
        vm.openList() // el encargado sale a la lista

        puerta.complete(Unit)

        assertNull(vm.detail.value)
        assertEquals(TrasladosScreen.List, vm.screen.value)
    }

    @Test
    fun `el cuerpo del 409 con codigo trae el estado y cualquier otro cuerpo no`() {
        assertEquals(
            "CANCELLED",
            estadoActualDelRechazo("""{"message":"x","code":"TRANSFER_STATE_CHANGED","details":{"status":"CANCELLED"}}"""),
        )
        assertNull(estadoActualDelRechazo("""{"message":"Existencia insuficiente"}"""))
        assertNull(estadoActualDelRechazo("""{"message":"x","code":"OTRO","details":{"status":"CANCELLED"}}"""))
        assertNull(estadoActualDelRechazo("no es json"))
    }
}
