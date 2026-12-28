package com.avoqado.pos.reservations.data.model
import com.avoqado.pos.core.util.formatMoney

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

@Serializable
enum class ClassSessionStatus {
    @SerialName("SCHEDULED") SCHEDULED,
    @SerialName("CANCELLED") CANCELLED,
    @SerialName("COMPLETED") COMPLETED,
}

@Serializable
data class ClassSession(
    val id: String,
    val venueId: String,
    val productId: String,
    val product: ClassSessionProduct? = null,
    val startsAt: String,
    val endsAt: String,
    val duration: Int,
    val capacity: Int,
    val assignedStaffId: String? = null,
    val assignedStaff: StaffLite? = null,
    val status: ClassSessionStatus = ClassSessionStatus.SCHEDULED,
    val internalNotes: String? = null,
    val createdById: String? = null,
    val createdBy: StaffLite? = null,
    val reservations: List<ClassSessionAttendee> = emptyList(),
    val enrolled: Int = 0,
    val available: Int = capacity - enrolled,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    /** D4: quienes quedaron como «No se presentó», APARTE: `reservations` y `enrolled` no cambian. */
    val noShows: List<ClassSessionAttendee> = emptyList(),
    /** Cuántas faltas hay en total (el SERVIDOR manda hasta 500 en `noShows`). */
    val noShowsTotal: Int? = null,
    /** hz:2d212ea6:D7: quienes ya quedaron «Completada», también APARTE. Un SERVIDOR anterior no las manda. */
    val completed: List<ClassSessionAttendee> = emptyList(),
    val completedTotal: Int? = null,
    /** Lo mismo en el calendario, que no trae los nombres: sólo cuántos lugares (hz:2d212ea6:D4). */
    val completedSeats: Int? = null,
    /** Se vende con paquetes: la tablet ofrece «Usar su paquete» (hz:99e19f75:D3). Un SERVIDOR anterior no lo manda. */
    val acceptsPackages: Boolean = false,
    /** hz:0e9fdf20:D4: lo que se devolvería al cancelarla. Sólo lo trae el detalle; un SERVIDOR anterior no lo manda. */
    val cancelRefunds: DevolucionesDeLaClase? = null,
    /** hz:0e9fdf20:D4: lo que de verdad se devolvió. Sólo lo trae la respuesta de cancelarla; un SERVIDOR anterior no lo manda. */
    val depositRefunds: DevolucionesDeLaClase? = null,
) {
    /** Las faltas que no vinieron en `noShows`: la lista dice «y N más». */
    val moreNoShows: Int get() = ((noShowsTotal ?: 0) - noShows.size).coerceAtLeast(0)
    val moreCompleted: Int get() = ((completedTotal ?: 0) - completed.size).coerceAtLeast(0)
    /** Los que se enseñan arriba, con las «Completada», como en el panel. El cupo sigue siendo [enrolled]. */
    val asistentes: Int get() = enrolled + (completedSeats ?: completed.sumOf { it.partySize })
    val title: String get() = product?.name ?: "Clase"
    val isFull: Boolean get() = asistentes >= capacity
    val esGratis: Boolean get() = product?.price?.jsonPrimitive?.doubleOrNull == 0.0
}

/** Cuántas reservas pagadas en línea (no personas), cuánto en total, y cuántas de ésas son de quien no se presentó. */
@Serializable
data class DevolucionesDeLaClase(val count: Int = 0, val total: String? = null, val noShowCount: Int = 0)

@Serializable
data class ClassSessionProduct(
    val id: String,
    val name: String,
    val price: JsonElement? = null,
    val duration: Int? = null,
    val maxParticipants: Int? = null,
) {
    val displayPrice: String?
        get() {
            val primitive = price?.jsonPrimitive ?: return null
            val value = primitive.doubleOrNull ?: primitive.content.toDoubleOrNull() ?: return null
            return formatMoney(value)
        }
}

