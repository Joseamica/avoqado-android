package com.avoqado.pos.inventory.data

import com.avoqado.pos.inventory.data.model.estadoDeOrdenDeCompra
import com.avoqado.pos.inventory.data.model.formatInvQty
import com.avoqado.pos.inventory.waste.domain.TextosMerma
import kotlinx.serialization.Serializable

/**
 * hz:77bc0e80:D54 — lo que ya está pedido de un artículo en OTRAS órdenes de compra abiertas de la sucursal
 * (`GET /mobile/venues/:venueId/purchase-orders/on-order`). Sólo informa: nunca frena la compra.
 */
@Serializable
data class OrdenQueYaLoTrae(
    val id: String,
    val orderNumber: String,
    /** El estado GUARDADO de esa orden. «Enviada» no prueba que el proveedor ya la surtió. */
    val status: String,
    /** Pedido menos recibido, en la unidad del renglón. */
    val pendiente: Double,
    val unit: String,
    val presentationName: String? = null,
)

@Serializable
data class ArticuloYaPedido(
    val rawMaterialId: String? = null,
    val productId: String? = null,
    /** Hasta 3 órdenes (una fila por unidad o presentación), primero las ya enviadas. */
    val ordenes: List<OrdenQueYaLoTrae> = emptyList(),
    val totalDeOrdenes: Int = 0,
)

@Serializable
internal data class YaPedidoResponse(val data: List<ArticuloYaPedido> = emptyList())

/** Lo más que acepta el servidor por consulta de «ya pedido». */
internal const val YA_PEDIDO_POR_CONSULTA = 100

/** Las líneas que se enseñan bajo el artículo. Cada unidad o presentación va en su línea: nunca se suman. */
fun lineasDeYaPedido(pedido: ArticuloYaPedido): List<String> {
    val lineas = pedido.ordenes.map { o ->
        val unidad = o.presentationName?.takeIf { it.isNotBlank() } ?: TextosMerma.UNIDADES[o.unit.uppercase()] ?: o.unit
        "Ya pedido: ${formatInvQty(o.pendiente, o.unit)} $unidad en la orden ${o.orderNumber} · ${estadoDeOrdenDeCompra(o.status)}"
    }
    val demas = pedido.totalDeOrdenes - pedido.ordenes.map { it.id }.distinct().size
    return when {
        demas == 1 -> lineas + "y 1 orden abierta más"
        demas > 1 -> lineas + "y $demas órdenes abiertas más"
        else -> lineas
    }
}
