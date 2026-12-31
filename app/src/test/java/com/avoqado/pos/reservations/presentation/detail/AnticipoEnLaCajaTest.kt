package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.CajaParaElServidor
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApi.EnLaCaja
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ToqueEnLaCaja
import com.avoqado.pos.reservations.data.ToquesEnLaCaja
import com.avoqado.pos.reservations.data.model.AnticipoEnLaCaja
import com.avoqado.pos.reservations.data.model.AnticipoPorPagar
import com.avoqado.pos.reservations.data.model.AnticipoPorPedir
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D24 · la CAJERA recibe el anticipo y lo devuelve: qué se manda, qué se le dice y cuándo se entrega. Con el repositorio de verdad. */
class AnticipoEnLaCajaTest {
    @get:Rule val mainRule = MainDispatcherRule()

    private val api = mockk<ReservationApi>()
    private val dao = mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }
    private var conRed = true
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { isOnline() } answers { conRed }
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v"
        every { venueType } returns "SALON"
    }
    private val caja = mockk<CashDrawerRepository> {
        coEvery { cajaParaElServidor(any()) } returns CajaParaElServidor.Abierta("srv-1")
        coEvery { guardarMovimientoDelServidor(any()) } just runs
    }
    private val todo = ReservationsCapability(true, true, true, true, canCharge = true)

    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s", guestName = "Ana",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "2026-04-28T16:00:00.000Z",
        productId = "p1", product = ProductLite(id = "p1", name = "Corte"),
        depositRequestable = AnticipoPorPedir(offered = true, ok = true, min = "10", max = "350.5"),
        depositCollectable = AnticipoPorPedir(offered = true, ok = true, max = "350.5"),
    )
    private val pedida = cita.copy(
        depositAmount = "300", depositStatus = DepositStatus.PENDING, depositRequestedAt = "2026-04-28T16:01:00.000Z",
        updatedAt = "2026-04-28T16:01:00.000Z", depositPayable = AnticipoPorPagar(ok = true),
    )
    private val dejada = pedida.copy(
        depositStatus = DepositStatus.PAID, depositPaidWith = "CASH", updatedAt = "2026-04-28T16:02:00.000Z", depositPayable = null,
        depositRequestable = null, depositCollectable = null, depositAtRegister = AnticipoEnLaCaja("CASH", "Lupita Gómez", "2026-04-28T16:02:00.000Z", canPayBack = true),
    )
    private val devuelta = dejada.copy(
        depositStatus = DepositStatus.REFUNDED, refundStatus = "SUCCEEDED", updatedAt = "2026-04-28T16:03:00.000Z",
        depositAtRegister = dejada.depositAtRegister!!.copy(canPayBack = false, returnedBy = "Lupita Gómez", returnedAt = "2026-04-28T16:03:00.000Z"),
    )
    private val movimiento = buildJsonObject { put("id", "e1"); put("sessionId", "srv-1") }

    /** Lo que quedó escrito en el aparato, y si acepta escribir. */
    private var disco: String? = null
    private var discoAcepta = true
    private fun alPrender() = ToquesEnLaCaja(disco) { discoAcepta.also { ok -> if (ok) disco = it } }
    private var toques = alPrender()
    private val entregale get() = toques.todos.value.singleOrNull { it.porEntregar }?.queSeLeEntrega

    /** La ficha con la ventana ya abierta. */
    private fun abrir(r: Reservation = cita, c: ReservationsCapability = todo, conVentana: Boolean = true): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        return ReservationDetailViewModel(
            ReservationRepository(api, dao, red, toques), { c }, almacen, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            SavedStateHandle(mapOf("reservationId" to "r1")), red, mockk(), caja,
            mockk(relaxed = true),
        ).also { if (conVentana) it.alAbrirSuVentana() }
    }

    private fun yaQuedo(r: Reservation): Result<Reservation> {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        return Result.success(r.copy(movimientoDeCaja = movimiento))
    }

    @Test fun `al abrir la ventana se releen la cita y la caja`() {
        val vm = abrir(conVentana = false)
        clearMocks(api, caja, answers = false, childMocks = false)
        vm.alAbrirSuVentana()
        coVerify(atLeast = 1) { api.get("r1", any(), any()) }
        coVerify(exactly = 1) { caja.cajaParaElServidor(preguntando = true) }
        assertEquals(CajaParaElServidor.Abierta("srv-1"), vm.state.value.caja)
    }

    /** Quien no puede recibirlo aquí puede no tener permiso de ver la caja: preguntarle al SERVIDOR le sacaría un «No tienes permiso». */
    @Test fun `solo se le pregunta al SERVIDOR por la caja si aqui puede entrar o salir efectivo`() {
        abrir(cita.copy(depositCollectable = null))
        coVerify(exactly = 0) { caja.cajaParaElServidor(preguntando = true) }
        abrir(dejada)
        coVerify(exactly = 1) { caja.cajaParaElServidor(preguntando = true) }
    }

    @Test fun `recibir en efectivo entra a la caja que se veia y a su corte`() {
        val vm = abrir()
        coEvery { api.receiveDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(dejada) }
        vm.recibirAnticipo("300", "CASH", null)

        coVerify(exactly = 1) { api.receiveDeposit("r1", "300", EnLaCaja("CASH", "srv-1"), null, any()) }
        coVerify(exactly = 1) { caja.guardarMovimientoDelServidor(movimiento) }
        assertEquals(ReservationAction.DEPOSIT_RECEIVE, vm.state.value.justCompletedAction)
        assertEquals("Lo dejó en efectivo", estadoDelAnticipo(vm.state.value.reservation!!))
        assertFalse(vm.ofreceAnticipo(vm.state.value))
    }

    @Test fun `el que se le pidio por la liga se recibe sobre ese mismo, y una transferencia no necesita caja`() {
        coEvery { caja.cajaParaElServidor(any()) } returns CajaParaElServidor.Cerrada
        val vm = abrir(pedida)
        assertFalse("ya está pedido: no se pide otro", vm.ofreceAnticipo(vm.state.value))
        assertNotNull(vm.state.value.dejandoloAqui)
        coEvery { api.receiveDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(dejada.copy(depositPaidWith = "TRANSFER")) }
        vm.recibirAnticipo("300", "TRANSFER", pedida.depositRequestedAt)
        coVerify(exactly = 1) { api.receiveDeposit("r1", "300", EnLaCaja("TRANSFER", null), pedida.depositRequestedAt, any()) }
    }

    @Test fun `P1 sin una caja abierta que conozca el SERVIDOR el efectivo no se mueve, y dice por que`() {
        for ((cual, dice) in listOf(
            CajaParaElServidor.Cerrada to "Abre la caja para recibirlo en efectivo",
            CajaParaElServidor.PorSubir to "La caja se abrió sin internet y todavía no termina de subir. Espera un momento",
            CajaParaElServidor.Ninguna to "Este aparato no lleva caja",
        )) {
            coEvery { caja.cajaParaElServidor(any()) } returns cual
            abrir().run { recibirAnticipo("300", "CASH", null); assertEquals(dice, sinCaja(state.value.caja, "recibirlo")) }
            abrir(dejada).devolverEnLaCaja(contesta = false)
        }
        abrir(conVentana = false).recibirAnticipo("300", "CASH", null)
        assertNull(sinCaja(CajaParaElServidor.Abierta("srv-1"), "recibirlo"))
        coVerify(exactly = 0) { api.receiveDeposit(any(), any(), any(), any(), any()); api.payBackDeposit(any(), any(), any(), any(), any()) }
    }

    /** Lo que evita entregar dos veces: sólo un «sí» del SERVIDOR saca «Entrégale». */
    @Test fun `P1 devolver - se entrega hasta que quedo registrado, y sale de esta caja`() {
        val vm = abrir(dejada)
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(devuelta) }
        vm.devolverEnLaCaja(contesta = false)

        coVerify(exactly = 1) {
            api.payBackDeposit("r1", EnLaCaja("CASH", "srv-1"), false, "Para devolverle \$300.00 en efectivo a Ana (RES-ANA)", any())
        }
        coVerify(exactly = 1) { caja.guardarMovimientoDelServidor(movimiento) }
        assertEquals("Entrégale \$300.00 en efectivo", entregale)
        assertNull("la ventana lo dice; sin palomita encima", vm.state.value.justCompletedAction)
        assertEquals("Devolución registrada en la caja, en efectivo", estadoDelAnticipo(vm.state.value.reservation!!))
        assertNull(vm.state.value.porRevisar)
    }

    @Test fun `P1 otra persona ya lo devolvio - no se entrega y dice quien`() {
        val vm = abrir(dejada)
        val dice = "Ya se devolvió: \$300 en efectivo, Beto Ruiz, 28/12 11:03. No entregues otra vez."
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(devuelta)
            Result.failure(ReservationApiException(409, dice, "DEPOSIT_ALREADY_REFUNDED"))
        }
        vm.devolverEnLaCaja(contesta = false)
        assertEquals(dice, vm.state.value.error)
        assertEquals(emptyList<ToqueEnLaCaja>(), toques.todos.value)
        assertNull(vm.state.value.porRevisar)
        coVerify(exactly = 0) { caja.guardarMovimientoDelServidor(any()) }
    }

    /** La red se cae justo ahí: ni «Entrégale» ni «listo». «Revisar» pregunta por ese toque; no lo repite (Codex código r2 #2). */
    @Test fun `P1 devolver sin respuesta - no se entrega, y Revisar pregunta sin mover dinero`() {
        val vm = abrir(dejada)
        val llaves = mutableListOf<String?>()
        coEvery { api.payBackDeposit("r1", any(), any(), any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(devuelta)
        vm.devolverEnLaCaja(contesta = false)
        assertNull("la relectura ya dice «devuelto», pero pudo ser otra persona", entregale)
        assertEquals(ReservationAction.DEPOSIT_PAY_BACK, vm.state.value.porRevisar?.accion)
        assertTrue(ReservationRepository.sinSaberSiSeGuardo(ReservationAction.DEPOSIT_PAY_BACK).contains("No entregues nada todavía"))

        coEvery { api.comoQuedoEnLaCaja("r1", false, llaves.single()!!) } returns Result.failure(SocketTimeoutException())
        vm.revisarSiSeRegistro()
        assertNotNull("sigue sin saberse", vm.state.value.porRevisar)
        coEvery { api.comoQuedoEnLaCaja("r1", false, llaves.single()!!) } coAnswers { yaQuedo(devuelta) }
        vm.revisarSiSeRegistro()
        assertEquals("Entrégale \$300.00 en efectivo", entregale)
        assertNull(vm.state.value.porRevisar)
        coVerify(exactly = 1) { caja.guardarMovimientoDelServidor(movimiento) }
        coVerify(exactly = 1) { api.payBackDeposit(any(), any(), any(), any(), any()) }
    }

    /** Codex código r1 #1 y #2: la duda y el «Entrégale» vivían en la pantalla. */
    @Test fun `P1 se cierra la ficha o se apaga la tableta - al volver sigue la duda, con su llave aunque hayan pasado horas`() {
        val llaves = mutableListOf<String?>()
        coEvery { api.payBackDeposit("r1", any(), any(), any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(devuelta)
        abrir(dejada).devolverEnLaCaja(contesta = false)
        assertEquals("otra ficha de la misma cita", ReservationAction.DEPOSIT_PAY_BACK, abrir(devuelta).state.value.porRevisar?.accion)

        toques = alPrender()
        val vm = abrir(devuelta)
        assertEquals(ReservationAction.DEPOSIT_PAY_BACK, vm.state.value.porRevisar?.accion)
        assertEquals(
            listOf("No sabemos si se registró la devolución del anticipo de Ana (RES-ANA): \$300.00 en efectivo. Abre su cita y toca «Revisar»."),
            toques.porRevisar("v"),
        )
        assertEquals("otra sucursal", emptyList<String>(), toques.porRevisar("otra"))
        coEvery { api.comoQuedoEnLaCaja("r1", false, llaves.single()!!) } coAnswers { yaQuedo(devuelta) }
        vm.revisarSiSeRegistro()
        assertEquals("Entrégale \$300.00 en efectivo", entregale)

        toques = alPrender()
        assertEquals("nadie tocó «Listo»: vuelve a salir", "Entrégale \$300.00 en efectivo", entregale)
        assertTrue(abrir(devuelta).state.value.avisoDeLaCaja!!.porEntregar)
        assertEquals(
            listOf("Falta entregarle \$300.00 en efectivo a Ana (RES-ANA): la devolución de su anticipo ya quedó registrada."), toques.porRevisar("v"),
        )
    }

    /** Codex código r3 #1: la hoja de «Cerrar caja» sólo decía lo de efectivo, y una transferencia pendiente no la veía la siguiente persona. */
    @Test fun `P1 devolver por transferencia sin respuesta - tambien se dice al cerrar la caja, en duda y por entregar`() {
        val porTransferencia = dejada.copy(depositPaidWith = "TRANSFER", depositAtRegister = dejada.depositAtRegister!!.copy(paidWith = "TRANSFER"))
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(porTransferencia)
        val vm = abrir(porTransferencia)
        vm.devolverEnLaCaja(contesta = false)
        assertEquals(
            listOf("No sabemos si se registró la devolución del anticipo de Ana (RES-ANA): \$300.00 por transferencia. Abre su cita y toca «Revisar»."),
            toques.porRevisar("v"),
        )
        coEvery { api.comoQuedoEnLaCaja("r1", false, any()) } coAnswers { yaQuedo(devuelta.copy(depositPaidWith = "TRANSFER")) }
        vm.revisarSiSeRegistro()
        assertEquals("Ahora transfiérele \$300.00", entregale)
        assertEquals(
            listOf("Falta entregarle \$300.00 por transferencia a Ana (RES-ANA): la devolución de su anticipo ya quedó registrada."), toques.porRevisar("v"),
        )
    }

    /** Codex código r2 #4: borrado sólo en memoria, al reiniciar volvía a pedir que se los entregaran. */
    @Test fun `P1 Listo - si el aparato no lo guarda sigue pendiente, y guardado ya no vuelve`() {
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(devuelta) }
        abrir(dejada).devolverEnLaCaja(contesta = false)
        val llave = toques.todos.value.single().llave
        discoAcepta = false
        assertFalse(toques.entregado(llave))
        assertEquals("Entrégale \$300.00 en efectivo", entregale)
        discoAcepta = true
        assertTrue(toques.entregado(llave))
        assertNull(entregale)
        assertEquals(emptyList<ToqueEnLaCaja>(), alPrender().todos.value)
    }

    /** Codex código r2 #1: dos peticiones del mismo toque, y el «no» de la primera borraba lo que registró la segunda. */
    @Test fun `P1 va en camino y se abre otra ficha - espera a que termine, sin preguntar ni mover nada`() {
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Reservation>>()
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers { respuesta.await() }
        abrir(dejada).devolverEnLaCaja(contesta = false)
        val otra = abrir(dejada)
        assertFalse(otra.state.value.avisoDeLaCaja!!.enDuda)
        otra.revisarSiSeRegistro()
        otra.devolverEnLaCaja(contesta = false)
        coVerify(exactly = 0) { api.comoQuedoEnLaCaja(any(), any(), any()) }
        coVerify(exactly = 1) { api.payBackDeposit(any(), any(), any(), any(), any()) }

        respuesta.complete(Result.failure(ReservationApiException(403, "Sin permiso")))
        assertNull("ese no se registró", otra.state.value.avisoDeLaCaja)
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(devuelta) }
        otra.devolverEnLaCaja(contesta = false)
        assertEquals("Entrégale \$300.00 en efectivo", entregale)
    }

    @Test fun `P1 se apaga la tableta antes de que conteste - queda en duda`() {
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers {
            assertEquals("ya estaba guardado antes de mandarlo", true, alPrender().todos.value.single().enDuda)
            yaQuedo(devuelta)
        }
        abrir(dejada).devolverEnLaCaja(contesta = false)
        coVerify(exactly = 1) { api.payBackDeposit("r1", any(), any(), any(), any()) }
    }

    @Test fun `P1 el aparato no lo puede guardar - no se manda`() {
        val vm = abrir(dejada)
        discoAcepta = false
        vm.devolverEnLaCaja(contesta = false)
        coVerify(exactly = 0) { api.payBackDeposit(any(), any(), any(), any(), any()) }
        assertEquals(ReservationRepository.NO_SE_PUDO_GUARDAR_AQUI, vm.state.value.error)
        assertNull(vm.state.value.porRevisar)
    }

    @Test fun `P1 en duda y la pregunta no se pudo contestar - la duda sigue, y no empieza otro toque`() {
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(dejada)
        val vm = abrir(dejada)
        vm.devolverEnLaCaja(contesta = false)
        val llave = vm.state.value.porRevisar?.llave
        for (falla in listOf(ReservationApiException(403, "Sin permiso"), ReservationApiException(404, "No está"), ReservationApiException(429, "Espera"), java.net.ConnectException())) {
            coEvery { api.comoQuedoEnLaCaja("r1", any(), any()) } returns Result.failure(falla)
            vm.revisarSiSeRegistro()
            assertEquals("$falla", llave, vm.state.value.porRevisar?.llave)
        }
        clearMocks(api, answers = false, childMocks = false)
        vm.devolverEnLaCaja(contesta = false)
        coVerify(exactly = 0) { api.payBackDeposit(any(), any(), any(), any(), any()) }
    }

    /** Codex código r1 #5: el DUEÑO le dejó reembolsar, no cancelar citas. */
    @Test fun `quien reembolsa y no cancela lo devuelve, y no puede quedarselo`() {
        val sinCancelar = todo.copy(canCancel = false)
        for (estado in listOf(ReservationStatus.CANCELLED, ReservationStatus.NO_SHOW)) {
            val r = dejada.copy(status = estado, depositDecision = DecisionDelDeposito(amount = "300", options = listOf("KEEP")))
            assertEquals(listOf(DestinoDelDeposito.REFUND), destinosPosibles(r, sinCancelar))
            assertTrue(puedeDecidir(r, sinCancelar))
            assertFalse("lo pagado en línea, como siempre", puedeDecidir(r.copy(depositPaidWith = null, depositAtRegister = null), sinCancelar))
        }
    }

    @Test fun `P1 recibir sin respuesta - no se le cobra otra vez, y Revisar dice como quedo`() {
        val vm = abrir()
        val llaves = mutableListOf<String?>()
        coEvery { api.receiveDeposit("r1", any(), any(), any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(cita)
        vm.recibirAnticipo("300", "CASH", null)
        assertEquals(ReservationAction.DEPOSIT_RECEIVE, vm.state.value.porRevisar?.accion)
        assertTrue(ReservationRepository.sinSaberSiSeGuardo(ReservationAction.DEPOSIT_RECEIVE).contains("No le cobres otra vez"))

        val dice = "No quedó registrado. Si ya te dio el dinero, recíbelo otra vez."
        coEvery { api.comoQuedoEnLaCaja("r1", true, llaves.single()!!) } returns
            Result.failure(ReservationApiException(409, dice, ReservationRepository.INTENTO_DESCARTADO))
        vm.revisarSiSeRegistro()
        assertEquals(dice, vm.state.value.error)
        assertNull(vm.state.value.porRevisar)
        coEvery { api.receiveDeposit("r1", any(), any(), any(), captureNullable(llaves)) } coAnswers { yaQuedo(dejada) }
        vm.recibirAnticipo("300", "CASH", null)
        assertEquals("es otro toque: el de antes ya no puede entrar", 2, llaves.toSet().size)
    }

    @Test fun `sin internet no se manda ni queda en duda`() {
        val vm = abrir(dejada)
        conRed = false
        vm.devolverEnLaCaja(contesta = false)
        assertEquals("Sin conexión: para registrar la devolución del anticipo necesitas internet. Inténtalo cuando regrese.", vm.state.value.error)
        assertNull(vm.state.value.porRevisar)
        coVerify(exactly = 0) { api.payBackDeposit(any(), any(), any(), any(), any()) }
    }

    @Test fun `lo recibe quien cobra y manda la liga quien edita`() {
        fun vista(r: Reservation = cita, c: ReservationsCapability) = abrir(r, c).run { Triple(ofreceAnticipo(state.value), state.value.porLaLiga != null, state.value.dejandoloAqui != null) }
        assertEquals("cajera", Triple(true, false, true), vista(c = todo.copy(canUpdate = false)))
        assertEquals("recepción", Triple(true, true, false), vista(c = todo.copy(canCharge = false)))
        assertEquals("ninguna", Triple(false, false, false), vista(c = todo.copy(canCharge = false, canUpdate = false)))
        val sinCobrosEnLinea = cita.copy(depositRequestable = AnticipoPorPedir(offered = true, motivo = "No tiene cobros en línea", code = "DEPOSIT_ONLINE_CHARGES_REQUIRED"))
        assertEquals("sin cobros en línea sí se deja aquí", Triple(true, false, true), vista(sinCobrosEnLinea, todo))
        assertEquals("un SERVIDOR anterior", Triple(true, true, false), vista(cita.copy(depositCollectable = null), todo))
        assertEquals("ya llegó", Triple(false, false, false), vista(cita.copy(status = ReservationStatus.CHECKED_IN), todo))
        assertTrue(ReservationsCapability.fromPermissions(listOf("reservations:read", "payments:create")).canCharge)
        assertFalse(ReservationsCapability.fromPermissions(listOf("reservations:*")).canCharge)
    }

    /** El SERVIDOR no lo pone en sus opciones porque esa ruta le devuelve a su tarjeta: aquí se le agrega lo que sí se puede. */
    @Test fun `las preguntas de siempre ofrecen devolverlo de la caja`() {
        val noVino = dejada.copy(status = ReservationStatus.NO_SHOW, depositDecision = DecisionDelDeposito(amount = "300", options = listOf("KEEP")))
        assertEquals(listOf(DestinoDelDeposito.REFUND, DestinoDelDeposito.KEEP), destinosPosibles(noVino, todo))
        assertEquals("ya se devolvió", listOf(DestinoDelDeposito.KEEP), destinosPosibles(noVino.copy(depositAtRegister = null), todo))

        val llego = dejada.copy(
            status = ReservationStatus.CHECKED_IN, depositQuestion = PreguntaDelAnticipo("300"),
            depositDecision = DecisionDelDeposito(amount = "300", options = listOf("CHARGED_REMAINDER")),
        )
        assertEquals(listOf(RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA, RespuestaDelAnticipo.TODO), respuestasPosibles(llego, todo.copy(canCancel = false)))
        val vm = abrir(llego)
        coEvery { api.payBackDeposit("r1", any(), any(), any(), any()) } coAnswers { yaQuedo(devuelta) }
        vm.devolverEnLaCaja(contesta = true)
        coVerify(exactly = 1) { api.payBackDeposit("r1", EnLaCaja("CASH", "srv-1"), true, any(), any()) }
    }
}
