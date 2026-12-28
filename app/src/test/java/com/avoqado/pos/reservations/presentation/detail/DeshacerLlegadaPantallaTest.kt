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
    private fun confirmar() {
        rule.ventanaQuieta()
        rule.onNodeWithText("Deshacer llegada").performClick()
    }

    @Test
    fun `pregunta antes con el nombre y la hora en que se marco, y hasta confirmar la deshace, una vez`() {
        pintar()

        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(pregunta).assertExists()
        // La hora distingue esta llegada de otra más nueva de la misma persona (Codex r2 #1).
        rule.onNodeWithText("Se marcó a las ${VenueDateTimeFormatter(reloj).formatTime(llego.checkedInAt!!)}.", substring = true).assertExists()
        verify(exactly = 0) { vm.undoCheckIn(any()) }

        confirmar()
        verify(exactly = 1) { vm.undoCheckIn(llego) }
        rule.onNodeWithText(pregunta).assertDoesNotExist()
    }

    /** hz:0e9fdf20:D4: picando con la red lenta, la ventana sale bajo el dedo y cancela la cuenta que se abrió al llegar. */
    @Test
    fun `P1 una rafaga en la ventana no deshace la llegada`() {
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.rafagaQueAcabaEn(rule.onNodeWithText("Deshacer llegada"))
        verify(exactly = 0) { vm.undoCheckIn(any()) }
        confirmar()
        verify(exactly = 1) { vm.undoCheckIn(llego) }
    }

    /** Codex ventanas r1 #4: su pago entra con la pregunta abierta y la ventana ya dice otra cosa. */
    @Test
    fun `P1 si la pregunta cambia espera otra vez`() {
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.ventanaQuieta()
        estado.update { it.copy(reservation = llego.copy(depositAmount = "300", depositStatus = DepositStatus.PAID)) }
        rule.waitForIdle()
        rule.onNodeWithText("se conserva en la reserva.", substring = true).assertExists()
        rule.onNodeWithText("Deshacer llegada").performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.undoCheckIn(any()) }
        confirmar()
        verify(exactly = 1) { vm.undoCheckIn(llego) }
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
        confirmar()

        verify(exactly = 1) { vm.undoCheckIn(match { it.checkedInAt == llego.checkedInAt }) }
    }

    @Test
    fun `con anticipo pagado en linea dice que se conserva, y sin anticipo no lo menciona`() {
        val seConserva = "El depósito pagado en línea se conserva en la reserva."
        pintar()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(seConserva, substring = true).assertDoesNotExist()
        confirmar()

        estado.update { it.copy(reservation = llego.copy(depositAmount = "300", depositStatus = DepositStatus.PAID)) }
        rule.waitForIdle()
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText(seConserva, substring = true).assertExists()
        confirmar()

        // Ya se devolvió, o el banco lo rechazó: ese dinero no se queda en la reserva.
        for (devolucion in listOf("PENDING", "SUCCEEDED", "FAILED")) {
            estado.update { it.copy(reservation = llego.copy(depositAmount = "300", depositStatus = DepositStatus.PAID, refundStatus = devolucion)) }
            rule.waitForIdle()
            rule.onNodeWithText(boton).performScrollTo().performClick()
            rule.onNodeWithText(pregunta).assertExists()
            rule.onNodeWithText(seConserva, substring = true).assertDoesNotExist()
            confirmar()
        }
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
