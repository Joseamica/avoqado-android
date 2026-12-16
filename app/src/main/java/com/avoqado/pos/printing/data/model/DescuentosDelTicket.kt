package com.avoqado.pos.printing.data.model

import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.receiptlayout.ReceiptDiscount
import com.avoqado.pos.tables.data.OrderDetail

/*
 * hz:a029cb6b:D28: con qué nombre sale cada descuento en el papel. Los MISMOS que guarda el SERVIDOR en la venta (`OrderDiscount.name`),
 * para que el ticket del cobro y su reimpresión digan lo mismo. Aquí no se decide si caben: si no suman exacto el descuento del ticket,
 * el intérprete pinta «Descuento:» como siempre (`ReceiptLayoutInterpreter.renglonesDeDescuento`).
 */

/** El cobro completo de un carrito. [premioCents]: lo que bajó el premio de sellos, confirmado por el SERVIDOR o el estimado de la caja. */
fun descuentosDelTicket(cart: CartState, premioCents: Int): List<ReceiptDiscount> = cart.descuentosDelPapel ?: juntarPorNombre(
    cart.items.map { (it.itemDiscountName ?: "Descuento") to it.itemDiscountCents } + listOf(
        // Sin etiqueta del catálogo, del cliente ni cupón, el SERVIDOR lo guarda como «Descuento de la cuenta».
        (cart.orderDiscount?.name?.takeIf { cart.descuentoDeCatalogoQueViaja != null || cart.descuentoEsDelCliente || cart.couponCode != null }
            ?: "Descuento de la cuenta") to cart.descuentoDeCuentaMostradoCents,
        // Con «Usar sin Flan», «Premio: Bebida + Flan (sin Flan)»: el papel no anuncia una parte que no se regaló.
        listOfNotNull(
            cart.pendingStampReward?.etiqueta?.takeIf { it.isNotBlank() }?.let { if (it.contains("premio", ignoreCase = true)) it else "Premio: $it" } ?: "Premio",
            cart.textoSinPartes?.let { "($it)" },
        ).joinToString(" ") to premioCents,
    ),
)

/** El ticket final y la precuenta de una mesa: las filas de la cuenta que leyó del SERVIDOR. */
fun descuentosDelTicket(detalle: OrderDetail): List<ReceiptDiscount> =
    juntarPorNombre(detalle.discounts.map { (it.ticketName ?: it.name) to it.amount.aCentavos() })

/** El mismo descuento en varios productos es UN renglón con su suma. Lo que rebaja $0 no sale. */
internal fun juntarPorNombre(descuentos: List<Pair<String, Int>>): List<ReceiptDiscount> =
    descuentos.filter { it.second != 0 }.groupBy({ it.first }, { it.second.toLong() }).map { (nombre, cents) -> ReceiptDiscount(nombre, cents.sum()) }
