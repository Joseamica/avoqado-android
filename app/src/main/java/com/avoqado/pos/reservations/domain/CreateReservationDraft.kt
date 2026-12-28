package com.avoqado.pos.reservations.domain

import com.avoqado.pos.pos.data.model.Product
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

/**
 * hz:c4dc4b15:D3: cuánto se aparta. Sin duración propia, o sin servicio, lo que dicen los Ajustes ([deLosAjustes]; `null`: sin leer).
 * Una clase no los usa, igual que en el panel.
 */
fun minutosAlReservar(servicio: Product?, deLosAjustes: Int?): Int? =
    servicio?.duration ?: if (servicio?.type == "CLASS") 60 else deLosAjustes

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
    /** `null`: la de los Ajustes, que todavía no se leen. */
    val durationMinutes: Int? = null,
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
        val minutos = requireNotNull(durationMinutes) { "No se guarda sin saber cuánto dura" }
        val endLocal = startLocal.plusMinutes(minutos.toLong())
        val iso = DateTimeFormatter.ISO_INSTANT
        return CreateReservationRequest(
            customerId = customerId.takeUnless { isGuest },
            guestName = if (isGuest) guestName else null,
            guestPhone = if (isGuest) guestPhone else null,
            guestEmail = if (isGuest) guestEmail else null,
            partySize = partySize,
            startsAt = iso.format(startLocal.toInstant()),
            endsAt = iso.format(endLocal.toInstant()),
            duration = minutos,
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
     * Sólo lo que cambió desde que se leyó ([leida]): lo que no se tocó pudo cambiarlo otra persona mientras tanto.
     */
    fun toUpdateRequest(leida: CreateReservationDraft): UpdateReservationRequest {
        fun <T : Any> siCambio(dato: (CreateReservationDraft) -> T?): T? = dato(this).takeIf { it != dato(leida) }
        fun oVacio(dato: (CreateReservationDraft) -> String?): JsonElement? =
            if (dato(leida) != dato(this)) JsonPrimitive(dato(this)) else null
        return UpdateReservationRequest(
            customerId = if (isGuest) null else siCambio { it.customerId },
            guestName = if (isGuest) siCambio { it.guestName } else null,
            // Borrado viaja vacío: el SERVIDOR no acepta `null` en el teléfono (hz:01434b10:D4).
            guestPhone = if (isGuest) siCambio { it.guestPhone.orEmpty() } else null,
            guestEmail = if (isGuest) oVacio { it.guestEmail } else null,
            partySize = siCambio { it.partySize },
            productId = oVacio { it.productId },
            tableId = oVacio { it.tableId },
            assignedStaffId = oVacio { it.assignedStaffId },
            specialRequests = oVacio { it.specialRequests },
            internalNotes = oVacio { it.internalNotes },
        )
    }
}
