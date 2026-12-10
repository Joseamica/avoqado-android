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
    /**
     * Vales por área emitidos HOY (día del negocio, [from]..[to]) que nadie cobró (SERVIDOR aditivo, hz:ddfcd1d0:D2). null = el
     * negocio no usa vales por área, o el servidor todavía no lo manda: el renglón no se enseña. Con vales y ninguno
     * pendiente llega con `count = 0`. No cuenta para [readyToClose]: avisa, no bloquea.
     */
    val unpaidAreaTickets: UnpaidAreaTickets? = null,
    /**
     * Varias cajas (SERVIDOR aditivo, hz:de3ca3e4:D1): como [readyToClose] pero sin contar las cajas abiertas (una caja abierta avisa,
     * no frena el cierre del día). null = SERVIDOR viejo: manda [readyToClose].
     */
    val listoParaCerrar: Boolean? = null,
    /** Varias cajas: una fila por caja del día. null = SERVIDOR viejo (la pantalla pinta lo de hoy). */
    val porCaja: List<FilaDeCaja>? = null,
    /** Las filas + «Sin caja» en «debe haber»; «contado» y «diferencia», sólo de las filas. */
    val porCajaTotal: TotalPorCaja? = null,
    /** El efectivo del día que no entró a ninguna caja (aparatos en «Ninguna», cobrado sin caja abierta…), con signo. null = sin dato. */
    val sinCajaCents: Int? = null,
) {
    /** El renglón «Redondeo de efectivo» en centavos, o null si no se enseña (no vino o es 0). */
    val redondeoCents: Int? get() = cashRounding?.let { kotlin.math.round(it * 100).toInt() }?.takeIf { it != 0 }

    /**
     * Los vales sin cobrar que pueden ir en el PAPEL de un corte que cerró (o se imprime, si es parcial) en [cierreMillis].
     * Son los de HOY: sólo van en el corte de una caja de hoy. Reimprimir el corte de otro día con los vales de hoy dejaría
     * archivado un papel falso, así que ahí no sale la sección.
     */
    fun valesParaElCorte(cierreMillis: Long): ValesDelDia? {
        val vales = unpaidAreaTickets ?: return null
        val desde = runCatching { java.time.Instant.parse(from).toEpochMilli() }.getOrNull() ?: return null
        val hasta = runCatching { java.time.Instant.parse(to).toEpochMilli() }.getOrNull() ?: return null
        return ValesDelDia(vales, from).takeIf { cierreMillis in desde..hasta }
    }
}

/**
 * Los vales sin cobrar de UN día del negocio, listos para el papel de un corte. [desde] es el inicio de ese día (instante
 * ISO, el `from` del resumen): el papel imprime esa fecha, porque una caja que abrió ayer y cierra hoy a las 00:05 lleva en el
 * encabezado la fecha de ayer y sus vales son los de hoy.
 */
data class ValesDelDia(val vales: UnpaidAreaTickets, val desde: String)

/** Vales por área sin cobrar. [count] y [totalCents] son de TODOS; [tickets] puede venir acotada por el servidor. */
@Serializable
data class UnpaidAreaTickets(
    val count: Int = 0,
    val totalCents: Int = 0,
    val tickets: List<UnpaidAreaTicket> = emptyList(),
)

/** [status]: `ISSUED` (emitido), `CLAIMED` (una caja lo está cobrando) o `EXPIRED` (venció sin cobrarse). */
@Serializable
data class UnpaidAreaTicket(
    val code: String = "",
    val areaName: String = "",
    val totalCents: Int = 0,
    val issuedAt: String = "",
    val issuedByName: String? = null,
    val terminalName: String? = null,
    val status: String = "",
)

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
    /** Varias cajas (aditivo): «Caja principal» o el nombre de la caja extra. */
    val cajaNombre: String? = null,
)

/**
 * Una caja en el «Cierre del día» (Task 8 del SERVIDOR). «Debe haber» = el esperado firmado de cada sesión cerrada + el de ahora de cada
 * abierta; «contado» y «diferencia», sólo de las cerradas con conteo (null si no hay). Sin `cash-drawer:view-expected`, «debe haber» y
 * «diferencia» llegan null (conteo ciego). [cajaId] null = la principal.
 */
@Serializable
data class FilaDeCaja(
    val cajaId: String? = null,
    val nombre: String = "",
    val abierta: Boolean = false,
    val debeHaberCents: Int? = null,
    val contadoCents: Int? = null,
    val diferenciaCents: Int? = null,
    val enCursoCents: Int? = null,
    /**
     * hz:e442c30d:D2: lo que llegó a esta caja después de firmar su corte (con signo). No está en [debeHaberCents] (el corte firmado no
     * cambia) pero sí en el «debe haber» del Total. Sólo viaja si hay; null en conteo ciego.
     */
    val llegoDespuesCents: Int? = null,
)

@Serializable
data class TotalPorCaja(
    val debeHaberCents: Int? = null,
    val contadoCents: Int? = null,
    val diferenciaCents: Int? = null,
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