@Serializable
data class ClassSessionAttendee(
    val id: String,
    val confirmationCode: String? = null,
    val status: ReservationStatus? = null,
    val partySize: Int = 1,
    val guestName: String? = null,
    val guestPhone: String? = null,
    val guestEmail: String? = null,
    val specialRequests: String? = null,
    val customer: CustomerLite? = null,
    /** Sólo en `noShows`: la falta vino de un pase (TotalPass/Wellhub) y se corrige desde su app. */
    val aggregatorBooking: AggregatorBookingLite? = null,
    /** Sólo al inscribir con [AddAttendeeRequest.usePackage]. `null`: clase que no se vende con paquetes, o SERVIDOR anterior. */
    val packageUse: PackageUse? = null,
    /** `null`: no ha llegado, llegó y no se sabe a qué hora, o SERVIDOR anterior. */
    val arrivedAt: String? = null,
    val access: ClassAccess? = null,
) {
    val displayName: String get() = nombreDeQuienReserva(customer, guestName) ?: "Invitado"
    val displayContact: String? get() = listOf(customer?.phone, guestPhone, guestEmail).firstOrNull { !it.isNullOrBlank() }

    /** Lo que va bajo su nombre en la lista: «Invitado» sólo si no está ligada a un cliente (hz:d4b40380:D8). */
    val renglonDeContacto: String? get() = displayContact ?: "Invitado".takeIf { customer == null }
}

/**
 * Con qué entró a su clase (hz:2d212ea6:D7), con las palabras del panel. `NONE` = no hay pago ligado a su reserva; NO quiere decir que
 * deba: un descuento hecho a mano en su paquete no se liga a la clase.
 */
@Serializable
data class ClassAccess(
    val kind: String? = null,
    val provider: String? = null,
    val packName: String? = null,
    val coveredSeats: Int? = null,
    val amount: Double? = null,
) {
    /** `null` = un tipo que esta versión no conoce: no se pinta nada. */
    fun texto(partySize: Int): String? = when (kind) {
        "PASS" -> when (provider) {
            "WELLHUB" -> "Wellhub"
            "TOTALPASS" -> "TotalPass"
            else -> null
        }
        "CREDIT_PACK" -> packName?.let { if (coveredSeats != null && coveredSeats < partySize) "$it · cubre $coveredSeats de $partySize lugares" else it }
        "PAID_ORDER" -> "Clase pagada"
        "PARTIAL_ORDER" -> "Con abono, falta el resto"
        "ONLINE_PAYMENT" -> amount?.let { "Pagó ${formatMoney(it)} en línea" }
        "NO_CHARGE" -> "Cortesía o descuento: $0"
        "FREE" -> "Clase gratis"
        "REFUNDED" -> "Pago devuelto"
        "NONE" -> "Sin pago registrado"
        else -> null
    }
}

/** hz:99e19f75:D3: qué pasó con su paquete al inscribirla. Lo decide el SERVIDOR; [message] se pinta tal cual. */
@Serializable
data class PackageUse(val used: Boolean, val message: String, val reason: String? = null) {
    /** No tiene ninguno que sirva aquí. Cualquier otra razón es de un paquete que SÍ tiene y no alcanzó. */
    val noTiene: Boolean get() = reason == "NO_PACKAGE"
}

@Serializable
data class CreateClassSessionRequest(
    val productId: String,
    val startsAt: String,
    val endsAt: String,
    val capacity: Int,
    val assignedStaffId: String? = null,
    val internalNotes: String? = null,
)

@Serializable
data class CreateClassSessionBulkRequest(
    val productId: String,
    val startDate: String,
    val startTime: String,
    val endTime: String,
    val weekdays: List<Int>,
    val endDate: String? = null,
    val occurrences: Int? = null,
    val capacity: Int,
    val assignedStaffId: String? = null,
    val internalNotes: String? = null,
)

/** Lo que es `null` no viaja y el SERVIDOR lo deja como está; para quitarlo va `JsonNull` (hz:01434b10:D1). */
@Serializable
data class UpdateClassSessionRequest(
    val capacity: Int? = null,
    val assignedStaffId: JsonElement? = null,
    val internalNotes: JsonElement? = null,
)

@Serializable
data class AddAttendeeRequest(
    val guestName: String,
    val guestPhone: String? = null,
    val guestEmail: String? = null,
    val partySize: Int = 1,
    val specialRequests: String? = null,
    val customerId: String? = null,
    /** Usar su paquete si tiene uno que sirva (hz:99e19f75:D3). Sólo con ficha de cliente. */
    val usePackage: Boolean? = null,
    /** Ya se le preguntó ([YaSeConto]) y es otra: otro lugar, u otra clase que la descontada a mano. */
    val addAnother: Boolean? = null,
)

@Serializable
data class BulkCreateResult(
    val count: Int = 0,
    val skipped: Int = 0,
    val created: List<BulkCreatedSession> = emptyList(),
)

@Serializable
data class BulkCreatedSession(
    val id: String,
    val startsAt: String,
    val endsAt: String,
)
