package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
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
 * el SERVIDOR dice que no (409). El texto salía, pero el detalle seguía en «Aprobado». Sólo tras ese 409 se vuelve a leer:
 * un 403, un fallo local o la falta de red no prueban que el traslado cambió (Codex r1).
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

    @Test
    fun `409 del servidor - el detalle se vuelve a leer y dice la verdad`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returnsMany listOf(Result.success(traslado("APPROVED")), Result.success(traslado("CANCELLED")))
        coEvery { api.approve(any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")
        assertEquals("APPROVED", vm.detail.value?.status)

        vm.approve("tr-1")

        assertEquals("CANCELLED", vm.detail.value?.status)
        assertEquals(rechazo, vm.error.value)
        assertEquals(false, vm.isMutating.value)
    }

    @Test
    fun `409 al recibir - sale del formulario y enseña el traslado como quedo`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returnsMany listOf(Result.success(traslado("IN_TRANSIT")), Result.success(traslado("COMPLETED")))
        coEvery { api.receive(any(), any()) } returns Result.failure(TrasladoYaCambio("No se puede recibir este traslado: ya está recibido."))
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.openReceive("tr-1")

        vm.submitReceive("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertEquals("COMPLETED", vm.detail.value?.status)
    }

    @Test
    fun `un rechazo que no es 409 (permiso, fallo local) no vuelve a leer`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.approve(any()) } returns Result.failure(IllegalStateException("No tienes permiso"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.approve("tr-1")

        coVerify(exactly = 1) { api.get("tr-1") }
        assertEquals("No tienes permiso", vm.error.value)
    }

    @Test
    fun `sin red no se vuelve a leer y el aviso de sin conexion no se pisa`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.approve(any()) } returns Result.failure(IOException("Failed to connect"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.approve("tr-1")

        coVerify(exactly = 1) { api.get("tr-1") }
        assertEquals("Sin conexión. Revisa la red y mira cómo quedó el traslado antes de repetir.", vm.error.value)
    }

    @Test
    fun `si ya saliste a otra pantalla, la lectura tardia no pisa lo que estas viendo`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.list() } returns Result.success(TransferListPage())
        var lecturas = 0
        coEvery { api.get("tr-1") } coAnswers {
            if (++lecturas == 1) Result.success(traslado("APPROVED")) else { puerta.await(); Result.success(traslado("CANCELLED")) }
        }
        coEvery { api.approve(any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.approve("tr-1") // la relectura queda esperando la puerta
        vm.openList() // el encargado sale a la lista

        puerta.complete(Unit)

        assertNull(vm.detail.value)
        assertEquals(TrasladosScreen.List, vm.screen.value)
    }
}
