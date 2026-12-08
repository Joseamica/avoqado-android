package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable

@Serializable
data class CreateReservationRequest(
    val customerId: String? = null,
    val guestName: String? = null,
    val guestPhone: String? = null,
    val guestEmail: String? = null,
    val partySize: Int,
    val startsAt: String, // ISO-8601 UTC
    val endsAt: String,
    val duration: Int, // minutes — server requires this and validates against (endsAt - startsAt)
    val productId: String? = null,
    val productIds: List<String>? = null,
    val windowSemantics: String? = null,
    val allowOverCapacity: Boolean? = null,
    /** hz:fa9494ad:D9: que el SERVIDOR revise si ya hay una cita igual (409 POSSIBLE_DUPLICATE_RESERVATION). */
    val checkDuplicates: Boolean? = null,
    /** hz:fa9494ad:D9: «Crear otra»: la persona ya vio la cita que existe. */
    val allowDuplicate: Boolean? = null,
    val classSessionId: String? = null,
    val tableId: String? = null,
    val assignedStaffId: String? = null,
    val channel: String = "DASHBOARD", // DASHBOARD | WALK_IN | PHONE | etc.
    val specialRequests: String? = null,
    val internalNotes: String? = null,
    val tags: List<String> = emptyList(),
)
