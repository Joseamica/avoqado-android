package com.avoqado.pos.pos.data.model

import com.avoqado.pos.pos.domain.notasPorExtra
import com.avoqado.pos.pos.presentation.cart.comentarioDeCuentaQueViaja
import com.avoqado.pos.pos.presentation.cart.descuentoPideMotivo
import com.avoqado.pos.pos.presentation.cart.motivoDeCuentaQueViaja
import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.OrderItemRequest
import com.avoqado.pos.payment.data.model.OrderModifierRequest
import com.avoqado.pos.payment.data.model.PromotionRefRequest
import com.avoqado.pos.payment.data.model.PromotionSelectionRequest

/**
 * A2 (hz:ca384958:D3): el pedido de la venta de mostrador, el MISMO para el alta del cobro (`PaymentFlowViewModel.buildOrderRequest`) y
 * para la cotización del combo (`huellaDelCombo`, `OrderRepository.cotizarCombo`): lo que el SERVIDOR valora no puede salir de dos
 * copias. Lo del pago (propina, método, calificación, división) lo pone quien cobra; [totalCents] es sólo el de la caja (el SERVIDOR
 * recalcula).
 */
fun com.avoqado.pos.pos.presentation.cart.CartState.pedidoDelAlta(
    totalCents: Int,
    tip: Int = 0,
    paymentMethod: String = "CARD",
    rating: Int? = null,
    splitType: String? = null,
    descuentoDeCuentaCreaOrden: Boolean = false,
) = CreateOrderRequest(
    items = buildOrderItemRequests(items),
    subtotal = subtotalCents,
    // 🔴 SÓLO el descuento de ORDEN, nunca `discountCents` (que ya incluye los de línea). El server calcula los de línea POR SU CUENTA
    // desde el `discountId` de cada item y los suma a éste (`discountDecimal = itemDiscountTotal + orderLevelDiscount`,
    // `order.mobile.service.ts`). Mandar el combinado los restaría DOS veces y la orden saldría más barata de lo que se cobró.
    discount = orderDiscountCents,
    tip = tip,
    total = totalCents + tip,
    paymentMethod = paymentMethod,
    rating = rating,
    note = orderNote,
    splitType = splitType,
    reservationId = reservationId,
    // hz:539f3754:D1: con cuántas personas se armó el carrito de la cita; el SERVIDOR lo compara con la reserva de hoy.
    personasDeLaCita = personasQueViajan,
    orderType = orderType,
    couponCode = couponCode,
    // hz:f0195707:D2: quien recomendó viaja con la venta, en línea y en la cola.
    referralCode = referido?.codigo,
    // D2: la etiqueta y el PIN del descuento del cliente, igual en el cobro, `pay-new-order` y la cola sin red.
    descuentoDelClienteId = descuentoDelClienteQueViaja,
    autorizacionDelDescuento = autorizacionQueViaja,
    // D21: el carrito que pidió el PIN del descuento de cuenta (sólo junto a ese PIN).
    ventaDelDescuento = ventaDelDescuentoQueViaja,
    // D4: la etiqueta del descuento de cuenta del catálogo (el importe sigue en `discount`).
    descuentoDeCatalogoId = descuentoDeCatalogoQueViaja,
    descuentoDeCatalogoPideAprobacion = orderDiscount?.pideAprobacion == true,
    descuentoDeCuentaCreaOrden = descuentoDeCuentaCreaOrden,
    // f998c8: el motivo del descuento de la cuenta (o la razón de la cortesía de la cuenta), sólo si es del descuento de ahora.
    orderDiscountReason = motivoDeCuentaQueViaja,
    orderDiscountReasonComment = comentarioDeCuentaQueViaja,
)

/**
 * Las líneas del carrito → los items de `POST /mobile/venues/:venueId/orders`.
 *
 * 🔴 **ÚNICO sitio donde se hace esta conversión.** Antes vivía copiada en
 * `PaymentFlowViewModel.buildOrderRequest` (cobrar) y en
 * `CartViewModel.createPayLaterOrder` (pagar después): dos copias del mismo
 * mapeo que se tienen que mover JUNTAS. Ya costó un bug con otro campo — el que
 * toca una y olvida la otra deja "pagar después" mandando algo distinto de lo
 * que se cobra, y nadie lo nota hasta que el ticket no cuadra.
 *
 * Lo que hace de especial con las promociones:
 *
 * - Las N líneas de producto de un combo (todas con el mismo
 *   [CartItem.promotionInstanceId]) **se colapsan en UNA** con `promotionRef`.
 *   Si además viajaran como productos sueltos, el server cobraría el combo
 *   Y sus productos: la promoción se pagaría dos veces.
 * - Esa línea viaja SOLA — sin `productId`, `name` ni `unitPrice`. El POS no
 *   manda precios de promoción: manda qué promoción y qué eligió la persona, y
 *   el server calcula.
 * - Una instancia = un combo. 3 combos son 3 líneas con 3 instancias; nunca
 *   `quantity: 3`, que el server rechaza con 400.
 *
 * El orden del carrito se conserva: la promoción ocupa el lugar de su PRIMERA
 * línea.
 */
fun buildOrderItemRequests(items: List<CartItem>): List<OrderItemRequest> {
    val refPorInstancia = items
        .mapNotNull { it.promotionInstanceId }
        .distinct()
        .associateWith { promotionRefDe(items, it) }
    val instanciasYaEmitidas = mutableSetOf<String>()
    return items.mapNotNull { item ->
        val instanceId = item.promotionInstanceId
            ?: return@mapNotNull item.toOrderItemRequest()
        // Sin ids no se puede armar el ref. TODAS las líneas de esa instancia
        // viajan como productos normales en vez de desaparecer: la mercancía ya
        // está en el mostrador y dejarla fuera del pedido sería regalarla. Sólo
        // pasa con un carrito corrupto — el guardado conserva los 5 campos.
        val ref = refPorInstancia[instanceId]
            ?: return@mapNotNull item.toOrderItemRequest()
        // La promoción entera ocupa el lugar de su PRIMERA línea; las hermanas
        // no viajan, o el server cobraría el combo Y sus productos.
        if (!instanciasYaEmitidas.add(instanceId)) return@mapNotNull null
        OrderItemRequest.promocion(ref)
    }
}

