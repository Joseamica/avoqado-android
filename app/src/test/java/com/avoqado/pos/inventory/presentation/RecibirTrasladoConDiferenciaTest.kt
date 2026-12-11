package com.avoqado.pos.inventory.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.TransferListPage
import com.avoqado.pos.inventory.data.transfers.TransferRawMaterialRef
import com.avoqado.pos.inventory.data.transfers.TransferVarianceLine
import com.avoqado.pos.inventory.data.transfers.TransferVarianceResolution
import com.avoqado.pos.inventory.data.transfers.TransferVenue
import com.avoqado.pos.inventory.presentation.traslados.InterVenueTransfersViewModel
import com.avoqado.pos.inventory.presentation.traslados.TrasladosScreen
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** hz:385fe583:D3: «Recibir…» propone sólo lo que todavía puede llegar, y sin nada pendiente no abre un formulario vacío. */
class RecibirTrasladoConDiferenciaTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)

    private fun detalle(cerrado: String?) = InterVenueTransferDetail(
        id = "tr-1", number = "TR-1", mode = "PULL", status = "PARTIALLY_RECEIVED",
        sourceVenueId = "venue-2", destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "venue-2", name = "CEDIS"),
        destinationVenue = TransferVenue(id = "venue-1", name = "Tienda"),
        items = listOf(
            InterVenueTransferItem(
                id = "item-1", unit = "KILOGRAM",
                quantityRequested = "3", quantityDispatched = "3", quantityReceived = "1",
                sourceRawMaterial = TransferRawMaterialRef(id = "s", name = "Harina"),
                destinationRawMaterial = TransferRawMaterialRef(id = "d", name = "Harina"),
            ),
        ),
        varianceResolutions = cerrado?.let {
            listOf(TransferVarianceResolution(listOf(TransferVarianceLine("item-1", it, "LOST_IN_TRANSIT"))))
        }.orEmpty(),
    )

    private fun viewModel(d: InterVenueTransferDetail): InterVenueTransfersViewModel {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "venue-1"
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(d)
        return InterVenueTransfersViewModel(api = api, secureStorage = storage, roleManager = mockk(relaxed = true), stockRefresher = mockk(relaxed = true))
    }

    @Test
    fun `con 1 kg cerrado como perdido, Recibir propone sólo el que falta`() = runTest {
        val vm = viewModel(detalle(cerrado = "1"))
        vm.openDetail("tr-1")

        vm.openReceive("tr-1")

        assertEquals(TrasladosScreen.Receive("tr-1"), vm.screen.value)
        assertEquals(1.0, vm.receiveLines.value.single().dispatched, 0.0)
        assertEquals("1", vm.receiveLines.value.single().quantityText)
        coVerify(exactly = 1) { api.get("tr-1") } // abre al instante, sin otra lectura
    }

    @Test
    fun `sin nada por recibir no abre un formulario vacío y lo dice`() = runTest {
        val vm = viewModel(detalle(cerrado = "2"))
        vm.openDetail("tr-1")

        vm.openReceive("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertEquals("De este traslado ya no queda nada por recibir.", vm.error.value)
    }
}
