package com.avoqado.pos.payment.data

import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.CierreDeLaCuenta
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.domain.ajustesDeLaCuenta
import com.avoqado.pos.payment.domain.nombrePropioDelPago
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.presentation.combosDeLosRenglones
import com.avoqado.pos.tables.presentation.renglonesDePreCuenta
import kotlinx.coroutines.CancellationException

internal suspend fun TableServiceRepository.leerCuenta(venueId: String, orderId: String): EstadoDeLaCuenta? =
    leerDetalleDeCuenta(venueId, orderId)?.comoEstadoDeLaCuenta()

internal suspend fun TableServiceRepository.leerDetalleDeCuenta(venueId: String, orderId: String): OrderDetail? {
    val detalle = getOrderDetail(venueId, orderId)
    (detalle.exceptionOrNull() as? CancellationException)?.let { throw it }
    return detalle.getOrNull()?.takeIf { it.id == orderId }
}

internal val fuentesDePlataforma = setOf("RAPPI", "UBER_EATS", "DIDI_FOOD", "DELIVERY_PLATFORM")

/** hz:a5bfa5e4:D6: un pago con saldo de tarjeta de regalo se llama así en el ticket, no «Otra forma de pago». */
internal fun OrderDetailPayment.etiquetaEnElPapel(): String =
    if (esSaldoDeTarjeta) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.FILA_COBRO
    else nombrePropioDelPago(method, tenderLabel) ?: when (method) {
        "CASH" -> "Efectivo"
        "CREDIT_CARD", "DEBIT_CARD" -> "Tarjeta"
        "BANK_TRANSFER" -> "Transferencia"
        else -> "Otra forma de pago"
    }

internal fun OrderDetail.comoEstadoDeLaCuenta(): EstadoDeLaCuenta? {
    val saldo = preBillBalance ?: return null
    if (paymentStatus.isBlank() || saldo.remainingBalanceCents < 0 ||
        saldo.tipAmountCents !in 0..saldo.orderTotalCents || saldo.totalPaidCents < 0
    ) return null
    val cierre = when {
        status == "CANCELLED" -> if (juntadaCon != null) CierreDeLaCuenta.JUNTADA else CierreDeLaCuenta.CANCELADA
        status == "DELETED" || paymentStatus == "REFUNDED" -> CierreDeLaCuenta.CERRADA
        else -> null
    }
    val pagada = cierre == null && paymentStatus.equals("PAID", ignoreCase = true)
    return EstadoDeLaCuenta(
        totalCents = saldo.orderTotalCents,
        pagadoCents = saldo.totalPaidCents,
        faltaCents = if (pagada) 0 else saldo.remainingBalanceCents,
        propinaPagadaCents = saldo.tipAmountCents,
        pagada = pagada,
        // El GET publica los reembolsos con importe negativo y separa la propina del importe.
        pagos = payments.mapNotNull { pago ->
            if (pago.status != "COMPLETED" || pago.id.isBlank() || !pago.amount.isFinite() ||
                !pago.tipAmount.isFinite() || pago.amount <= 0
            ) return@mapNotNull null
            PagoDeLaCuenta(
                paymentId = pago.id,
                etiqueta = pago.etiquetaEnElPapel(),
                montoCents = pago.amount.aCentavos() + pago.tipAmount.aCentavos(),
                propinaCents = pago.tipAmount.aCentavos(),
                esEfectivo = pago.method == "CASH" && !pago.esSaldoDeTarjeta,
            )
        },
        admitePagoMixto = !esCuentaDeTarjetas && source !in fuentesDePlataforma,
        cierre = cierre,
        version = version,
        pagadoEnLineaCents = pagadoEnLineaCents ?: 0,
        pagadoEnLineaEtiqueta = pagadoEnLineaEtiqueta,
        otrasLlaves = otrasLlaves,
        renglones = renglonesDePreCuenta(items).zip(combosDeLosRenglones(items, promotions)) { renglon, combo ->
            PaymentItem(
                name = renglon.name,
                quantity = renglon.quantity,
                unitPrice = renglon.unitPrice,
                lineTotal = renglon.totalPrice,
                modifiers = renglon.modifiers.orEmpty(),
                note = renglon.note,
                isCortesia = renglon.isCortesia,
                weightSummary = renglon.weightSummary,
                combo = combo,
            )
        },
    ).let { cuenta ->
        cuenta.copy(ajustes = ajustesDeLaCuenta(
            productosCents = cuenta.renglones.sumOf { it.lineTotal },
            descuentoCents = discountAmount.aCentavos(),
            cargoPorServicioCents = serviceChargeAmount.aCentavos(),
            ivaAparteCents = addedTaxAmount.aCentavos(),
            consumoCents = cuenta.baseDeLaCuentaCents,
        ))
    }
}
