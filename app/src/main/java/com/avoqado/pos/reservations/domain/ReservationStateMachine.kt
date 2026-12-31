package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ReservationStatus.*

enum class ReservationAction {
    CONFIRM, CHECK_IN, UNDO_CHECK_IN, COMPLETE, NO_SHOW, CANCEL, RESCHEDULE, CREATE, UPDATE,

    /** hz:db4e970e:D1: ya llegó y la atendió otra persona. Desde «Personal» en la ficha, no en la barra. */
    CHANGE_STAFF,

    /** hz:0e9fdf20:D1: sólo desde «¿Qué pasó en la caja?»; nunca en la barra de botones (por eso no están en la tabla de abajo). */
    DEPOSIT_SETTLED, DEPOSIT_REFUND,

    /** hz:0e9fdf20:D4: «El negocio se los queda». */
    DEPOSIT_KEEP,

    /** hz:0e9fdf20:D23: «Pedir anticipo», «Volver a mandar» y «Quitar anticipo», desde su sección de la ficha. */
    DEPOSIT_REQUEST, DEPOSIT_SEND, DEPOSIT_REMOVE,

    /** hz:0e9fdf20:D24: el anticipo entra a la caja, o sale de ella. */
    DEPOSIT_RECEIVE, DEPOSIT_PAY_BACK,
}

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
        ReservationAction.UPDATE to setOf(PENDING, CONFIRMED),  // igual: con «Llegó», «Guardar» siempre se rechazaba (hz:b0318b41:D6)
        ReservationAction.CHANGE_STAFF to setOf(CHECKED_IN, COMPLETED), // antes de llegar va con «Editar»
    )

    fun canExecute(current: ReservationStatus, action: ReservationAction): Boolean =
        current in (table[action] ?: emptySet())
}
