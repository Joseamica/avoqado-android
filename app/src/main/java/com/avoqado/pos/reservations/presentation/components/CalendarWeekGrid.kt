package com.avoqado.pos.reservations.presentation.components

import com.avoqado.pos.core.util.VenueTimeZone
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.domain.primeraHoraDelCalendario
import com.avoqado.pos.reservations.data.model.Reservation
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

private val HOUR_HEIGHT_DP = 56.dp

@Composable
fun CalendarWeekGrid(
    weekStart: LocalDate,
    today: LocalDate,
    reservations: List<Reservation>,
    classSessions: List<ClassSession> = emptyList(),
    venueZone: ZoneId,
    onReservationClick: (Reservation) -> Unit,
    onClassSessionClick: (ClassSession) -> Unit = {},
    onSlotTap: (LocalDate, LocalTime) -> Unit,
    onReservationReschedule: ((Reservation, ZonedDateTime, ZonedDateTime) -> Unit)? = null,
    startHour: Int = 6,
    endHour: Int = 23,
    modifier: Modifier = Modifier,
) {
    val days = (0..6).map { weekStart.plusDays(it.toLong()) }
    val desde = primeraHoraDelCalendario(
        (reservations.map { it.startsAt } + classSessions.map { it.startsAt })
            .map { VenueTimeZone.at(ZonedDateTime.parse(it).toInstant(), venueZone.id) }
            .filter { it.toLocalDate() in days },
        startHour,
    )
    val hours = (desde..endHour).toList()
    val gridLine = Color.LightGray.copy(alpha = 0.4f)
    val density = LocalDensity.current
    val hourHeightPx = with(density) { HOUR_HEIGHT_DP.toPx() }
    val axisWidthPx = with(density) { 48.dp.toPx() }

    BoxWithConstraints(modifier) {
        val gridWidthPx = with(density) { maxWidth.toPx() }
        val dayColumnWidthPx = ((gridWidthPx - axisWidthPx) / 7f).coerceAtLeast(1f)

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(48.dp))
                days.forEach { d ->
                    Text(
                        "${d.dayOfMonth}\n${d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale("es"))}",
                        modifier = Modifier.weight(1f).padding(4.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            hours.forEach { hour ->
                Row(Modifier.height(HOUR_HEIGHT_DP).fillMaxWidth()) {
                    Text(
                        "%02d".format(hour),
                        modifier = Modifier.width(48.dp).padding(start = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    days.forEachIndexed { index, d ->
                        DayHourCell(
                            date = d,
                            hour = hour,
                            reservations = reservations.filter {
                                val starts = VenueTimeZone.at(ZonedDateTime.parse(it.startsAt).toInstant(), venueZone.id)
                                starts.toLocalDate() == d && starts.hour == hour
                            },
                            classSessions = classSessions.filter {
                                val starts = VenueTimeZone.at(ZonedDateTime.parse(it.startsAt).toInstant(), venueZone.id)
                                starts.toLocalDate() == d && starts.hour == hour
                            },
                            venueZone = venueZone,
                            onReservationClick = onReservationClick,
                            onClassSessionClick = onClassSessionClick,
                            onSlotTap = onSlotTap,
                            onReservationReschedule = onReservationReschedule,
                            hourHeightPx = hourHeightPx,
                            dayColumnWidthPx = dayColumnWidthPx,
                            gridLine = gridLine,
                            drawRightBorder = index < days.size - 1,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DayHourCell(
    date: LocalDate,
    hour: Int,
    reservations: List<Reservation>,
    classSessions: List<ClassSession>,
    venueZone: ZoneId,
    onReservationClick: (Reservation) -> Unit,
    onClassSessionClick: (ClassSession) -> Unit,
    onSlotTap: (LocalDate, LocalTime) -> Unit,
    onReservationReschedule: ((Reservation, ZonedDateTime, ZonedDateTime) -> Unit)?,
    hourHeightPx: Float,
    dayColumnWidthPx: Float,
    gridLine: Color,
    drawRightBorder: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier.clickable { onSlotTap(date, LocalTime.of(hour, 0)) }) {
        Canvas(Modifier.fillMaxSize()) {
            drawLine(
                color = gridLine,
                start = Offset(0f, 0f),
                end = Offset(size.width, 0f),
                strokeWidth = 1f,
            )
            if (drawRightBorder) {
                drawLine(
                    color = gridLine,
                    start = Offset(size.width, 0f),
                    end = Offset(size.width, size.height),
                    strokeWidth = 1f,
                )
            }
        }
        Column(Modifier.padding(2.dp)) {
            classSessions.forEach { session ->
                ClassSessionBlock(
                    session = session,
                    onClick = { onClassSessionClick(session) },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                )
            }
            reservations.forEach { r ->
                ReservationBlock(
                    reservation = r,
                    onClick = { onReservationClick(r) },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    onDragRescheduleRequested = onReservationReschedule?.let { cb ->
                        { dxPx, dyPx ->
                            val deltaMin = ((dyPx / hourHeightPx) * 60f / 15f).roundToInt() * 15
                            val deltaDays = (dxPx / dayColumnWidthPx).roundToInt()
                            if (deltaMin != 0 || deltaDays != 0) {
                                val origStarts = VenueTimeZone.at(ZonedDateTime.parse(r.startsAt).toInstant(), venueZone.id)
                                val origEnds = VenueTimeZone.at(ZonedDateTime.parse(r.endsAt).toInstant(), venueZone.id)
                                cb(
                                    r,
                                    VenueTimeZone.at(origStarts.toInstant().plusSeconds(deltaMin.toLong() * 60), venueZone.id).let { moved ->
                                        if (deltaDays == 0) moved else VenueTimeZone.fromLocalDateTime(
                                            moved.toLocalDateTime().plusDays(deltaDays.toLong()), venueZone.id, moved.offset,
                                        )
                                    },
                                    VenueTimeZone.at(origEnds.toInstant().plusSeconds(deltaMin.toLong() * 60), venueZone.id).let { moved ->
                                        if (deltaDays == 0) moved else VenueTimeZone.fromLocalDateTime(
                                            moved.toLocalDateTime().plusDays(deltaDays.toLong()), venueZone.id, moved.offset,
                                        )
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}
