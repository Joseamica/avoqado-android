package com.avoqado.pos.reservations.presentation.calendar

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * hz:ea4f509b:D6 (Codex r6 #11) · RECEPCIÓN arrastra una cita, escribe el mensaje para la clienta y se va la red: «Reprogramar cita»
 * no cierra la confirmación ni pierde lo escrito. El aviso sale dentro, en gris, y sólo se cierra cuando sí se reagendó.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReagendarDesdeElCalendarioTest {

    @get:Rule val rule = createComposeRule()

    private val zona = ZoneId.of("America/Mexico_City")
    private val inicio = ZonedDateTime.of(2026, 12, 7, 16, 0, 0, 0, zona)
    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-12-07T21:00:00.000Z", endsAt = "2026-12-07T22:00:00.000Z",
        duration = 60, guestName = "Ana", createdAt = "2026-12-01T00:00:00.000Z", updatedAt = "2026-12-01T00:00:00.000Z",
    )

    @Test
    fun `P1 r6-11 sin red la confirmacion lo dice dentro y un fallo no la cierra`() {
        var cerrada = 0
        var salio = 0
        var alTerminar: ((Boolean, String?) -> Unit)? = null
        rule.setContent {
            ReagendarDesdeElCalendario(
                cita = Triple(cita, inicio.plusHours(1), inicio.plusHours(2)),
                venueZone = zona,
                isOnline = false,
                isSubmitting = false,
                reagendar = { _, _, cb -> alTerminar = cb },
                alReagendar = { salio++ },
                alCerrar = { cerrada++ },
            )
        }
        rule.onNodeWithText(ReservationRepository.SIN_RED_EDITAR_O_CREAR).assertExists()

        rule.onNodeWithText("Reprogramar cita", useUnmergedTree = true).assertExists()
        rule.onAllNodesWithTextReprogramar().performClick()
        rule.runOnIdle { alTerminar!!(false, ReservationRepository.SIN_RED_EDITAR_O_CREAR) }
        rule.waitForIdle()

        rule.onNodeWithText(ReservationRepository.SIN_RED_EDITAR_O_CREAR).assertExists()
        assertEquals(0, cerrada)
        assertEquals(0, salio)

        rule.runOnIdle { alTerminar!!(true, null) }
        rule.waitForIdle()
        assertEquals(1, salio)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextReprogramar() =
        onAllNodes(androidx.compose.ui.test.hasText("Reprogramar cita") and androidx.compose.ui.test.hasClickAction())[0]
}
