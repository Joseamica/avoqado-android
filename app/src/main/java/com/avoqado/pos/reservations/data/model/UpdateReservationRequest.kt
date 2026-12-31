package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Sin cliente: el de una reserva guardada no se cambia (hz:01434b10:D5). Sólo lo que cambió: `null` no viaja. En los que se pueden vaciar, `JsonNull` sí viaja («Sin mesa», «Cualquiera», sin notas, sin correo). */
@Serializable
data class UpdateReservationRequest(
    val guestName: String? = null,
    val guestPhone: String? = null,
    val guestEmail: JsonElement? = null,
    val partySize: Int? = null,
    val duration: Int? = null,
    val productId: JsonElement? = null,
    val tableId: JsonElement? = null,
    val assignedStaffId: JsonElement? = null,
    /** hz:db4e970e:D1: a quién enseñaba la ficha (`JsonNull`, a nadie): si otra persona ya la cambió, el SERVIDOR dice que no. */
    val expectedStaffId: JsonElement? = null,
    val specialRequests: JsonElement? = null,
    val internalNotes: JsonElement? = null,
    val tags: List<String>? = null,
)
