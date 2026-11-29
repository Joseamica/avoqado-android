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

/** «+$0.08» / «−$0.42»: el importe del redondeo con su signo, para PANTALLAS (el papel usa el guion ASCII: `CorteTicketBuilder.importeDelRedondeo`). */
fun importeDeRedondeo(r: Int): String = (if (r < 0) "−" else "+") + formatMoneyFromCents(abs(r))

/**
 * La línea gris bajo «Cobrado $40.00» en la pantalla del cajero y en la del cliente: «Venta $39.92 · Redondeo +$0.08». null sin
 * redondeo (la pantalla queda como hoy). [ventaCents] es la venta exacta (con propina); lo cobrado es `venta + r`.
 */
fun lineaDeVentaYRedondeo(ventaCents: Int, r: Int): String? =
    if (r == 0) null else "Venta ${formatMoneyFromCents(ventaCents)} · Redondeo ${importeDeRedondeo(r)}"

/** Lo que se manda cuando el SERVIDOR corrigió el total al crear la orden (decisión «B» del founder, 27-nov). Importes con propina. */
data class Correccion(
    val amountCents: Int,
    val roundingCents: Int,
    val cambioCents: Int,
    /** Cambio definitivo − cambio enseñado antes de confirmar: + «devuelve más», − «diste de más». */
    val diferenciaDeCambioCents: Int,
    /** > 0 sólo si no alcanza ni redondeado (regla 4): lo mismo que pedirá el siguiente intento. */
    val faltanCents: Int,
)

/**
 * 🔴 Nunca se recalcula el redondeo con el precio nuevo si eso cambia lo que la cajera ya cobró (r7 #4, r8 #1, r9 #2/#3, r10 #3/#4):
 * 1. mismo escalón (`T + r(T) == E + r(E)`) ⇒ T con r(T): mismo efectivo, mismo cambio;
 * 2. cambia el escalón y `recibido ≥ T` ⇒ T exacto con r 0, cambio con centavos (el camino de hoy sin redondeo);
 * 3. `T > recibido ≥ T + r(T)` ⇒ T con r(T): no se pide un dinero que el siguiente intento aceptaría;
 * 4. no alcanza ni redondeado ⇒ E con r(E), como hoy («se cobra el estimado»), y `faltanCents = T + r(T) − recibido`.
 * Con [modo] null (no liquida, modo apagado o servidor viejo) es exactamente la regla de hoy.
 */
fun decidirTrasCorreccion(estimadoCents: Int, servidorCents: Int, recibidoCents: Int, modo: ModoDeRedondeo?): Correccion {
    fun r(x: Int) = modo?.let { redondearEfectivo(x, it) } ?: 0
    val efectivoVisto = estimadoCents + r(estimadoCents)
    val efectivoNuevo = servidorCents + r(servidorCents)
    var faltan = 0
    val (amount, rounding) = when {
        efectivoNuevo == efectivoVisto -> servidorCents to r(servidorCents)
        recibidoCents >= servidorCents -> servidorCents to 0
        recibidoCents >= efectivoNuevo -> servidorCents to r(servidorCents)
        else -> {
            // Sólo aquí: en la regla 2 con «hacia arriba» T + r(T) puede pasar de lo recibido y aun así alcanza (se cobra T exacto).
            faltan = efectivoNuevo - recibidoCents
            estimadoCents to r(estimadoCents)
        }
    }
    val cambio = (recibidoCents - amount - rounding).coerceAtLeast(0)
    val cambioEnsenado = (recibidoCents - efectivoVisto).coerceAtLeast(0)
    return Correccion(amount, rounding, cambio, cambio - cambioEnsenado, faltan)
}
