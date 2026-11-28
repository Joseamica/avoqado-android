package com.avoqado.pos.payment.domain

import com.avoqado.pos.core.util.formatMoneyFromCents
import kotlin.math.abs

/**
 * Redondeo de efectivo configurable: el negocio elige en el DASHBOARD cómo se redondea el cobro EN EFECTIVO al $0.50. La venta
 * queda exacta; `r` (centavos, con signo) es del cajón, como el «cash rounding» de Square.
 *
 * 🔴 El POS es el ÚNICO que decide `r`. Espejo exacto de avoqado-server `src/services/shared/redondeoDeEfectivo.ts`, con los
 * mismos vectores (`src/test/resources/redondeo-de-efectivo-casos.json`). «Nunca a $0»: si dejaría el cobro en 0, no se redondea.
 */
enum class ModoDeRedondeo { OFF, DOWN, NEAREST, UP }

private const val PASO_CENTS = 50

fun redondearEfectivo(dueCents: Int, modo: ModoDeRedondeo): Int {
    val resto = dueCents % PASO_CENTS
    if (dueCents <= 0 || resto == 0 || modo == ModoDeRedondeo.OFF) return 0
    val r = when (modo) {
        ModoDeRedondeo.DOWN -> -resto
        ModoDeRedondeo.UP -> PASO_CENTS - resto
        else -> if (resto < PASO_CENTS / 2) -resto else PASO_CENTS - resto
    }
    return if (dueCents + r <= 0) 0 else r
}

/** El valor que manda el SERVIDOR; null (servidor viejo o valor que esta versión no conoce) ⇒ no se redondea. */
fun modoDeRedondeoDe(valor: String?): ModoDeRedondeo? = ModoDeRedondeo.entries.firstOrNull { it.name == valor }

/** La línea gris de la pantalla de cobro: «Redondeo +$0.08 · al $0.50 más cercano». */
fun textoDeRedondeo(r: Int, modo: ModoDeRedondeo): String {
    val signo = if (r < 0) "−" else "+"
    val como = when (modo) {
        ModoDeRedondeo.DOWN -> "hacia abajo"
        ModoDeRedondeo.UP -> "hacia arriba"
        else -> "al \$0.50 más cercano"
    }
    return "Redondeo $signo${formatMoneyFromCents(abs(r))} · $como"
}

/** Lo que se manda cuando el SERVIDOR corrigió el total al crear la orden (decisión «B» del founder, 27-nov). Importes con propina. */
data class Correccion(
    val amountCents: Int,
    val roundingCents: Int,
    val cambioCents: Int,
    val cambioDeMasCents: Int,
    /** El precio subió de escalón y el efectivo no alcanza: se cobra lo que vio la cajera, como hoy («se cobra el estimado»). */
    val faltaDinero: Boolean,
)

/**
 * 🔴 Nunca se recalcula el redondeo con el precio nuevo si eso cambia lo que la cajera ya cobró (r7 #4, r8 #1, r9 #2/#3):
 * 1. mismo escalón (`T + r(T) == E + r(E)`) ⇒ T con r(T): mismo efectivo, mismo cambio;
 * 2. cambia el escalón y `recibido ≥ T` ⇒ T exacto con r 0, cambio con centavos (el camino de hoy sin redondeo);
 * 3. cambia el escalón y no alcanza ⇒ E con r(E), como hoy.
 * Con [modo] null (no liquida, modo apagado o servidor viejo) es exactamente la regla de hoy.
 */
fun decidirTrasCorreccion(estimadoCents: Int, servidorCents: Int, recibidoCents: Int, modo: ModoDeRedondeo?): Correccion {
    fun r(x: Int) = modo?.let { redondearEfectivo(x, it) } ?: 0
    val efectivoVisto = estimadoCents + r(estimadoCents)
    val (amount, rounding, falta) = when {
        servidorCents + r(servidorCents) == efectivoVisto -> Triple(servidorCents, r(servidorCents), false)
        recibidoCents >= servidorCents -> Triple(servidorCents, 0, false)
        else -> Triple(estimadoCents, r(estimadoCents), true)
    }
    val retenido = amount + rounding
    return Correccion(amount, rounding, (recibidoCents - retenido).coerceAtLeast(0), (efectivoVisto - retenido).coerceAtLeast(0), falta)
}
