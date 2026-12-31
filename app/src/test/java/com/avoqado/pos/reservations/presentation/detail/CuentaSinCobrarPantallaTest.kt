package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:97e5caff:D1 · «Completar» decía «¡Reserva completada!» y nada avisaba que su cuenta seguía sin cobrar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CuentaSinCobrarPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val cuenta = CuentaSinCobrar("o1", "RES-77", 20050)
    private val enCurso = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CHECKED_IN, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...", unpaidOrder = cuenta,
    )
    private val estado = MutableStateFlow(
        ReservationDetailUiState(isLoading = false, reservation = enCurso, capability = ReservationsCapability(true, true, true, true)),
    )
    private val enLinea = MutableStateFlow(true)
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { cosa } returns "cita"
        every { state } returns estado
        every { isOnline } returns enLinea
        every { undo } returns siLlego
        every { conMesas } returns false
        coEvery { sePuedeCobrar(any()) } returns true
        every { consumeJustCompleted() } answers { estado.update { it.copy(justCompletedAction = null) } }
    }

    private fun pintar() = rule.setContent {
        ReservationDetailScreen(
            onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm,
            cobroDeLaCuenta = { id, saldo, salir -> TextButton(onClick = { salir(true) }) { Text("VENTANA $id $saldo") } },
        )
    }

    private val falta = "Falta cobrar $200.50 de su cuenta RES-77."

    @Test
    fun `P1 al completar lo dice con folio y monto, y al quitarse la palomita se queda en la ficha`() {
        pintar()
        rule.onAllNodesWithText(falta).assertCountEquals(1) // también antes de completar

        estado.update { it.copy(reservation = enCurso.copy(status = ReservationStatus.COMPLETED), justCompletedAction = ReservationAction.COMPLETE) }
        rule.waitForIdle()
        rule.onNodeWithText("¡Cita completada!").assertExists()
        rule.onAllNodesWithText(falta).assertCountEquals(2) // la palomita y la ficha

        rule.mainClock.advanceTimeBy(6_000)
        rule.waitForIdle()
        rule.onNodeWithText("¡Cita completada!").assertDoesNotExist()
        rule.onAllNodesWithText(falta).assertCountEquals(1)
    }

    @Test
    fun `P1 Cobrar abre esa cuenta y al salir se vuelve a leer la reserva`() {
        pintar()
        rule.onNodeWithText("Cobrar $200.50").performScrollTo().performClick()
        rule.onNodeWithText("VENTANA o1 20050").assertExists()

        // La cobró otra caja a media ventana: la ficha cambia, el cobro abierto no se quita.
        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = null)) }
        rule.waitForIdle()
        rule.onNodeWithText(falta).assertDoesNotExist()

        clearMocks(vm, answers = false)
        rule.onNodeWithText("VENTANA o1 20050").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("VENTANA o1 20050").assertDoesNotExist()
        verify(exactly = 1) { vm.salioDelCobro(true) }
    }

    @Test
    fun `P1 mientras se relee dice Consultando, y solo si todavia se puede abre el cobro`() {
        var lectura = CompletableDeferred<Boolean>()
        coEvery { vm.sePuedeCobrar(cuenta) } coAnswers { lectura.await() }
        pintar()
        rule.onNodeWithText("Cobrar $200.50").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Consultando…").assertIsNotEnabled().performClick()
        lectura.complete(false)
        rule.waitForIdle()
        rule.onNodeWithText("VENTANA", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Consultando…").assertDoesNotExist()

        lectura = CompletableDeferred()
        rule.onNodeWithText("Cobrar $200.50").performClick()
        lectura.complete(true)
        rule.waitForIdle()
        rule.onNodeWithText("VENTANA o1 20050").assertExists()
        coVerify(exactly = 2) { vm.sePuedeCobrar(cuenta) }
    }

    /** Codex ventanas r2 #5: se encimaban, y al salir del cobro la pregunta estaba lista debajo del dedo: cancelaba la cuenta sin cobrar. */
    @Test
    fun `P1 mientras se consulta la cuenta no se abre Deshacer llegada, ni al reves`() {
        val deshacer = "↩︎ Deshacer llegada"
        val lectura = CompletableDeferred<Boolean>()
        coEvery { vm.sePuedeCobrar(cuenta) } coAnswers { lectura.await() }
        pintar()
        rule.onNodeWithText("Cobrar $200.50").performScrollTo().performClick()
        rule.onNodeWithText(deshacer).assertIsNotEnabled().performClick()
        rule.onNodeWithText("¿Deshacer la llegada de Ana López?").assertDoesNotExist()
        lectura.complete(true)
        rule.waitForIdle()
        rule.onNodeWithText("VENTANA o1 20050").assertExists().performClick()
        rule.onNodeWithText(deshacer).assertIsEnabled()
    }

    @Test
    fun `sin cuenta por cobrar no dice nada, tampoco al completar`() {
        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = null)) }
        pintar()
        rule.onNodeWithText("Cobrar $200.50").assertDoesNotExist()

        estado.update { it.copy(reservation = it.reservation!!.copy(status = ReservationStatus.COMPLETED), justCompletedAction = ReservationAction.COMPLETE) }
        rule.waitForIdle()
        rule.onNodeWithText("¡Cita completada!").assertExists()
        rule.onNodeWithText("Falta cobrar", substring = true).assertDoesNotExist()
    }

    @Test
    fun `la de una mesa manda a Mesas, y sin internet el boton sale en gris y dice por que`() {
        enLinea.value = false
        pintar()
        rule.onNodeWithText("Cobrar $200.50").assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para cobrar esta cuenta necesitas internet").assertExists()

        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = cuenta.copy(isTableOrder = true))) }
        rule.waitForIdle()
        rule.onNodeWithText("Cobrar $200.50").assertDoesNotExist()
        rule.onNodeWithText("Está en una mesa: cóbrala en Mesas, en un aparato que esté en ese modo.").assertExists()
    }

    @Test
    fun `la de una mesa, en un aparato en modo Mesas, manda a su pestana`() {
        every { vm.conMesas } returns true
        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = cuenta.copy(isTableOrder = true))) }
        pintar()
        rule.onNodeWithText("Está en una mesa: cóbrala en Mesas.").assertExists()
    }

    // hz:15ec4b14:D22: la que llegó con su paquete no decía nada; en recepción no se sabía si faltaba cobrarla.
    @Test
    fun `la que su paquete ya pago lo dice`() {
        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = null, paidWithPack = true)) }
        pintar()
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertExists()
        estado.update { it.copy(reservation = enCurso.copy(unpaidOrder = null)) }
        rule.waitForIdle()
        rule.onNodeWithText("Pagada con paquete: no hay nada que cobrar.").assertDoesNotExist()
    }

    @Test
    fun `se lee lo que manda el SERVIDOR, y uno viejo que no lo manda no truena`() {
        val json = Json { ignoreUnknownKeys = true }
        val base = """"id":"r1","venueId":"v","confirmationCode":"X","cancelSecret":"s","status":"COMPLETED","channel":"DASHBOARD",
            "startsAt":"a","endsAt":"b","duration":60,"createdAt":"c","updatedAt":"d""""
        fun leer(extra: String) = json.decodeFromString(Reservation.serializer(), "{$base$extra}").unpaidOrder
        assertEquals(cuenta, leer(""","unpaidOrder":{"id":"o1","orderNumber":"RES-77","amountDueCents":20050,"isTableOrder":false}"""))
        assertNull(leer(""","unpaidOrder":null"""))
        assertNull(leer(""))
    }
}
