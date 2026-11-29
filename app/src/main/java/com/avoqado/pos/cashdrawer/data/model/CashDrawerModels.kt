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
     * del cobro de este aparato). null = sin llave, o no se sabe (mira [paymentKeyKnown]). Con [paymentKeyKnown] false puede traer
     * `CashDrawerRepository.LLAVE_NO_DISPONIBLE`: llegó en una lectura en la que al SERVIDOR le fallaron las llaves (no se parea por importe).
     */
    val paymentIdempotencyKey: String? = null,
    /**
     * true = se sabe de qué cobro es: el SERVIDOR mandó el campo (aunque fuera `null`: un pago sin llave, una liquidación del DASHBOARD)
     * o la escribió este aparato con la llave de su cobro. false = servidor viejo o fila de antes de la v25: se parea por importe.
     */
    @androidx.room.ColumnInfo(defaultValue = "0") val paymentKeyKnown: Boolean = false,
)
