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

enum class CierreDeLaCuenta { CANCELADA, JUNTADA, CERRADA }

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
    /** Las otras llaves con que la cola puede nombrar esta cuenta, según ese mismo GET ([com.avoqado.pos.tables.data.OrderDetail.otrasLlaves]). */
    val otrasLlaves: List<String> = emptyList(),
    /** El SERVIDOR le rechazó a este aparato algo de esta cuenta (hz:14c40593:D11) o de una unida (hz:b7db38c8:D2) y nadie lo ha revisado: no se cobra (el aviso). */
    val rechazoEnLaCola: String? = null,
    /** hz:c17d3715:D2: lo que lleva de [renglones] a [baseDeLaCuentaCents] (descuentos, cargo por servicio, IVA aparte), sólo para mostrarlo. */
    val ajustes: List<AjusteDeLaCuenta> = emptyList(),
    /** hz:14c40593:D4 (A10): la versión de la cuenta en ese mismo GET. null = no la dijo. */
    val version: Int? = null,
    /**
     * hz:0e9fdf20:D1: el anticipo de su cita, pagado en línea; ya está en [pagadoCents]. Sólo para mostrarlo: en [pagos] no va, porque esa lista
     * decide qué cobró otra persona.
     */
    val pagadoEnLineaCents: Int = 0,
    val pagadoEnLineaEtiqueta: String? = null,
) {
    val permiteCobrar: Boolean get() = !pagada && cierre == null && rechazoEnLaCola == null
    val baseDeLaCuentaCents: Int get() = totalCents - propinaPagadaCents

    /**
     * El resultado del cobro (la caja y la pantalla del cliente) puede decir el total de la cuenta: esta lectura ya es la de después de pagarla.
     * hz:2d85d6fc:D20: que falte $0 no basta. Una mesa en $0.00 tampoco debe nada ANTES de cobrarla, y quien dejó $10 de propina leía $0.00.
     */
    val cobradaCompleta: Boolean get() = admitePagoMixto && pagada && cierre == null && faltaCents == 0

    /**
     * hz:2ff61ccf:D3 (founder, 24-dic): el % de propina va sobre lo que paga ESTA persona: lo que falta, más lo que ella misma ya pagó de otra
     * forma ([deEstaPersona]; una sola persona que paga en dos formas sigue viendo el % de toda la cuenta, 28-nov). Si ese pago ya llevaba
     * propina, ya la dejó. Lo que no conste como suyo es de otra persona: ante la duda el % sale más chico, nunca sobre lo que pagó otro.
     */
    fun baseDeLaPropinaCents(deEstaPersona: Set<String>): Int = minOf(
        baseDeLaCuentaCents,
        faltaCents + pagos.filter { it.propinaCents == 0 && it.paymentId in deEstaPersona }.sumOf { it.montoCents },
    )
}

/** Un renglón entre los productos y «Consumo»: negativo si baja la cuenta, positivo si la sube. */
data class AjusteDeLaCuenta(val etiqueta: String, val cents: Int)

/**
 * hz:c17d3715:D2: productos por $250 y «Consumo $210.00» sin decir por qué. Los nombres son los de la cuenta de la mesa («IVA agregado»,
 * el de Pedidos). Salen sólo si con ellos la suma da EXACTO el consumo; si no, ninguno: nunca un importe que no se sabe de dónde viene.
 */
fun ajustesDeLaCuenta(
    productosCents: Int,
    descuentoCents: Int,
    cargoPorServicioCents: Int,
    ivaAparteCents: Int,
    consumoCents: Int,
): List<AjusteDeLaCuenta> = buildList {
    if (descuentoCents > 0) add(AjusteDeLaCuenta("Descuentos", -descuentoCents))
    if (cargoPorServicioCents > 0) add(AjusteDeLaCuenta("Cobros por servicio", cargoPorServicioCents))
    if (ivaAparteCents > 0) add(AjusteDeLaCuenta("IVA agregado", ivaAparteCents))
}.takeIf { ajustes -> productosCents + ajustes.sumOf { it.cents } == consumoCents }.orEmpty()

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
