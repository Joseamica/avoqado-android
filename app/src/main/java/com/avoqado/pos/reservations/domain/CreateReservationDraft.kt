package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.core.util.VenueTimeZone
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class CreateReservationDraft(
    val customerId: String? = null,
    val customerName: String? = null,    // display
    val guestName: String? = null,
    val guestPhone: String? = null,
    val guestEmail: String? = null,
    val isGuest: Boolean = false,
    val productId: String? = null,
    val productName: String? = null,
    val productType: String? = null,
    val durationMinutes: Int = 60,
    val date: LocalDate = VenueTimeZone.now().toLocalDate(),
    val time: LocalTime = LocalTime.of(9, 0),
    val partySize: Int = 1,
    val tableId: String? = null,
    val tableNumber: String? = null,
    val assignedStaffId: String? = null,
    val assignedStaffName: String? = null,
    val specialRequests: String? = null,
    val internalNotes: String? = null,
    val channel: ReservationChannel = ReservationChannel.DASHBOARD,
) {
    /**
     * Qué falta para poder crearla, en palabras; `null` si ya se puede. [cosa] es «cita» o «reserva», según el giro.
     *
     * El botón "Crear" se apagaba sin decir por qué: quien abre la pantalla ve dos
     * renglones que dicen "Seleccionar cliente" y "Seleccionar servicio" y un botón
     * muerto arriba, sin nada que los conecte. Con un cliente enfrente esperando
     * mesa, adivinar no es una opción.
     */
    fun loQueFalta(servicioOpcional: Boolean, cosa: String): String? {
        val hasCustomer = customerId != null || (isGuest && !guestName.isNullOrBlank())
        val hasProduct = productId != null || servicioOpcional
        return when {
            !hasCustomer && !hasProduct -> "Elige el cliente y el servicio para crear la $cosa"
            !hasCustomer -> "Elige el cliente para crear la $cosa"
            !hasProduct -> "Elige el servicio para crear la $cosa"
            else -> null
        }
    }

    fun toRequest(
        zone: ZoneId,
        useBaseWindow: Boolean = false,
        allowOverCapacity: Boolean = false,
        allowDuplicate: Boolean = false,
    ): CreateReservationRequest {
        val startLocal = VenueTimeZone.fromLocalDateTime(date.atTime(time), zone.id)
        val endLocal = startLocal.plusMinutes(durationMinutes.toLong())
        val iso = DateTimeFormatter.ISO_INSTANT
        return CreateReservationRequest(
            customerId = customerId.takeUnless { isGuest },
            guestName = if (isGuest) guestName else null,
            guestPhone = if (isGuest) guestPhone else null,
            guestEmail = if (isGuest) guestEmail else null,
            partySize = partySize,
            startsAt = iso.format(startLocal.toInstant()),
            endsAt = iso.format(endLocal.toInstant()),
            duration = durationMinutes,
            productId = productId,
            productIds = if (useBaseWindow) productId?.let(::listOf) else null,
            windowSemantics = if (useBaseWindow) "base" else null,
            allowOverCapacity = true.takeIf { allowOverCapacity },
            checkDuplicates = true,
            allowDuplicate = true.takeIf { allowDuplicate },
            tableId = tableId,
            assignedStaffId = assignedStaffId,
            channel = channel.name,
            specialRequests = specialRequests,
            internalNotes = internalNotes,
        )
    }

    // Note: UpdateReservationRequest does not include date/time fields — those go through
    // the dedicated reschedule endpoint.
    /**
     * Sólo lo que cambió: lo que no se tocó pudo cambiarlo otra persona mientras tanto. [guardadas]: cómo puede estar en el servidor
     * (la que se leyó y, si una respuesta se perdió, también lo que se mandó); un dato sólo se omite si es igual en todas.
     */
    fun toUpdateRequest(guardadas: List<CreateReservationDraft>): UpdateReservationRequest {
        fun <T : Any> siCambio(dato: (CreateReservationDraft) -> T?): T? = dato(this).takeIf { yo -> guardadas.any { dato(it) != yo } }
        fun oVacio(dato: (CreateReservationDraft) -> String?): JsonElement? =
            if (guardadas.any { dato(it) != dato(this) }) JsonPrimitive(dato(this)) else null
        return UpdateReservationRequest(
            customerId = if (isGuest) null else siCambio { it.customerId },
            guestName = if (isGuest) siCambio { it.guestName } else null,
            guestPhone = if (isGuest) siCambio { it.guestPhone } else null,
            guestEmail = if (isGuest) siCambio { it.guestEmail } else null,
            partySize = siCambio { it.partySize },
            productId = oVacio { it.productId },
            tableId = oVacio { it.tableId },
            assignedStaffId = oVacio { it.assignedStaffId },
            specialRequests = oVacio { it.specialRequests },
            internalNotes = oVacio { it.internalNotes },
        )
    }
}
