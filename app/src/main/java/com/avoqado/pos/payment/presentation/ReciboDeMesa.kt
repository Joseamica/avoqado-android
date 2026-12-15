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

/**
 * hz:a5bfa5e4:D6 (plan B): el ticket de una venta de Cobrar que nació de un abono con saldo, al quedar pagada con [base] (el ticket de ESTE
 * cobro): los productos de la cuenta y cada forma de pago, lo de antes de la cuenta guardada y lo de este cobro de [base]. Sin red de por
 * medio: [detalle] es la lectura con que se abrió este cobro. null = la cuenta no trae su saldo; sale [base] como siempre.
 */
internal fun reciboDeCuentaLiquidada(
    base: ReceiptData,
    detalle: OrderDetail,
    pagoDeEsteCobro: String?,
    method: com.avoqado.pos.payment.data.model.PaymentMethod,
    etiquetaManual: String?,
): ReceiptData? {
    val antes = detalle.comoEstadoDeLaCuenta() ?: return null
    val este = PagoDelTicket(
        etiqueta = etiquetaManual ?: method.displayName,
        montoCents = base.total,
        recibidoCents = base.cashTendered,
        cambioCents = base.changeAmount,
        ultimos4 = base.cardLastFour,
        redondeoCents = base.cashRoundingCents,
    )
    val deAntes = antes.pagos.filter { it.paymentId != pagoDeEsteCobro }.map { PagoDelTicket(it.etiqueta, it.montoCents) }
    // Codex r3 #3: [detalle] es la lectura de ANTES de este cobro: su total y su propina todavía no traen la propina de este cobro.
    val propinaDeEste = base.tipAmount ?: 0
    return base.conDatosDeLaMesa(detalle,
        antes.copy(totalCents = antes.totalCents + propinaDeEste, propinaPagadaCents = antes.propinaPagadaCents + propinaDeEste), deAntes + este)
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
