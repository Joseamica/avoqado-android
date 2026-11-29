package com.avoqado.pos.cashdrawer.data

import kotlinx.serialization.Serializable

/**
 * "Cierre del día" (Square's end-of-day): the day's sales by tender plus the
 * blockers a manager must clear before closing. Read-only aggregate served by
 * GET /mobile/venues/:venueId/end-of-day — the server composes it from orders,
 * payments, cash drawer sessions and time entries, scoped to the VENUE-LOCAL day.
 */
@Serializable
data class EndOfDaySummary(
    val from: String = "",
    val to: String = "",
    val sales: EndOfDaySales = EndOfDaySales(),
    val openChecks: OpenChecks = OpenChecks(),
    val openDrawers: List<OpenDrawer> = emptyList(),
    val clockedInStaff: List<ClockedInStaff> = emptyList(),
    val readyToClose: Boolean = false,
    /**
     * Redondeo de efectivo del día (SERVIDOR aditivo, 27-nov; pesos con signo). Ya NO está en [sales] (la venta exacta). Sólo viene con
     * el permiso de ver el esperado (conteo ciego). null = no vino.
     */
    val cashRounding: Double? = null,
) {
    /** El renglón «Redondeo de efectivo» en centavos, o null si no se enseña (no vino o es 0). */
    val redondeoCents: Int? get() = cashRounding?.let { kotlin.math.round(it * 100).toInt() }?.takeIf { it != 0 }
}

@Serializable
data class EndOfDaySales(
    val totalCents: Int = 0,
    val tipsCents: Int = 0,
    val transactionCount: Int = 0,
    val averageTicketCents: Int = 0,
    val tenders: List<TenderTotal> = emptyList(),
)

@Serializable
data class TenderTotal(val method: String = "", val totalCents: Int = 0)

@Serializable
data class OpenChecks(val count: Int = 0, val totalCents: Int = 0)

@Serializable
data class OpenDrawer(
    val id: String = "",
    val openedByName: String = "",
    val openedAt: String = "",
    val startingAmountCents: Int = 0,
)

@Serializable
data class ClockedInStaff(
    val id: String = "",
    val name: String = "",
    val clockInTime: String = "",
    val status: String = "",
)

@Serializable
data class EndOfDayResponse(val success: Boolean = true, val data: EndOfDaySummary? = null)
