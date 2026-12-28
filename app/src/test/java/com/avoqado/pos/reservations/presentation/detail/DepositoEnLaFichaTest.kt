package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.model.CustomerLite
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ReservationStatus.CANCELLED
import com.avoqado.pos.reservations.data.model.ReservationStatus.CHECKED_IN
import com.avoqado.pos.reservations.data.model.ReservationStatus.COMPLETED
import com.avoqado.pos.reservations.data.model.ReservationStatus.CONFIRMED
import com.avoqado.pos.reservations.data.model.ReservationStatus.NO_SHOW
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.calendar.CalendarTabHost
import com.avoqado.pos.reservations.presentation.calendar.CalendarUiState
import com.avoqado.pos.reservations.presentation.calendar.CalendarViewModel
import com.avoqado.pos.reservations.presentation.calendar.DiasDelCalendario
import com.avoqado.pos.reservations.presentation.calendar.LecturaDelCalendario
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.KEEP
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.REFUND
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.SETTLED
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.NO_VINO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODAVIA_NO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODO
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** hz:0e9fdf20:D4 · la ficha pregunta por el dinero que el cliente ya pagó con lo que ofrece el SERVIDOR (`depositDecision`). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1600dp")
class DepositoEnLaFichaTest {
    @get:Rule val rule = createComposeRule()

    private val todo = ReservationsCapability(true, true, true, true)
    private val deLaCaja = listOf("NOT_CHARGED", "CHARGED_REMAINDER", "CHARGED_ALL")

