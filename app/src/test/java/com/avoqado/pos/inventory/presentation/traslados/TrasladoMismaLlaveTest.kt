package com.avoqado.pos.inventory.presentation.traslados

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.inventory.data.transfers.DispatchTransferBody
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.ReceiveTransferBody
import com.avoqado.pos.inventory.data.transfers.RechazoDelServidor
import com.avoqado.pos.inventory.data.transfers.TransferListPage
import com.avoqado.pos.inventory.data.transfers.TransferRawMaterialRef
import com.avoqado.pos.inventory.data.transfers.TransferVenue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * hz:35560d5d:D1. El ENCARGADO recibe 4 de 10; el SERVIDOR lo guarda pero la respuesta se pierde; toca «Confirmar recepción»
 * otra vez. Con OTRA llave entraban 8. Regla (v3): la captura nace al abrir «Recibir» (o «¿Despachar traslado?») con su llave y la
 * versión del traslado que vio la persona; «Confirmar» otra vez repite las dos. Volver a abrir «Recibir» es otra entrega: otra llave
 * y la versión de ese momento; si es la misma cantidad de hace minutos, el SERVIDOR pregunta «¿Son otras?».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrasladoMismaLlaveTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val api = mockk<InterVenueTransferApi>(relaxed = true)
    private val llavesDeRecepcion = mutableListOf<String>()
    private val cuerposDeRecepcion = mutableListOf<ReceiveTransferBody>()
    private val llavesDeSalida = mutableListOf<String>()
    private val cuerposDeSalida = mutableListOf<DispatchTransferBody>()
    private var version = 3

    private fun detalle(id: String, status: String = "IN_TRANSIT", recibido: String = "0") = InterVenueTransferDetail(
        id = id,
        number = "TR-$id",
        mode = "PULL",
        status = status,
        sourceVenueId = "cedis",
        destinationVenueId = "venue-1",
        sourceVenue = TransferVenue(id = "cedis", name = "CEDIS"),
        destinationVenue = TransferVenue(id = "venue-1", name = "Centro"),
        version = version,
        items = listOf(
            InterVenueTransferItem(
                id = "item-$id",
                unit = "KILOGRAM",
                quantityRequested = "10",
                quantityDispatched = if (status == "APPROVED") "0" else "10",
                quantityReceived = recibido,
                sourceRawMaterial = TransferRawMaterialRef(id = "rm-src", name = "Clavo"),
                destinationRawMaterial = TransferRawMaterialRef(id = "rm-dst", name = "Clavo"),
            ),
        ),
    )

    private var estado = "IN_TRANSIT"

    @Before
    fun setup() {
        coEvery { api.list() } returns Result.success(TransferListPage())
        coEvery { api.get(any()) } answers { Result.success(detalle(firstArg(), estado)) }
        coEvery { api.receive(any(), capture(cuerposDeRecepcion), capture(llavesDeRecepcion)) } returns
            Result.failure(IOException("respuesta perdida"))
        coEvery { api.dispatch(any(), capture(cuerposDeSalida), capture(llavesDeSalida)) } returns
            Result.failure(IOException("respuesta perdida"))
    }

    private fun vm() = InterVenueTransfersViewModel(api, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    private fun recibir(vm: InterVenueTransfersViewModel, cantidad: String = "4") {
        vm.openReceive("t1")
        vm.updateReceiveLine("item-t1", cantidad)
    }

    private fun rechazo(codigo: String, cuerpo: String = """{"code":"$codigo","message":"x"}""", mensaje: String = "x") =
        Result.failure<InterVenueTransferDetail>(RechazoDelServidor(codigo, cuerpo, mensaje))

    @Test
    fun `Confirmar otra vez tras perder la respuesta repite la llave, la versión y lo capturado`() = runTest {
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        vm.submitReceive("t1")
        assertEquals(2, llavesDeRecepcion.size)
        assertEquals(llavesDeRecepcion[0], llavesDeRecepcion[1])
        assertEquals(cuerposDeRecepcion[0], cuerposDeRecepcion[1])
        assertEquals(3, cuerposDeRecepcion[0].expectedVersion)
        assertEquals(InterVenueTransfersViewModel.SIN_RED_AL_RECIBIR, vm.error.value)
    }

    @Test
    fun `volver a abrir Recibir es otra entrega - otra llave y la versión de ese momento (Codex r2 #2)`() = runTest {
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        // Sí había entrado: al volver al traslado se lee la versión 4.
        version = 4
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        assertNotEquals(llavesDeRecepcion[0], llavesDeRecepcion[1])
        assertEquals(4, cuerposDeRecepcion[1].expectedVersion)
    }

    @Test
    fun `una lectura del traslado que llega con la captura abierta no cambia su versión (Codex r3)`() = runTest {
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        // Llega una lectura del DETALLE con la versión 4 (la del envío que sí entró): la captura sigue con la que vio la persona.
        version = 4
        vm.openDetail("t1")
        assertEquals(4, vm.detail.value?.version)
        vm.submitReceive("t1")
        assertEquals(llavesDeRecepcion[0], llavesDeRecepcion[1])
        assertEquals(3, cuerposDeRecepcion[1].expectedVersion)
    }

    @Test
    fun `¿Son otras? pregunta sin soltar la captura - Sí, llegaron otras manda lo mismo con la confirmación`() = runTest {
        coEvery { api.receive(any(), capture(cuerposDeRecepcion), capture(llavesDeRecepcion)) } returnsMany listOf(
            rechazo(
                "RECEIVE_LOOKS_REPEATED",
                """{"code":"RECEIVE_LOOKS_REPEATED","message":"¿Son otras?","details":{"repetidos":[""" +
                    """{"itemId":"item-t1","nombre":"Clavo destino","cantidad":4,"unidad":"KILOGRAM","recibidoEn":"2026-12-11T10:00:00.000Z","por":"Ana"}]}}""",
            ),
            Result.success(detalle("t1", "PARTIALLY_RECEIVED", "8")),
        )
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        val pregunta = vm.repetida.value
        assertTrue(pregunta!!.texto, pregunta.texto.contains("ya se registraron 4 kg de Clavo destino, por Ana"))
        assertNull(vm.error.value)
        assertEquals(TrasladosScreen.Receive("t1"), vm.screen.value)

        // Mientras esperaba, el ENCARGADO corrigió el campo a 5: «Sí, llegaron otras» confirma las 4 de la pregunta (Codex r3 #2).
        vm.updateReceiveLine("item-t1", "5")
        vm.sonOtras("t1")
        assertEquals(llavesDeRecepcion[0], llavesDeRecepcion[1])
        assertEquals(cuerposDeRecepcion[0].copy(confirmarRepetida = true), cuerposDeRecepcion[1])
        assertNull(cuerposDeRecepcion[0].confirmarRepetida)
        assertNull(vm.repetida.value)
        assertEquals(TrasladosScreen.Detail("t1"), vm.screen.value)
    }

    @Test
    fun `mientras se envía no se editan las cantidades - Sí, llegaron otras confirma lo que se ve (Codex r4 #3)`() = runTest {
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<InterVenueTransferDetail>>()
        coEvery { api.receive(any(), capture(cuerposDeRecepcion), capture(llavesDeRecepcion)) } coAnswers { respuesta.await() } andThen
            Result.success(detalle("t1", "PARTIALLY_RECEIVED", "8"))
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        assertTrue(vm.isMutating.value)
        // El ENCARGADO intenta corregir a 2 con el envío en el aire: el campo no cambia.
        vm.updateReceiveLine("item-t1", "2")
        assertEquals("4", vm.receiveLines.value.single().quantityText)
        respuesta.complete(rechazo("RECEIVE_LOOKS_REPEATED"))
        vm.sonOtras("t1")
        assertEquals(4.0, cuerposDeRecepcion[1].items.single().quantity, 0.0)
    }

    @Test
    fun `¿Son otras? - Volver no manda nada y deja la captura para poner en 0 lo repetido (Codex r3 #4)`() = runTest {
        coEvery { api.receive(any(), capture(cuerposDeRecepcion), capture(llavesDeRecepcion)) } returns rechazo("RECEIVE_LOOKS_REPEATED")
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        vm.cerrarRepetida()
        assertEquals(1, llavesDeRecepcion.size)
        assertNull(vm.repetida.value)
        assertEquals(TrasladosScreen.Receive("t1"), vm.screen.value)
        assertEquals("4", vm.receiveLines.value.single().quantityText)
    }

    @Test
    fun `el traslado cambió - vuelve al traslado al día con el texto del SERVIDOR y la siguiente captura es otra`() = runTest {
        coEvery { api.receive(any(), capture(cuerposDeRecepcion), capture(llavesDeRecepcion)) } returnsMany listOf(
            rechazo("TRANSFER_CHANGED", mensaje = "Este traslado cambió mientras capturabas"),
            Result.failure(IOException("x")),
        )
        val vm = vm()
        vm.openDetail("t1")
        recibir(vm)
        vm.submitReceive("t1")
        assertEquals("Este traslado cambió mientras capturabas", vm.error.value)
        assertEquals(TrasladosScreen.Detail("t1"), vm.screen.value)
        coVerify(exactly = 2) { api.get("t1") }

        recibir(vm)
        vm.submitReceive("t1")
        assertNotEquals(llavesDeRecepcion[0], llavesDeRecepcion[1])
    }

    @Test
    fun `Despachar otra vez tras perder la respuesta repite la llave y la versión vista al abrir la ventana`() = runTest {
        estado = "APPROVED"
        val vm = vm()
        vm.openDetail("t1")
        vm.abrirDespacho()
        vm.dispatchAll("t1")
        assertEquals(InterVenueTransfersViewModel.SIN_RED_AL_DESPACHAR, vm.error.value)
        vm.abrirDespacho()
        vm.dispatchAll("t1")
        assertEquals(llavesDeSalida[0], llavesDeSalida[1])
        assertEquals(3, cuerposDeSalida[0].expectedVersion)
        assertEquals(cuerposDeSalida[0], cuerposDeSalida[1])
    }

    @Test
    fun `Despachar con el traslado ya en otra versión es otra captura`() = runTest {
        estado = "APPROVED"
        val vm = vm()
        vm.openDetail("t1")
        vm.abrirDespacho()
        vm.dispatchAll("t1")
        version = 4
        vm.openDetail("t1")
        vm.abrirDespacho()
        vm.dispatchAll("t1")
        assertNotEquals(llavesDeSalida[0], llavesDeSalida[1])
        assertEquals(4, cuerposDeSalida[1].expectedVersion)
    }
}
