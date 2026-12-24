package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.core.util.VenueTimeZone
import java.time.LocalDate

enum class CalendarView { DAY, WEEK }

/** Los días que cubre una carga del calendario (uno, o domingo a sábado). */
data class DiasDelCalendario(val desde: LocalDate, val hasta: LocalDate) {
    operator fun contains(otros: DiasDelCalendario) = !otros.desde.isBefore(desde) && !otros.hasta.isAfter(hasta)
}

/** hz:d4b40380:D7: por qué no se pudo leer. Antes el motivo se guardaba y nadie lo pintaba: se veía como un día sin citas. */
enum class FalloDelCalendario {
    /** Le falta «ver reservas», y el negocio no usa el PIN de gerente. */
    SIN_PERMISO,
    SIN_PERMISO_CON_PIN,
    SIN_RED,
    SERVIDOR;

    companion object {
        fun de(error: Throwable?): FalloDelCalendario = when {
            error is ReservationApiException && error.status == 403 && error.required == "reservations:read" ->
                if (error.overridable) SIN_PERMISO_CON_PIN else SIN_PERMISO
            error != null && FalloDeLectura.de(error) == FalloDeLectura.SIN_RED -> SIN_RED
            else -> SERVIDOR
        }
    }
}

data class CalendarUiState(
    val view: CalendarView = CalendarView.DAY,
    val selectedDate: LocalDate = VenueTimeZone.now().toLocalDate(),
    val today: LocalDate = VenueTimeZone.now().toLocalDate(),
    val reservations: List<Reservation> = emptyList(),
    val classSessions: List<ClassSession> = emptyList(),
    val isLoading: Boolean = false,
    val visibleStatuses: Set<ReservationStatus> = setOf(ReservationStatus.PENDING, ReservationStatus.CONFIRMED, ReservationStatus.CHECKED_IN),
    val showCancelled: Boolean = false,
    val showClassSessions: Boolean = true,
    /** Cómo falló la última carga; `null` = salió bien. Lo que enseña la pantalla es [sinLeer] o [faltanSoloClases]. */
    val fallo: FalloDelCalendario? = null,
    /** De qué días son [reservations] y [classSessions]: una puede llegar sin la otra, y una recarga que falla no las toca. */
    val citasDe: DiasDelCalendario? = null,
    val clasesDe: DiasDelCalendario? = null,
) {
    val diasEnPantalla: DiasDelCalendario
        get() = when (view) {
            CalendarView.DAY -> DiasDelCalendario(selectedDate, selectedDate)
            CalendarView.WEEK -> {
                val domingo = selectedDate.minusDays((selectedDate.dayOfWeek.value % 7).toLong())
                DiasDelCalendario(domingo, domingo.plusDays(6))
            }
        }

    private val faltanCitas: Boolean
        get() = citasDe?.contains(diasEnPantalla) != true

    private val faltanClases: Boolean
        get() = showClassSessions && clasesDe?.contains(diasEnPantalla) != true

    /**
     * Por qué no se sabe qué hay en los días que se ven; va en lugar de la cuadrícula. Con esos días ya leídos es `null` aunque falle
     * una recarga: tras el PIN del gerente, el tic de 30 s vuelve a dar 403 y no debe taparle lo que ya le enseñaron.
     */
    val sinLeer: FalloDelCalendario?
        get() = fallo.takeIf { faltanCitas || (faltanClases && visibleReservations.isEmpty()) }

    /** Las citas sí llegaron y hay alguna que enseñar: el aviso de las clases va arriba, no en lugar de la cuadrícula. */
    val faltanSoloClases: Boolean
        get() = fallo != null && sinLeer == null && faltanClases

    val visibleReservations: List<Reservation>
        get() = reservations.filter {
            it.classSessionId == null &&
                ((it.status in visibleStatuses) || (showCancelled && it.status == ReservationStatus.CANCELLED))
        }

    val visibleClassSessions: List<ClassSession>
        get() = if (showClassSessions) classSessions else emptyList()
}
