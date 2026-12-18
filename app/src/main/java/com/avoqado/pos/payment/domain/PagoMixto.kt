package com.avoqado.pos.payment.domain

import com.avoqado.pos.payment.data.model.PaymentItem

data class PagoDeLaCuenta(
    val paymentId: String,
    val etiqueta: String,
    val montoCents: Int,
    val propinaCents: Int,
    val recibidoCents: Int? = null,
    val cambioCents: Int? = null,
    val redondeoCents: Int = 0,
    /** Codex r6 #1: si entró efectivo lo dice el método, nunca la etiqueta: un negocio puede llamar «Efectivo» a otra forma de pago. */
    val esEfectivo: Boolean = false,
)

enum class CierreDeLaCuenta { CANCELADA, CERRADA }

/** Cada instancia distingue un último pago preparado, incluso si otro tiene los mismos importes. */
class UltimoPagoDeMesa(
    val montoCents: Int,
    val etiqueta: String,
    val nombreTerminal: String? = null,
    val recibidoCents: Int? = null,
    val cambioCents: Int? = null,
    val redondeoCents: Int = 0,
    val propinaRegistradaCents: Int? = null,
    val urlDelReciboDelPago: String? = null,
)

data class EstadoDeLaCuenta(
    val totalCents: Int,
    val pagadoCents: Int,
    val faltaCents: Int,
    val propinaPagadaCents: Int,
    val pagada: Boolean,
    val pagos: List<PagoDeLaCuenta>,
    val admitePagoMixto: Boolean = true,
    val cierre: CierreDeLaCuenta? = null,
    /** Productos de la cuenta completa obtenidos del mismo GET del saldo, sólo para mostrarlos. */
    val renglones: List<PaymentItem> = emptyList(),
    /** hz:b7db38c8:D2: las cuentas que se juntaron en ésta, según ese mismo GET. */
    val cuentasUnidas: List<String> = emptyList(),
    /** hz:b7db38c8:D2: el SERVIDOR le rechazó a este aparato algo de una cuenta unida y nadie lo ha revisado: no se cobra (el aviso). */
    val rechazoDeUnida: String? = null,
) {
    val permiteCobrar: Boolean get() = !pagada && cierre == null && rechazoDeUnida == null
    val baseDeLaCuentaCents: Int get() = totalCents - propinaPagadaCents
}

sealed interface RepartoDeParte {
    data class Ok(val baseCents: Int, val propinaCents: Int, val cambioCents: Int) : RepartoDeParte
    data object MasQueLoQueFalta : RepartoDeParte
    data object MontoInvalido : RepartoDeParte
    data class PropinaDebeIrEnEstePago(val propinaCents: Int) : RepartoDeParte
}

fun repartirParte(
    montoCents: Int,
    faltaBaseCents: Int,
    propinaCents: Int,
    llevaPropina: Boolean,
    esEfectivo: Boolean,
): RepartoDeParte {
    if (montoCents <= 0 || faltaBaseCents <= 0 || propinaCents < 0) return RepartoDeParte.MontoInvalido
    if (propinaCents > 0 && (!llevaPropina || montoCents <= propinaCents)) {
        return RepartoDeParte.PropinaDebeIrEnEstePago(propinaCents)
    }
    val base = montoCents - propinaCents
    if (base > faltaBaseCents && !esEfectivo) return RepartoDeParte.MasQueLoQueFalta
    return RepartoDeParte.Ok(base.coerceAtMost(faltaBaseCents), propinaCents, (base - faltaBaseCents).coerceAtLeast(0))
}
