package com.avoqado.pos.payment.presentation

import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.printing.data.model.PagoDelTicket
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.presentation.renglonesDePreCuenta

internal fun ReceiptData.conDatosDeLaMesa(
    detalle: OrderDetail,
    cuenta: EstadoDeLaCuenta,
    pagos: List<PagoDelTicket>,
): ReceiptData {
    val bruto = detalle.subtotal.aCentavos().coerceAtLeast(0)
    return copy(
        orderNumber = detalle.orderNumber.takeIf { it.isNotBlank() } ?: orderNumber,
        items = renglonesDePreCuenta(detalle.items),
        subtotal = bruto,
        taxAmount = detalle.addedTaxAmount.aCentavos(),
        tipAmount = cuenta.propinaPagadaCents.takeIf { it > 0 },
        discountAmount = detalle.discountAmount.aCentavos().coerceIn(0, bruto).takeIf { it > 0 },
        serviceChargeAmount = detalle.serviceChargeAmount.aCentavos().takeIf { it > 0 },
        total = cuenta.totalCents,
        paymentMethod = null,
        cardLastFour = null,
        cardBrand = null,
        cashTendered = null,
        changeAmount = null,
        transactionId = null,
        pagos = pagos,
        cashRoundingCents = 0,
    )
}

/** hz:a5bfa5e4:D6: los renglones de cocina de una cuenta guardada (sólo productos), con la categoría del catálogo para su estación. */
internal fun lineasDeCocinaDeLaCuenta(
    detalle: OrderDetail,
    categoriaPorProducto: Map<String, String?>,
): List<com.avoqado.pos.printing.routing.RoutableItem> = detalle.items.filter { it.productId != null && it.quantity > 0 }.map { item ->
    com.avoqado.pos.printing.routing.RoutableItem(
        orderItemId = item.id,
        productId = item.productId,
        // Codex r3 #4: la categoría que dice el SERVIDOR (con la que él rutea su comanda de pantalla) gana a la del catálogo de esta caja,
        // que puede ir atrasado o vacío; la del catálogo queda de respaldo para un SERVIDOR viejo.
        categoryId = item.categoryId ?: item.productId?.let { categoriaPorProducto[it] },
        // Codex r3 #5: lo vendido por peso va con sus kilos, como en el carrito (`CartItem.nombreEnCocina`) y en el SERVIDOR.
        productName = (item.productName?.takeIf { it.isNotBlank() } ?: "Artículo").let { nombre ->
            item.weightQuantity?.let { "$nombre (${com.avoqado.pos.pos.data.model.formatWeightKg(it)} kg)" } ?: nombre
        },
        quantity = item.quantity,
        modifiers = item.modifiers.map { com.avoqado.pos.pos.domain.etiquetaEnCocina(it.name, it.notes) },
        notes = item.notes,
        // Codex r4 #6: el tiempo elegido al vender viaja con la línea; sin él, un tiempo retenido salía en papel antes de liberarlo.
        serviceCourse = item.serviceCourse,
        externalId = item.externalId,
        orderPromotionId = item.orderPromotionId,
    )
}

/**
 * hz:d97109a2:D2 (Codex r1): el ticket final de una cuenta de Más › Cuentas que [pagoDeEsteCobro] dejó pagada, armado con [fresca], la
 * lectura del SERVIDOR DESPUÉS de este cobro: los productos, el total (con todas las propinas) y cada pago, también los que hizo otra caja
 * mientras tanto. Sólo lo de ESTE pago (recibido, cambio, últimos 4, redondeo, y la etiqueta si el SERVIDOR sólo dice «otra») sale de [base], el ticket de este cobro. null =
 * no se puede afirmar el ticket de toda la cuenta y sale [base] como siempre: la lectura no dice pagada, no trae este pago, sus pagos
 * no suman el total, o hay un reembolso (un abono devuelto sigue `COMPLETED` y su devolución viene en negativo, también la de la propina).
 */
internal fun reciboFinalDeLaCuenta(base: ReceiptData, fresca: OrderDetail, pagoDeEsteCobro: String?): ReceiptData? {
    if (pagoDeEsteCobro == null || fresca.payments.any { it.amount < 0 || it.tipAmount < 0 || it.status.contains("REFUND") }) return null
    val cuenta = fresca.comoEstadoDeLaCuenta()?.takeIf { it.pagada && it.cierre == null } ?: return null
    if (cuenta.pagos.size < 2 || cuenta.pagos.none { it.paymentId == pagoDeEsteCobro }) return null
    // Codex r2 #4 y #5: si los pagos no suman el total (una propina devuelta, un cobro de más) el papel no lo puede explicar. Un centavo
    // sí: el SERVIDOR da por pagada la cuenta con esa tolerancia (Codex r3 #1, `orderBalance`).
    if (kotlin.math.abs(cuenta.pagos.sumOf { it.montoCents } - cuenta.totalCents) > 1) return null
    val pagos = cuenta.pagos.map { p ->
        if (p.paymentId != pagoDeEsteCobro) PagoDelTicket(p.etiqueta, p.montoCents)
        else PagoDelTicket(
            // La del SERVIDOR si sabe cuál es (efectivo, tarjeta, saldo de tarjeta de regalo); si sólo dice «otra», la que eligió la cajera.
            etiqueta = p.etiqueta.takeUnless { it == "Otra forma de pago" } ?: base.paymentMethod ?: p.etiqueta,
            montoCents = p.montoCents,
            recibidoCents = base.cashTendered,
            cambioCents = base.changeAmount,
            ultimos4 = base.cardLastFour,
            redondeoCents = base.cashRoundingCents,
        )
    }
    return base.conDatosDeLaMesa(fresca, cuenta, pagos)
}
