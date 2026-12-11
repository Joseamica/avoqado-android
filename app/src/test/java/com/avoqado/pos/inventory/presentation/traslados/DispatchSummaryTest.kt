package com.avoqado.pos.inventory.presentation.traslados

import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferItem
import com.avoqado.pos.inventory.data.transfers.TransferRawMaterialRef
import com.avoqado.pos.inventory.data.transfers.TransferVenue
import org.junit.Assert.assertEquals
import org.junit.Test

/** La ventana de «Despachar» enseña lo mismo que se manda: todo lo solicitado (hz:35560d5d:D6). */
class DispatchSummaryTest {

    private fun item(id: String, name: String, qty: String, unit: String?, refUnit: String? = null) = InterVenueTransferItem(
        id = id,
        unit = unit,
        quantityRequested = qty,
        sourceRawMaterial = TransferRawMaterialRef(id = "s-$id", name = name, unit = refUnit),
        // El destino lo puede haber ligado a otro insumo suyo: la ventana del ORIGEN no debe enseñar ese nombre.
        destinationRawMaterial = TransferRawMaterialRef(id = "d-$id", name = "$name (destino)", unit = refUnit),
    )

    @Test
    fun `cada insumo de ORIGEN con su cantidad solicitada exacta y su unidad en corto (kg, L), no el código del servidor`() {
        val detail = InterVenueTransferDetail(
            id = "t1",
            number = "TR-1",
            mode = "PULL",
            status = "APPROVED",
            sourceVenueId = "a",
            destinationVenueId = "b",
            sourceVenue = TransferVenue(id = "a", name = "CEDIS"),
            destinationVenue = TransferVenue(id = "b", name = "Sucursal Centro"),
            items = listOf(
                item("1", "Harina", "5.000", "KILOGRAM"),
                item("2", "Leche", "2.5", null, refUnit = "LITER"),
                item("3", "Vasos", "100", "UNIT"),
                item("4", "Cable", "1.234", "METER"),
                item("5", "Roto", "no-es-numero", "kg"),
            ),
        )

        assertEquals(
            listOf("Harina · 5 kg", "Leche · 2.5 L", "Vasos · 100", "Cable · 1.234 m"),
            InterVenueTransfersViewModel.dispatchSummary(detail),
        )
    }
}
