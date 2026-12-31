package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable

@Serializable
data class Reservation(
    val id: String,
    val venueId: String,
    val confirmationCode: String,
    val cancelSecret: String,
    val status: ReservationStatus,
    val channel: ReservationChannel,
    val startsAt: String,            // ISO-8601 UTC — converted via VenueDateTimeFormatter at display time
    val endsAt: String,
    val duration: Int,
    val customerId: String? = null,
    val customer: CustomerLite? = null,
    val guestName: String? = null,
    val guestPhone: String? = null,
    val guestEmail: String? = null,
    val partySize: Int = 1,
    val spotIds: List<String> = emptyList(),
    val tableId: String? = null,
    val table: TableLite? = null,
    val productId: String? = null,
    val product: ProductLite? = null,
    val classSessionId: String? = null,
    val classSession: ClassSessionLite? = null,
    val assignedStaffId: String? = null,
    val assignedStaff: StaffLite? = null,
    // Populated on the check-in response for multi-service bookings — one entry per booked
    // service. `id` IS the productId. Null/empty on older responses or single-service bookings
    // (those still resolve via [productId]/[product] above); default keeps decoding additive-safe.
    val services: List<ReservationServiceLite>? = null,
    val depositAmount: String? = null,    // BigDecimal as string
    val depositStatus: DepositStatus? = null,
    val depositPaidAt: String? = null,
    val depositRefundedAt: String? = null,
    val createdById: String? = null,
    val createdBy: StaffLite? = null,
    val confirmedAt: String? = null,
    val checkedInAt: String? = null,
    val completedAt: String? = null,
    val cancelledAt: String? = null,
    val noShowAt: String? = null,
    val cancelledBy: String? = null,
    val cancellationReason: String? = null,
    val specialRequests: String? = null,
    val internalNotes: String? = null,
    val tags: List<String> = emptyList(),
    val createdAt: String,
    val updatedAt: String,
    /** D4: la corrección de un «No asistió» («Sí llegó»). Null si nunca se corrigió o en un servidor viejo. */
    val noShowCorrection: NoShowCorrection? = null,
    /**
     * D6 · B: sólo en la respuesta de la llegada. `applied` = esta petición la marcó (o es la repetición de la misma llave cuya
     * primera respuesta se perdió); `already` = ya estaba marcada. Null en un SERVIDOR viejo: cuenta como aplicada, como antes.
     */
    val outcome: String? = null,
    /**
     * Codex A4 #7: sólo en la respuesta de la llegada. La llegada quedó guardada pero no se abrió su cuenta para cobrar
     * (`ORDER_CREATION_FAILED`). Null si se abrió, si no lleva cuenta o en un SERVIDOR viejo.
     */
    val orderError: String? = null,
    /** hz:97e5caff:D1: su cuenta, si sigue sin cobrar. Null si no debe nada o en un SERVIDOR viejo (no se sabe): entonces no se dice nada. */
    val unpaidOrder: CuentaSinCobrar? = null,
    /** hz:db4e970e:D1: por qué ya no se cambia quién la atendió; null, sí se cambia. [PersonaFija.NO_SE_SABE] si la respuesta no lo trae (una lista, un SERVIDOR anterior). */
    val staffLocked: PersonaFija? = PersonaFija.NO_SE_SABE,
    /** hz:15ec4b14:D22: llegó y su paquete la pagó completa. Sólo en la ficha; false en un SERVIDOR anterior. */
    val paidWithPack: Boolean = false,
    /** hz:0e9fdf20:D1: cuándo pidió el PERSONAL un anticipo. Con fecha es «anticipo»; null (o un SERVIDOR viejo) es el depósito en línea. */
    val depositRequestedAt: String? = null,
    /** Cuándo dijo el personal que la caja ya lo tomó en cuenta. Con «Le cobramos todo» trae además [refundStatus]. */
    val depositSettledAt: String? = null,
    /** La devolución del anticipo: PENDING · SUCCEEDED · FAILED. Texto suelto: un valor nuevo no rompe la lectura. */
    val refundStatus: String? = null,
    /** «¿Qué pasó en la caja?»: sólo si el SERVIDOR la está haciendo. */
    val depositQuestion: PreguntaDelAnticipo? = null,
    /** hz:0e9fdf20:D4: qué se puede hacer con lo que ya pagó. Null si no hay nada que decidir o en un SERVIDOR anterior: manda [depositQuestion]. */
    val depositDecision: DecisionDelDeposito? = null,
    /** hz:0e9fdf20:D4: nadie pregunta por su dinero, pero un gerente lo puede devolver en el panel. */
    val depositRefundable: Boolean = false,
    /** hz:0e9fdf20:D23: si se le puede pedir un anticipo. Sólo en la ficha; null en una respuesta que no la trae o en un SERVIDOR anterior. */
    val depositRequestable: AnticipoPorPedir? = null,
    /** Si el que ya se pidió todavía se puede pagar en línea. */
    val depositPayable: AnticipoPorPagar? = null,
    /** hz:0e9fdf20:D24: si lo puede dejar aquí, en efectivo o por transferencia. [AnticipoPorPedir.min] no viene: es desde un centavo. */
    val depositCollectable: AnticipoPorPedir? = null,
    /** CASH o TRANSFER: lo dejó en la caja. Null, en línea. Texto suelto: un valor nuevo no rompe la lectura. */
    val depositPaidWith: String? = null,
    /** Quién lo recibió y quién lo devolvió. Sólo en la ficha y sólo si lo dejó en la caja. */
    val depositAtRegister: AnticipoEnLaCaja? = null,
    /** La página donde el cliente lo paga. Sólo mientras se pueda pagar. */
    val depositPayUrl: String? = null,
    /** Cuándo salió la liga por WhatsApp la última vez. */
    val depositLinkSentAt: String? = null,
    /** Cómo se marcó la llegada: STAFF · QR · PHONE · KIOSK_LIST · KIOSK_CODE · PASS. Texto suelto: un valor nuevo no rompe la lectura. */
    val checkInMethod: String? = null,
    /** Sólo tras «Deshacer llegada»: el folio de la cuenta que se canceló con ella. La pone [com.avoqado.pos.reservations.data.ReservationApi]. */
    @kotlinx.serialization.Transient
    val cuentaCancelada: String? = null,
    /** hz:0e9fdf20:D24: sólo en la respuesta de recibir o devolver en efectivo: lo que entró o salió de la caja, para su corte. */
    @kotlinx.serialization.Transient
    val movimientoDeCaja: kotlinx.serialization.json.JsonObject? = null,
) {
    val displayName: String get() = nombreDeQuienReserva(customer, guestName) ?: "Sin nombre"
    val displayPhone: String? get() = customer?.phone ?: guestPhone
    val displayServiceName: String? get() = product?.name ?: classSession?.productName
    /** Una cita (o una mesa), no el lugar de una clase. */
    val noEsDeClase: Boolean get() = classSessionId == null && classSession == null
}

