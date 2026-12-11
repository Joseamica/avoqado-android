package com.avoqado.pos.inventory.data.transfers

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Traslados entre sucursales (CEDIS) — la máquina de estados espeja EXACTAMENTE
 * ALLOWED_ACTIONS de avoqado-server/src/services/dashboard/interVenueTransfer.domain.ts,
 * más el lado (origen/destino) que puede ejecutar cada acción.
 */
class InterVenueTransferModelsTest {

    // MARK: - Máquina de estados: origen

    @Test
    fun `REQUESTED como origen ofrece aprobar, rechazar y cancelar`() {
        val actions = availableTransferActions(TransferStatus.REQUESTED, isSource = true, isDestination = false)
        assertEquals(setOf(TransferAction.APPROVE, TransferAction.REJECT, TransferAction.CANCEL), actions)
    }

    @Test
    fun `APPROVED como origen ofrece despachar y cancelar`() {
        val actions = availableTransferActions(TransferStatus.APPROVED, isSource = true, isDestination = false)
        assertEquals(setOf(TransferAction.DISPATCH, TransferAction.CANCEL), actions)
    }

    @Test
    fun `IN_TRANSIT como origen no ofrece nada — recibir es del destino`() {
        val actions = availableTransferActions(TransferStatus.IN_TRANSIT, isSource = true, isDestination = false)
        assertTrue(actions.isEmpty())
    }

    // MARK: - Máquina de estados: destino

    @Test
    fun `REQUESTED como destino solo puede cancelar su solicitud`() {
        val actions = availableTransferActions(TransferStatus.REQUESTED, isSource = false, isDestination = true)
        assertEquals(setOf(TransferAction.CANCEL), actions)
    }

    @Test
    fun `IN_TRANSIT y PARTIALLY_RECEIVED como destino ofrecen recibir`() {
        for (status in listOf(TransferStatus.IN_TRANSIT, TransferStatus.PARTIALLY_RECEIVED)) {
            val actions = availableTransferActions(status, isSource = false, isDestination = true)
            assertEquals("status=$status", setOf(TransferAction.RECEIVE), actions)
        }
    }

    // MARK: - Estados terminales y terceros

    @Test
    fun `estados terminales no ofrecen acciones para nadie`() {
        val terminal = listOf(
            TransferStatus.COMPLETED,
            TransferStatus.COMPLETED_WITH_VARIANCE,
            TransferStatus.REJECTED,
            TransferStatus.CANCELLED,
        )
        for (status in terminal) {
            assertTrue("origen/$status", availableTransferActions(status, true, false).isEmpty())
            assertTrue("destino/$status", availableTransferActions(status, false, true).isEmpty())
        }
    }

    @Test
    fun `un venue que no es origen ni destino nunca ve acciones`() {
        for (status in listOf(TransferStatus.REQUESTED, TransferStatus.APPROVED, TransferStatus.IN_TRANSIT)) {
            assertTrue(availableTransferActions(status, isSource = false, isDestination = false).isEmpty())
        }
    }

    @Test
    fun `un estado futuro desconocido degrada a cero acciones, nunca revienta`() {
        assertTrue(availableTransferActions("ESTADO_NUEVO_V2", isSource = true, isDestination = true).isEmpty())
        // Y la etiqueta lo muestra tal cual en lugar de tronar:
        assertEquals("ESTADO_NUEVO_V2", TransferStatus.label("ESTADO_NUEVO_V2"))
    }

