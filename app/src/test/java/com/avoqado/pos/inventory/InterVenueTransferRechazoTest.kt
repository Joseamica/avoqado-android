package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferListItem
import com.avoqado.pos.inventory.data.transfers.esRechazoPorTrasladoYaCambiado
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * D2 (hz:385fe583): la tablet enseña un traslado «Aprobado», otro encargado lo cancela en el panel, y al tocar «Despachar»
 * el SERVIDOR dice que no (409 con su código y el estado actual). El texto salía, pero el detalle seguía en «Aprobado».
 * Ahora sale el aviso y la tablet vuelve a la lista, que se recarga; al abrir otra vez el traslado llega completo y con
 * su estado real (dirección A del founder tras Codex r3). Un 403, otro 409 (falta de existencia) o la falta de red no
 * prueban que el traslado cambió: ahí la pantalla no se mueve (Codex r1 y r2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InterVenueTransferRechazoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)
    private val venue = TransferVenue(id = "venue-1", name = "Sucursal Centro")
    private val rechazo = "No se puede despachar este traslado: ya está cancelado."

    private fun traslado(estado: String) = InterVenueTransferDetail(
        id = "tr-1",
        number = "TR-001",
        mode = "REQUEST",
        status = estado,
        sourceVenueId = "venue-2",
        destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "venue-2", name = "Almacén"),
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

    // venue-2 es el ORIGEN (ahí aparece «Despachar»); venue-1 el DESTINO (ahí aparece «Recibir»).
    private fun viewModel(venueId: String = "venue-2"): InterVenueTransfersViewModel {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns venueId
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
        sourceVenue = TransferVenue(id = "venue-2", name = "Almacén"),
        destinationVenue = venue,
    )

    @Test
    fun `409 al despachar - aviso y la tablet vuelve a la lista recargada`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage(items = listOf(fila("CANCELLED"))))
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals(TrasladosScreen.List, vm.screen.value)
        assertNull(vm.detail.value)
        assertEquals(rechazo, vm.error.value)
        assertEquals(false, vm.isMutating.value)
        assertEquals("CANCELLED", vm.transfers.value.single().status)
        coVerify(exactly = 1) { api.list() }
    }

    @Test
    fun `409 al recibir - sale del formulario a la lista`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("IN_TRANSIT"))
        coEvery { api.receive(any(), any(), any()) } returns
            Result.failure(TrasladoYaCambio("No se puede recibir este traslado: ya está recibido."))
        val vm = viewModel(venueId = "venue-1")
        vm.openDetail("tr-1")
        vm.openReceive("tr-1")

        vm.submitReceive("tr-1")

        assertEquals(TrasladosScreen.List, vm.screen.value)
        assertNull(vm.detail.value)
    }

    @Test
    fun `al volver a abrir el traslado se lee completo con su estado real`() = runTest {
        var lecturas = 0
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } coAnswers { Result.success(traslado(if (++lecturas == 1) "APPROVED" else "CANCELLED")) }
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.dispatchAll("tr-1")

        vm.openDetail("tr-1")

        assertEquals("CANCELLED", vm.detail.value?.status)
    }

    @Test
    fun `un rechazo que no dice que el traslado cambio (permiso, falta de existencia) deja la pantalla igual`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(IllegalStateException("Existencia insuficiente para despachar"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertEquals("APPROVED", vm.detail.value?.status)
        assertEquals("Existencia insuficiente para despachar", vm.error.value)
    }

    @Test
    fun `sin red la pantalla no se mueve y el aviso dice que mire como quedo`() = runTest {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(IOException("Failed to connect"))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals(TrasladosScreen.Detail("tr-1"), vm.screen.value)
        assertEquals("APPROVED", vm.detail.value?.status)
        // Despachar repite su llave (hz:35560d5d:D1): el aviso dice que se puede volver a tocar sin que salga dos veces.
        assertEquals(InterVenueTransfersViewModel.SIN_RED_AL_DESPACHAR, vm.error.value)
    }

    @Test
    fun `si ya abriste otro traslado, el rechazo tardio del primero no te saca de ahi`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.get("tr-2") } returns Result.success(traslado("APPROVED").copy(id = "tr-2", number = "TR-002"))
        coEvery { api.dispatch(any(), any(), any()) } coAnswers { puerta.await(); Result.failure(TrasladoYaCambio(rechazo)) }
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.dispatchAll("tr-1") // el rechazo queda esperando la puerta
        vm.openList()
        vm.openDetail("tr-2")

        puerta.complete(Unit)

        assertEquals(TrasladosScreen.Detail("tr-2"), vm.screen.value)
        assertEquals("tr-2", vm.detail.value?.id)
        assertEquals(rechazo, vm.error.value)
    }

    @Test
    fun `si la recarga de la lista falla, el aviso del rechazo no se tapa`() = runTest {
        coEvery { api.list() } returns Result.failure(IOException("Failed to connect"))
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")

        vm.dispatchAll("tr-1")

        assertEquals(TrasladosScreen.List, vm.screen.value)
        assertEquals("$rechazo\n\nLa lista no se pudo actualizar. Sin conexión. Revisa la red e inténtalo de nuevo.", vm.error.value)
    }

    @Test
    fun `una lectura vieja del detalle que falla no cambia el aviso del rechazo`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } coAnswers {
            if (++lecturas == 2) { vieja.await(); Result.failure(IOException("504")) } else Result.success(traslado("APPROVED"))
        }
        val despacho = CompletableDeferred<Unit>()
        coEvery { api.dispatch(any(), any(), any()) } coAnswers { despacho.await(); Result.failure(TrasladoYaCambio(rechazo)) }
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.dispatchAll("tr-1") // el despacho queda esperando
        vm.openList()
        vm.openDetail("tr-1") // reabre el mismo folio: esta lectura se queda en camino
        despacho.complete(Unit) // llega el 409 y vuelve a la lista

        vieja.complete(Unit) // la lectura vieja falla después

        assertEquals(TrasladosScreen.List, vm.screen.value)
        assertEquals(rechazo, vm.error.value)
    }

    @Test
    fun `una lista vieja que llega tarde no pisa la recien recargada`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { api.list() } coAnswers {
            if (++lecturas == 1) { vieja.await(); Result.success(TransferListPage(items = listOf(fila("APPROVED")))) }
            else Result.success(TransferListPage(items = listOf(fila("CANCELLED"))))
        }
        val vm = viewModel()
        vm.refresh() // queda esperando
        vm.refresh() // la nueva llega primero

        vieja.complete(Unit)

        assertEquals("CANCELLED", vm.transfers.value.single().status)
    }

    @Test
    fun `una lectura vieja del detalle no regresa el estado despues de reabrirlo`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get("tr-1") } coAnswers {
            if (++lecturas == 1) { vieja.await(); Result.success(traslado("IN_TRANSIT")) }
            else Result.success(traslado("RECEIVED"))
        }
        val vm = viewModel(venueId = "venue-1")
        vm.openDetail("tr-1") // la primera lectura se queda en camino
        vm.openList()
        vm.openDetail("tr-1")

        vieja.complete(Unit)

        assertEquals("RECEIVED", vm.detail.value?.status)
    }

    @Test
    fun `Entendido sobre el aviso viejo no borra lo que se le sumo despues`() = runTest {
        val recarga = CompletableDeferred<Unit>()
        coEvery { api.list() } coAnswers { recarga.await(); Result.failure(IOException("504")) }
        coEvery { api.get("tr-1") } returns Result.success(traslado("APPROVED"))
        coEvery { api.dispatch(any(), any(), any()) } returns Result.failure(TrasladoYaCambio(rechazo))
        val vm = viewModel()
        vm.openDetail("tr-1")
        vm.dispatchAll("tr-1") // sale el aviso y la recarga queda en camino
        recarga.complete(Unit) // la recarga falla y se suma al aviso

        vm.consumeError(rechazo) // el encargado tocó «Entendido» sobre el texto que vio

        assertEquals("$rechazo\n\nLa lista no se pudo actualizar. Sin conexión. Revisa la red e inténtalo de nuevo.", vm.error.value)
        vm.consumeError(vm.error.value)
        assertNull(vm.error.value)
    }

    @Test
    fun `una lista descartada no apaga el cargando de la mas nueva`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        val nueva = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { api.list() } coAnswers {
            if (++lecturas == 1) vieja.await() else nueva.await()
            Result.success(TransferListPage(items = listOf(fila("APPROVED"))))
        }
        val vm = viewModel()
        vm.refresh()
        vm.refresh()

        vieja.complete(Unit)
        assertTrue(vm.isLoading.value)
        nueva.complete(Unit)
        assertFalse(vm.isLoading.value)
    }

    @Test
    fun `solo el 409 con su codigo dice que el traslado cambio`() {
        assertTrue(esRechazoPorTrasladoYaCambiado("""{"message":"x","code":"TRANSFER_STATE_CHANGED","details":{"status":"CANCELLED"}}"""))
        assertTrue(esRechazoPorTrasladoYaCambiado("""{"message":"x","code":"TRANSFER_STATE_CHANGED"}"""))
        assertFalse(esRechazoPorTrasladoYaCambiado("""{"message":"Existencia insuficiente"}"""))
        assertFalse(esRechazoPorTrasladoYaCambiado("""{"message":"x","code":"OTRO"}"""))
        assertFalse(esRechazoPorTrasladoYaCambiado("no es json"))
    }
}
