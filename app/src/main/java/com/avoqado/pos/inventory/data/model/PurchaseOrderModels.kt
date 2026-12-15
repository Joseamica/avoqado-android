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
    /** Folio y totales de la cabecera en CENTAVOS, como los manda el SERVIDOR (hz:99a60f18:D1). Una copia local o una versión vieja no los trae. */
    val orderNumber: String? = null,
    val subtotal: Long? = null,
    val taxAmount: Long? = null,
    val total: Long? = null,
    /** La comisión de la orden en CENTAVOS (Codex r8 #11): va en el total y el correo la enseña; sin ella la ficha no cuadra. */
    val commission: Long? = null,
    /** La versión que se vio: «Mandar por correo» la manda y el SERVIDOR no manda una orden que cambió desde entonces. */
    val updatedAt: String? = null,
    /** Sólo en la ficha (`GET …/purchase-orders/:id`) y al «Enviar orden»; la lista no lo trae. */
    val correoAlProveedor: CorreoAlProveedor? = null,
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
    // Con decimales: el SERVIDOR guarda 1.5 kg y leerlo como entero tumbaba la lista entera (hz:8a5afd58:D2, hz:99a60f18:D1).
    @SerialName("quantityOrdered") val orderedQuantity: Double = 0.0,
    @SerialName("quantityReceived") val receivedQuantity: Double = 0.0,
    val unitCost: Double? = null,
    val unit: String? = null,
    /** PRODUCT o RAW_MATERIAL (lo manda el SERVIDOR). */
    val itemKind: String? = null,
    val presentationName: String? = null,
    val presentationFactor: Double? = null,
    /** IVA_16 · IVA_0 · EXENTO. */
    val ivaCompra: String? = null,
    /** Importe del renglón en CENTAVOS. */
    val total: Long? = null,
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

    /** Codex r8 #11: el costo con hasta 4 decimales, como lo guarda el SERVIDOR y lo pinta el correo ($0.1234 no se ve como $0.12). */
    val displayCost: String
        get() = unitCost?.let { precioUnitario(it) } ?: "—"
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

/**
 * hz:99a60f18:D1 (founder, «A», como Square): el correo al proveedor es un paso aparte de «Enviar orden». El SERVIDOR dice a dónde va,
 * si se puede mandar (si no, `motivo` lo explica en llano), cómo terminó el último envío (`ultimo`) y lo que pudo llegarle
 * (`pudoLlegar`: el último que salió o, si ninguno, el último en duda). Dos personas que lo mandan a la vez mandan dos correos, como
 * Square (founder, 10-dic: «B»). La ventana no avisa de un envío anterior (11-dic): lo dice esta línea.
 *
 * `revision` sube con cada cambio del correo: se regresa al mandar (así el SERVIDOR sabe si es el mismo envío otra vez o uno nuevo) y
 * dice cuál de dos lecturas es la más nueva, porque mandar un correo no cambia la versión de la orden (Codex r17 #3).
 */
@Serializable
data class CorreoAlProveedor(
    val correo: String? = null,
    val puedeMandar: Boolean = false,
    val motivo: String? = null,
    val revision: Int = 0,
    val ultimo: UltimoCorreo? = null,
    val pudoLlegar: UltimoCorreo? = null,
)

/** Lo que dice la ficha: cómo terminó el último intento y, si ése no salió, lo que pudo llegarle antes. */
fun CorreoAlProveedor.textoDeLaFicha(): String? {
    val ultimo = ultimo ?: return null
    val antes = pudoLlegar?.takeIf { ultimo.estado != "ENVIADO" && it != ultimo }
    val lineaDeAntes = antes?.let {
        val cuando = cuandoLegible(it.fecha)
        if (it.estado == "ENVIADO") "Ya se le había mandado a ${it.correo} · $cuando" else "No sabemos si salió el correo a ${it.correo} · $cuando"
    }
    return listOfNotNull(ultimo.textoDeLaFicha(), lineaDeAntes).joinToString("\n")
}

/** `estado`: ENVIADO, NO_SALIO o EN_DUDA (no se supo si salió). `fecha` en UTC, es la de su último cambio. */
@Serializable
data class UltimoCorreo(val estado: String, val correo: String, val fecha: String)

/** La línea de la ficha con el último intento, con la hora del negocio. */
fun UltimoCorreo.textoDeLaFicha(): String {
    val cuando = cuandoLegible(fecha)
    return when (estado) {
        "ENVIADO" -> "Correo enviado a $correo · $cuando"
        "EN_DUDA" -> "No sabemos si salió el correo a $correo · $cuando"
        else -> "El correo a $correo no salió · $cuando"
    }
}

private fun cuandoLegible(fecha: String): String = runCatching {
    com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.parse(fecha))
        .format(java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm", java.util.Locale("es", "MX")))
}.getOrDefault("")

/**
 * El precio de un renglón como el correo al proveedor: 2 decimales si no tiene más, y si los tiene, todos (a lo más los 8 que guarda la
 * columna: $12.50, $0.1234, $0.00004321). Sin esto la tablet enseñaba $0.00 de un costo que el correo manda como $0.00004321 (Codex r9 #9).
 */
fun precioUnitario(valor: Double): String {
    val exacto = java.math.BigDecimal.valueOf(valor).setScale(8, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
    return if (exacto.scale() <= 2) formatMoney(valor) else "$" + String.format(java.util.Locale("es", "MX"), "%,.${exacto.scale()}f", exacto)
}

/** Un renglón pedido o recibido con fracción (1.5 kg) no se captura en la tablet: se recibe desde el panel. */
fun renglonConDecimales(item: PurchaseOrderItem): Boolean =
    item.orderedQuantity % 1.0 != 0.0 || item.receivedQuantity % 1.0 != 0.0
