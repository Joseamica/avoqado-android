package com.avoqado.pos.reservations.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** hz:d4b40380:D11 · El segundo arrastre de la misma cita calculaba desde la hora que tenía en el primero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp-mdpi")
class ArrastrarDosVecesLaCitaTest {

    @get:Rule val rule = createComposeRule()

    private val zona = ZoneId.of("America/Mexico_City")
    private val dia = LocalDate.of(2026, 4, 29)

    private fun citaA(hora: String) = ZonedDateTime.of(dia, LocalTime.parse(hora), zona).toInstant().let { inicio ->
        Reservation(
            id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
            status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
            startsAt = inicio.toString(), endsAt = inicio.plusSeconds(3600).toString(),
            duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...",
        )
    }

    private var cita by mutableStateOf(citaA("12:00"))
    private val pedidos = mutableListOf<String>()
    private val alSoltar: (Reservation, ZonedDateTime, ZonedDateTime) -> Unit = { r, inicio, fin ->
        val original = ZonedDateTime.parse(r.startsAt).withZoneSameInstant(zona).toLocalTime()
        pedidos += "$original → ${inicio.toLocalTime()}-${fin.toLocalTime()}"
    }

    private fun pintar(contenido: @Composable () -> Unit) = rule.setContent { AvoqadoTheme { contenido() } }

    private fun arrastrar(alto: Int) {
        rule.onNodeWithText("Ana López").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset(0f, alto.dp.toPx()))
            up()
        }
        rule.waitForIdle()
    }

    @Test
    fun `en Dia, el segundo arrastre parte de la hora nueva`() {
        pintar {
            CalendarDayGrid(
                selectedDate = dia, today = dia.minusDays(1), reservations = listOf(cita), venueZone = zona, nowTime = LocalTime.NOON,
                onReservationClick = {}, onSlotTap = {}, onReservationReschedule = alSoltar,
            )
        }
        arrastrar(56) // una hora
        cita = citaA("13:00") // se confirmó, o alguien la movió en el DASHBOARD
        rule.waitForIdle()
        arrastrar(56)

        assertEquals(listOf("12:00 → 13:00-14:00", "13:00 → 14:00-15:00"), pedidos)
    }

    /** hz:4088e050:D6 (Codex r1 #1): con la hora de ahora, el SERVIDOR no podía saber que se partió de la vieja. */
    @Test
    fun `si se relee a medio arrastre, vale la cita como estaba al agarrarla`() {
        pintar {
            CalendarDayGrid(
                selectedDate = dia, today = dia.minusDays(1), reservations = listOf(cita), venueZone = zona, nowTime = LocalTime.NOON,
                onReservationClick = {}, onSlotTap = {}, onReservationReschedule = alSoltar,
            )
        }
        rule.onNodeWithText("Ana López").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset(0f, 56.dp.toPx()))
        }
        cita = citaA("12:15")
        rule.waitForIdle()
        rule.onNodeWithText("Ana López").performTouchInput { up() }
        rule.waitForIdle()

        assertEquals(listOf("12:00 → 13:00-14:00"), pedidos)
    }

    /** Codex r1 #9: en la frontera, el domingo 14-mar-2027 de las 2:00 se pasa a las 3:00. Llegaba con una hora menos. */
    @Test
    fun `en Semana, moverla al dia en que se adelanta el reloj no cambia lo que dura`() {
        val tijuana = ZoneId.of("America/Tijuana")
        val lunes = LocalDate.of(2027, 3, 15)
        val inicio = ZonedDateTime.of(lunes, LocalTime.of(1, 30), tijuana).toInstant()
        cita = cita.copy(startsAt = inicio.toString(), endsAt = inicio.plusSeconds(7200).toString(), duration = 120)
        var minutos = 0L
        pintar {
            CalendarWeekGrid(
                weekStart = lunes.minusDays(1), today = lunes, reservations = listOf(cita), venueZone = tijuana,
                onReservationClick = {}, onSlotTap = { _, _ -> },
                onReservationReschedule = { _, desde, hasta ->
                    pedidos += "${desde.toLocalDate()} ${desde.toLocalTime()}-${hasta.toLocalTime()}"
                    minutos = java.time.Duration.between(desde, hasta).toMinutes()
                },
            )
        }
        rule.onNodeWithText("Ana López").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            moveBy(Offset(-100.dp.toPx(), 0f)) // una columna a la izquierda: el domingo
            up()
        }
        rule.waitForIdle()

        assertEquals(listOf("2027-03-14 01:30-04:30"), pedidos)
        assertEquals(120L, minutos)
    }

    @Test
    fun `en Semana, tambien si se movio dentro de la misma hora`() {
        pintar {
            CalendarWeekGrid(
                weekStart = LocalDate.of(2026, 4, 26), today = dia, reservations = listOf(cita), venueZone = zona,
                onReservationClick = {}, onSlotTap = { _, _ -> }, onReservationReschedule = alSoltar,
            )
        }
        arrastrar(14) // un cuarto de hora
        cita = citaA("12:15")
        rule.waitForIdle()
        arrastrar(14)

        assertEquals(listOf("12:00 → 12:15-13:15", "12:15 → 12:30-13:30"), pedidos)
    }
}
