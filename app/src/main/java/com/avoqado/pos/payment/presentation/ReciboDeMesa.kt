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
    return base.conDatosDeLaMesa(detalle, antes.copy(propinaPagadaCents = antes.propinaPagadaCents + (base.tipAmount ?: 0)), deAntes + este)
}

/** hz:a5bfa5e4:D6: los renglones de cocina de una cuenta guardada (sólo productos), con la categoría del catálogo para su estación. */
internal fun lineasDeCocinaDeLaCuenta(
    detalle: OrderDetail,
    categoriaPorProducto: Map<String, String?>,
): List<com.avoqado.pos.printing.routing.RoutableItem> = detalle.items.filter { it.productId != null && it.quantity > 0 }.map { item ->
    com.avoqado.pos.printing.routing.RoutableItem(
        orderItemId = item.id,
        productId = item.productId,
        categoryId = item.productId?.let { categoriaPorProducto[it] },
        productName = item.productName?.takeIf { it.isNotBlank() } ?: "Artículo",
        quantity = item.quantity,
        modifiers = item.modifiers.map { com.avoqado.pos.pos.domain.etiquetaEnCocina(it.name, it.notes) },
        notes = item.notes,
    )
}
