package com.avoqado.pos.reservations.presentation.calendar

import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.core.util.VenueTimeZone
import java.time.LocalDate
import java.time.ZonedDateTime

enum class CalendarView { DAY, WEEK }

/** Los días que cubre una carga del calendario (uno, o domingo a sábado). */
data class DiasDelCalendario(val desde: LocalDate, val hasta: LocalDate) {
    operator fun contains(otros: DiasDelCalendario) = !otros.desde.isBefore(desde) && !otros.hasta.isAfter(hasta)
}

/** De qué días es una lista y a qué hora llegó (en la zona del negocio). [conInactivas]: traía también las canceladas, terminadas y «No se presentó». */
data class LecturaDelCalendario(val dias: DiasDelCalendario, val hora: ZonedDateTime, val conInactivas: Boolean = false)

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
    /** Cómo falló la última carga de cada lista; `null` = salió bien. */
    val falloDeCitas: FalloDelCalendario? = null,
    val falloDeClases: FalloDelCalendario? = null,
    /** Se fue o volvió la red después de la última carga: sin red nadie recarga, así que nada falla y lo leído ya puede ser viejo. */
    val huboCorte: Boolean = false,
    /** De cuándo son [reservations] y [classSessions]: una puede llegar sin la otra, y una recarga que falla no las toca. */
    val citasDe: LecturaDelCalendario? = null,
    val clasesDe: LecturaDelCalendario? = null,
) {
    /** El de lo que se ve: con las clases apagadas, su fallo no cuenta. Lo enseña [sinLeer], [faltanSoloClases] o [sinActualizarDesde]. */
    val fallo: FalloDelCalendario?
        get() = falloDeCitas ?: falloDeClases.takeIf { showClassSessions } ?: FalloDelCalendario.SIN_RED.takeIf { huboCorte }

    val diasEnPantalla: DiasDelCalendario
        get() = when (view) {
            CalendarView.DAY -> DiasDelCalendario(selectedDate, selectedDate)
            CalendarView.WEEK -> {
                val domingo = selectedDate.minusDays((selectedDate.dayOfWeek.value % 7).toLong())
                DiasDelCalendario(domingo, domingo.plusDays(6))
            }
        }

    private val faltanCitas: Boolean
        get() = citasDe?.dias?.contains(diasEnPantalla) != true

    private val faltanClases: Boolean
        get() = showClassSessions && clasesDe?.dias?.contains(diasEnPantalla) != true

    /** Se prendió un estado que esa lectura no pidió: sin ninguna cita a la vista, la cuadrícula vacía diría que no hay. */
    private val faltanInactivas: Boolean
        get() = todosLosEstados && citasDe?.conInactivas != true

    /**
     * Por qué no se sabe qué hay en los días que se ven; va en lugar de la cuadrícula. Con esos días ya leídos es `null` aunque falle
     * una recarga: tras el PIN del gerente, el tic de 30 s vuelve a dar 403 y no debe taparle lo que ya le enseñaron.
     */
    val sinLeer: FalloDelCalendario?
        get() = fallo.takeIf { faltanCitas || ((faltanClases || faltanInactivas) && visibleReservations.isEmpty()) }

    /** Las citas sí llegaron y hay alguna que enseñar: el aviso de las clases va arriba, no en lugar de la cuadrícula. */
    val faltanSoloClases: Boolean
        get() = fallo != null && sinLeer == null && faltanClases

    /** Desde qué hora es lo que se ve (la de la lista más atrasada, sin contar unas clases que nunca llegaron); `null` si no se ve nada. */
    val leidoDesde: ZonedDateTime?
        get() = if (faltanCitas || sinLeer != null) null
        else listOfNotNull(citasDe, clasesDe.takeIf { showClassSessions && !faltanClases }).minOf { it.hora }

    /**
     * hz:d4b40380:D10: lo que se ve ya se leyó, pero la última recarga falló: puede faltarle una cita nueva. El PIN del gerente vale una
     * lectura, así que a quien lo usó se le queda puesto.
     */
    val sinActualizarDesde: ZonedDateTime?
        get() = leidoDesde.takeIf { huboCorte || falloDeCitas != null || (fallo != null && !faltanClases) }

    /** Se ve algún estado que el SERVIDOR sólo manda si se le pide (hz:0e9fdf20:D4). */
    val todosLosEstados: Boolean
        get() = showCancelled || visibleStatuses.any { !it.isActive }

    val visibleReservations: List<Reservation>
        get() = reservations.filter {
            it.classSessionId == null &&
                ((it.status in visibleStatuses) || (showCancelled && it.status == ReservationStatus.CANCELLED))
        }

    val visibleClassSessions: List<ClassSession>
        get() = if (showClassSessions) classSessions else emptyList()
}
