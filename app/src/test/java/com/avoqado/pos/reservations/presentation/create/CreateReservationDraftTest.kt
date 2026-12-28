package com.avoqado.pos.reservations.presentation.create

import com.avoqado.pos.reservations.domain.CreateReservationDraft
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class CreateReservationDraftTest {
    @Test
    fun `draft produces matching ISO timestamps in venue zone`() {
        val draft = CreateReservationDraft(
            customerId = "c1",
            productId = "p1",
            durationMinutes = 90,
            date = LocalDate.of(2026, 5, 1),
            time = LocalTime.of(19, 30),
            partySize = 4,
        )
        val req = draft.toRequest(ZoneId.of("America/Mexico_City"))
        // 19:30 CDMX (UTC-6 standard) = 01:30 UTC next day
        assertEquals("2026-05-02T01:30:00Z", req.startsAt)
        assertEquals("2026-05-02T03:00:00Z", req.endsAt)
        assertEquals(4, req.partySize)
        assertEquals("c1", req.customerId)
        assertEquals("p1", req.productId)
    }

    @Test
    fun `staff aware appointment request opts into base window and over capacity consent`() {
        val draft = CreateReservationDraft(
            customerId = "c1",
            productId = "p1",
            productType = "APPOINTMENTS_SERVICE",
            durationMinutes = 60,
            date = LocalDate.of(2026, 7, 22),
            time = LocalTime.of(10, 0),
        )

        val request = draft.toRequest(
            zone = ZoneId.of("America/Mexico_City"),
            useBaseWindow = true,
            allowOverCapacity = true,
        )

        assertEquals(listOf("p1"), request.productIds)
        assertEquals("base", request.windowSemantics)
        assertEquals(true, request.allowOverCapacity)
    }

    // hz:b0318b41:D1
    @Test
    fun `lo que falta - el servicio sólo cuando es obligatorio`() {
        val vacio = CreateReservationDraft()
        assertEquals("Elige el cliente y el servicio para crear la cita", vacio.loQueFalta(servicioOpcional = false, "cita"))
        assertEquals("Elige el cliente para crear la reserva", vacio.loQueFalta(servicioOpcional = true, "reserva"))
        val conCliente = CreateReservationDraft(customerId = "c1", tableId = "m1")
        assertEquals("Elige el servicio para crear la cita", conCliente.loQueFalta(servicioOpcional = false, "cita"))
        assertEquals(null, conCliente.loQueFalta(servicioOpcional = true, "reserva"))
        assertEquals(null, conCliente.copy(productId = "p1").loQueFalta(servicioOpcional = false, "cita"))
    }

    @Test
    fun `una reserva de mesa viaja sin servicio`() {
        val req = CreateReservationDraft(customerId = "c1", tableId = "m1", durationMinutes = 90).toRequest(ZoneId.of("America/Mexico_City"))
        assertEquals(null, req.productId)
        assertEquals("m1", req.tableId)
    }
}
