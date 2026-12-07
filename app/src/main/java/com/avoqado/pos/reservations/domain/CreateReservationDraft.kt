package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.core.util.VenueTimeZone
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
    val canSubmit: Boolean
        get() = missingToSubmit == null

    /**
     * Qué le falta a la cita para poder crearse, en palabras.
     *
     * El botón "Crear" se apagaba sin decir por qué: quien abre la pantalla ve dos
     * renglones que dicen "Seleccionar cliente" y "Seleccionar servicio" y un botón
     * muerto arriba, sin nada que los conecte. Con un cliente enfrente esperando
     * mesa, adivinar no es una opción.
     */
    val missingToSubmit: String?
        get() {
            val hasCustomer = customerId != null || (isGuest && !guestName.isNullOrBlank())
            val hasProduct = productId != null
            return when {
                !hasCustomer && !hasProduct -> "Elige el cliente y el servicio para crear la cita"
                !hasCustomer -> "Elige el cliente para crear la cita"
                !hasProduct -> "Elige el servicio para crear la cita"
                else -> null
            }
        }

    fun toRequest(
        zone: ZoneId,
        useBaseWindow: Boolean = false,
        allowOverCapacity: Boolean = false,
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
            tableId = tableId,
            assignedStaffId = assignedStaffId,
            channel = channel.name,
            specialRequests = specialRequests,
            internalNotes = internalNotes,
        )
    }

    // Note: UpdateReservationRequest does not include date/time fields — those go through
    // the dedicated reschedule endpoint.
    fun toUpdateRequest(): UpdateReservationRequest =
        UpdateReservationRequest(
            customerId = customerId.takeUnless { isGuest },
            guestName = if (isGuest) guestName else null,
            guestPhone = if (isGuest) guestPhone else null,
            guestEmail = if (isGuest) guestEmail else null,
            partySize = partySize,
            productId = productId,
            tableId = tableId,
            assignedStaffId = assignedStaffId,
            specialRequests = specialRequests,
            internalNotes = internalNotes,
        )
}

// MARK: - hz:ea4f509b:D6 (founder, 7-dic: «Mandar sólo lo cambiado»)
//
// «Guardar» de una edición manda sólo las llaves que cambió la gerente. Antes viajaba el formulario completo: lo que otra
// persona cambió mientras tanto se pisaba con lo que esta tablet tenía en pantalla (y, sin red, con la copia de hace rato).

/** Todas las llaves de la edición, también las vacías, para comparar dos formularios. */
private val todasLasLlaves = kotlinx.serialization.json.Json { encodeDefaults = true; explicitNulls = true }

/** Lo que el SERVIDOR acepta en `null` para borrarlo (`updateReservationBodySchema`). Nombre y teléfono del invitado, no. */
private val SE_PUEDEN_BORRAR = setOf("guestEmail", "tableId", "productId", "assignedStaffId", "specialRequests", "internalNotes")

private fun CreateReservationDraft.edicion(): kotlinx.serialization.json.JsonObject =
    todasLasLlaves.encodeToJsonElement(UpdateReservationRequest.serializer(), toUpdateRequest()) as kotlinx.serialization.json.JsonObject

/** Las llaves de la edición que cambian entre [antes] y este formulario. */
fun CreateReservationDraft.llavesQueCambian(antes: CreateReservationDraft): Set<String> {
    val a = antes.edicion()
    val b = edicion()
    return b.keys.filterTo(mutableSetOf()) { a[it] != b[it] }
}

/**
 * El cuerpo de «Guardar»: sólo [tocadas], con `null` en la que se vació y el SERVIDOR deja borrar. El correo del invitado
 * vacío por elegir un cliente registrado no se borra: no lo vació la gerente.
 */
fun CreateReservationDraft.cambiosParaGuardar(tocadas: Set<String>): kotlinx.serialization.json.JsonObject {
    val borrables = if (isGuest) SE_PUEDEN_BORRAR else SE_PUEDEN_BORRAR - "guestEmail"
    return kotlinx.serialization.json.JsonObject(
        edicion().filter { (llave, valor) ->
            llave in tocadas && (valor !is kotlinx.serialization.json.JsonNull || llave in borrables)
        },
    )
}

/**
 * Este formulario (la ficha que llegó del SERVIDOR) con lo que la gerente ya cambió en [mia] encima, con su nombre en
 * pantalla. El cliente va junto (registrado o invitado se deciden juntos).
 */
fun CreateReservationDraft.conLoTocadoDe(mia: CreateReservationDraft, tocadas: Set<String>): CreateReservationDraft {
    var r = this
    if (tocadas.any { it in setOf("customerId", "guestName", "guestPhone", "guestEmail") }) {
        r = r.copy(
            customerId = mia.customerId, customerName = mia.customerName, isGuest = mia.isGuest,
            guestName = mia.guestName, guestPhone = mia.guestPhone, guestEmail = mia.guestEmail,
        )
    }
    if ("partySize" in tocadas) r = r.copy(partySize = mia.partySize)
    if ("productId" in tocadas) {
        r = r.copy(productId = mia.productId, productName = mia.productName, productType = mia.productType, durationMinutes = mia.durationMinutes)
    }
    if ("tableId" in tocadas) r = r.copy(tableId = mia.tableId, tableNumber = mia.tableNumber)
    if ("assignedStaffId" in tocadas) r = r.copy(assignedStaffId = mia.assignedStaffId, assignedStaffName = mia.assignedStaffName)
    if ("specialRequests" in tocadas) r = r.copy(specialRequests = mia.specialRequests)
    if ("internalNotes" in tocadas) r = r.copy(internalNotes = mia.internalNotes)
    return r
}