    /** Pagó un depósito al reservar en línea: nadie del personal lo pidió. */
    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...",
        depositAmount = "300", depositStatus = DepositStatus.PAID,
    )
    private fun Reservation.con(vararg opciones: String) = copy(depositDecision = DecisionDelDeposito("300", opciones.toList()))
    private val noVino = cita.copy(status = NO_SHOW).con("REFUND", "KEEP", *deLaCaja.toTypedArray())
    private val cancelada = cita.copy(status = CANCELLED).con("REFUND", "KEEP", "SETTLED")

    private val estado = MutableStateFlow(ReservationDetailUiState(isLoading = false, reservation = cita, capability = todo))
    private val enLinea = MutableStateFlow(true)
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { cosa } returns "cita"
        every { state } returns estado
        every { isOnline } returns enLinea
        every { undo } returns siLlego
        every { consumeJustCompleted() } answers { estado.update { it.copy(justCompletedAction = null) } }
    }

    private fun pintar(r: Reservation = cita, c: ReservationsCapability = todo) {
        estado.update { it.copy(reservation = r, capability = c) }
        rule.setContent {
            AvoqadoTheme {
                ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
            }
        }
        rule.mainClock.advanceTimeBy(1_100) // al salir, un segundo en gris
    }

    /** La ficha cambia y pasa el segundo en gris. */
    private fun ficha(r: Reservation, c: ReservationsCapability = todo) {
        estado.update { it.copy(reservation = r, capability = c) }
        seAsienta()
    }

    private fun seAsienta() {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_100)
        rule.waitForIdle()
    }

    private val queHacemos = "¿Qué hacemos con sus \$300.00?"
    private val enLaCaja = "Depósito sin usar: \$300.00 · ¿Qué pasó en la caja?"
    private val DEVOLVER = "Se le devuelven"
    private val QUEDARSELOS = "El negocio se los queda"
    private val SI_VINO_YA = "Sí vino: ya se los descontamos"
    private val UN_GERENTE = "Pide a un gerente que conteste"

    private fun sale(texto: String) = rule.onNodeWithText(texto).assertExists()
    private fun noSale(texto: String) = rule.onNodeWithText(texto).assertDoesNotExist()
    private fun boton(texto: String): SemanticsNodeInteraction = rule.onNode(hasText(texto) and hasClickAction())
    private fun toca(texto: String) = boton(texto).performScrollTo().performClick()
    private fun nadaMarcado() {
        rule.onAllNodes(isSelectable()).fetchSemanticsNodes().indices.forEach { rule.onAllNodes(isSelectable())[it].assertIsNotSelected() }
        boton("Guardar respuesta").assertIsNotEnabled()
    }

    // MARK: - «No se presentó»

    @Test fun `P1 No se presento - dos renglones sin marcar, guardar apagado, y elegir y guardar sale una vez aunque se toque dos`() {
        // Como el modelo de verdad: con una respuesta en camino, lo demás no sale.
        every { vm.decidirDeposito(any()) } answers { estado.update { it.copy(pendingAction = ReservationAction.DEPOSIT_KEEP) } }
        pintar(noVino)
        sale(queHacemos)
        sale("A su tarjeta. No se puede deshacer")
        sale("No tiene correo: avísale tú")
        rule.onAllNodes(isSelectable()).assertCountEquals(2)
        nadaMarcado()
        noSale("¿Qué pasó en la caja?")
        for (r in RespuestaDelAnticipo.entries) noSale(r.texto)

        toca(QUEDARSELOS)
        boton(QUEDARSELOS).assertIsSelected().assertHeightIsAtLeast(48.dp)
        boton(DEVOLVER).assertIsNotSelected()
        verify(exactly = 0) { vm.decidirDeposito(any()) }

        toca("Guardar respuesta")
        rule.waitForIdle()
        boton("Guardando…").assertIsNotEnabled().performClick()
        boton(DEVOLVER).assertIsNotEnabled()
        verify(exactly = 1) { vm.decidirDeposito(KEEP) }
        verify(exactly = 0) { vm.contestarAnticipo(any(), any(), any()) }
    }

    @Test fun `Si vino ensena las de la caja, y Volver regresa sin nada marcado`() {
        pintar(noVino)
        toca(DEVOLVER)
        toca("Sí vino")
        seAsienta()
        sale(enLaCaja)
        noSale(queHacemos)
        noSale(DEVOLVER)
        sale("Se marca su llegada y su cuenta sale con el depósito descontado. Su llegada ya no se podrá deshacer.")
        for (r in listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO)) boton(r.texto).assertIsEnabled()

        toca("Volver")
        seAsienta()
        sale(queHacemos)
        nadaMarcado()
    }

    /** Ahí mismo queda «Todavía no le cobramos», que marca la llegada sin confirmar. */
    @Test fun `P1 dos toques en Si vino no marcan la llegada`() {
        pintar(noVino)
        rule.mainClock.autoAdvance = false
        boton("Sí vino").performClick()
        rule.mainClock.advanceTimeBy(200)
        for (r in listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO)) boton(r.texto).assertIsNotEnabled().performClick()
        verify(exactly = 0) { vm.contestarAnticipo(any(), any(), any()) }
        rule.mainClock.advanceTimeBy(1_200)
        boton(TODAVIA_NO.texto).assertIsEnabled()
    }

    @Test fun `en No se presento, Si llego se esconde solo si Todavia no le cobramos hace lo mismo`() {
        pintar(noVino)
        noSale("↩︎ Sí llegó")
        ficha(noVino.con("REFUND", "KEEP", "CHARGED_REMAINDER"))
        sale("↩︎ Sí llegó")
        ficha(noVino.copy(depositDecision = null))
        sale("↩︎ Sí llegó")
    }

    // MARK: - Cancelada

    @Test fun `Cancelada - los tres renglones, sin las de la caja, y manda lo elegido`() {
        pintar(cancelada.copy(customer = CustomerLite("c1", firstName = "Ana", email = "ana@example.com")))
        sale(queHacemos)
        sale("Se le avisa por correo")
        sale("No se devuelve nada ni se le escribe. No se puede cambiar")
        noSale("Sí vino")
        rule.onAllNodes(isSelectable()).assertCountEquals(3)
        nadaMarcado()

        toca(DEVOLVER)
        toca(SI_VINO_YA) // cambió de idea: sólo queda la última
        toca("Guardar respuesta")
        verify(exactly = 1) { vm.decidirDeposito(SETTLED) }
        verify(exactly = 0) { vm.decidirDeposito(REFUND) }
    }

    @Test fun `el correo de quien reservo sin ficha tambien cuenta, y uno vacio no`() {
        pintar(cancelada.copy(guestEmail = "ana@example.com"))
        sale("Se le avisa por correo")
        ficha(cancelada.copy(customer = CustomerLite("c1", email = ""), guestEmail = "ana@example.com"))
        sale("Se le avisa por correo")
        ficha(cancelada.copy(customer = CustomerLite("c1", email = "")))
        sale("No tiene correo: avísale tú")
    }

    // MARK: - Permisos

    @Test fun `P1 con cancelar y sin editar - en No se presento manda con un gerente, y en Cancelada decide menos Si vino`() {
        pintar(noVino, todo.copy(canUpdate = false))
        sale(queHacemos)
        sale(UN_GERENTE)
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        noSale("Guardar respuesta")
        noSale("Sí vino")

        ficha(cancelada, todo.copy(canUpdate = false))
        noSale(UN_GERENTE)
        boton(DEVOLVER).assertIsEnabled()
        boton(QUEDARSELOS).assertIsEnabled()
        noSale(SI_VINO_YA)
    }

    @Test fun `P1 sin permiso de cancelar nadie decide sobre su dinero, pero si vino se contesta`() {
        pintar(noVino, todo.copy(canCancel = false))
        sale(UN_GERENTE)
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        noSale("Guardar respuesta")
        toca("Sí vino")
        seAsienta()
        boton(TODAVIA_NO.texto).assertIsEnabled()
        noSale(TODO.texto)
        sale("Si ya le cobraron todo, pide a un gerente que conteste.")

        ficha(cancelada, todo.copy(canCancel = false))
        sale(UN_GERENTE)
        noSale("Guardar respuesta")
    }

    // MARK: - Nada marcado de antes

    @Test fun `P1 marcado, y otro aparato cambia la cita o se abre otra - nada marcado`() {
        pintar(noVino)
        toca(DEVOLVER)
        ficha(cancelada)
        nadaMarcado()

        toca(DEVOLVER)
        ficha(cancelada.copy(id = "r2"))
        nadaMarcado()

        ficha(noVino)
        toca("Sí vino")
        ficha(noVino.copy(id = "r2"))
        sale(queHacemos)
        nadaMarcado()
    }

    @Test fun `P1 lo marcado ya no se ofrece al releer - guardar se apaga`() {
        pintar(cancelada)
        toca(SI_VINO_YA)
        boton("Guardar respuesta").assertIsEnabled()
        ficha(cancelada.con("REFUND", "KEEP"))
        nadaMarcado()
    }

    // MARK: - ¿Qué pasó en la caja?

    @Test fun `las respuestas son las que ofrece el SERVIDOR, y sin su lista las de D1`() {
        fun posibles(r: Reservation, c: ReservationsCapability = todo) = respuestasPosibles(r, c)
        val pregunta = PreguntaDelAnticipo("300")
        val viva = cita.copy(depositQuestion = pregunta)

        assertEquals(listOf(TODAVIA_NO, NO_VINO), posibles(viva.con("NO_SHOW", "NOT_CHARGED")))
        assertEquals(listOf(TODAVIA_NO), posibles(viva.con("NO_SHOW", "NOT_CHARGED").copy(status = CHECKED_IN)))
        assertEquals("también desde «No se presentó»", listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO), posibles(noVino))
        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA), posibles(noVino, todo.copy(canCancel = false)))
        assertEquals(emptyList<RespuestaDelAnticipo>(), posibles(noVino, todo.copy(canUpdate = false)))
        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO, NO_VINO), posibles(viva))
        assertEquals(emptyList<RespuestaDelAnticipo>(), posibles(cita))
    }

    /** Ahí no hay cuenta que abrir con él descontado: lo descuenta quien cobra. */
    @Test fun `una mesa sin servicio pregunta aunque depositQuestion venga vacio, y dice que lo descuenten en la caja`() {
        val mesa = cita.con("CHARGED_REMAINDER", "CHARGED_ALL", "NO_SHOW")
        pintar(mesa)
        sale(enLaCaja)
        sale("Descuéntale los \$300.00 en la caja y contesta aquí")
        for (r in listOf(SOLO_LO_QUE_FALTABA, TODO, NO_VINO)) boton(r.texto).assertIsEnabled()
        noSale(TODAVIA_NO.texto)
        noSale("Volver")

        ficha(mesa.copy(status = CHECKED_IN))
        sale("Descuéntale los \$300.00 en la caja y contesta aquí")
        ficha(mesa.copy(status = COMPLETED)) // ya se cobró: no hay de qué descontarlo
        noSale("Descuéntale los \$300.00 en la caja y contesta aquí")
        ficha(mesa.con("NOT_CHARGED", "CHARGED_REMAINDER"))
        noSale("Descuéntale los \$300.00 en la caja y contesta aquí")
    }

    @Test fun `Si ya le cobraron todo solo si esa respuesta existe`() {
        val siYa = "Si ya le cobraron todo, pide a un gerente que conteste."
        pintar(cita.con("NOT_CHARGED", "CHARGED_REMAINDER"), todo.copy(canCancel = false))
        noSale(siYa)
        ficha(cita.con("NOT_CHARGED", "CHARGED_REMAINDER", "CHARGED_ALL"), todo.copy(canCancel = false))
        sale(siYa)
    }

    // MARK: - Textos

    @Test fun `sin un monto que se lea no se inventa una cantidad, y con anticipo se dice anticipo`() {
        pintar(noVino.copy(depositDecision = noVino.depositDecision!!.copy(amount = "N/A")))
        sale("¿Qué hacemos con su dinero?")
        toca("Sí vino")
        seAsienta()
        sale("Depósito sin usar · ¿Qué pasó en la caja?")
        ficha(cita.con("CHARGED_REMAINDER").copy(depositDecision = DecisionDelDeposito(null, listOf("CHARGED_REMAINDER"))))
        sale("Descuéntaselo en la caja y contesta aquí")

        ficha(noVino.copy(depositRequestedAt = "2026-04-28T09:00:00.000Z"))
        toca("Sí vino")
        seAsienta()
        sale("Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?")
        sale("Se marca su llegada y su cuenta sale con el anticipo descontado. Su llegada ya no se podrá deshacer.")
    }

    @Test fun `sin red se apaga y dice para que hace falta`() {
        enLinea.value = false
        pintar(cancelada)
        sale("Sin conexión: para decir qué hacer con su dinero necesitas internet. Inténtalo cuando regrese.")
        boton("Guardar respuesta").assertIsNotEnabled()
        boton(DEVOLVER).assertIsNotEnabled()

        ficha(cita.con("CHARGED_REMAINDER"))
        sale("Sin conexión: para contestar qué pasó con el depósito necesitas internet. Inténtalo cuando regrese.")
    }

    @Test fun `un valor desconocido se ignora, y uno solo no deja botones`() {
        pintar(noVino.con("UNO_NUEVO", "REFUND"))
        rule.onAllNodes(isSelectable()).assertCountEquals(1)
        boton(DEVOLVER).assertIsEnabled()
        noSale("Sí vino")

        ficha(noVino.con("UNO_NUEVO"))
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        noSale("Guardar respuesta")
        for (r in RespuestaDelAnticipo.entries) noSale(r.texto)
    }

    @Test fun `el dinero que se devuelve en el panel lo dice con su palabra, y si no se puede no dice nada`() {
        val deposito = "Para devolverlo: en el panel, desde su cita, con «Devolver depósito»."
        pintar(cita.copy(depositRefundable = true))
        sale(deposito)
        ficha(cita.copy(depositRefundable = true, depositRequestedAt = "2026-04-28T09:00:00.000Z"))
        sale("Para devolverlo: en el panel, desde su cita, con «Devolver anticipo».")
        ficha(cita)
        rule.onNodeWithText("Para devolverlo", substring = true).assertDoesNotExist()
    }

    @Test fun `el Estado de un deposito dice en que va su devolucion`() {
        fun dice(r: Reservation, texto: String) { ficha(r); sale("Depósito"); sale(texto) }
        pintar()
        sale("\$300.00")
        sale("Pagado")
        dice(cita.copy(refundStatus = "PENDING"), "Devolución en proceso")
        dice(cita.copy(refundStatus = "FAILED"), DEVOLUCION_RECHAZADA)
        dice(cita.copy(depositSettledAt = "2026-04-29T18:00:00.000Z"), "Ya se descontó en la caja")
        dice(cita.copy(depositStatus = DepositStatus.FORFEITED), "Retenido")
        dice(cita.copy(depositStatus = DepositStatus.REFUNDED, refundStatus = "SUCCEEDED"), "Reembolsado")
    }

    @Test fun `su banco va primero - lo reclamo, o ya se lo regreso`() {
        fun dice(r: Reservation, texto: String) { ficha(r); sale("Depósito"); sale(texto) }
        val reclamado = cita.copy(depositStatus = DepositStatus.DISPUTED)
        val RECLAMADO = "El cliente reclamó este pago a su banco y el banco ya retiró el dinero."
        pintar()
        dice(reclamado, "$RECLAMADO Cóbrale completo cuando llegue.")
        dice(reclamado.copy(status = ReservationStatus.COMPLETED, depositSettledAt = "2026-04-29T18:00:00.000Z"), RECLAMADO)
        dice(cita.copy(depositStatus = DepositStatus.REFUNDED), "El banco le regresó este pago al cliente. Cóbrale completo cuando llegue.")
        dice(cita.copy(depositStatus = DepositStatus.REFUNDED, status = ReservationStatus.CANCELLED), "El banco le regresó este pago al cliente.")
    }

    /** Otra persona pudo contestar un segundo antes: la palomita dice cómo quedó, no qué se pidió. */
    @Test fun `P1 la palomita dice como quedo su dinero`() {
        fun termina(accion: ReservationAction, r: Reservation, dice: String) {
            estado.update { it.copy(reservation = r, justCompletedAction = accion) }
            rule.waitForIdle()
            rule.onAllNodesWithText(dice).assertCountEquals(2) // el aviso y el renglón «Estado» de la ficha
        }
        val retenido = cancelada.copy(depositDecision = null, depositStatus = DepositStatus.FORFEITED)
        pintar(cancelada)
        termina(ReservationAction.DEPOSIT_KEEP, retenido, "Retenido")
        termina(ReservationAction.DEPOSIT_REFUND, retenido.copy(depositStatus = DepositStatus.PAID, refundStatus = "PENDING"), "Devolución en proceso")
        termina(ReservationAction.DEPOSIT_REFUND, retenido, "Retenido")
        termina(ReservationAction.DEPOSIT_KEEP, retenido.copy(depositStatus = DepositStatus.PAID, refundStatus = "PENDING"), "Devolución en proceso")
        termina(ReservationAction.DEPOSIT_SETTLED, retenido, "Retenido")
    }

    // MARK: - Volver a abrirla

    @Test fun `P1 en el Calendario salen solo con su interruptor, y al tocarla abre la ficha que pregunta`() {
        val dia = LocalDate.of(2026, 4, 29)
        val zona = ZoneId.of("America/Mexico_City")
        val leido = LecturaDelCalendario(DiasDelCalendario(dia, dia), ZonedDateTime.of(2026, 4, 29, 9, 0, 0, 0, zona))
        val calendario = MutableStateFlow(
            CalendarUiState(
                selectedDate = dia, today = dia, citasDe = leido, clasesDe = leido,
                reservations = listOf(
                    noVino.copy(guestName = "Beto No Vino"),
                    cancelada.copy(id = "r2", guestName = "Caro Cancelada", startsAt = "2026-04-29T19:00:00.000Z", endsAt = "2026-04-29T20:00:00.000Z"),
                ),
            ),
        )
        val delCalendario = mockk<CalendarViewModel>(relaxed = true) {
            every { state } returns calendario
            every { isOnline } returns enLinea
            every { venueZoneId } returns zona
            every { rescheduleSubmitting } returns MutableStateFlow(false)
            every { rescheduleOverCapacityConfirmation } returns MutableStateFlow(null)
        }
        var abierta by mutableStateOf<String?>(null)
        rule.setContent {
            AvoqadoTheme {
                if (abierta == null) CalendarTabHost(onOpenReservation = { abierta = it }, viewModel = delCalendario)
                else ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
            }
        }
        rule.waitForIdle()
        noSale("Beto No Vino")
        noSale("Caro Cancelada")

        calendario.update { it.copy(visibleStatuses = it.visibleStatuses + NO_SHOW, showCancelled = true) }
        rule.waitForIdle()
        sale("Caro Cancelada")
        estado.update { it.copy(reservation = noVino) }
        rule.onNodeWithText("Beto No Vino").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("r1", abierta)
        sale(queHacemos)
    }
}
