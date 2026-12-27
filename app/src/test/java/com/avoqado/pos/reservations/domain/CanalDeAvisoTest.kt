package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.CustomerLite
import com.avoqado.pos.reservations.data.model.RescheduleNotificationChannel
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** nafc2b18: la opción «Notificación push» avisa por WhatsApp o correo y debe decirlo; sin contacto, «Sin notificación». */
class CanalDeAvisoTest {

    private fun cita(customer: CustomerLite? = null, guestPhone: String? = null, guestEmail: String? = null) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-11-12T21:00:00.000Z", endsAt = "2026-11-12T22:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "...",
        customer = customer, guestPhone = guestPhone, guestEmail = guestEmail,
    )

    @Test
    fun `ninguna opcion dice push y la automatica dice WhatsApp o correo`() {
        val opciones = CanalDeAviso.opciones(cita(guestPhone = "+5215551234567", guestEmail = "a@example.test"))
        assertFalse(opciones.any { it.texto.contains("push", ignoreCase = true) })
        assertEquals("WhatsApp o correo (el que tenga)", opciones.first().texto)
        assertEquals(
            listOf(RescheduleNotificationChannel.push, RescheduleNotificationChannel.whatsapp, RescheduleNotificationChannel.email, RescheduleNotificationChannel.none),
            opciones.map { it.valor },
        )
    }

    @Test
    fun `con solo telefono se omite Solo correo`() {
        assertEquals(
            listOf(RescheduleNotificationChannel.push, RescheduleNotificationChannel.whatsapp, RescheduleNotificationChannel.none),
            CanalDeAviso.opciones(cita(guestPhone = "+5215551234567")).map { it.valor },
        )
    }

    @Test
    fun `con solo correo se omite Solo WhatsApp`() {
        val esperado = listOf(RescheduleNotificationChannel.push, RescheduleNotificationChannel.email, RescheduleNotificationChannel.none)
        assertEquals(esperado, CanalDeAviso.opciones(cita(customer = CustomerLite(id = "c", email = "a@example.test"))).map { it.valor })
        assertEquals(esperado, CanalDeAviso.opciones(cita(customer = CustomerLite(id = "c", email = ""), guestEmail = "a@example.test")).map { it.valor })
    }

    @Test
    fun `sin telefono ni correo solo se ofrece Sin notificacion`() {
        val esperado = listOf(RescheduleNotificationChannel.none)
        assertEquals(esperado, CanalDeAviso.opciones(cita()).map { it.valor })
        assertEquals(esperado, CanalDeAviso.opciones(cita(guestPhone = " ", guestEmail = "")).map { it.valor })
    }
}
