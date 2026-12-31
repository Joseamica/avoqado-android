package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.CuentaSinAnticipo
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.NoShowCorrection
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.NO_VINO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODAVIA_NO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODO
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D1 · «¿Qué pasó en la caja?»: qué se manda y qué se dice con cada respuesta del SERVIDOR. Con el repositorio de verdad. */
class ContestarElAnticipoTest {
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
    private val impresora = mockk<ComandaPrinter>(relaxed = true)
    private val estaciones = mockk<PrintConfigRepository>(relaxed = true) {
        coEvery { savedConfig(any()) } returns
            PrintConfig(stations = listOf(StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)), defaultStationId = "st1")
    }

    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "2026-04-29T16:00:00.000Z",
        productId = "p1", product = ProductLite(id = "p1", name = "Corte"),
        depositAmount = "300", depositStatus = DepositStatus.PAID, depositRequestedAt = "2026-04-28T09:00:00.000Z",
        depositQuestion = PreguntaDelAnticipo("300"),
    )
    /** Como contesta el SERVIDOR una transición: la reserva, sin la pregunta (sólo la trae la lectura de la ficha). */
    private val llego = cita.copy(
        status = ReservationStatus.CHECKED_IN, updatedAt = "2026-04-29T16:01:00.000Z", depositQuestion = null, outcome = "applied",
    )
    private val debe = CuentaSinCobrar("o1", "RES-77", 50000)

    private fun abrir(r: Reservation = cita, c: ReservationsCapability = ReservationsCapability(true, true, true, true)): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        return ReservationDetailViewModel(
            ReservationRepository(api, dao, red), { c }, almacen, estaciones, impresora, mockk(relaxed = true),
            SavedStateHandle(mapOf("reservationId" to "r1")), red, mockk(), mockk(),
            mockk(relaxed = true),
        )
    }

    private fun comandas(cuantas: Int) = coVerify(exactly = cuantas) { impresora.printComandas(any(), any(), any(), any(), any()) }

    @Test fun `Todavia no - marca la llegada, imprime su comanda una vez y relee cuanto falta cobrar`() {
        val vm = abrir()
        coEvery { api.checkIn("r1", any(), true) } returns Result.success(llego)
        coEvery { api.get("r1", any(), any()) } returns Result.success(llego.copy(unpaidOrder = debe, outcome = null))

        vm.contestarAnticipo(TODAVIA_NO)

        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        assertEquals("Falta cobrar \$500.00 de su cuenta RES-77.", faltaCobrar(vm.state.value.cuentaSinCobrar!!))
        assertNull(vm.state.value.reservation?.depositQuestion)
        comandas(1)
    }

    @Test fun `cada respuesta va a su ruta y solo la pregunta dice que contesta el anticipo`() {
        val vm = abrir()
        coEvery { api.checkIn("r1", any(), any()) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { api.noShow("r1", any(), any()) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { api.depositSettled("r1", any()) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { api.depositRefund("r1", any()) } returns Result.failure(ReservationApiException(400, "no"))

        for (cual in RespuestaDelAnticipo.entries) vm.contestarAnticipo(cual)
        vm.runAction(ReservationAction.CHECK_IN)
        vm.runAction(ReservationAction.NO_SHOW)

        coVerify(exactly = 1) {
            api.checkIn("r1", any(), true); api.depositSettled("r1", any()); api.depositRefund("r1", any()); api.noShow("r1", any(), true)
            api.checkIn("r1", any(), false); api.noShow("r1", any(), false)
        }
    }

    @Test fun `lo que no se puede contestar no sale, y las acciones del anticipo no se corren desde la barra`() {
        val vm = abrir(cita.copy(status = ReservationStatus.CHECKED_IN), ReservationsCapability(true, true, canUpdate = true, canCancel = false))
        vm.contestarAnticipo(NO_VINO)
        vm.contestarAnticipo(TODO)
        vm.runAction(ReservationAction.DEPOSIT_SETTLED)
        vm.runAction(ReservationAction.DEPOSIT_REFUND, ReservationRepository.ActionPayload.ContestaElAnticipo)

        assertNull(vm.state.value.pendingAction)
        coVerify(atLeast = 1) { api.get("r1", any(), any()) }
        confirmVerified(api)
    }

    @Test fun `P1 doble toque - una sola peticion, y mientras va ni la barra ni otra respuesta salen`() {
        val vm = abrir()
        val respuesta = CompletableDeferred<Result<Reservation>>()
        coEvery { api.depositSettled("r1", any()) } coAnswers { respuesta.await() }

        vm.contestarAnticipo(SOLO_LO_QUE_FALTABA)
        assertEquals(SOLO_LO_QUE_FALTABA, vm.state.value.contestando)
        vm.contestarAnticipo(SOLO_LO_QUE_FALTABA)
        vm.contestarAnticipo(TODO)
        vm.runAction(ReservationAction.CHECK_IN)
        vm.runAction(ReservationAction.CANCEL)
        respuesta.complete(Result.success(llego.copy(depositSettledAt = "2026-04-29T16:01:00.000Z")))

        assertNull(vm.state.value.contestando)
        assertEquals(ReservationAction.DEPOSIT_SETTLED, vm.state.value.justCompletedAction)
        coVerify(exactly = 1) { api.depositSettled("r1", any()) }
        coVerify(exactly = 0) { api.depositRefund(any(), any()); api.checkIn(any(), any(), any()); api.cancel(any(), any(), any()) }
        comandas(0)
    }

    @Test fun `P1 con una respuesta en camino Si llego no empieza`() {
        val vm = abrir(cita.copy(status = ReservationStatus.NO_SHOW))
        coEvery { api.depositRefund("r1", any()) } coAnswers { CompletableDeferred<Result<Reservation>>().await() }
        vm.contestarAnticipo(TODO)
        vm.undoNoShow()
        coVerify(exactly = 0) { api.previewUndoNoShow(any(), any()) }
    }

    @Test fun `P1 la llegada quedo sin cuenta - lo dice, la pregunta sigue, y el siguiente toque la abre sin otra comanda`() {
        val vm = abrir()
        coEvery { api.checkIn("r1", any(), true) } returns Result.success(llego.copy(orderError = "ORDER_CREATION_FAILED"))
        // La relectura no contesta: la pregunta no puede depender de ella.
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))

        vm.contestarAnticipo(TODAVIA_NO)

        assertEquals(
            "Su llegada quedó marcada, pero no se abrió su cuenta. Vuelve a tocar «Todavía no le cobramos»", vm.state.value.error,
        )
        assertNull("nunca «Llegada registrada»", vm.state.value.justCompletedAction)
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        assertTrue(TODAVIA_NO in vm.state.value.respuestasDelAnticipo)
        comandas(1)

        // Ya estaba marcada (`already`) y otra vez no se abrió: sigue sin ser un éxito.
        coEvery { api.checkIn("r1", any(), true) } returns Result.success(llego.copy(outcome = "already", orderError = "ORDER_CREATION_FAILED"))
        vm.contestarAnticipo(TODAVIA_NO)
        assertTrue(vm.state.value.error!!.startsWith("Su llegada quedó marcada, pero no se abrió su cuenta."))
        assertNull(vm.state.value.justCompletedAction)

        // A la tercera se abrió: `already` habla de la llegada, no de la cuenta.
        coEvery { api.checkIn("r1", any(), true) } returns Result.success(llego.copy(outcome = "already"))
        coEvery { api.get("r1", any(), any()) } returns Result.success(llego.copy(unpaidOrder = debe, outcome = null))
        vm.contestarAnticipo(TODAVIA_NO)
        assertNull(vm.state.value.error)
        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        assertEquals(debe, vm.state.value.cuentaSinCobrar)
        comandas(1)
    }

    @Test fun `P1 el banco rechazo la devolucion - lo dice y nunca como listo, y en proceso si es un exito`() {
        val devuelve = llego.copy(depositSettledAt = "2026-04-29T16:01:00.000Z", outcome = null)
        val vm = abrir()
        coEvery { api.depositRefund("r1", any()) } returns Result.success(devuelve.copy(refundStatus = "FAILED"))
        vm.contestarAnticipo(TODO)
        assertEquals("El banco rechazó la devolución. Avoqado ya lo está revisando: no le digas que ya la tiene", vm.state.value.error)
        assertNull(vm.state.value.justCompletedAction)
        assertEquals("FAILED", vm.state.value.reservation?.refundStatus)

        val otra = abrir()
        coEvery { api.depositRefund("r1", any()) } returns Result.success(devuelve.copy(refundStatus = "PENDING"))
        otra.contestarAnticipo(TODO)
        assertNull(otra.state.value.error)
        assertEquals(ReservationAction.DEPOSIT_REFUND, otra.state.value.justCompletedAction)
    }

    @Test fun `un 409 dice el texto del SERVIDOR y relee la ficha`() {
        for ((codigo, texto) in listOf(
            "DEPOSIT_ALREADY_ANSWERED" to "Ya contestaron qué pasó con este anticipo.",
            "DEPOSIT_NOT_IN_ORDER" to "Su cuenta ya se abrió sin el anticipo.",
        )) {
            val vm = abrir()
            coEvery { api.checkIn("r1", any(), true) } returns Result.failure(ReservationApiException(409, texto, code = codigo))
            coEvery { api.get("r1", any(), any()) } returns Result.success(llego.copy(outcome = null))

            vm.contestarAnticipo(TODAVIA_NO)

            assertEquals(texto, vm.state.value.error)
            assertNull(vm.state.value.justCompletedAction)
            assertEquals("releída", ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
            assertNull(vm.state.value.reservation?.depositQuestion)
            comandas(0)
        }
    }

    @Test fun `P1 sin respuesta no se afirma nada ni se reenvia - no sabemos si se guardo, con la ficha releida`() {
        val vm = abrir()
        coEvery { api.depositRefund("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(llego.copy(refundStatus = "PENDING", outcome = null))

        vm.contestarAnticipo(TODO)

        assertEquals("Sin conexión: no sabemos si se guardó. Revisa cómo quedó.", vm.state.value.error)
        assertTrue("en gris, no en rojo", vm.state.value.errorSinRed)
        assertNull(vm.state.value.justCompletedAction)
        assertEquals("PENDING", vm.state.value.reservation?.refundStatus)
        coVerify(exactly = 1) { api.depositRefund("r1", any()) }
    }

    @Test fun `sin red no sale nada y dice para que hace falta`() {
        val vm = abrir()
        conRed = false
        vm.contestarAnticipo(SOLO_LO_QUE_FALTABA)
        assertEquals(
            "Sin conexión: para contestar qué pasó con el anticipo necesitas internet. Inténtalo cuando regrese.", vm.state.value.error,
        )
        coVerify(exactly = 0) { api.depositSettled(any(), any()) }
        assertNotNull(vm.state.value.reservation?.depositQuestion)
    }

    @Test fun `P1 tras una respuesta dudosa Marcar llegada lleva otra llave, y volver a contestar la misma`() {
        val vm = abrir()
        val deLaPregunta = mutableListOf<String?>()
        val deLaBarra = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(deLaPregunta), true) } returnsMany
            listOf(Result.failure(SocketTimeoutException("timeout")), Result.success(llego))
        coEvery { api.checkIn("r1", captureNullable(deLaBarra), false) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(cita)

        vm.contestarAnticipo(TODAVIA_NO)
        vm.runAction(ReservationAction.CHECK_IN)
        vm.contestarAnticipo(TODAVIA_NO)

        assertEquals(2, deLaPregunta.size)
        // Con otra, el SERVIDOR diría «ya estaba» y su comanda, que nunca salió, no se imprimiría.
        assertEquals("la misma respuesta otra vez", deLaPregunta[0], deLaPregunta[1])
        comandas(1)
        assertNotEquals(deLaPregunta[0], deLaBarra.single())
    }

    /** Se abrió sin descontar lo que ya pagó: cobrarla completa sería cobrárselo dos veces, y la ficha ya dice cómo se arregla. */
    @Test fun `P1 la cuenta sin su anticipo no se ofrece cobrar mientras se pueda deshacer la llegada`() {
        fun sinDescontar(orden: String) = PreguntaDelAnticipo("300", CuentaSinAnticipo(orden, "RES-77"))
        val puede = ReservationsCapability(true, true, true, true)
        val r = llego.copy(unpaidOrder = debe, depositQuestion = sinDescontar(debe.id))
        fun porCobrar(r: Reservation, c: ReservationsCapability = puede) = ReservationDetailUiState(reservation = r, capability = c).cuentaSinCobrar

        assertNull(porCobrar(r))
        assertEquals("ya contestaron", debe, porCobrar(r.copy(depositQuestion = null)))
        assertEquals("es otra cuenta", debe, porCobrar(r.copy(depositQuestion = sinDescontar("o2"))))
        // Quien no puede deshacerla tampoco la cobra: se lo pide a un gerente.
        assertNull("sin permiso de editar", porCobrar(r, puede.copy(canUpdate = false)))
        // Donde ya no se puede deshacer, que nadie se quede sin poder cobrar.
        assertEquals("completada", debe, porCobrar(r.copy(status = ReservationStatus.COMPLETED)))
        assertEquals("con un pase", debe, porCobrar(r.copy(checkInMethod = "PASS")))
        assertEquals("corrigió un «No se presentó»", debe, porCobrar(r.copy(noShowCorrection = NoShowCorrection())))
    }

    /** Pagó y otra caja abrió su cuenta sin descontarlo: aquí todavía sale su pago pendiente y «Cobrar» con todo. */
    @Test fun `P1 con su pago pendiente se relee antes de cobrar su cuenta, y con cualquier otro no`() = runTest {
        val porPagar = llego.copy(depositStatus = DepositStatus.PENDING, unpaidOrder = debe, outcome = null)
        suspend fun sePuede(leida: Result<Reservation>, vm: ReservationDetailViewModel = abrir(porPagar)): Pair<Boolean, ReservationDetailUiState> {
            coEvery { api.releer("r1") } returns leida
            return vm.sePuedeCobrar(debe) to vm.state.value
        }
        val pagada = porPagar.copy(
            updatedAt = "2026-04-29T16:02:00.000Z", depositStatus = DepositStatus.PAID,
            depositQuestion = PreguntaDelAnticipo("300", CuentaSinAnticipo(debe.id, "RES-77")),
        )
        val (seCobra, s) = sePuede(Result.success(pagada))
        assertFalse(seCobra)
        assertEquals("la ficha enseña lo nuevo", pagada, s.reservation)
        assertNull("sin aviso: lo dice la ficha", s.error)
        assertFalse("ya la cobraron", sePuede(Result.success(porPagar.copy(unpaidOrder = null))).first)
        assertFalse("es otra cuenta", sePuede(Result.success(porPagar.copy(unpaidOrder = debe.copy(id = "o2")))).first)
        assertTrue("sigue sin pagar", sePuede(Result.success(porPagar)).first)

        val (sinRed, avisa) = sePuede(Result.failure(java.net.UnknownHostException("x")))
        assertFalse(sinRed)
        assertEquals("Sin conexión: para cobrar esta cuenta necesitas internet", avisa.error)
        assertTrue("en gris, no en rojo", avisa.errorSinRed)
        val (lenta, tarda) = sePuede(Result.failure(SocketTimeoutException("timeout")))
        assertFalse(lenta)
        assertEquals("El servidor tardó demasiado en responder. Inténtalo de nuevo.", tarda.error)
        // Su liga venció, y el pago todavía puede confirmarse.
        assertFalse(sePuede(Result.success(pagada), abrir(porPagar.copy(depositStatus = DepositStatus.EXPIRED))).first)
        coVerify(exactly = 7) { api.releer("r1") }

        for (otro in DepositStatus.entries - DepositStatus.PENDING - DepositStatus.EXPIRED + null) {
            assertTrue("$otro", abrir(porPagar.copy(depositStatus = otro)).sePuedeCobrar(debe))
        }
        coVerify(exactly = 7) { api.releer("r1") }
    }

    /** La lectura cortada llega como una falla cualquiera: al volver a la ficha saldría un aviso de algo que nadie espera. */
    @Test fun `si sale de la ficha mientras se relee, ese toque se olvida sin aviso`() = runTest {
        val vm = abrir(llego.copy(depositStatus = DepositStatus.PENDING, unpaidOrder = debe, outcome = null))
        coEvery { api.releer("r1") } coAnswers { runCatching { awaitCancellation() } }
        val toque = launch(start = CoroutineStart.UNDISPATCHED) { vm.sePuedeCobrar(debe) }
        toque.cancelAndJoin()
        assertNull(vm.state.value.error)
    }

    /** Tocó «Cobrar» y, mientras se relee, «Completar»: el cobro no se abre encima de lo que va en camino. */
    @Test fun `si mientras se relee va otra accion en camino, el cobro no se abre`() = runTest {
        val porPagar = llego.copy(depositStatus = DepositStatus.PENDING, unpaidOrder = debe, outcome = null)
        val vm = abrir(porPagar)
        coEvery { api.complete("r1", any()) } coAnswers { awaitCancellation() }
        coEvery { api.releer("r1") } coAnswers { vm.runAction(ReservationAction.COMPLETE); Result.success(porPagar) }
        assertFalse(vm.sePuedeCobrar(debe))
    }

    /** Deshecha la llegada que quedó sin respuesta, contestar otra vez es otro toque: con la llave vieja el SERVIDOR diría que ésa ya se deshizo. */
    @Test fun `P1 deshacer la llegada tambien olvida la llave de la pregunta`() {
        val vm = abrir()
        val llaves = mutableListOf<String?>()
        coEvery { api.checkIn("r1", captureNullable(llaves), true) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.success(llego)
        vm.contestarAnticipo(TODAVIA_NO)

        val deshecha = cita.copy(updatedAt = "2026-04-29T16:02:00.000Z")
        coEvery { api.undoCheckIn("r1", any(), any()) } returns Result.success(deshecha.copy(outcome = "applied"))
        coEvery { api.get("r1", any(), any()) } returns Result.success(deshecha)
        vm.undoCheckIn(vm.state.value.reservation!!)
        vm.contestarAnticipo(TODAVIA_NO)

        assertEquals(2, llaves.size)
        assertNotEquals(llaves[0], llaves[1])
    }
}
