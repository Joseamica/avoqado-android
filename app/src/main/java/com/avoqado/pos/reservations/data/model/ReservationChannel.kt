package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ReservationChannel {
    @SerialName("DASHBOARD") DASHBOARD,
    @SerialName("WEB") WEB,
    @SerialName("PHONE") PHONE,
    @SerialName("WHATSAPP") WHATSAPP,
    @SerialName("APP") APP,
    @SerialName("WALK_IN") WALK_IN,
    @SerialName("THIRD_PARTY") THIRD_PARTY;

    fun displayLabel(cosa: String): String = when (this) {
        DASHBOARD -> "El personal" // la agendó alguien del negocio, en la caja o en el panel
        WEB -> "Web"
        PHONE -> "Teléfono"
        WHATSAPP -> "WhatsApp"
        APP -> "App"
        WALK_IN -> "Sin $cosa"
        THIRD_PARTY -> "Externo"
    }
}
