package com.avoqado.pos.cashdrawer.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

// MARK: - Enums

enum class CashDrawerStatus {
    OPEN,
    CLOSED,
}

enum class CashDrawerEventType {
    OPEN,
    PAY_IN,
    PAY_OUT,
    CASH_SALE,
    CLOSE,

    /**
     * hz:da5edf63:D1: una entrada o un retiro que el SERVIDOR rechazó al volver la red. Sólo existen en el aparato: se ven en
     * «Movimientos» y no cuentan en ninguna suma (todas filtran por [PAY_IN] o [PAY_OUT]).
     */
    PAY_IN_NO_REGISTRADA,
    PAY_OUT_NO_REGISTRADO,
}

// MARK: - Room Entities

@Entity(tableName = "cash_drawer_sessions")
data class CashDrawerSessionEntity(
    @PrimaryKey val id: String,
    val venueId: String,
    val deviceName: String?,
    val openedByStaffId: String,
    val openedByName: String,
    val openedAt: Long,
    val startingAmountCents: Int,
    val closedByStaffId: String? = null,
    val closedByName: String? = null,
    val closedAt: Long? = null,
    val actualAmountCents: Int? = null,
    val overShortCents: Int? = null,
    val closingNote: String? = null,
    val status: String = CashDrawerStatus.OPEN.name,
    /**
     * Varias cajas (v26, hz:de3ca3e4:D1): de qué caja de la sucursal es esta sesión. `null` = la «Caja principal» (como en el
     * SERVIDOR, `cashRegisterId = null`); una fila de antes de la v26 queda en null, que es lo que era. Dos sesiones de cajas
     * distintas nunca se funden.
     */
    val cajaId: String? = null,
)

@Entity(tableName = "cash_drawer_events")
data class CashDrawerEventEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val venueId: String,
    val type: String,
    val amountCents: Int,
    val note: String?,
    val staffId: String,
    val staffName: String,
    val orderId: String? = null,
    val createdAt: Long,
    /** Redondeo de efectivo (v25): la parte de [amountCents] que es ajuste de caja (con signo), no venta. 0 = sin redondeo. */
    @androidx.room.ColumnInfo(defaultValue = "0") val roundingCents: Int = 0,
    /**
     * Redondeo de efectivo (v25, Codex POS r3 #2): la llave del cobro que originó esta venta (`paymentIdempotencyKey` del SERVIDOR, o la
     * del cobro de este aparato). null = sin llave, o no se sabe (mira [paymentKeyKnown]).
     */
    val paymentIdempotencyKey: String? = null,
    /**
     * true = se sabe de qué cobro es: el SERVIDOR mandó el campo (aunque fuera `null`: un pago sin llave, una liquidación del DASHBOARD)
     * o la escribió este aparato con la llave de su cobro. false = servidor viejo o fila de antes de la v25: se parea por importe.
     */
    @androidx.room.ColumnInfo(defaultValue = "0") val paymentKeyKnown: Boolean = false,
    /**
     * v30 (hz:ddb06eb6:D2) — a qué hora se cobró esta venta: la del SERVIDOR (`horaDelCobro`) o, mientras no sube, la que viaja con su cobro en
     * la cola. Sólo para ENSEÑARLA y ordenar la lista ([horaQueSeEnsena]). null = se enseña [createdAt]. 🔴 [createdAt] sigue siendo la
     * hora de llegada: con ella deciden las reglas de dinero de la caja (qué movimientos se mudan, qué venta es la copia de cuál). No
     * pongas ésta ahí.
     */
    val horaDelCobro: Long? = null,
)

/** La hora de un movimiento en pantalla: la del cobro si se sabe; si no, la que ya tenía. */
internal val CashDrawerEventEntity.horaQueSeEnsena: Long get() = horaDelCobro ?: createdAt
