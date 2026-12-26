package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class RescheduleNotificationChannel { push, whatsapp, email, sms, none }

@Serializable
data class RescheduleRequest(
    val startsAt: String,
    val endsAt: String,
    val notificationChannel: RescheduleNotificationChannel? = null,
    val customMessage: String? = null,
    val allowOverCapacity: Boolean? = null,
    /** hz:4088e050:D6: el horario del que se partió, tal cual lo mandó el SERVIDOR. Si ya no es ése, no guarda y contesta 409. */
    val expectedStartsAt: String? = null,
    val expectedEndsAt: String? = null,
)

@Serializable
data class CancelReservationRequest(val reason: String? = null)
