package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ReservationStatus.*

enum class ReservationAction { CONFIRM, CHECK_IN, UNDO_CHECK_IN, COMPLETE, NO_SHOW, CANCEL, RESCHEDULE, CREATE, UPDATE }

object ReservationStateMachine {

    private val table: Map<ReservationAction, Set<ReservationStatus>> = mapOf(
        ReservationAction.CONFIRM to setOf(PENDING),
        ReservationAction.CHECK_IN to setOf(PENDING, CONFIRMED),
        ReservationAction.UNDO_CHECK_IN to setOf(CHECKED_IN),
        ReservationAction.COMPLETE to setOf(CHECKED_IN),
        ReservationAction.NO_SHOW to setOf(PENDING, CONFIRMED),
        // Como el SERVIDOR (Codex A2 #4): una vez que llegó, sólo se completa; un botón de cancelar ahí sólo daba un rechazo.
        ReservationAction.CANCEL to setOf(PENDING, CONFIRMED),
        ReservationAction.RESCHEDULE to setOf(PENDING, CONFIRMED),
        ReservationAction.UPDATE to setOf(PENDING, CONFIRMED, CHECKED_IN),  // can edit before completion
    )

    fun canExecute(current: ReservationStatus, action: ReservationAction): Boolean =
        current in (table[action] ?: emptySet())

    fun predictedNextStatus(current: ReservationStatus, action: ReservationAction): ReservationStatus = when (action) {
        ReservationAction.CONFIRM -> CONFIRMED
        ReservationAction.CHECK_IN -> CHECKED_IN
        ReservationAction.UNDO_CHECK_IN -> CONFIRMED
        ReservationAction.COMPLETE -> COMPLETED
        ReservationAction.CANCEL -> CANCELLED
        ReservationAction.NO_SHOW -> NO_SHOW
        ReservationAction.RESCHEDULE -> current  // reschedule keeps status
        ReservationAction.CREATE -> current      // not a transition; callers won't invoke this
        ReservationAction.UPDATE -> current      // update keeps existing status
    }
}
