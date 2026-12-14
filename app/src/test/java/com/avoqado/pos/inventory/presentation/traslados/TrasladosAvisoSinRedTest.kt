package com.avoqado.pos.inventory.presentation.traslados

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.TransferRawMaterialRef
import com.avoqado.pos.inventory.data.transfers.TransferVenue
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/** Sin red, Traslados avisa en español: antes salía «Failed to connect to /127.0.0.1:3008» (hz:def4cf7a:D1). */
@OptIn(ExperimentalCoroutinesApi::class)
class TrasladosAvisoSinRedTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)

    private fun vm() = InterVenueTransfersViewModel(api, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    private fun avisoAlAprobar(fallo: Exception): String? {
        coEvery { api.approve(any()) } returns Result.failure(fallo)
        return vm().also { it.approve("t1") }.error.value
    }

    @Test
    fun `una acción sin red pide mirar el traslado antes de repetir, también si se perdió la respuesta`() = runTest {
        val esperado = "Sin conexión. Revisa la red y mira cómo quedó el traslado antes de repetir."
        assertEquals(esperado, avisoAlAprobar(ConnectException("Failed to connect to /127.0.0.1:3008")))
        assertEquals(esperado, avisoAlAprobar(SocketTimeoutException("timeout")))
        assertEquals(esperado, avisoAlAprobar(IOException("unexpected end of stream on http://x/...")))
    }

    @Test
    fun `lo que el servidor rechaza se dice tal cual`() = runTest {
        assertEquals("No hay existencia de Harina", avisoAlAprobar(IllegalStateException("No hay existencia de Harina")))
    }

    @Test
    fun `leer sin red sólo pide intentar de nuevo`() = runTest {
        coEvery { api.list() } returns Result.failure(ConnectException("Failed to connect to /127.0.0.1:3008"))
        assertEquals("Sin conexión. Revisa la red e inténtalo de nuevo.", vm().also { it.refresh() }.error.value)
    }

    @Test
    fun `lo que falta por recibir (3 - 2,1) se propone como 0,9 y se puede confirmar`() = runTest {
        val ref = TransferRawMaterialRef(id = "rm", name = "Harina")
        coEvery { api.get(any()) } returns Result.success(
            InterVenueTransferDetail(
                id = "t1", number = "TR-1", mode = "PULL", status = "PARTIALLY_RECEIVED",
                sourceVenueId = "a", destinationVenueId = "b",
                sourceVenue = TransferVenue(id = "a", name = "CEDIS"),
                destinationVenue = TransferVenue(id = "b", name = "Centro"),
                items = listOf(
                    InterVenueTransferItem(
                        id = "i", unit = "KILOGRAM", quantityRequested = "3", quantityDispatched = "3", quantityReceived = "2.1",
                        sourceRawMaterial = ref, destinationRawMaterial = ref,
                    ),
                ),
            ),
        )
        coEvery { api.receive(any(), any(), any()) } returns Result.failure(ConnectException())
        val vm = vm()
        vm.openDetail("t1")
        vm.openReceive("t1")
        assertEquals("0.9", vm.receiveLines.value.single().quantityText)
        assertEquals(true, vm.submitReceive("t1"))

        vm.updateReceiveLine("i", "2")
        assertEquals(false, vm.submitReceive("t1"))
        assertEquals("No puedes recibir más de lo que falta de Harina (0.9 kg)", vm.error.value)
    }
}
