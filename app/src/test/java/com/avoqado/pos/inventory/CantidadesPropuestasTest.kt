package com.avoqado.pos.inventory

import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.presentation.purchaseorders.cantidadesPropuestas
import com.avoqado.pos.inventory.presentation.purchaseorders.renglonesQueCambiaron
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:b269897f:D1 — qué propone la hoja «Recibir» al abrirse.
 *
 * Sin envío rechazado: todo lo que falta, como hoy. Tras «La orden cambió. Vuelve a abrirla.»: lo capturado en los renglones
 * que siguen con los «Ya recibidos» que se vieron, y 0 en los que cambiaron o no venían en el envío.
 */
class CantidadesPropuestasTest {
    // Recargada: A sigue en 0, B pasó de 0 a 1 (otra entrega), C nunca se capturó.
    private val orden = PurchaseOrder(
        id = "po-1",
        venueId = "venue-1",
        supplierName = "Proveedor",
        status = "PARTIAL",
        items = listOf(
            PurchaseOrderItem(id = "a", productName = "A", orderedQuantity = 10, receivedQuantity = 0),
            PurchaseOrderItem(id = "b", productName = "B", orderedQuantity = 5, receivedQuantity = 1),
            PurchaseOrderItem(id = "c", productName = "C", orderedQuantity = 4, receivedQuantity = 1),
        ),
        createdAt = "2026-12-07",
        createdByName = "",
    )

    private val rechazado = listOf(
        ReceiveItemRequest(purchaseOrderItemId = "a", receivedQuantity = 2, quantityReceivedBefore = 0),
        ReceiveItemRequest(purchaseOrderItemId = "b", receivedQuantity = 3, quantityReceivedBefore = 0),
    )

    @Test
    fun `sin envio rechazado propone todo lo que falta`() {
        assertEquals(mapOf("a" to 10, "b" to 4, "c" to 3), cantidadesPropuestas(orden, null))
    }

    @Test
    fun `tras el 409 conserva el renglon igual y pone 0 en el que cambio y en el que no venia`() {
        assertEquals(mapOf("a" to 2, "b" to 0, "c" to 0), cantidadesPropuestas(orden, rechazado))
    }

    @Test
    fun `los renglones que cambiaron son los del envio con otro Ya recibidos`() {
        assertEquals(listOf("B"), renglonesQueCambiaron(orden, rechazado))
    }

    @Test
    fun `un renglon sin lo que vio no se propone`() {
        val sinDato = listOf(ReceiveItemRequest(purchaseOrderItemId = "a", receivedQuantity = 2))
        assertEquals(mapOf("a" to 0, "b" to 0, "c" to 0), cantidadesPropuestas(orden, sinDato))
    }
}