/**
 * hz:0e9fdf20:D23 · [offered]: Avoqado ya lo encendió; sin eso no se ofrece. [ok] en falso trae su [motivo], ya en llano. [min] y [max] en
 * pesos, como texto («1550.5»).
 */
@Serializable
data class AnticipoPorPedir(
    val offered: Boolean = false,
    val ok: Boolean = false,
    val motivo: String? = null,
    val code: String? = null,
    val min: String? = null,
    val max: String? = null,
)

/** hz:0e9fdf20:D24 · Lo que el cliente dejó en la caja. [canPayBack]: todavía se le puede devolver aquí. */
@Serializable
data class AnticipoEnLaCaja(
    val paidWith: String,
    val receivedBy: String? = null,
    val receivedAt: String? = null,
    val canPayBack: Boolean = false,
    val returnedBy: String? = null,
    val returnedAt: String? = null,
)

/** [motivo]: ENDED · ABOVE_TOTAL · HAS_BILL · ONLINE_CHARGES_OFF · ARRIVED… Texto suelto: uno nuevo no rompe la lectura. */
@Serializable
data class AnticipoPorPagar(val ok: Boolean = true, val motivo: String? = null)

/** Un anticipo pagado que nadie ha usado. [amount] en pesos, como texto («300»); sin él, la ficha se abre igual. */
@Serializable
data class PreguntaDelAnticipo(val amount: String? = null, val orderWithoutDeposit: CuentaSinAnticipo? = null)

/** Lo que el SERVIDOR deja contestar: en la ficha ([options]), al cancelar y al marcar «No se presentó». Textos sueltos: uno nuevo se ignora. */
@Serializable
data class DecisionDelDeposito(
    val amount: String? = null,
    val options: List<String> = emptyList(),
    /** `REFUND`: se le devuelve sin preguntar · `ASK`: se contesta con [cancelOptions]. */
    val onCancel: String? = null,
    val cancelOptions: List<String> = emptyList(),
    val noShowOptions: List<String> = emptyList(),
)

/** Su cuenta, si se abrió sin descontarle el anticipo. */
@Serializable
data class CuentaSinAnticipo(val id: String, val orderNumber: String)

@Serializable
data class CustomerLite(
    val id: String,
    val firstName: String? = null,
    val lastName: String? = null,
    val phone: String? = null,
    val email: String? = null,
) {
    /** Sólo su nombre: null si su ficha no lo trae. */
    val nombre: String? get() = listOfNotNull(firstName, lastName).joinToString(" ").ifBlank { null }
    val fullName: String get() = nombre ?: phone ?: email ?: id
}

