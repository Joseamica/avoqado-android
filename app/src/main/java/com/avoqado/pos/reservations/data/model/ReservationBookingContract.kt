package com.avoqado.pos.reservations.data.model

import kotlinx.serialization.Serializable

@Serializable
data class ReservationAvailabilitySlot(
    val startsAt: String,
    val endsAt: String? = null,
    val available: Boolean = true,
    val reason: String? = null,
    /** Quién está libre a esa hora. `null`: el SERVIDOR no lo dijo. */
    val availableStaff: List<AvailableStaffContract>? = null,
) {
    val isFull: Boolean get() = !available && reason == "FULL"
}

@Serializable
data class AvailableStaffContract(val id: String)

@Serializable
data class ReservedTablesContract(val tableIds: List<String>)

@Serializable
data class ReservationSettingsContract(
    val scheduling: ReservationSchedulingContract = ReservationSchedulingContract(),
    val publicBooking: ReservationPublicBookingContract = ReservationPublicBookingContract(),
    /** hz:0e9fdf20:D23: «Pedir anticipo» ya se encendió y este negocio cobra en línea. */
    val depositRequestsOffered: Boolean = false,
) {
    val isStaffAware: Boolean
        get() = scheduling.capacityMode == "per_staff" || publicBooking.showStaffPicker == true
}

@Serializable
data class ReservationSchedulingContract(
    val capacityMode: String? = null,
    /**
     * Minutos de tolerancia tras la hora de inicio. Lo configura el admin en
     * Ajustes de Reservaciones y es lo que cierra la ventana de check-in del
     * kiosco (`startsAt + noShowGraceMin`). Opcional para no romper binarios
     * viejos: sin él se cae al mismo default que usa el servidor.
     */
    val noShowGraceMin: Int? = null,
    /** Cuánto se aparta una mesa, o un servicio sin duración propia. */
    val defaultDurationMin: Int? = null,
)

@Serializable
data class ReservationPublicBookingContract(
    val showStaffPicker: Boolean? = null,
)

@Serializable
data class ProductStaffContract(
    val productId: String,
    val staffVenueIds: List<String> = emptyList(),
    val staff: List<ProductStaffMemberContract> = emptyList(),
    val explicit: Boolean = false,
)

@Serializable
data class ProductStaffMemberContract(
    val staffVenueId: String,
    val staffId: String,
)
