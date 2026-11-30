package com.avoqado.pos.payment.presentation

import com.avoqado.pos.core.util.aCentavos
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
