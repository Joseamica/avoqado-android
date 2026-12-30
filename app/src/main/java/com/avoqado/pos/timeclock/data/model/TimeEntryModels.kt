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
    /** Las llaves de lo que esta caja tiene por subir (hz:47a60776:D7). null: no hay nada. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val pendientes: List<String>? = null,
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
    /** Con ella suben las checadas de esta persona aunque se vaya el internet (hz:45c542ef:D4). Un SERVIDOR viejo no la manda. */
    val firma: String? = null,
    /** Cuándo leyó el SERVIDOR lo de arriba, y cuáles de las [StaffIdentifyRequest.pendientes] ya tiene (hz:47a60776:D7). Uno viejo no los manda. */
    val leidoEn: Long? = null,
    val yaGuardadas: List<YaGuardadaPayload> = emptyList(),
) {
    override fun toString() = "StaffIdentifyResponse(success=$success)"   // ni la firma ni la persona van a un log
}

/** [timeEntryId]: su turno, si es una entrada o una salida. */
@Serializable
data class YaGuardadaPayload(val llave: String, val timeEntryId: String? = null)

@Serializable
data class LastEntryPayload(
    /** El turno (hz:45c542ef:D1, W2): con él, la caja sabe si el turno cerrado es el que enseñaba. */
    val id: String? = null,
    val clockInTime: String? = null,
    val clockOutTime: String? = null,
)

@Serializable
data class IdentifiedStaffPayload(
    val id: String,
    val firstName: String,
    val lastName: String,
    val role: String? = null,
    /** [role] como lo llama el negocio (hz:2d212ea6:D3). Un SERVIDOR viejo no lo manda. */
    val roleDisplayName: String? = null,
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
    val activeBreak: ActiveBreakPayload? = null,
    /** La llave del toque que lo abrió, en este aparato o en otro (hz:5930cb52:D2). Un SERVIDOR viejo no la manda. */
    val llaveEntrada: String? = null,
)

@Serializable
data class ActiveBreakPayload(
    val id: String? = null,
    /** La llave del toque que lo inició. null: empezó sin ella. */
    val llaveInicio: String? = null,
)

@Serializable
data class StaffData(
    val id: String,
    val name: String,
    val role: String? = null,
    /** Ver [IdentifiedStaffPayload.roleDisplayName]. */
    val roleDisplayName: String? = null,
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
    /** Ver [StaffIdentifyResponse.firma]. Los de abajo los pone la caja, no el SERVIDOR (hz:45c542ef:D4). */
    @kotlinx.serialization.Transient val firma: String? = null,
    /** La llave de la Entrada que abrió su turno. Si sigue guardada en esta caja, [entryId] es null. */
    @kotlinx.serialization.Transient val llaveEntrada: String? = null,
    /** El descanso abierto ([TurnoRecordado.descanso][com.avoqado.pos.timeclock.data.TurnoRecordado.descanso]). */
    @kotlinx.serialization.Transient val descanso: String? = null,
    /** Lo dijo la memoria de esta caja, no el SERVIDOR: es lo último que supo. */
    @kotlinx.serialization.Transient val sinInternet: Boolean = false,
    /** Tocó su Entrada aquí y el SERVIDOR todavía no la acepta (hz:47a60776:D7). */
    @kotlinx.serialization.Transient val entradaEnEspera: Boolean = false,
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
        roleDisplayName = staffPayload.roleDisplayName,
        clockedIn = currentEntryPayload != null,
        onBreak = currentEntryPayload?.isOnBreak == true || currentEntryPayload?.status == "ON_BREAK",
        clockInTime = currentEntryPayload?.clockInTime,
        entryId = currentEntryPayload?.id,
        llaveEntrada = currentEntryPayload?.llaveEntrada,
        descanso = currentEntryPayload?.activeBreak?.run { llaveInicio ?: id },
        requireClockInPhoto = requireClockInPhoto,
        lastEntry = lastEntry,
    )
}
