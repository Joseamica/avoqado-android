package com.avoqado.pos.timeclock.data.model

import kotlinx.serialization.Serializable

@Serializable
data class StaffIdentifyRequest(
    val pin: String,
    // Huella en lugar del PIN (hz:45c542ef:D1): sin huella el cuerpo es el de hoy (el `Json` del checador escribe los default).
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val paraStaffVenueId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val huellaRevision: String? = null,
) {
    override fun toString() = "StaffIdentifyRequest(paraStaffVenueId=$paraStaffVenueId, huellaRevision=$huellaRevision)"   // el PIN no
}

@Serializable
data class StaffIdentifyResponse(
    val success: Boolean = true,
    val data: StaffData? = null,
    val staff: IdentifiedStaffPayload? = null,
    val currentEntry: CurrentEntryPayload? = null,
    val message: String? = null,
    /**
     * «Foto de entrada» del negocio (Equipo → Asistencia en el panel). Con true, marcar Entrada pide una selfie.
     * Un servidor viejo no lo manda: false, y la entrada sigue como siempre.
     */
    val requireClockInPhoto: Boolean = false,
    /** El último turno cerrado (el SERVIDOR lo manda sólo sin turno abierto): con él, una salida cuya respuesta se perdió dice su hora. */
    val lastEntry: LastEntryPayload? = null,
)

@Serializable
data class LastEntryPayload(
    /** El turno (hz:45c542ef:D1, W2): con él, la caja sabe si el turno cerrado es el que enseñaba. */
    val id: String? = null,
    val clockInTime: String? = null,
    val clockOutTime: String? = null,
    /** Lo cerró la regla de «salida olvidada», no la persona. */
    val autoClockOut: Boolean = false,
    /** Horas netas del SERVIDOR (ya sin descansos). Llega como texto («7.5») o número: ver [horasNetas]. */
    val totalHours: kotlinx.serialization.json.JsonPrimitive? = null,
)

/** «7.5», 7.5 o nada → las horas netas que dio el SERVIDOR; la caja nunca las calcula restando horas. */
fun kotlinx.serialization.json.JsonPrimitive?.horasNetas(): Double? = this?.content?.toDoubleOrNull()

@Serializable
data class IdentifiedStaffPayload(
    val id: String,
    val firstName: String,
    val lastName: String,
    val role: String? = null,
)

@Serializable
data class CurrentEntryPayload(
    /** El turno abierto: la Salida lo manda como `timeEntryId` (W2). Opcional: sin él, la Salida va como siempre. */
    val id: String? = null,
    val status: String,
    val isOnBreak: Boolean = false,
    // El server ya lo manda desde siempre; Android lo ignoraba y por eso, a
    // diferencia de iOS, no podía decir desde qué hora lleva trabajando.
    val clockInTime: String? = null,
)

@Serializable
data class StaffData(
    val id: String,
    val name: String,
    val role: String? = null,
    val clockedIn: Boolean = false,
    val onBreak: Boolean = false,
    /** ISO del inicio del turno activo. null cuando no ha marcado entrada. */
    val clockInTime: String? = null,
    /** El negocio pide selfie al marcar Entrada (ver [StaffIdentifyResponse.requireClockInPhoto]). */
    val requireClockInPhoto: Boolean = false,
    /** Ver [StaffIdentifyResponse.lastEntry]. */
    val lastEntry: LastEntryPayload? = null,
    /** El id del turno abierto ([CurrentEntryPayload.id]); null sin turno o si el SERVIDOR no lo manda. */
    val entryId: String? = null,
)

@Serializable
data class TimeEntry(
    val id: String,
    val staffId: String,
    val staffName: String? = null,
    val clockInTime: String? = null,
    val clockOutTime: String? = null,
    val breakStartTime: String? = null,
    val breakEndTime: String? = null,
)

enum class TimeClockAction {
    CLOCK_IN,
    CLOCK_OUT,
    BREAK_START,
    BREAK_END,
}

fun StaffIdentifyResponse.toStaffDataOrNull(): StaffData? {
    data?.let { return it.copy(requireClockInPhoto = it.requireClockInPhoto || requireClockInPhoto) }

    val staffPayload = staff ?: return null
    val currentEntryPayload = currentEntry
    val fullName = "${staffPayload.firstName} ${staffPayload.lastName}".trim()

    return StaffData(
        id = staffPayload.id,
        name = fullName.ifBlank { staffPayload.firstName },
        role = staffPayload.role,
        clockedIn = currentEntryPayload != null,
        onBreak = currentEntryPayload?.isOnBreak == true || currentEntryPayload?.status == "ON_BREAK",
        clockInTime = currentEntryPayload?.clockInTime,
        entryId = currentEntryPayload?.id,
        requireClockInPhoto = requireClockInPhoto,
        lastEntry = lastEntry,
    )
}
