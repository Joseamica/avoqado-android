package com.avoqado.pos.reservations.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:ea4f509b:D6 (founder, 7-dic: «Mandar sólo lo cambiado») · «Guardar» manda sólo las llaves que cambió la gerente; lo que
 * no tocó no viaja y el SERVIDOR lo conserva.
 */
class CreateReservationDraftEdicionTest {

    private val base = CreateReservationDraft(
        customerId = "cust-1", customerName = "Ana López",
        productId = "prod-1", productName = "Clase de prueba",
        partySize = 2, tableId = "t1", tableNumber = "4",
        assignedStaffId = "s1", assignedStaffName = "Lu",
        specialRequests = "Ventana", internalNotes = "VIP",
    )

    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    @Test
    fun `P1 cambiar las personas marca solo esa llave`() {
        assertEquals(setOf("partySize"), base.copy(partySize = 3).llavesQueCambian(base))
    }

    @Test
    fun `P1 guardar manda solo lo tocado`() {
        val d = base.copy(partySize = 3, internalNotes = "Otra")
        assertEquals(obj("""{"partySize":3}"""), d.cambiosParaGuardar(setOf("partySize")))
    }

    @Test
    fun `P1 vaciar una nota o quitar la mesa manda null para borrarlo`() {
        val d = base.copy(internalNotes = null, tableId = null, tableNumber = null)
        val tocadas = d.llavesQueCambian(base)
        assertEquals(setOf("internalNotes", "tableId"), tocadas)
        assertEquals(obj("""{"internalNotes":null,"tableId":null}"""), d.cambiosParaGuardar(tocadas))
    }

    @Test
    fun `P1 nombre y telefono del invitado nunca viajan en null`() {
        // El SERVIDOR no los acepta en null (los rechazaria con un 400 y la edicion iria a revision).
        val invitado = CreateReservationDraft(isGuest = true, guestName = "Luis", guestPhone = "5512345678", productId = "prod-1")
        val d = invitado.copy(guestPhone = null)
        assertEquals(obj("{}"), d.cambiosParaGuardar(d.llavesQueCambian(invitado)))
    }

    @Test
    fun `P2 pasar de invitado a cliente registrado no borra el correo del invitado`() {
        val invitado = CreateReservationDraft(isGuest = true, guestName = "Luis", guestEmail = "l@x.mx", productId = "prod-1")
        val d = invitado.copy(isGuest = false, customerId = "cust-9", customerName = "Luis R", guestName = null, guestEmail = null)
        assertEquals(obj("""{"customerId":"cust-9"}"""), d.cambiosParaGuardar(d.llavesQueCambian(invitado)))
    }

    @Test
    fun `P1 la ficha que llega tarde reemplaza lo no tocado y conserva lo que la gerente cambio`() {
        val mia = base.copy(partySize = 3)
        val delServidor = base.copy(partySize = 4, internalNotes = "Pasillo", assignedStaffId = "s2", assignedStaffName = "Mar")
        val r = delServidor.conLoTocadoDe(mia, setOf("partySize"))
        assertEquals(3, r.partySize)
        assertEquals("Pasillo", r.internalNotes)
        assertEquals("s2", r.assignedStaffId)
        assertEquals("Mar", r.assignedStaffName)
    }

    @Test
    fun `P2 lo tocado conserva tambien su nombre en pantalla`() {
        val mia = base.copy(productId = "prod-2", productName = "Facial", assignedStaffId = null, assignedStaffName = null)
        val delServidor = base.copy(productName = "Clase renombrada", internalNotes = "Pasillo")
        val r = delServidor.conLoTocadoDe(mia, setOf("productId", "assignedStaffId"))
        assertEquals("prod-2", r.productId)
        assertEquals("Facial", r.productName)
        assertEquals(null, r.assignedStaffName)
        assertEquals("Pasillo", r.internalNotes)
    }
}
