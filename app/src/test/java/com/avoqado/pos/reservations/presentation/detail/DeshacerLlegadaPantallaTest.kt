package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:nube0000:na59c6c6 · «Deshacer llegada» en la ficha de la reserva: qué se ve, qué se pregunta y qué se dice al terminar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DeshacerLlegadaPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val llego = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CHECKED_IN, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...", checkedInAt = "2026-04-29T16:02:00.000Z",
    )
    private val estado = MutableStateFlow(
        ReservationDetailUiState(isLoading = false, reservation = llego, capability = ReservationsCapability(true, true, true, true)),
    )
    private val enLinea = MutableStateFlow(true)
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { isOnline } returns enLinea
        every { undo } returns siLlego
        // Como la de verdad: consumir la acción cambia el estado y la ficha se vuelve a pintar.
        every { consumeJustCompleted() } answers { estado.update { it.copy(justCompletedAction = null) } }
    }

    private fun pintar() = rule.setContent {
        ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
    }

    private val boton = "↩︎ Deshacer llegada"
    private val pregunta = "¿Deshacer la llegada de Ana López?"

    @Test
    fun `pregunta antes con el nombre y la hora en que se marco, y hasta confirmar la deshace, una vez`() {
        pintar()

        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(pregunta).assertExists()
        // La hora distingue esta llegada de otra más nueva de la misma persona (Codex r2 #1).
        rule.onNodeWithText("Se marcó a las ${VenueDateTimeFormatter(reloj).formatTime(llego.checkedInAt!!)}.", substring = true).assertExists()
        verify(exactly = 0) { vm.undoCheckIn(any()) }

        rule.onNodeWithText("Deshacer llegada").performClick()
        verify(exactly = 1) { vm.undoCheckIn(llego) }
        rule.onNodeWithText(pregunta).assertDoesNotExist()
    }

    @Test
    fun `P1 al terminar dice que cuenta se cancelo, y el aviso se queda a la vista`() {
        pintar()

        estado.update {
            it.copy(
                reservation = llego.copy(status = ReservationStatus.CONFIRMED),
                justCompletedAction = ReservationAction.UNDO_CHECK_IN,
                cuentaCancelada = "RES-12345678",
            )
        }
        rule.waitForIdle()

        rule.onNodeWithText("Llegada deshecha").assertExists()
        rule.onNodeWithText("Se canceló su cuenta RES-12345678.").assertExists()
        rule.onNodeWithText(boton).assertDoesNotExist()
    }

    /** Respuesta perdida: otro aparato la deshizo, la clienta volvió a llegar y la ficha se actualizó con la pregunta abierta. */
    @Test
    fun `P1 con la pregunta abierta llega otra vez - se deshace la llegada que se ensenaba, no la nueva`() {
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()

        estado.update { it.copy(reservation = llego.copy(checkedInAt = "2026-04-29T16:20:00.000Z")) }
        rule.waitForIdle()
        rule.onNodeWithText("Deshacer llegada").performClick()

        verify(exactly = 1) { vm.undoCheckIn(match { it.checkedInAt == llego.checkedInAt }) }
    }

    /** Se perdió la respuesta al deshacer y ya volvió a llegar: se dice junto al botón, para no borrar la verdadera. */
    @Test
    fun `P1 si la de ahora es otra llegada lo dice junto al boton, y si no, no`() {
        val otra = "La de ahora es otra, más nueva: revísala."
        every { vm.esOtraLlegada(any()) } answers { firstArg<Reservation>().checkedInAt == "2026-04-29T16:20:00.000Z" }
        pintar()
        rule.onNodeWithText(otra, substring = true).assertDoesNotExist()

        estado.update { it.copy(reservation = llego.copy(checkedInAt = "2026-04-29T16:20:00.000Z")) }
        rule.waitForIdle()

        rule.onNodeWithText("Esa llegada ya se deshizo").performScrollTo().assertExists()
        rule.onNodeWithText(otra, substring = true).assertExists()
        rule.onNodeWithText(boton).assertExists()
    }

    @Test
    fun `con anticipo pagado en linea dice que se conserva, y sin anticipo no lo menciona`() {
        val seConserva = "El anticipo pagado en línea se conserva en la reserva."
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(seConserva, substring = true).assertDoesNotExist()
        rule.onNodeWithText("Deshacer llegada").performClick()

        estado.update { it.copy(reservation = llego.copy(depositAmount = "300", depositStatus = DepositStatus.PAID)) }
        rule.waitForIdle()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(seConserva, substring = true).assertExists()
    }

    @Test
    fun `sin internet sale en gris y dice por que`() {
        enLinea.value = false
        pintar()

        rule.onNodeWithText(boton).assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para deshacer la llegada necesitas internet. Inténtalo cuando regrese.").assertExists()
    }

    @Test
    fun `otro aparato la deshizo con la pregunta abierta - la pregunta se quita`() {
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()

        estado.update { it.copy(reservation = llego.copy(status = ReservationStatus.CONFIRMED)) }
        rule.waitForIdle()

        rule.onNodeWithText(pregunta).assertDoesNotExist()
    }
}
