package com.avoqado.pos.giftcards.domain

import kotlin.math.min

/** [exacto] (fase 2, hz:ca384958:D3): con un premio combo sólo se paga [montoCents] completo, sin abono. */
data class MontoOfrecido(val montoCents: Int, val propinaCents: Int, val aviso: String?, val exacto: Boolean = false)
fun montoOfrecido(faltanteCents: Int, saldoCents: Int, propinaCents: Int, unSoloPago: Boolean = false): MontoOfrecido {
    // Un solo pago: la deuda completa sin propina, o nada (la hoja dice por qué y no ofrece el abono).
    if (unSoloPago) return if (faltanteCents in 1..saldoCents) MontoOfrecido(faltanteCents, 0, null, exacto = true)
        else MontoOfrecido(0, 0, com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO, exacto = true)
    val base = min(faltanteCents, saldoCents - propinaCents)
    return if (base > 0) MontoOfrecido(base, propinaCents, null)
    else MontoOfrecido(min(faltanteCents, saldoCents).coerceAtLeast(0), 0, when {
        saldoCents <= 0 -> TextosDeTarjetas.TARJETA_SIN_SALDO
        propinaCents > 0 -> TextosDeTarjetas.SALDO_NO_ALCANZA_PROPINA
        else -> null
    })
}
