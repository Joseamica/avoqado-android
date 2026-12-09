package com.avoqado.pos.tables.domain

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail

/**
 * hz:d8f737a3:D3 (D1 del SERVIDOR, hz:1b1ff063:D1): al cambiar o quitar la clienta de una cuenta abierta, el SERVIDOR quita lo que sólo
 * era de la anterior (su premio de referidos, su cupón asignado, sus canjes de puntos o sellos) y el total sube. El mesero tiene que ver
 * por qué: se comparan los descuentos de antes con la cuenta releída. null = no se quitó nada (el aviso de siempre).
 */
fun avisoDeDescuentosQuitados(antes: List<AppliedOrderDiscount>, despues: OrderDetail): String? {
    val siguen = despues.discounts.map { it.id }.toSet()
    val quitados = antes.filter { it.id !in siguen }.map { it.name.ifBlank { "Descuento" } }
    if (quitados.isEmpty()) return null
    val total = formatMoney(despues.total)
    return if (quitados.size == 1) {
        "Se quitó el descuento «${quitados[0]}» porque era de la clienta anterior. Nuevo total: $total"
    } else {
        val nombres = quitados.dropLast(1).joinToString(", ") { "«$it»" } + " y «${quitados.last()}»"
        "Se quitaron los descuentos $nombres porque eran de la clienta anterior. Nuevo total: $total"
    }
}
