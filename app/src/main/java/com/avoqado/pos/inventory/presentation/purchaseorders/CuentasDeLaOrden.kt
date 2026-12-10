package com.avoqado.pos.inventory.presentation.purchaseorders

import com.avoqado.pos.inventory.data.CostoSugerido
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.cantidadLegible
import java.math.BigDecimal
import java.math.RoundingMode

// hz:99a60f18:D1: lo que la hoja «Crear orden» lee del teclado y lo que estima antes de guardar. El SERVIDOR recalcula todo al guardar.

/** Cantidad del renglón: entera y mayor que cero (el SERVIDOR pide enteros). «1,5», vacío o ≤ 0 → null. */
fun leerCantidad(texto: String): Int? = texto.trim().toIntOrNull()?.takeIf { it > 0 }

/** Costo en pesos: «12,50» vale como 12.50. Más de [decimales] (2 producto, 8 insumo), vacío o ≤ 0 → null. */
fun leerCosto(texto: String, decimales: Int): Double? {
    val limpio = texto.trim().replace(',', '.')
    val numero = limpio.toBigDecimalOrNull() ?: return null
    if (numero.signum() <= 0 || numero.stripTrailingZeros().scale() > decimales) return null
    return numero.toDouble()
}

/** Un renglón pedido o recibido con fracción (2.5 kg) no se captura en la tablet: se recibe desde el panel. */
fun renglonConDecimales(item: PurchaseOrderItem): Boolean =
    item.orderedQuantity % 1.0 != 0.0 || item.receivedQuantity % 1.0 != 0.0

/** [comision]: la de la orden, que ya va dentro del total (Codex r8 #11); la hoja de alta no la estima. */
data class Estimado(val subtotal: Double, val iva: Double, val total: Double, val comision: Double = 0.0)

/** (cantidad, costo, ivaCompra) → subtotal, IVA y total al centavo. IVA_16 = 16 %; IVA_0 y EXENTO no llevan IVA. */
fun estimar(renglones: List<Triple<Double, Double, String>>): Estimado {
    var subtotal = BigDecimal.ZERO
    var iva = BigDecimal.ZERO
    renglones.forEach { (cantidad, costo, ivaCompra) ->
        val importe = BigDecimal.valueOf(cantidad).multiply(BigDecimal.valueOf(costo)).setScale(2, RoundingMode.HALF_UP)
        subtotal += importe
        if (ivaCompra == "IVA_16") iva += importe.multiply(BigDecimal("0.16")).setScale(2, RoundingMode.HALF_UP)
    }
    return Estimado(subtotal.toDouble(), iva.toDouble(), (subtotal + iva).toDouble())
}

/** El costo que se ve y se manda: lo tecleado, o el sugerido mientras la persona no lo toque (null = no lo ha tocado). */
fun costoVisible(tecleado: String?, sugerido: Double?): String =
    tecleado ?: sugerido?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() } ?: ""

/** Por qué el renglón todavía no se puede mandar, con el texto que ve el COMPRADOR (null = listo). */
fun faltaDelRenglon(cantidad: String, costo: String, esInsumo: Boolean, sugerencia: CostoSugerido?): String? = when {
    sugerencia == null -> "No encontramos este artículo: quítalo de la orden"
    !sugerencia.comprable -> sugerencia.motivo ?: "Este artículo no se compra"
    leerCantidad(cantidad) == null -> "La cantidad es un número entero mayor que cero"
    leerCosto(costo, if (esInsumo) 8 else 2) == null ->
        if (esInsumo) "Escribe el costo (hasta 8 decimales)" else "Escribe el costo (hasta 2 decimales)"
    else -> null
}

/** «4 × Costal 25 kg»: la tablet recibe en la presentación en que se compró. Sin presentación, la cantidad sola. */
fun cantidadConPresentacion(cantidad: Double, item: PurchaseOrderItem): String =
    item.presentationName?.takeIf { it.isNotBlank() }?.let { "${cantidadLegible(cantidad)} × $it" } ?: cantidadLegible(cantidad)

/** Subtotal, IVA y total como los guardó el SERVIDOR (llegan en centavos). null si una versión vieja o una copia local no los trae. */
fun totalesDelServidor(orden: PurchaseOrder): Estimado? {
    val subtotal = orden.subtotal ?: return null
    val iva = orden.taxAmount ?: return null
    val total = orden.total ?: return null
    return Estimado(subtotal / 100.0, iva / 100.0, total / 100.0, (orden.commission ?: 0L) / 100.0)
}

/** El importe de la fila de la lista: el total del SERVIDOR (con IVA) y, si no lo trae, la suma de los renglones. */
fun importeDeLaOrden(orden: PurchaseOrder): Double? = orden.total?.let { it / 100.0 } ?: orden.totalCost