/** El nombre de su ficha; si no lo trae, el que dio al reservar, y sólo sin ninguno su teléfono o su correo (Codex r3 #3). */
internal fun nombreDeQuienReserva(customer: CustomerLite?, guestName: String?): String? =
    customer?.nombre ?: guestName?.ifBlank { null } ?: customer?.fullName

@Serializable
data class TableLite(
    val id: String,
    val number: String,
    val capacity: Int? = null,
)

@Serializable
data class ProductLite(
    val id: String,
    val name: String,
    val durationMinutes: Int? = null,
    val price: String? = null,

    /** Acomodo del salón. Traduce un id de `spotIds` a algo legible. */
    val layoutConfig: LayoutConfig? = null,
)

/**
 * One booked service on a multi-service reservation, as returned in the check-in response's
 * `services[]` array. `id` IS the productId (server does not send a separate field). No
 * `categoryId`/modifiers/quantity here — those are resolved client-side (categoryId via
 * [com.avoqado.pos.pos.data.ProductsRepository]) or defaulted (quantity = 1) when building a
 * printable comanda line.
 */
@Serializable
data class ReservationServiceLite(
    val id: String,
    val name: String,
    val duration: Int? = null,
)

@Serializable
data class ClassSessionLite(
    val id: String,
    /**
     * 🔴 En una clase el instructor vive AQUÍ, no en la reserva: medido en la
     * base, 44 de 44 sesiones lo traen y 0 de 9 reservas de clase. Quien quiera
     * decir "con Sofía" tiene que mirar este campo primero.
     */
    val assignedStaff: StaffLite? = null,
    val product: ProductLite? = null,
    val productId: String? = null,
    val productName: String? = null,
    val capacity: Int,
    val attendeeCount: Int = 0,
)

@Serializable
data class StaffLite(
    val id: String,
    val firstName: String? = null,
    val lastName: String? = null,
    val avatarUrl: String? = null,
) {
    val displayName: String get() = listOfNotNull(firstName, lastName).joinToString(" ").ifBlank { id }
}

/**
 * El acomodo del salón de una clase: tapetes, reformers, bicis.
 *
 * Espejo exacto de lo que escribe `ClassLayoutEditor.tsx` del dashboard y de lo
 * que lee el `SeatPicker` del widget de reservas. Los tres tienen que coincidir
 * por nombre; si allá cambia, aquí también, en el mismo trabajo.
 */
@Serializable
data class LayoutConfig(
    /** circle · bike · mat · reformer · bed · chair · generic */
    val iconType: String? = null,
    val rows: Int = 0,
    val cols: Int = 0,
    val showInstructor: Boolean = false,
    val spots: List<LayoutSpot> = emptyList(),
) {
    /** "3" -> "3". Devuelve null si ese lugar ya no existe en el acomodo. */
    fun labelFor(spotId: String): String? =
        spots.firstOrNull { it.id == spotId }?.label

    /**
     * "3" -> "Tapete 3" · "Bici 5" · "Cama 2", según lo que el negocio configuró.
     *
     * 🔴 Antes todo salía como "Lugar 3", incluso en un estudio de yoga con tapetes o en
     * uno de ciclismo con bicis. El acomodo YA sabe de qué es —`iconType` lo guarda desde
     * que se arma en el dashboard— y no usarlo hacía que el kiosco hablara en un idioma
     * que no es el del negocio. Quien llega a su clase de spinning busca su BICI, no su
     * "lugar".
     *
     * Un tipo que no conocemos cae en "Lugar", que es cierto para cualquier acomodo.
     */
    fun spotLabelFor(spotId: String): String? {
        val numero = labelFor(spotId) ?: return null
        val sustantivo = when (iconType) {
            "mat" -> "Tapete"
            "bike" -> "Bici"
            "bed" -> "Cama"
            "reformer" -> "Reformer"
            "chair" -> "Silla"
            else -> "Lugar"
        }
        return "$sustantivo $numero"
    }
}

@Serializable
data class LayoutSpot(
    val id: String,
    val row: Int = 0,
    val col: Int = 0,
    val label: String = "",
    val enabled: Boolean = true,
)

/** La cuenta de una reserva que todavía debe. [isTableOrder]: está en una mesa y se cobra en «Mesas». */
@Serializable
data class CuentaSinCobrar(
    val id: String,
    val orderNumber: String,
    val amountDueCents: Int,
    val isTableOrder: Boolean = false,
    /** hz:db4e970e:D1: lo que ya pagó, sin propina. 0 en un SERVIDOR anterior. */
    val paidCents: Int = 0,
)

/** hz:db4e970e:D1 · ORDER_CLOSED o ORDER_SHARED, y el folio de esa cuenta. Texto suelto: un motivo nuevo no rompe la lectura. */
@Serializable
data class PersonaFija(val code: String, val orderNumber: String = "") {
    companion object {
        val NO_SE_SABE = PersonaFija("UNKNOWN")
    }
}