/**
 * Reconstruye `promotionRef` desde las líneas de UNA instancia: un par
 * `{groupId, optionId}` por grupo, en el orden en que entraron al carrito.
 *
 * Devuelve null cuando no alcanza para mandarlo — sin `promotionId` o sin
 * ninguna elección. Mandar un ref a medias es un 400 del server, y peor: con
 * `selections` incompletas el server cobraría OTRA cosa.
 */
internal fun promotionRefDe(items: List<CartItem>, instanceId: String): PromotionRefRequest? {
    val lineas = items.filter { it.promotionInstanceId == instanceId }
    val promotionId = lineas.firstNotNullOfOrNull { it.promotionId }?.takeIf { it.isNotBlank() }
        ?: return null
    val selections = lineas
        .mapNotNull { linea ->
            val groupId = linea.promotionGroupId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val optionId = linea.promotionOptionId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PromotionSelectionRequest(
                groupId = groupId,
                optionId = optionId,
                serviceCourse = linea.serviceCourse,
                modifierIds = if (linea.comboConExtras) linea.selectedModifiers.map { it.modifierId } else null,
            )
        }
        // El server resuelve cada grupo con `selections.find(s => s.groupId === group.id)`:
        // un grupo repetido sólo usaría la primera. Se deduplica aquí para que
        // lo que se manda diga exactamente lo que se va a cobrar.
        .distinctBy { it.groupId }
    if (selections.isEmpty()) return null
    return PromotionRefRequest(
        promotionId = promotionId,
        promotionInstanceId = instanceId,
        selections = selections,
        addedAt = lineas.firstNotNullOfOrNull { it.promotionAddedAt },
    )
}

/**
 * Una línea normal del carrito, tal cual viajaba antes de las promociones. Si nació del catálogo (tiene
 * `catalogAt`), además lleva el precio de CATÁLOGO que vio el cliente (nunca el manual) y su identidad.
 */
private fun CartItem.toOrderItemRequest(): OrderItemRequest {
    val delCatalogo = type is CartItemType.ProductItem && catalogAt != null
    return OrderItemRequest(
        productId = when (val tipo = type) {
            is CartItemType.ProductItem -> tipo.productId
            CartItemType.CustomAmount -> null
            // No es una línea de producto: los créditos se otorgan aparte.
            is CartItemType.CreditPack -> null
        },
        name = name,
        quantity = quantity,
        unitPrice = effectiveUnitPrice,
        modifiers = selectedModifiers.map { modifier ->
            OrderModifierRequest(
                modifierId = modifier.modifierId,
                name = modifier.modifierName,
                price = modifier.priceInCents,
            )
        },
        modifierNotes = selectedModifiers.notasPorExtra().ifEmpty { null },
        note = itemNote,
        isCortesia = isCortesia,
        cortesiaReason = cortesiaReason?.trim()?.takeIf { isCortesia && it.isNotEmpty() },
        discountId = itemDiscountId.takeUnless { isCortesia },
        // f998c8: sólo con un descuento o ajuste que lo pide; la cortesía lleva su propio motivo.
        discountReason = discountReason?.trim()?.takeIf { it.isNotEmpty() && descuentoPideMotivo },
        discountReasonComment = discountReasonComment?.trim()?.takeIf { it.isNotEmpty() && descuentoPideMotivo && !discountReason.isNullOrBlank() },
        weightQuantity = weightKg,
        serviceCourse = serviceCourse,
        externalId = id.takeIf { isCortesia || delCatalogo || serviceCourse?.preparationVersion == 1 },
        displayedUnitPrice = unitPrice.takeIf { delCatalogo },
        catalogAt = catalogAt.takeIf { delCatalogo },
        adjustedUnitPrice = ajusteQueViaja(),
        autoDiscount = automaticoQueViaja(),
        addedAt = agregadoEn,
        removedAutoDiscounts = quitadas.toList().ifEmpty { null },
        lineaQueVioElCliente = totalPrice.takeUnless { isCortesia },
    )
}

/**
 * D12: el «Ajuste de precio» que viaja como `adjustedUnitPrice`: sólo un producto, nunca una cortesía, y sólo si BAJA el precio (si
 * no, no hay nada que descontar). Encargo 1afe04: es también lo que pide «Aplicar descuentos en TPV» o el PIN del encargado
 * ([com.avoqado.pos.pos.presentation.cart.CartState.llevaAjusteDePrecio]); el SERVIDOR pide el permiso por este mismo campo.
 */
internal fun CartItem.ajusteQueViaja(): Int? =
    priceAdjustment.takeIf { type is CartItemType.ProductItem && !isCortesia && it != null && it < unitPrice }

/**
 * hz:3d4be3d8:D3: el descuento automático que se está cobrando en el renglón. La firma y la hora son las guardadas: un reintento manda lo
 * mismo. Una rebaja de $0.00 no viaja: en la caja no se ve ni se puede quitar.
 */
internal fun CartItem.automaticoQueViaja(): AutoDiscountRequest? =
    automaticoVigente?.takeIf { itemDiscountCents > 0 }?.let { AutoDiscountRequest(it.firma, it.agregadoEn) }
