package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable

/**
 * «Deshacer llegada» (`POST …/{id}/check-in/undo`). [expectedCheckedInAt] es la llegada que enseña la pantalla: si la reserva ya trae
 * otra más nueva, el SERVIDOR se niega en vez de deshacer ésa.
 */
@Serializable
data class UndoCheckInRequest(val expectedCheckedInAt: String? = null)

/** `ALREADY_UNDONE` = ya no estaba en «Llegó». [cancelledOrder]: la cuenta sin cobrar que abrió esa llegada y se canceló con ella. */
@Serializable
data class UndoCheckInResult(
    val outcome: String,
    val reservation: Reservation,
    val cancelledOrder: CancelledOrderLite? = null,
)

@Serializable
data class CancelledOrderLite(val id: String, val orderNumber: String)
