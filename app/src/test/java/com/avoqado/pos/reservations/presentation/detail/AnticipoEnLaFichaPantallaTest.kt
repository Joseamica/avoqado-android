package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.reservations.data.model.AnticipoPorPagar
import com.avoqado.pos.reservations.data.model.CuentaSinAnticipo
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:0e9fdf20:D1: la ficha distingue el anticipo que pidió el personal del depósito que se paga al reservar en línea. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AnticipoEnLaFichaPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** La respuesta de un SERVIDOR anterior: con depósito pagado y sin un solo campo del anticipo. */
    private val deServidorViejo = File("src/test/resources/fixtures/reservation_single.json").readText()
    private fun leer(cuerpo: String) = json.decodeFromString(Reservation.serializer(), cuerpo)
    private val deposito = leer(deServidorViejo)
    private val anticipo = deposito.copy(depositRequestedAt = "2026-04-28T09:00:00.000Z")

    private val estado = MutableStateFlow(ReservationDetailUiState(isLoading = false, reservation = deposito))
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { isOnline } returns MutableStateFlow(true)
        every { undo } returns mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    }

    private val RECHAZADA = "El banco rechazó la devolución. Avoqado ya lo está revisando: no le digas que ya la tiene"

    private fun pintar() = rule.setContent {
        ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
    }

    private fun dice(cita: Reservation, seccion: String, texto: String) {
        estado.value = estado.value.copy(reservation = cita)
        rule.waitForIdle()
        rule.onNodeWithText(texto).assertExists("«$texto» con ${cita.depositStatus}, ${cita.refundStatus}, ${cita.depositSettledAt}")
        rule.onNodeWithText(seccion).assertExists()
        rule.onNodeWithText(if (seccion == "Anticipo") "Depósito" else "Anticipo").assertDoesNotExist()
    }

    @Test fun `el anticipo del personal se llama Anticipo y dice en que va`() {
        val enLaCaja = "2026-04-29T18:00:00.000Z"
        pintar()
        dice(anticipo.copy(depositStatus = DepositStatus.PENDING, status = ReservationStatus.CONFIRMED), "Anticipo", "Falta que lo pague")
        dice(anticipo.copy(depositStatus = DepositStatus.PENDING, status = ReservationStatus.CHECKED_IN), "Anticipo", "Pendiente")
        dice(
            anticipo.copy(depositStatus = DepositStatus.PENDING, status = ReservationStatus.CONFIRMED, depositPayable = AnticipoPorPagar(false, "ABOVE_TOTAL")),
            "Anticipo", "No se puede pagar: es más de lo que cobra la reserva. Quítalo y pide otro",
        )
        dice(anticipo, "Anticipo", "Pagado")
        dice(anticipo.copy(depositSettledAt = enLaCaja), "Anticipo", "Ya se descontó en la caja")
        dice(anticipo.copy(refundStatus = "PENDING"), "Anticipo", "Devolución en proceso")
        dice(anticipo.copy(refundStatus = "SUCCEEDED", depositStatus = DepositStatus.REFUNDED), "Anticipo", "Devuelto")
        dice(anticipo.copy(refundStatus = "FAILED"), "Anticipo", RECHAZADA)
    }

    /** «Le cobramos todo» deja las dos cosas: lo que importa es si su dinero ya regresó. */
    @Test fun `cobrado completo en la caja dice la devolucion, nunca que se desconto`() {
        val cobradoTodo = anticipo.copy(depositSettledAt = "2026-04-29T18:00:00.000Z")
        pintar()
        dice(cobradoTodo.copy(refundStatus = "PENDING"), "Anticipo", "Devolución en proceso")
        dice(cobradoTodo.copy(refundStatus = "FAILED"), "Anticipo", RECHAZADA)
        dice(cobradoTodo.copy(refundStatus = "UN_VALOR_NUEVO"), "Anticipo", "Pagado")
    }

    @Test fun `el anticipo lleva centavos como lo demas de la caja, y el deposito en linea tambien`() {
        pintar()
        dice(anticipo.copy(depositAmount = "1300"), "Anticipo", "\$1,300.00")
        dice(anticipo.copy(depositAmount = "N/A"), "Anticipo", "N/A")
        dice(deposito.copy(depositAmount = "300"), "Depósito", "\$300.00")
    }

    @Test fun `el deposito en linea se ve igual que hoy`() {
        pintar()
        dice(deposito, "Depósito", "Pagado")
        dice(deposito.copy(depositStatus = DepositStatus.REFUNDED, refundStatus = "SUCCEEDED"), "Depósito", "Reembolsado")
    }

    @Test fun `una respuesta vieja, una nueva y un valor desconocido se leen`() {
        assertNull(deposito.depositRequestedAt)
        assertNull(deposito.depositSettledAt)
        assertNull(deposito.refundStatus)
        assertNull(deposito.depositQuestion)

        val nueva = leer(
            deServidorViejo.trimEnd().removeSuffix("}") + """, "depositRequestedAt": "2026-04-28T09:00:00.000Z", "depositSettledAt": null,
                "refundStatus": "UN_VALOR_NUEVO", "depositQuestion": {"amount": "300", "since": "2026-04-29T16:00:00.000Z",
                "orderWithoutDeposit": {"id": "o1", "orderNumber": "RES-77"}}}""",
        )
        assertEquals("UN_VALOR_NUEVO", nueva.refundStatus)
        assertEquals(PreguntaDelAnticipo("300", CuentaSinAnticipo("o1", "RES-77")), nueva.depositQuestion)

        // La ficha se abre aunque la pregunta venga sin su monto.
        val sinMonto = leer(deServidorViejo.trimEnd().removeSuffix("}") + """, "depositQuestion": {"amount": null, "since": null}}""")
        assertNull(sinMonto.depositQuestion!!.amount)
    }
}
