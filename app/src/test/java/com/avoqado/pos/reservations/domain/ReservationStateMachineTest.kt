package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.ReservationStatus.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReservationStateMachineTest {

    @Test
    fun `confirm allowed only from PENDING`() {
        assertTrue(ReservationStateMachine.canExecute(PENDING, ReservationAction.CONFIRM))
        assertFalse(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.CONFIRM))
        assertFalse(ReservationStateMachine.canExecute(CANCELLED, ReservationAction.CONFIRM))
    }

    @Test
    fun `check-in allowed from PENDING or CONFIRMED`() {
        assertTrue(ReservationStateMachine.canExecute(PENDING, ReservationAction.CHECK_IN))
        assertTrue(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.CHECK_IN))
        assertFalse(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.CHECK_IN))
        assertFalse(ReservationStateMachine.canExecute(COMPLETED, ReservationAction.CHECK_IN))
    }

    @Test
    fun `complete allowed only from CHECKED_IN`() {
        assertTrue(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.COMPLETE))
        assertFalse(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.COMPLETE))
    }

    @Test
    fun `no-show allowed from PENDING or CONFIRMED`() {
        assertTrue(ReservationStateMachine.canExecute(PENDING, ReservationAction.NO_SHOW))
        assertTrue(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.NO_SHOW))
        assertFalse(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.NO_SHOW))
    }

    @Test
    fun `cancel allowed before arrival, like the server (Codex A2 #4)`() {
        assertTrue(ReservationStateMachine.canExecute(PENDING, ReservationAction.CANCEL))
        assertTrue(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.CANCEL))
        // El SERVIDOR sólo deja COMPLETED desde CHECKED_IN: un botón de cancelar ahí sólo daría un rechazo.
        assertFalse(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.CANCEL))
        assertFalse(ReservationStateMachine.canExecute(COMPLETED, ReservationAction.CANCEL))
    }

    @Test
    fun `reschedule allowed from active non-checked-in`() {
        assertTrue(ReservationStateMachine.canExecute(PENDING, ReservationAction.RESCHEDULE))
        assertTrue(ReservationStateMachine.canExecute(CONFIRMED, ReservationAction.RESCHEDULE))
        assertFalse(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.RESCHEDULE))
        assertFalse(ReservationStateMachine.canExecute(CANCELLED, ReservationAction.RESCHEDULE))
    }

    /** hz:b0318b41:D6: el SERVIDOR sólo cambia una reserva PENDING o CONFIRMED; con «Llegó», «Guardar» siempre se rechazaba. */
    @Test
    fun `editar solo antes de la llegada, como el SERVIDOR`() {
        for (antes in listOf(PENDING, CONFIRMED)) {
            assertTrue("$antes", ReservationStateMachine.canExecute(antes, ReservationAction.UPDATE))
        }
        for (despues in listOf(CHECKED_IN, COMPLETED, CANCELLED, NO_SHOW)) {
            assertFalse("$despues", ReservationStateMachine.canExecute(despues, ReservationAction.UPDATE))
        }
    }

    @Test
    fun `deshacer llegada solo desde Llego`() {
        assertTrue(ReservationStateMachine.canExecute(CHECKED_IN, ReservationAction.UNDO_CHECK_IN))
        for (otro in listOf(PENDING, CONFIRMED, COMPLETED, CANCELLED, NO_SHOW)) {
            assertFalse("$otro", ReservationStateMachine.canExecute(otro, ReservationAction.UNDO_CHECK_IN))
        }
    }
}
