package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationRepository.ActionPayload
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.KEEP
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.REFUND
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito.SETTLED
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.NO_VINO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODAVIA_NO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODO
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D4 · «¿Qué hacemos con sus $300.00?»: qué se manda y qué se dice con cada respuesta. Con el repositorio de verdad. */
class DecidirElDepositoTest {
    @get:Rule val mainRule = MainDispatcherRule()

    private val api = mockk<ReservationApi>()
    private val dao = mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }
    private var conRed = true
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { isOnline() } answers { conRed }
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "v" }

    private val opciones = listOf("REFUND", "KEEP", "NOT_CHARGED", "CHARGED_REMAINDER", "CHARGED_ALL")
    private val viva = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "2026-04-29T16:00:00.000Z",
        depositAmount = "300", depositStatus = DepositStatus.PAID,
        depositDecision = DecisionDelDeposito("300", listOf("NOT_CHARGED", "NO_SHOW"), "ASK", listOf("REFUND", "KEEP"), listOf("REFUND", "KEEP")),
    )
    private val noVino = viva.copy(status = ReservationStatus.NO_SHOW, depositDecision = DecisionDelDeposito("300", opciones))
    private val cancelada = viva.copy(status = ReservationStatus.CANCELLED, depositDecision = DecisionDelDeposito("300", listOf("REFUND", "KEEP", "SETTLED")))

    /** Como contesta el SERVIDOR una escritura: la reserva, sin `depositDecision` (sólo la trae la lectura de la ficha). */
    private fun Reservation.contestada() = copy(updatedAt = "2026-04-29T16:01:00.000Z", depositDecision = null)
    private val retenido = noVino.contestada().copy(depositStatus = DepositStatus.FORFEITED)
    private val enProceso = noVino.contestada().copy(refundStatus = "PENDING")

    private val todo = ReservationsCapability(true, true, true, true)
    private fun abrir(r: Reservation, c: ReservationsCapability = todo): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        return ReservationDetailViewModel(
            ReservationRepository(api, dao, red), { c }, almacen, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            SavedStateHandle(mapOf("reservationId" to "r1")), red, mockk(), mockk(),
            mockk(relaxed = true),
        )
    }

    private fun ReservationDetailViewModel.salioBien(accion: ReservationAction) {
        assertNull(state.value.error)
        assertEquals(accion, state.value.justCompletedAction)
        assertNull(state.value.pendingAction)
    }

    private fun ReservationDetailViewModel.dice(texto: String) {
        assertEquals(texto, state.value.error)
        assertNull("nunca una palomita", state.value.justCompletedAction)
        assertNull(state.value.pendingAction)
    }

    /** «No se presentó» de quien no puede cancelar: sin decidir su dinero, pero con la hora que vio. */
    private val sinDecidir = ActionPayload.NoSePresento(null, contestaElAnticipo = false, viva.startsAt)

    private val SIN_GUARDAR = "No se guardó qué hacer con su dinero. Revisa cómo quedó."

    // MARK: - A dónde va cada una

    /** La otra ruta le cancelaría su cuenta a quien marcaron «Sí llegó» en ese rato; `no-show` contesta error. */
    @Test fun `P1 en No se presento devolver va por no-show y quedarselos por keep`() {
        coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(enProceso)
        coEvery { api.depositKeep("r1", any()) } returns Result.success(retenido)

        abrir(noVino).apply { decidirDeposito(REFUND) }.salioBien(ReservationAction.DEPOSIT_REFUND)
        coVerify(exactly = 1) { api.noShow("r1", any(), false, "REFUND") }
        abrir(noVino).apply { decidirDeposito(KEEP) }.salioBien(ReservationAction.DEPOSIT_KEEP)
        coVerify(exactly = 1) { api.depositKeep("r1", any()) }
        coVerify(exactly = 0) { api.depositRefund(any(), any(), any()) }
    }

    /** `answersDepositQuestion` es «Le cobramos todo», y a ése no se le avisa que se le devuelve. */
    @Test fun `P1 en una Cancelada devolver va por refund con el cuerpo vacio, y Si vino por settled`() {
        val yaDescontado = cancelada.contestada().copy(depositSettledAt = "2026-04-29T16:01:00.000Z")
        coEvery { api.depositRefund("r1", any(), any()) } returns Result.success(cancelada.contestada().copy(refundStatus = "PENDING"))
        coEvery { api.depositSettled("r1", any()) } returns Result.success(yaDescontado)

        abrir(cancelada).apply { decidirDeposito(REFUND) }.salioBien(ReservationAction.DEPOSIT_REFUND)
        coVerify(exactly = 1) { api.depositRefund("r1", any(), false) }
        abrir(cancelada).apply { decidirDeposito(SETTLED) }.salioBien(ReservationAction.DEPOSIT_SETTLED)
        coVerify(exactly = 1) { api.depositSettled("r1", any()) }
        coVerify(exactly = 0) { api.noShow(any(), any(), any(), any()) }
    }

    @Test fun `Le cobramos todo sigue diciendo que contesta la caja`() {
        val vm = abrir(viva.copy(status = ReservationStatus.CHECKED_IN, depositDecision = DecisionDelDeposito("300", listOf("CHARGED_ALL"))))
        coEvery { api.depositRefund("r1", any(), any()) } returns Result.success(viva.contestada().copy(refundStatus = "PENDING"))
        vm.contestarAnticipo(TODO)
        vm.salioBien(ReservationAction.DEPOSIT_REFUND)
        coVerify(exactly = 1) { api.depositRefund("r1", any(), true) }
    }

    @Test fun `P1 lo que no se ofrece o no puede esa persona no sale`() {
        abrir(viva).decidirDeposito(REFUND) // viva: ahí se decide al cancelar o al marcar que no vino
        abrir(noVino).decidirDeposito(SETTLED)
        abrir(noVino, todo.copy(canCancel = false)).decidirDeposito(KEEP)
        abrir(noVino, todo.copy(canUpdate = false)).decidirDeposito(KEEP)
        abrir(cancelada, todo.copy(canUpdate = false)).decidirDeposito(SETTLED)
        coVerify(exactly = 0) {
            api.noShow(any(), any(), any(), any()); api.depositKeep(any(), any())
            api.depositRefund(any(), any(), any()); api.depositSettled(any(), any())
        }
    }

    @Test fun `P1 doble toque - una sola peticion, y mientras va no sale otra respuesta`() {
        val respuesta = CompletableDeferred<Result<Reservation>>()
        coEvery { api.depositKeep("r1", any()) } coAnswers { respuesta.await() }
        val vm = abrir(noVino)
        vm.decidirDeposito(KEEP)
        vm.decidirDeposito(KEEP)
        vm.decidirDeposito(REFUND)
        vm.contestarAnticipo(SOLO_LO_QUE_FALTABA)
        assertEquals(ReservationAction.DEPOSIT_KEEP, vm.state.value.pendingAction)
        respuesta.complete(Result.success(retenido))
        vm.salioBien(ReservationAction.DEPOSIT_KEEP)
        coVerify(exactly = 1) { api.depositKeep("r1", any()) }
        coVerify(exactly = 0) { api.noShow(any(), any(), any(), any()); api.depositSettled(any(), any()) }

        val otra = CompletableDeferred<Result<Reservation>>()
        coEvery { api.noShow("r1", any(), any(), any()) } coAnswers { otra.await() }
        coEvery { api.cancel("r1", any(), any()) } coAnswers { otra.await() }
        abrir(viva).apply { repeat(2) { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false)) } }
        abrir(viva).apply { repeat(2) { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "KEEP")) } }
        coVerify(exactly = 1) { api.noShow(any(), any(), any(), any()); api.cancel(any(), any(), any()) }
    }

    // MARK: - Al cancelar y al marcar «No se presentó»

    @Test fun `P1 cancelar y marcar No se presento mandan la respuesta, y sin ella lo de hoy`() {
        coEvery { api.cancel("r1", any(), any()) } returns Result.success(null)
        coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(retenido)

        abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel("Ya no puede", "KEEP")) }.salioBien(ReservationAction.CANCEL)
        coVerify(exactly = 1) { api.cancel("r1", CancelReservationRequest("Ya no puede", "KEEP"), any()) }
        abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null)) }.salioBien(ReservationAction.CANCEL)
        coVerify(exactly = 1) { api.cancel("r1", CancelReservationRequest(null, null), any()) }

        abrir(viva).apply { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", contestaElAnticipo = false)) }.salioBien(ReservationAction.NO_SHOW)
        coVerify(exactly = 1) { api.noShow("r1", any(), false, "KEEP") }
        abrir(viva).apply { contestarAnticipo(NO_VINO, KEEP) }.salioBien(ReservationAction.NO_SHOW)
        coVerify(exactly = 1) { api.noShow("r1", any(), true, "KEEP") }
        abrir(viva).contestarAnticipo(NO_VINO)
        coVerify(exactly = 1) { api.noShow("r1", any(), true, null) }
        abrir(viva).runAction(ReservationAction.NO_SHOW)
        coVerify(exactly = 1) { api.noShow("r1", any(), false, null) }
    }

    /** Quien no puede cancelar recibe un 200 y su respuesta se ignora: nunca una palomita. */
    @Test fun `P1 un 200 que no guardo el dinero se dice, empezando con lo que si quedo`() {
        val sinTocar = noVino.contestada()
        coEvery { api.noShow("r1", any(), any(), any(), any()) } returns Result.success(sinTocar)
        coEvery { api.depositKeep("r1", any()) } returns Result.success(sinTocar)
        coEvery { api.cancel("r1", any(), any()) } returns Result.success(cancelada.contestada())

        abrir(noVino).apply { decidirDeposito(REFUND) }.dice(SIN_GUARDAR)
        abrir(noVino).apply { decidirDeposito(KEEP) }.dice(SIN_GUARDAR)
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false)) }.dice("Marcada como «No se presentó». $SIN_GUARDAR")
        abrir(viva).apply { contestarAnticipo(NO_VINO, REFUND) }.dice("Marcada como «No se presentó». $SIN_GUARDAR")
        val vm = abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "REFUND")) }
        vm.dice("Reserva cancelada. $SIN_GUARDAR")
        assertEquals("cancelada sí quedó", ReservationStatus.CANCELLED, vm.state.value.reservation?.status)

        // Sin haber contestado nada, que quede sin decidir es lo de hoy.
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW, sinDecidir) }.salioBien(ReservationAction.NO_SHOW)
        abrir(viva).apply { contestarAnticipo(NO_VINO, null, viva.startsAt) }.salioBien(ReservationAction.NO_SHOW)
        abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null)) }.salioBien(ReservationAction.CANCEL)
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW) }.salioBien(ReservationAction.NO_SHOW)
    }

    @Test fun `P1 el banco rechazo la devolucion - se dice, empezando con lo que si quedo`() {
        val rechazada = noVino.contestada().copy(refundStatus = "FAILED")
        coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(rechazada)
        coEvery { api.cancel("r1", any(), any()) } returns Result.success(rechazada.copy(status = ReservationStatus.CANCELLED))

        abrir(noVino).apply { decidirDeposito(REFUND) }.dice(DEVOLUCION_RECHAZADA)
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("REFUND", false)) }
            .dice("Marcada como «No se presentó». $DEVOLUCION_RECHAZADA")
        abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "REFUND")) }.dice("Reserva cancelada. $DEVOLUCION_RECHAZADA")
    }

    /** Otra persona contestó un segundo antes, y lo contrario: sin decirlo, le prometerían al cliente una devolución que no va. */
    @Test fun `P1 se cancelo o se marco, pero su dinero quedo al reves de lo elegido`() {
        fun contesta(quedo: Reservation) {
            coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(quedo)
            coEvery { api.cancel("r1", any(), any()) } returns Result.success(quedo.copy(status = ReservationStatus.CANCELLED))
        }
        fun lasTres(deposit: DestinoDelDeposito, dicen: String) {
            abrir(viva).apply { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento(deposit.name, false)) }.dice("Marcada como «No se presentó». $dicen")
            abrir(viva).apply { contestarAnticipo(NO_VINO, deposit) }.dice("Marcada como «No se presentó». $dicen")
            val vm = abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, deposit.name)) }
            vm.dice("Reserva cancelada. $dicen")
            assertEquals("cancelada sí quedó", ReservationStatus.CANCELLED, vm.state.value.reservation?.status)
        }
        contesta(retenido)
        lasTres(REFUND, "Ya habían contestado: el negocio se los queda.")
        contesta(enProceso)
        lasTres(KEEP, "Ya habían contestado: se le devuelven.")
        contesta(noVino.contestada().copy(depositStatus = DepositStatus.DISPUTED))
        lasTres(REFUND, "El cliente reclamó este pago a su banco y el banco ya retiró el dinero.")
        contesta(enProceso)

        // Como se eligió, o sin haber elegido nada: la palomita de siempre.
        abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "REFUND")) }.salioBien(ReservationAction.CANCEL)
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW) }.salioBien(ReservationAction.NO_SHOW)
    }

    /** Se compara lo que se mandó con cómo quedó, no por pares: cualquiera de las tres pudo ganar. */
    @Test fun `P1 quedo otra cosa que la elegida - dice cual, tambien si ya se los descontaron`() {
        val SE_LOS_QUEDA = "Ya habían contestado: el negocio se los queda."
        val SE_LE_DEVUELVEN = "Ya habían contestado: se le devuelven."
        val SE_LOS_DESCONTARON = "Ya habían contestado: ya se los descontaron en la caja."
        val descontado = noVino.contestada().copy(depositSettledAt = "2026-04-29T16:01:00.000Z")
        fun cancelar(mando: DestinoDelDeposito, quedo: Reservation): ReservationDetailViewModel {
            coEvery { api.cancel("r1", any(), any()) } returns Result.success(quedo.copy(status = ReservationStatus.CANCELLED))
            return abrir(viva).apply { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, mando.name)) }
        }
        cancelar(REFUND, descontado).dice("Reserva cancelada. $SE_LOS_DESCONTARON")
        cancelar(KEEP, descontado).dice("Reserva cancelada. $SE_LOS_DESCONTARON")
        cancelar(SETTLED, retenido).dice("Reserva cancelada. $SE_LOS_QUEDA")
        cancelar(SETTLED, enProceso).dice("Reserva cancelada. $SE_LE_DEVUELVEN")
        cancelar(SETTLED, descontado).salioBien(ReservationAction.CANCEL)
        cancelar(SETTLED, enProceso.copy(refundStatus = "FAILED")).dice("Reserva cancelada. $DEVOLUCION_RECHAZADA")
        // «Le cobramos todo» anota las dos cosas: lo que vale es la devolución.
        cancelar(REFUND, descontado.copy(refundStatus = "PENDING")).salioBien(ReservationAction.CANCEL)

        coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(descontado)
        abrir(viva).apply { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false)) }.dice("Marcada como «No se presentó». $SE_LOS_DESCONTARON")
        abrir(viva).apply { contestarAnticipo(NO_VINO, REFUND) }.dice("Marcada como «No se presentó». $SE_LOS_DESCONTARON")

        // Desde la pregunta de la ficha no se canceló ni se marcó nada: sólo cómo quedó su dinero.
        coEvery { api.noShow("r1", any(), any(), any()) } returns Result.success(retenido)
        abrir(noVino).apply { decidirDeposito(REFUND) }.dice(SE_LOS_QUEDA)
        coEvery { api.depositSettled("r1", any()) } returns Result.success(retenido.copy(status = ReservationStatus.CANCELLED))
        abrir(cancelada).apply { decidirDeposito(SETTLED) }.dice(SE_LOS_QUEDA)
    }

    // MARK: - «Sí vino» y luego «Todavía no le cobramos»

    @Test fun `P1 la llegada quedo sin cuenta - siguen las de la caja y ya no se ofrece devolverle`() {
        val vm = abrir(noVino)
        val llego = noVino.contestada().copy(status = ReservationStatus.CHECKED_IN, outcome = "applied", orderError = "ORDER_CREATION_FAILED")
        coEvery { api.checkIn("r1", any(), true) } returns Result.success(llego)
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))

        vm.contestarAnticipo(TODAVIA_NO)

        vm.dice("Su llegada quedó marcada, pero no se abrió su cuenta. Vuelve a tocar «Todavía no le cobramos»")
        val s = vm.state.value
        assertEquals(ReservationStatus.CHECKED_IN, s.reservation?.status)
        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO), s.respuestasDelAnticipo)
        assertEquals(emptyList<DestinoDelDeposito>(), destinosPosibles(s.reservation!!, s.capability))
    }

    // MARK: - Sin respuesta, sin red y rechazos

    private val perdida = Result.failure<Reservation>(SocketTimeoutException("timeout"))

    /** Con la llave de antes, el SERVIDOR repetiría lo que contestó entonces, y su dinero pudo cambiar en ese rato. */
    @Test fun `P1 respuesta perdida - no se afirma nada, y el segundo toque lleva otra llave si contesta por su dinero`() {
        val llaves = mutableListOf<String?>()
        coEvery { api.noShow("r1", captureNullable(llaves), any(), any(), any()) } returns perdida
        coEvery { api.depositKeep("r1", captureNullable(llaves)) } returns perdida
        coEvery { api.depositRefund("r1", captureNullable(llaves), any()) } returns perdida
        coEvery { api.depositSettled("r1", captureNullable(llaves)) } returns perdida
        coEvery { api.cancel("r1", any(), captureNullable(llaves)) } returns perdida
        coEvery { api.releer("r1") } returns perdida
        fun dosToques(r: Reservation, toque: ReservationDetailViewModel.() -> Unit): Int {
            llaves.clear()
            val vm = abrir(r)
            repeat(2) {
                vm.apply(toque).dice("Sin conexión: no sabemos si se guardó. Revisa cómo quedó.")
                assertTrue("en gris, no en rojo", vm.state.value.errorSinRed)
                assertEquals("nada se reenvía solo", it + 1, llaves.size)
            }
            return llaves.filterNotNull().distinct().size
        }
        val yaLlego = viva.copy(status = ReservationStatus.CHECKED_IN, depositDecision = DecisionDelDeposito("300", listOf("CHARGED_REMAINDER", "CHARGED_ALL")))
        assertEquals("devolverle a quien no vino", 2, dosToques(noVino) { decidirDeposito(REFUND) })
        assertEquals("quedárselos", 2, dosToques(noVino) { decidirDeposito(KEEP) })
        assertEquals("devolver la cancelada", 2, dosToques(cancelada) { decidirDeposito(REFUND) })
        assertEquals("Le cobramos todo", 2, dosToques(yaLlego) { contestarAnticipo(TODO) })
        assertEquals("No se presentó", 2, dosToques(viva) { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false)) })
        assertEquals("No vino", 2, dosToques(viva) { contestarAnticipo(NO_VINO, KEEP) })
        assertEquals("cancelar", 2, dosToques(viva) { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "KEEP")) })
        assertEquals("ya se los descontamos", 2, dosToques(cancelada) { decidirDeposito(SETTLED) })
        assertEquals("Le cobramos sólo lo que faltaba", 2, dosToques(yaLlego) { contestarAnticipo(SOLO_LO_QUE_FALTABA) })
        assertEquals("No vino, sin permiso de decidir", 2, dosToques(viva) { contestarAnticipo(NO_VINO, null, viva.startsAt) })
        assertEquals("No se presentó, sin permiso de decidir", 2, dosToques(viva) { runAction(ReservationAction.NO_SHOW, sinDecidir) })

        // Lo que no habla de su dinero, la misma: el SERVIDOR lo aplica una sola vez.
        assertEquals("cancelar sin nada pagado", 1, dosToques(viva) { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null)) })
        assertEquals("No se presentó sin nada pagado", 1, dosToques(viva) { runAction(ReservationAction.NO_SHOW) })
    }

    /** Como está hoy: pudo ganar la contraria, o el dueño ya se lo devolvió. */
    @Test fun `P1 segundo toque tras una respuesta perdida - dice lo que contesto el SERVIDOR, sin releer`() {
        coEvery { api.releer("r1") } returns perdida
        val YA_SE_DEVUELVE = "Ya se pidió devolver este depósito. Su estado está en la ficha de la cita."
        val yaSeDevuelve = Result.failure<Reservation>(ReservationApiException(409, YA_SE_DEVUELVE, code = "DEPOSIT_ALREADY_REFUNDED"))
        fun alSegundo(r: Reservation, quedo: Reservation, toque: ReservationDetailViewModel.() -> Unit): ReservationDetailViewModel {
            coEvery { api.noShow("r1", any(), any(), any(), any()) } returnsMany listOf(perdida, Result.success(quedo))
            coEvery { api.depositKeep("r1", any()) } returnsMany listOf(perdida, if (quedo.refundStatus == null) Result.success(quedo) else yaSeDevuelve)
            coEvery { api.cancel("r1", any(), any()) } returnsMany listOf(perdida, Result.success(quedo.copy(status = ReservationStatus.CANCELLED)))
            return abrir(r).apply(toque).apply(toque)
        }
        fun lasTres(cual: DestinoDelDeposito, quedo: Reservation, dicen: String, enLaFicha: String = dicen) {
            alSegundo(noVino, quedo) { decidirDeposito(cual) }.dice(enLaFicha)
            alSegundo(viva, quedo) { runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento(cual.name, false)) }
                .dice("Marcada como «No se presentó». $dicen")
            alSegundo(viva, quedo) { runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, cual.name)) }.dice("Reserva cancelada. $dicen")
        }
        lasTres(REFUND, retenido, "Ya habían contestado: el negocio se los queda.")
        val yaDevuelto = noVino.contestada().copy(depositStatus = DepositStatus.REFUNDED, refundStatus = "SUCCEEDED")
        lasTres(KEEP, yaDevuelto, "Ya habían contestado: se le devuelven.", enLaFicha = YA_SE_DEVUELVE)

        // La misma, ya guardada desde el primer toque.
        val vm = alSegundo(noVino, retenido) { decidirDeposito(KEEP) }
        vm.salioBien(ReservationAction.DEPOSIT_KEEP)
        assertEquals("Retenido", successCopy(ReservationAction.DEPOSIT_KEEP, vm.state.value.reservation))
        coVerify(exactly = 7) { api.releer("r1") } // la de cada respuesta perdida
    }

    @Test fun `P1 la reagendaron antes de confirmar - dice el mensaje del SERVIDOR, no se repite y relee la ficha`() {
        val cambio = "Esta cita cambió de horario. Revísala antes de decidir."
        val no = Result.failure<Reservation>(ReservationApiException(409, cambio, code = "APPOINTMENT_TIME_CHANGED"))
        val lasDoce = "2026-04-29T18:00:00.000Z"
        val mandadas = mutableListOf<String?>()
        coEvery { api.noShow("r1", any(), any(), any(), captureNullable(mandadas)) } returns no
        coEvery { api.cancel("r1", any(), any()) } answers { mandadas += secondArg<CancelReservationRequest>().expectedStartsAt; no }
        val acciones = listOf<(ReservationDetailViewModel) -> Unit>(
            { it.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, viva.startsAt)) },
            { it.contestarAnticipo(NO_VINO, KEEP, viva.startsAt) },
            // Quien no puede decidir su dinero tampoco marca una cita que ya movieron.
            { it.runAction(ReservationAction.NO_SHOW, sinDecidir) },
            { it.contestarAnticipo(NO_VINO, null, viva.startsAt) },
            { it.runAction(ReservationAction.CANCEL, ActionPayload.Cancel(null, "KEEP", viva.startsAt)) },
        )
        acciones.forEachIndexed { i, accion ->
            val vm = abrir(viva)
            coEvery { api.releer("r1") } returns Result.success(viva.copy(startsAt = lasDoce, updatedAt = "2026-04-29T16:05:00.000Z"))
            accion(vm)
            vm.dice(cambio)
            assertFalse("en rojo, como los demás rechazos", vm.state.value.errorSinRed)
            assertEquals(lasDoce, vm.state.value.reservation?.startsAt)
            assertEquals(List(i + 1) { viva.startsAt }, mandadas)
        }
    }

    @Test fun `sin red no sale nada y dice para que hace falta, con la palabra de su dinero`() {
        val vm = abrir(cancelada)
        val conAnticipo = abrir(cancelada.copy(depositRequestedAt = "2026-04-28T09:00:00.000Z"))
        conRed = false
        fun para(que: String) = "Sin conexión: para $que necesitas internet. Inténtalo cuando regrese."
        vm.apply { decidirDeposito(KEEP) }.dice(para("decir qué hacer con su dinero"))
        vm.apply { decidirDeposito(REFUND) }.dice(para("devolver el depósito"))
        vm.apply { decidirDeposito(SETTLED) }.dice(para("contestar qué pasó con el depósito"))
        conAnticipo.apply { decidirDeposito(REFUND) }.dice(para("devolver el anticipo"))
        assertTrue(vm.state.value.errorSinRed)
        coVerify(exactly = 0) { api.depositKeep(any(), any()); api.depositRefund(any(), any(), any()); api.depositSettled(any(), any()) }
    }

    @Test fun `un rechazo dice el texto del SERVIDOR y relee la ficha`() {
        val vm = abrir(noVino)
        coEvery { api.depositKeep("r1", any()) } returns
            Result.failure(ReservationApiException(409, "Ya contestaron qué se hace con este depósito.", code = "DEPOSIT_ALREADY_ANSWERED"))
        coEvery { api.get("r1", any(), any()) } returns Result.success(enProceso)
        vm.decidirDeposito(KEEP)
        vm.dice("Ya contestaron qué se hace con este depósito.")
        assertFalse(vm.state.value.errorSinRed)
        assertEquals("PENDING", vm.state.value.reservation?.refundStatus)
    }

    /** La otra pregunta puede cambiar en otro aparato: se repasa mientras siga sin contestar. */
    @Test fun `la ficha se sigue poniendo al dia mientras falte decidir`() {
        assertTrue(ReservationDetailUiState(reservation = noVino).esperaDelAnticipo)
        assertTrue(ReservationDetailUiState(reservation = cancelada).esperaDelAnticipo)
        assertFalse(ReservationDetailUiState(reservation = retenido).esperaDelAnticipo)
        assertFalse(ReservationDetailUiState(reservation = viva.copy(depositDecision = DecisionDelDeposito("300", onCancel = "REFUND"))).esperaDelAnticipo)
    }

    /** Lo que contesta una escritura no trae la pregunta: si la red se cae antes de releerla, tiene que volver sola. */
    @Test fun `P1 recien cancelada o marcada con su dinero sin decidir tambien se pone al dia`() {
        for (r in listOf(noVino.contestada(), cancelada.contestada())) {
            assertTrue(ReservationDetailUiState(reservation = r).esperaDelAnticipo)
            assertFalse("ya se descontó", ReservationDetailUiState(reservation = r.copy(depositSettledAt = "2026-04-29T16:01:00.000Z")).esperaDelAnticipo)
            assertFalse("se devolvió", ReservationDetailUiState(reservation = r.copy(refundStatus = "SUCCEEDED")).esperaDelAnticipo)
            assertFalse("no pagó", ReservationDetailUiState(reservation = r.copy(depositStatus = null)).esperaDelAnticipo)
        }
        assertFalse("viva", ReservationDetailUiState(reservation = viva.contestada()).esperaDelAnticipo)
    }
}
