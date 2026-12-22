package com.avoqado.pos.kiosk.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Asistencia verificada (16-nov-2026): la alumna sin celular teclea su teléfono en el kiosco y cuenta «con teléfono»
 * (decisión «C» del founder). Las que una versión anterior guardó sin red en `pending_reservation_action` ya no se mandan
 * (D6 · A, founder 7-dic): esperan a una persona en «Operaciones por revisar», que las lee con [parse].
 *
 * - [Saved.occurredAt]: la hora del SERVIDOR estimada por el aparato (último `Date` que contestó + reloj monótono). Sin esa
 *   ancla NO se guarda nada (Codex r1 #4): la hora del aparato podía caer en la clase de ayer.
 * - [Saved.opId]: el id de esta llegada. El servidor lo deja en la historia de la reserva; un reintento con el mismo id
 *   nunca vuelve a marcar una llegada que una gerente deshizo después (Codex r1 #5).
 *
 * No entra al enum `ReservationAction`: es una acción de la COLA, como [KioskTap].
 */
object KioskPhone {
    const val ACTION = "KIOSK_PHONE_CHECK_IN"

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class Saved(val venueId: String, val phone: String, val occurredAt: String, val opId: String)

    fun parse(payloadJson: String?): Saved? =
        payloadJson
            ?.let { runCatching { json.decodeFromString(Saved.serializer(), it) }.getOrNull() }
            ?.takeIf { it.venueId.isNotBlank() && it.phone.isNotBlank() && it.occurredAt.isNotBlank() && it.opId.length >= 8 }
}