    // MARK: - Parsing del wire (cantidades como String, envelope tolerante)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun `el detalle parsea el wire real con cantidades string y campos extra`() {
        val raw = """
            {
              "id": "t1", "number": "TR-20260723-ABC", "mode": "PULL", "status": "IN_TRANSIT",
              "sourceVenueId": "vA", "destinationVenueId": "vB",
              "sourceVenue": {"id":"vA","name":"El Atole","operationalRole":"HYBRID","salesEnabled":true},
              "destinationVenue": {"id":"vB","name":"La Ribera","operationalRole":"STORE"},
              "campoFuturo": {"x": 1},
              "items": [{
                "id":"i1","unit":"KILOGRAM","quantityRequested":"2","quantityDispatched":"2.000",
                "quantityReceived":"0","quantityVarianceResolved":"0",
                "sourceRawMaterial":{"id":"rmA","name":"Piña","sku":"PIN-01","unit":"KILOGRAM"},
                "destinationRawMaterial":{"id":"rmB","name":"Piña","sku":"PIN-02","unit":"KILOGRAM"},
                "allocations":[{"ignorado":true}]
              }]
            }
        """.trimIndent()
        val detail = json.decodeFromString(InterVenueTransferDetail.serializer(), raw)
        assertEquals("TR-20260723-ABC", detail.number)
        assertEquals(1, detail.items.size)
        assertEquals("2.000", detail.items.first().quantityDispatched)
        assertEquals("HYBRID", detail.sourceVenue.operationalRole)
    }

    @Test
    fun `la pagina de lista parsea con defaults cuando faltan campos opcionales`() {
        val raw = """
            {"items":[{"id":"t1","number":"TR-1","mode":"PULL","status":"REQUESTED",
              "sourceVenueId":"vA","destinationVenueId":"vB",
              "sourceVenue":{"id":"vA","name":"A"},"destinationVenue":{"id":"vB","name":"B"}}],
             "total":1,"page":1,"pageSize":100,"totalPages":1}
        """.trimIndent()
        val page = json.decodeFromString(TransferListPage.serializer(), raw)
        assertEquals(1, page.items.size)
        assertEquals(0, page.items.first()._count.items)
    }

    @Test
    fun `las etiquetas de estado estan en espanol`() {
        assertEquals("Solicitado", TransferStatus.label(TransferStatus.REQUESTED))
        assertEquals("En tránsito", TransferStatus.label(TransferStatus.IN_TRANSIT))
        assertEquals("Recibido", TransferStatus.label(TransferStatus.COMPLETED))
        assertEquals("Recibido con diferencias", TransferStatus.label(TransferStatus.COMPLETED_WITH_VARIANCE))
    }

    // MARK: - Permiso por acción (hz:def4cf7a:D2): cada botón pide el MISMO permiso que su ruta del SERVIDOR

    @Test
    fun `cada accion pide el permiso de su ruta y cancelar depende del lado`() {
        assertEquals("inventory-transfers:approve", transferActionPermission(TransferAction.APPROVE, isSource = true))
        assertEquals("inventory-transfers:approve", transferActionPermission(TransferAction.REJECT, isSource = true))
        assertEquals("inventory-transfers:dispatch", transferActionPermission(TransferAction.DISPATCH, isSource = true))
        assertEquals("inventory-transfers:receive", transferActionPermission(TransferAction.RECEIVE, isSource = false))
        assertEquals("inventory-transfers:approve", transferActionPermission(TransferAction.CANCEL, isSource = true))
        assertEquals("inventory-transfers:request", transferActionPermission(TransferAction.CANCEL, isSource = false))
    }

    @Test
    fun `el destino que puede pedir pero no aprobar ve Cancelar`() {
        val actions = allowedTransferActions(TransferStatus.REQUESTED, isSource = false, isDestination = true) {
            it == "inventory-transfers:request"
        }
        assertEquals(setOf(TransferAction.CANCEL), actions)
    }

    @Test
    fun `el origen que sólo aprueba no ve Despachar, y el que sólo despacha no ve Aprobar ni Cancelar`() {
        val soloAprueba = allowedTransferActions(TransferStatus.APPROVED, isSource = true, isDestination = false) {
            it == "inventory-transfers:approve"
        }
        assertEquals(setOf(TransferAction.CANCEL), soloAprueba)

        val soloDespacha = allowedTransferActions(TransferStatus.APPROVED, isSource = true, isDestination = false) {
            it == "inventory-transfers:dispatch"
        }
        assertEquals(setOf(TransferAction.DISPATCH), soloDespacha)
    }

    @Test
    fun `el destino que sólo recibe ve Recibir`() {
        val actions = allowedTransferActions(TransferStatus.IN_TRANSIT, isSource = false, isDestination = true) {
            it == "inventory-transfers:receive"
        }
        assertEquals(setOf(TransferAction.RECEIVE), actions)
    }

    // MARK: - Lo que falta por recibir (hz:385fe583:D3)

    private fun detalleConDiferencias(lineas: String): InterVenueTransferDetail = json.decodeFromString(
        """
        {"id":"t1","number":"T-1","mode":"PULL","status":"PARTIALLY_RECEIVED",
         "sourceVenueId":"a","destinationVenueId":"b",
         "sourceVenue":{"id":"a","name":"CEDIS"},"destinationVenue":{"id":"b","name":"Tienda"},
         "items":[{"id":"i1","quantityRequested":"5","quantityDispatched":"3","quantityReceived":"1",
                   "quantityVarianceResolved":"0",
                   "sourceRawMaterial":{"id":"s","name":"Harina"},"destinationRawMaterial":{"id":"d","name":"Harina"}}],
         "varianceResolutions":[{"id":"r1","lines":[$lineas]}]}
        """.trimIndent(),
    )

    @Test
    fun `lo que el panel ya cerró como perdido en el camino no se propone para recibir`() {
        // Enviado 3, recibido 1, el panel cerró 1 kg perdido: sólo queda 1 por recibir (el servidor rechaza 2).
        val d = detalleConDiferencias("""{"itemId":"i1","quantity":"1","reason":"LOST_IN_TRANSIT"}""")
        assertEquals(1.0, pendienteDeRecibir(d, d.items.single()), 0.0)
    }

    @Test
    fun `lo no despachado cerrado en el panel no baja lo que falta por recibir`() {
        // Pidió 5, salieron 3: cerrar los 2 que nunca salieron no toca los 2 que vienen en camino.
        val d = detalleConDiferencias(
            """{"itemId":"i1","quantity":"2","reason":"NOT_DISPATCHED"},{"itemId":"otro","quantity":"1","reason":"DAMAGED"}""",
        )
        assertEquals(2.0, pendienteDeRecibir(d, d.items.single()), 0.0)
    }

    @Test
    fun `un servidor que no manda las diferencias propone lo de siempre`() {
        val d = json.decodeFromString<InterVenueTransferDetail>(
            """{"id":"t1","number":"T-1","mode":"PULL","status":"IN_TRANSIT","sourceVenueId":"a","destinationVenueId":"b",
               "sourceVenue":{"id":"a","name":"A"},"destinationVenue":{"id":"b","name":"B"},
               "items":[{"id":"i1","quantityRequested":"3","quantityDispatched":"3","quantityReceived":"0.1",
                         "sourceRawMaterial":{"id":"s","name":"X"},"destinationRawMaterial":{"id":"d","name":"X"}}]}""",
        )
        // Redondeado como se propone: 3 − 0.1 no es «2.9000000000000004».
        assertEquals(2.9, pendienteDeRecibir(d, d.items.single()), 0.0)
    }
}
