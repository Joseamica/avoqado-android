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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:385fe583:D3 (Codex r1): «Recibir…» se arma con el traslado leído de nuevo, no con el que la pantalla tenía abierto.
 * Si en el panel cerraron la diferencia mientras tanto, se propone sólo lo que todavía puede llegar.
 */
class RecibirTrasladoConDiferenciaTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)

    private fun detalle(cerrado: String?, recibido: String = "1") = InterVenueTransferDetail(
        id = "tr-1", number = "TR-1", mode = "PULL", status = "PARTIALLY_RECEIVED",
        sourceVenueId = "venue-2", destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "venue-2", name = "CEDIS"),
        destinationVenue = TransferVenue(id = "venue-1", name = "Tienda"),
        items = listOf(
            InterVenueTransferItem(
                id = "item-1", unit = "KILOGRAM",
                quantityRequested = "3", quantityDispatched = "3", quantityReceived = recibido,
                sourceRawMaterial = TransferRawMaterialRef(id = "s", name = "Harina"),
                destinationRawMaterial = TransferRawMaterialRef(id = "d", name = "Harina"),
            ),
        ),
        varianceResolutions = cerrado?.let {
            listOf(TransferVarianceResolution(listOf(TransferVarianceLine("item-1", it, "LOST_IN_TRANSIT"))))
        }.orEmpty(),
    )

    private fun viewModel(): InterVenueTransfersViewModel {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "venue-1"
        coEvery { api.list() } returns Result.success(TransferListPage())
        return InterVenueTransfersViewModel(api = api, secureStorage = storage, roleManager = mockk(relaxed = true), stockRefresher = mockk(relaxed = true))
    }

    @Test
    fun `si el panel cerró la diferencia con la pantalla abierta, Recibir propone sólo lo que falta`() = runTest {
        val vm = viewModel()
        coEvery { api.get("tr-1") } returns Result.success(detalle(cerrado = null))
        vm.openDetail("tr-1")
        // Mientras la ENCARGADA mira el detalle, el GERENTE cierra 1 kg perdido en el panel.
        coEvery { api.get("tr-1") } returns Result.success(detalle(cerrado = "1"))

        vm.openReceive("tr-1")

        assertEquals(TrasladosScreen.Receive("tr-1"), vm.screen.value)
        assertEquals(1.0, vm.receiveLines.value.single().dispatched, 0.0)
        assertEquals("1", vm.receiveLines.value.single().quantityText)
    }

    @Test
    fun `sin nada por recibir no abre un formulario vacío y lo dice`() = runTest {
        val vm = viewModel()
        coEvery { api.get("tr-1") } returns Result.success(detalle(cerrado = null))
        vm.openDetail("tr-1")
        coEvery { api.get("tr-1") } returns Result.success(detalle(cerrado = "2"))

        vm.openReceive("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertTrue(vm.error.value.orEmpty().contains("no queda nada por recibir"))
    }

    @Test
    fun `sin red abre Recibir con lo que ya tenía la pantalla`() = runTest {
        val vm = viewModel()
        coEvery { api.get("tr-1") } returns Result.success(detalle(cerrado = null))
        vm.openDetail("tr-1")
        coEvery { api.get("tr-1") } returns Result.failure(java.io.IOException("sin red"))

        vm.openReceive("tr-1")

        assertEquals(TrasladosScreen.Receive("tr-1"), vm.screen.value)
        assertEquals(2.0, vm.receiveLines.value.single().dispatched, 0.0)
    }
}
