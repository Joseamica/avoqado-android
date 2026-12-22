package com.avoqado.pos.inventory.data

import com.avoqado.pos.inventory.data.model.estadoDeOrdenDeCompra
import com.avoqado.pos.inventory.data.model.unitSuffixOf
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

/**
 * Artículos por consulta. El servidor acepta 100 ids, y cada artículo va dos veces (como producto y como insumo): la hoja no
 * sabe cuál de los dos es.
 */
internal const val YA_PEDIDO_POR_CONSULTA = 50

/**
 * Lo leído hace más de esto ya pudo recibirse o cancelarse: al volver a leer (otro artículo, o al regresar a la app) no se deja
 * a la vista mientras llega la lectura nueva. Lo mismo que el panel (`VIGENCIA_MS`; Codex r4 #2).
 */
internal const val YA_PEDIDO_VIGENCIA_MS = 90_000L

/** `leidoEnMs` = 0 es «todavía no se ha leído». Los dos relojes son el de arranque del aparato (cuenta también el reposo). */
fun yaPedidoSigueVigente(leidoEnMs: Long, ahoraMs: Long): Boolean = leidoEnMs > 0 && ahoraMs - leidoEnMs <= YA_PEDIDO_VIGENCIA_MS

/** El aviso de cada artículo de la hoja, por su id (de producto o de insumo). */
fun yaPedidoPorArticulo(pedidos: List<ArticuloYaPedido>): Map<String, ArticuloYaPedido> =
    pedidos.mapNotNull { pedido -> (pedido.productId ?: pedido.rawMaterialId)?.let { it to pedido } }.toMap()

/** Tres decimales en cualquier unidad, como los guarda el servidor: 0.004 m no puede leerse «0» (Codex r3 #5). */
private fun cantidadDelAviso(valor: Double): String =
    String.format(java.util.Locale.US, "%.3f", valor).trimEnd('0').trimEnd('.')

/** «En camino» afirmaría que la mercancía ya salió; el aviso sólo dice que falta por recibir (Codex r3 #11). */
private fun estadoEnElAviso(status: String): String = if (status == "SHIPPED") "Por recibir" else estadoDeOrdenDeCompra(status)

/** Las líneas que se enseñan bajo el artículo. Cada unidad o presentación va en su línea: nunca se suman. */
fun lineasDeYaPedido(pedido: ArticuloYaPedido): List<String> {
    val lineas = pedido.ordenes.map { o ->
        val unidad = o.presentationName?.takeIf { it.isNotBlank() }
            ?: TextosMerma.UNIDADES[o.unit.uppercase()]
            ?: unitSuffixOf(o.unit).trim().ifEmpty { o.unit }
        "Ya pedido: ${cantidadDelAviso(o.pendiente)} $unidad en la orden ${o.orderNumber} · ${estadoEnElAviso(o.status)}"
    }
    val demas = pedido.totalDeOrdenes - pedido.ordenes.map { it.id }.distinct().size
    return when {
        demas == 1 -> lineas + "y 1 orden abierta más"
        demas > 1 -> lineas + "y $demas órdenes abiertas más"
        else -> lineas
    }
}
