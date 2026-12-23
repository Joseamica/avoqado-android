package com.avoqado.pos.payment.domain

import com.avoqado.pos.pos.domain.etiquetasEnCocina
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tables.data.kitchenCourseLabel
import com.avoqado.pos.tables.presentation.EN_EL_LOCAL

/** Frozen choices reach paper and KDS; null keeps the existing counter dispatch unchanged. */
fun buildCounterCoursePedidos(items: List<CartItem>): List<ComandaDispatcher.Pedido>? =
    pedidosPorTiempo(items.map { item -> RoutableItem(
                orderItemId = item.id, productId = (item.type as? CartItemType.ProductItem)?.productId,
                categoryId = item.categoryId, productName = item.nombreEnCocina, quantity = item.quantity,
                modifiers = item.selectedModifiers.etiquetasEnCocina(), notes = item.itemNote, // D40: con la nota de cada parte
                comboName = item.promotionInstanceId?.let { item.promotionName ?: "Combo" },
                serviceCourse = item.serviceCourse,
                externalId = if (item.promotionInstanceId != null) "combo:" + item.promotionInstanceId + ":g:" + item.promotionGroupId else item.id,
                orderPromotionId = item.promotionInstanceId,
    ) })

/** hz:a5bfa5e4:D6 (Codex r4 #6): las mismas comandas por tiempo para un carrito y para una cuenta guardada que se liquida. */
fun pedidosPorTiempo(lineas: List<RoutableItem>): List<ComandaDispatcher.Pedido>? {
    if (lineas.none { it.serviceCourse != null }) return null
    return lineas.groupBy { kitchenCourseLabel(it.serviceCourse, null) }.map { (course, deEseTiempo) ->
        ComandaDispatcher.Pedido(
            lines = deEseTiempo,
            orderType = EN_EL_LOCAL + (course?.let { " · $it" } ?: ""),
            curso = course, etiquetaPantalla = EN_EL_LOCAL,
            omitirSinComanda = true, // «No lleva comanda»: venta del POS.
        )
    }
}
