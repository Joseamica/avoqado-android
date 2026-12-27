package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.RescheduleNotificationChannel
import com.avoqado.pos.reservations.data.model.Reservation

/**
 * Cómo se le avisa al cliente que su cita cambió (nafc2b18, 17-nov-2026).
 *
 * El cliente no tiene una app con avisos: «Notificación push» nunca le llegaba a nadie. Desde el SERVIDOR #461 (ya en
 * producción) el valor `push` se entrega por WhatsApp si hay teléfono y, si no hay o WhatsApp falla, por correo. Por eso se
 * sigue mandando `push`, pero la opción dice lo que hace. Las apps viejas que aún dicen «push» también avisan.
 */
object CanalDeAviso {
    data class Opcion(val valor: RescheduleNotificationChannel, val texto: String, val ayuda: String? = null)

    private val OPCIONES: List<Opcion> = listOf(
        Opcion(RescheduleNotificationChannel.push, "WhatsApp o correo (el que tenga)", "Por WhatsApp si tiene teléfono; si no tiene, por correo."),
        Opcion(RescheduleNotificationChannel.whatsapp, "Sólo WhatsApp"),
        Opcion(RescheduleNotificationChannel.email, "Sólo correo"),
        Opcion(RescheduleNotificationChannel.none, "Sin notificación"),
    )

    /** La primera opción es la predeterminada y la última permite guardar sin avisar. */
    fun opciones(reservation: Reservation): List<Opcion> {
        val tieneTelefono = !reservation.customer?.phone.isNullOrBlank() || !reservation.guestPhone.isNullOrBlank()
        val tieneCorreo = !reservation.customer?.email.isNullOrBlank() || !reservation.guestEmail.isNullOrBlank()
        return OPCIONES.filter { opcion ->
            when (opcion.valor) {
                RescheduleNotificationChannel.push -> tieneTelefono || tieneCorreo
                RescheduleNotificationChannel.whatsapp -> tieneTelefono
                RescheduleNotificationChannel.email -> tieneCorreo
                RescheduleNotificationChannel.none -> true
                RescheduleNotificationChannel.sms -> false
            }
        }
    }
}
