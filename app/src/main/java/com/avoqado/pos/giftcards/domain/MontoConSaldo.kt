package com.avoqado.pos.giftcards.domain

import kotlin.math.min

/** [exacto] (fase 2, hz:ca384958:D3): con un premio combo sólo se paga [montoCents] completo, sin abono. */
data class MontoOfrecido(val montoCents: Int, val propinaCents: Int, val aviso: String?, val exacto: Boolean = false)
fun montoOfrecido(faltanteCents: Int, saldoCents: Int, propinaCents: Int, unSoloPago: Boolean = false): MontoOfrecido {
    // Un solo pago: la deuda completa, o nada (la hoja dice por qué y no ofrece el abono). Con propina, las dos juntas (D26).
    if (unSoloPago) return when {
        faltanteCents == 0 && propinaCents > 0 -> MontoOfrecido(0, 0, TextosDeTarjetas.PREMIO_CUBRE_TODO, exacto = true) // Codex r2 #4
        faltanteCents > saldoCents -> MontoOfrecido(0, 0, TextosDeTarjetas.SALDO_NO_ALCANZA_COMBO, exacto = true)
        faltanteCents <= 0 -> MontoOfrecido(0, 0, com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO, exacto = true)
        propinaCents <= saldoCents - faltanteCents -> MontoOfrecido(faltanteCents, propinaCents, null, exacto = true)
        else -> MontoOfrecido(0, 0, TextosDeTarjetas.SALDO_NO_ALCANZA_PROPINA_COMBO, exacto = true) // Codex r5 #2
    }
    val base = min(faltanteCents, saldoCents - propinaCents)
    return if (base > 0) MontoOfrecido(base, propinaCents, null)
    else MontoOfrecido(min(faltanteCents, saldoCents).coerceAtLeast(0), 0, when {
        saldoCents <= 0 -> TextosDeTarjetas.TARJETA_SIN_SALDO
        propinaCents > 0 -> TextosDeTarjetas.SALDO_NO_ALCANZA_PROPINA
        else -> null
    })
}
