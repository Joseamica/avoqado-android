package com.avoqado.pos.inventory.data.model
import com.avoqado.pos.core.util.formatMoney

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** El estado de una orden de compra como lo lee el personal. Uno que la app no conoce sale tal cual. */
fun estadoDeOrdenDeCompra(status: String): String = when (status) {
    "DRAFT" -> "Borrador"
    "PENDING_APPROVAL" -> "Por aprobar"
    "REJECTED" -> "Rechazada"
    "APPROVED" -> "Aprobada"
    "SENT" -> "Enviada al proveedor"
    "CONFIRMED" -> "Confirmada"
    "SHIPPED" -> "En camino"
    "PARTIAL" -> "Recibida en parte"
    "RECEIVED" -> "Recibida"
    "CANCELLED" -> "Cancelada"
    else -> status
}

@Serializable
data class PurchaseOrder(
    val id: String,
    val venueId: String,
    val supplierName: String,
    val status: String, // DRAFT, SENT, PARTIALLY_RECEIVED, RECEIVED, CANCELLED
    val notes: String? = null,
    val expectedDate: String? = null,
    val items: List<PurchaseOrderItem> = emptyList(),
    val createdAt: String,
    val createdByName: String,
) {
    val canBeSent: Boolean
        get() = status == "DRAFT"

    /**
     * 🔴 Los estados se espejan por nombre EXACTO con `PurchaseOrderStatus` del
     * server (`prisma/schema.prisma`). Antes había DOS que no existen —
     * "PARTIALLY_RECEIVED" y "COMPLETED"— y faltaban seis que sí. Un nombre que
     * no coincide no falla: se cae al `else` y sigue de largo en silencio.
     *
     * Eso rompía la recepción de mercancía: el server marca las órdenes a medio
     * recibir como `PARTIAL`, nunca como "PARTIALLY_RECEIVED", así que
     * `canReceiveStock` daba false y no había forma de recibir lo que faltaba.
     */
    val canReceiveStock: Boolean
        get() = status in setOf("SENT", "CONFIRMED", "SHIPPED", "PARTIAL")

    val canBeCancelled: Boolean
        get() = status !in setOf("RECEIVED", "CANCELLED", "REJECTED")

    val statusDisplay: String
        get() = estadoDeOrdenDeCompra(status)

    val totalItems: Double
        get() = items.sumOf { it.orderedQuantity }

    val totalReceived: Double
        get() = items.sumOf { it.receivedQuantity }

    val isFullyReceived: Boolean
        get() = items.isNotEmpty() && items.all { it.receivedQuantity >= it.orderedQuantity }

    /**
     * Lo que cuesta la orden. La lista sólo decía "3 artículos" — para decidir si
     * aprobarla, quien la revisa necesita el importe, no el número de renglones.
     */
    val totalCost: Double?
        get() {
            // Si alguna línea no trae costo, NO se suma como 0: un total a la
            // baja es peor que no enseñar total, porque se aprueba creyendo que
            // cuesta menos.
            if (items.isEmpty() || items.any { it.unitCost == null }) return null
            return items.sumOf { it.orderedQuantity * (it.unitCost ?: 0.0) }
        }
}

@Serializable
data class PurchaseOrderItem(
    val id: String,
    @SerialName("rawMaterialId") val productId: String? = null,
    @SerialName("rawMaterialName") val productName: String? = null,
    // Con decimales: el SERVIDOR guarda 1.5 kg y leerlo como entero tumbaba la lista entera (hz:8a5afd58:D2).
    @SerialName("quantityOrdered") val orderedQuantity: Double = 0.0,
    @SerialName("quantityReceived") val receivedQuantity: Double = 0.0,
    val unitCost: Double? = null,
    /** PENDING · RECEIVED · DAMAGED · NOT_PROCESSED (lo manda el SERVIDOR; una versión vieja no lo trae). */
    val receiveStatus: String? = null,
) {
    /**
     * «Dañado» o «No se tramitará» sin mercancía: el renglón ya se cerró y la hoja de «Recibir» no lo ofrece, igual que el panel
     * (hz:b269897f:D1, Codex r14 #3). Si sí llegó, primero lo regresan a pendiente en el panel.
     */
    val cerradoSinMercancia: Boolean
        get() = (receiveStatus == "DAMAGED" || receiveStatus == "NOT_PROCESSED") && receivedQuantity == 0.0

    val isComplete: Boolean
        get() = receivedQuantity >= orderedQuantity

    val displayCost: String
        get() = unitCost?.let { formatMoney(it) } ?: "—"
}

@Serializable
data class PurchaseOrdersResponse(
    val success: Boolean = true,
    val orders: List<PurchaseOrder> = emptyList(),
    val purchaseOrders: List<PurchaseOrder> = emptyList(),
    val data: List<PurchaseOrder> = emptyList(),
) {
    /** Resolve whichever field the API actually populates. */
    val resolved: List<PurchaseOrder>
        get() = orders.ifEmpty { purchaseOrders.ifEmpty { data } }
}

/** Una cantidad como la lee una persona: «10», «2.5», «1.125» (hasta 3 decimales, como la guarda el SERVIDOR). */
fun cantidadLegible(cantidad: Double): String =
    java.math.BigDecimal.valueOf(cantidad).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/** Un renglón pedido o recibido con fracción (1.5 kg) no se captura en la tablet: se recibe desde el panel. */
fun renglonConDecimales(item: PurchaseOrderItem): Boolean =
    item.orderedQuantity % 1.0 != 0.0 || item.receivedQuantity % 1.0 != 0.0
