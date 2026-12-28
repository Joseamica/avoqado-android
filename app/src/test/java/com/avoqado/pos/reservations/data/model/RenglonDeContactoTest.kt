package com.avoqado.pos.reservations.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:d4b40380:D8 */
class RenglonDeContactoTest {
    @Test
    fun `una clienta sin telefono no es una invitada`() {
        val clienta = ClassSessionAttendee(id = "r1", customer = CustomerLite(id = "c1", firstName = "Lucía"))
        assertNull(clienta.renglonDeContacto)
        assertEquals("Invitado", ClassSessionAttendee(id = "r2", guestName = "Ana").renglonDeContacto)
    }

    @Test
    fun `con telefono se ve el telefono`() {
        val clienta = CustomerLite(id = "c1", firstName = "Lucía", phone = "5512345678")
        assertEquals("5512345678", ClassSessionAttendee(id = "r1", customer = clienta).renglonDeContacto)
        assertEquals("5587654321", ClassSessionAttendee(id = "r2", guestName = "Ana", guestPhone = "5587654321").renglonDeContacto)
        // Un teléfono borrado se guarda vacío: se enseña el correo (hz:01434b10:D4).
        assertEquals("ana@ejemplo.com", ClassSessionAttendee(id = "r3", guestName = "Ana", guestPhone = "", guestEmail = "ana@ejemplo.com").renglonDeContacto)
    }
}
