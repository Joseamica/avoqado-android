package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApi.AnticipoPedido
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.AnticipoPorPagar
import com.avoqado.pos.reservations.data.model.AnticipoPorPedir
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D23 · pedir, volver a mandar y quitar el anticipo desde la ficha: qué se manda y qué se dice. Con el repositorio de verdad. */
class PedirAnticipoTest {
    @get:Rule val mainRule = MainDispatcherRule()

    private val api = mockk<ReservationApi>()
    private val dao = mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }
    private var conRed = true
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { isOnline() } answers { conRed }
    }
    private var giro = "SALON"
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v"
        every { venueType } answers { giro }
    }
    private val repo = ReservationRepository(api, dao, red)

    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "2026-04-28T16:00:00.000Z",
        productId = "p1", product = ProductLite(id = "p1", name = "Corte"),
        depositRequestable = AnticipoPorPedir(offered = true, ok = true, min = "10", max = "350.5"),
    )
    private val pedida = cita.copy(
        depositAmount = "100", depositStatus = DepositStatus.PENDING, depositRequestedAt = "2026-04-28T16:01:00.000Z",
        updatedAt = "2026-04-28T16:01:00.000Z", depositPayUrl = "https://x/liga", depositPayable = AnticipoPorPagar(ok = true),
        depositRequestable = AnticipoPorPedir(offered = true, motivo = "Ya se pidió un anticipo de \$100 para esta cita."),
    )

    private fun abrir(r: Reservation = cita, c: ReservationsCapability = ReservationsCapability(true, true, true, true)): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        return ReservationDetailViewModel(
            repo, { c }, almacen, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            SavedStateHandle(mapOf("reservationId" to "r1")), red, mockk(),
        )
    }

    private fun contestaAlPedir(whatsapp: String?) {
        coEvery { api.requestDeposit("r1", any(), any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(pedida)
            Result.success(AnticipoPedido(pedida, whatsapp))
        }
    }

    @Test fun `pedir y que salga por WhatsApp es listo, y la ficha ya trae su liga`() {
        val vm = abrir()
        contestaAlPedir("SENT")
        vm.pedirAnticipo("100", porWhatsApp = true)

        coVerify(exactly = 1) { api.requestDeposit("r1", "100", true, any()) }
        assertEquals(ReservationAction.DEPOSIT_REQUEST, vm.state.value.justCompletedAction)
        assertNull(vm.state.value.error)
        assertTrue(vm.state.value.esperaQueLoPague)
        assertFalse(vm.ofreceAnticipo(vm.state.value))
    }

    /** Quedó pedido, pero nadie se lo ha mandado: con una palomita, RECEPCIÓN creería que el cliente ya tiene la liga. */
    @Test fun `si la liga no salio se dice que hay que mandarsela, y el anticipo si queda pedido`() {
        for ((whatsapp, porWhatsApp, dice) in listOf(
            Triple("FAILED", true, ReservationRepository.PEDIDO_SIN_MANDAR),
            Triple("NO_PHONE", true, ReservationRepository.PEDIDO_SIN_MANDAR),
            Triple("UN_VALOR_NUEVO", true, ReservationRepository.PEDIDO_SIN_MANDAR),
            Triple("NOT_SENT", false, ReservationRepository.PEDIDO_COPIA_LA_LIGA),
        )) {
            val vm = abrir()
            contestaAlPedir(whatsapp)
            vm.pedirAnticipo("100", porWhatsApp)
            assertEquals(whatsapp, dice, vm.state.value.error)
            assertTrue("$whatsapp: es un aviso, no una falla", vm.state.value.errorSinRed)
            assertNull(whatsapp, vm.state.value.justCompletedAction)
            assertEquals(whatsapp, "https://x/liga", vm.state.value.reservation?.depositPayUrl)
        }
    }

    @Test fun `P1 dos toques piden una sola vez, y mientras va no sale otra accion`() {
        val vm = abrir()
        val espera = CompletableDeferred<Result<AnticipoPedido>>()
        coEvery { api.requestDeposit("r1", any(), any(), any()) } coAnswers { runCatching { espera.await().getOrThrow() } }
        vm.pedirAnticipo("100", true)
        vm.pedirAnticipo("100", true)
        vm.runAction(ReservationAction.CHECK_IN)
        assertEquals(ReservationAction.DEPOSIT_REQUEST, vm.state.value.pendingAction)
        espera.complete(Result.success(AnticipoPedido(pedida, "SENT")))

        coVerify(exactly = 1) { api.requestDeposit(any(), any(), any(), any()) }
        coVerify(exactly = 0) { api.checkIn(any(), any(), any()) }
        assertNull(vm.state.value.pendingAction)
    }

    /** Sin respuesta no se sabe si quedó. El mismo toque lleva la misma llave: el SERVIDOR repite lo que contestó y no manda otro mensaje. */
    @Test fun `P1 sin respuesta avisa, relee la cita y el mismo toque lleva la misma llave`() {
        val vm = abrir()
        val llaves = mutableListOf<String?>()
        coEvery { api.requestDeposit("r1", any(), any(), captureNullable(llaves)) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(cita)
        vm.pedirAnticipo("100", true)
        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, vm.state.value.error)
        vm.pedirAnticipo("100", true)
        vm.pedirAnticipo("200", true)

        assertEquals(3, llaves.size)
        assertEquals(llaves[0], llaves[1])
        assertNotEquals("otro importe es otro toque", llaves[1], llaves[2])
    }

    @Test fun `P1 sin respuesta, pero si quedo - la ficha lo ensena pedido`() {
        val vm = abrir()
        coEvery { api.requestDeposit("r1", any(), any(), any()) } returns Result.failure(SocketTimeoutException())
        coEvery { api.releer("r1") } returns Result.success(pedida)
        vm.pedirAnticipo("100", true)
        assertTrue(vm.state.value.esperaQueLoPague)
        assertFalse(vm.ofreceAnticipo(vm.state.value))
    }

    @Test fun `sin internet no se manda ni se guarda nada`() {
        val vm = abrir()
        conRed = false
        vm.pedirAnticipo("100", true)
        assertEquals("Sin conexión: para pedir el anticipo necesitas internet. Inténtalo cuando regrese.", vm.state.value.error)
        coVerify(exactly = 0) { api.requestDeposit(any(), any(), any(), any()) }
    }

    @Test fun `otra persona ya lo habia pedido - se dice con el texto del SERVIDOR`() {
        val vm = abrir()
        coEvery { api.requestDeposit("r1", any(), any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(pedida)
            Result.failure(ReservationApiException(409, "Ya se pidió un anticipo de \$300 para esta cita.", "DEPOSIT_ALREADY_REQUESTED"))
        }
        vm.pedirAnticipo("100", true)
        assertEquals("Ya se pidió un anticipo de \$300 para esta cita.", vm.state.value.error)
        assertTrue("la ficha se actualiza sola", vm.state.value.esperaQueLoPague)
    }

    @Test fun `no se ofrece ni se pide si Avoqado no lo ha encendido, sin permiso, en una mesa sin servicio o si ya llego`() {
        fun ofrece(r: Reservation = cita, c: ReservationsCapability = ReservationsCapability(true, true, true, true), g: String = "SALON"): Boolean {
            giro = g
            val vm = abrir(r, c)
            return vm.ofreceAnticipo(vm.state.value).also { vm.pedirAnticipo("100", true) }
        }
        contestaAlPedir("SENT")
        assertFalse(ofrece(cita.copy(depositRequestable = cita.depositRequestable!!.copy(offered = false))))
        assertFalse("un SERVIDOR anterior", ofrece(cita.copy(depositRequestable = null)))
        assertFalse(ofrece(c = ReservationsCapability(true, true, canUpdate = false, canCancel = true)))
        assertFalse(ofrece(cita.copy(status = ReservationStatus.CHECKED_IN)))
        assertFalse(ofrece(cita.copy(depositAmount = "50", depositStatus = DepositStatus.PAID)))
        assertFalse(ofrece(cita.copy(productId = null, product = null), g = "RESTAURANT"))
        coVerify(exactly = 0) { api.requestDeposit(any(), any(), any(), any()) }

        assertTrue("una estética sin servicio lo ve en gris con su motivo", ofrece(cita.copy(productId = null, product = null, depositRequestable = AnticipoPorPedir(offered = true, motivo = "Agrega un servicio"))))
        coVerify(exactly = 0) { api.requestDeposit(any(), any(), any(), any()) }
        assertTrue(ofrece(g = "RESTAURANT"))
        coVerify(exactly = 1) { api.requestDeposit(any(), any(), any(), any()) }
    }

    @Test fun `volver a mandar - si salio lo dice, y si no, hay que copiar la liga`() {
        val vm = abrir(pedida)
        coEvery { api.sendDepositLink("r1", any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(pedida.copy(depositLinkSentAt = "2026-04-28T16:02:00.000Z"))
            Result.success("SENT")
        }
        vm.mandarLiga(pedida.depositRequestedAt)
        assertEquals(ReservationAction.DEPOSIT_SEND, vm.state.value.justCompletedAction)
        assertEquals("ya dice a qué hora salió", "2026-04-28T16:02:00.000Z", vm.state.value.reservation?.depositLinkSentAt)
        assertEquals("la ficha no se borra", "100", vm.state.value.reservation?.depositAmount)

        val otra = abrir(pedida)
        coEvery { api.sendDepositLink("r1", any(), any()) } returns Result.success("FAILED")
        otra.mandarLiga(pedida.depositRequestedAt)
        assertEquals(ReservationRepository.NO_SE_PUDO_MANDAR, otra.state.value.error)
        assertNull(otra.state.value.justCompletedAction)
    }

    /** El minuto lo cuida el SERVIDOR. Con la llave de antes, pasado ese minuto repetía «enviada» sin mandarla. */
    @Test fun `P1 cada vez que se manda la liga lleva otra llave, tambien sin respuesta`() {
        val vm = abrir(pedida)
        val llaves = mutableListOf<String?>()
        coEvery { api.releer("r1") } returns Result.success(pedida)
        coEvery { api.sendDepositLink("r1", captureNullable(llaves), any()) } returnsMany
            listOf(Result.failure(SocketTimeoutException()), Result.success("SENT"), Result.success("SENT"))
        vm.mandarLiga(pedida.depositRequestedAt)
        assertTrue(vm.state.value.error!!.startsWith("Sin conexión: no sabemos si se mandó"))
        vm.mandarLiga(pedida.depositRequestedAt)
        vm.mandarLiga(pedida.depositRequestedAt)
        assertEquals(3, llaves.filterNotNull().toSet().size)
    }

    @Test fun `quitar lo deja como antes y se puede volver a pedir`() {
        val vm = abrir(pedida)
        coEvery { api.removeDepositRequest("r1", any(), any()) } coAnswers {
            val sinEl = cita.copy(updatedAt = "2026-04-28T16:05:00.000Z")
            coEvery { api.get("r1", any(), any()) } returns Result.success(sinEl)
            Result.success(sinEl)
        }
        vm.quitarAnticipo(pedida.depositRequestedAt)
        assertEquals(ReservationAction.DEPOSIT_REMOVE, vm.state.value.justCompletedAction)
        assertTrue(vm.ofreceAnticipo(vm.state.value))
    }

    @Test fun `el cliente lo pago mientras se quitaba - no se quita, y se dice`() {
        val vm = abrir(pedida)
        val pagada = pedida.copy(depositStatus = DepositStatus.PAID, updatedAt = "2026-04-28T16:05:00.000Z")
        coEvery { api.removeDepositRequest("r1", any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(pagada)
            Result.failure(ReservationApiException(409, "El cliente ya lo pagó.", "DEPOSIT_ALREADY_PAID"))
        }
        vm.quitarAnticipo(pedida.depositRequestedAt)
        assertEquals("El cliente ya lo pagó.", vm.state.value.error)
        assertFalse(vm.state.value.puedeQuitarAnticipo)
        assertEquals(DepositStatus.PAID, vm.state.value.reservation?.depositStatus)
    }

    @Test fun `mandar y quitar solo donde aplican`() {
        fun prueba(r: Reservation, c: ReservationsCapability = ReservationsCapability(true, true, true, true)) = abrir(r, c).run {
            mandarLiga(pedida.depositRequestedAt); quitarAnticipo(pedida.depositRequestedAt); state.value.esperaQueLoPague to state.value.puedeQuitarAnticipo
        }
        val puede = ReservationsCapability(true, true, true, true)
        assertEquals("pagado", false to false, prueba(pedida.copy(depositStatus = DepositStatus.PAID)))
        assertEquals("el depósito de quien reservó en línea", false to false, prueba(pedida.copy(depositRequestedAt = null)))
        assertEquals("cancelada", false to false, prueba(pedida.copy(status = ReservationStatus.CANCELLED)))
        assertEquals("ya terminó", false to false, prueba(pedida.copy(depositPayable = AnticipoPorPagar(false, "ENDED"))))
        assertEquals("sin permiso", true to false, prueba(pedida, puede.copy(canUpdate = false)))
        coVerify(exactly = 0) { api.sendDepositLink(any(), any(), any()); api.removeDepositRequest(any(), any(), any()) }

        coEvery { api.removeDepositRequest("r1", any(), any()) } returns Result.failure(ReservationApiException(400, "no"))
        val llego = pedida.copy(status = ReservationStatus.CHECKED_IN, depositPayable = AnticipoPorPagar(false, "ARRIVED"))
        assertEquals("ya llegó sin pagarlo: se puede quitar", false to true, prueba(llego.copy(endsAt = java.time.Instant.now().plusSeconds(600).toString())))
        assertEquals("ya llegó y su cita terminó: el SERVIDOR ya no deja", false to false, prueba(llego.copy(endsAt = java.time.Instant.now().minusSeconds(60).toString())))
        assertEquals("vale más que la cita: se quita y se pide otro", false to true, prueba(pedida.copy(depositPayable = AnticipoPorPagar(false, "ABOVE_TOTAL"))))
        coVerify(exactly = 2) { api.removeDepositRequest(any(), any(), any()) }
    }

    /** Con la misma llave el SERVIDOR repetía el «listo» de los $100, y al cliente le seguían cobrando los $200. */
    @Test fun `P1 quitar 100 sin respuesta, pedir 200 y quitarlos es otro toque, sobre el que se ve`() {
        val vm = abrir(pedida)
        val quitadas = mutableListOf<Pair<String?, String?>>()
        coEvery { api.removeDepositRequest("r1", any(), any()) } answers { quitadas += secondArg<String?>() to thirdArg<String?>(); Result.failure(SocketTimeoutException()) }
        coEvery { api.releer("r1") } returns Result.success(pedida)
        vm.quitarAnticipo(pedida.depositRequestedAt)
        vm.quitarAnticipo(pedida.depositRequestedAt)
        assertEquals("sin saber y sin leer nada nuevo, es el mismo toque", quitadas[0], quitadas[1])

        coEvery { api.releer("r1") } returns Result.success(cita.copy(updatedAt = "2026-04-28T16:05:00.000Z"))
        vm.quitarAnticipo(pedida.depositRequestedAt)
        assertTrue("la relectura ya dice que se quitó", vm.ofreceAnticipo(vm.state.value))
        val otro = pedida.copy(depositAmount = "200", depositRequestedAt = "2026-04-28T16:06:00.000Z", updatedAt = "2026-04-28T16:06:00.000Z")
        coEvery { api.requestDeposit("r1", "200", true, any()) } returns Result.success(AnticipoPedido(otro, "SENT"))
        vm.pedirAnticipo("200", true)
        vm.quitarAnticipo(otro.depositRequestedAt)
        assertNotEquals(quitadas[2].first, quitadas[3].first)
        assertEquals(listOf(pedida.depositRequestedAt, otro.depositRequestedAt), quitadas.takeLast(2).map { it.second })
    }

    @Test fun `P1 la liga salio y la relectura falla - ya no dice Sin enviar`() {
        val vm = abrir(pedida)
        coEvery { api.sendDepositLink("r1", any(), any()) } returns Result.success("SENT")
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException())
        vm.mandarLiga(pedida.depositRequestedAt)
        assertEquals(ReservationAction.DEPOSIT_SEND, vm.state.value.justCompletedAction)
        assertNotNull(vm.state.value.reservation?.depositLinkSentAt)
    }

    @Test fun `P1 una lectura que salio antes de mandar no regresa la ficha a Sin enviar`() {
        val vm = abrir(pedida)
        val tarda = CompletableDeferred<Result<Reservation>>()
        coEvery { api.get("r1", any(), any()) } coAnswers { tarda.await() }
        vm.refrescar()
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException())
        coEvery { api.sendDepositLink("r1", any(), any()) } returns Result.success("SENT")
        vm.mandarLiga(pedida.depositRequestedAt)
        tarda.complete(Result.success(pedida))
        assertNotNull(vm.state.value.reservation?.depositLinkSentAt)
    }

    /** Codex r3 #3: la cajera de junto ya cobró la cuenta (eso no mueve la fecha de la cita) y aquí un toque ni salió, por falta de internet. */
    @Test fun `una lectura buena no se tira porque despues hubo un toque que no salio`() {
        val vm = abrir(pedida.copy(unpaidOrder = CuentaSinCobrar("o1", "RES-ANA", 35050)))
        val tarda = CompletableDeferred<Result<Reservation>>()
        coEvery { api.get("r1", any(), any()) } coAnswers { tarda.await() }
        vm.refrescar()
        coEvery { api.get("r1", any(), any()) } returns Result.failure(ConnectException())
        coEvery { api.sendDepositLink("r1", any(), any()) } returns Result.failure(ConnectException())
        vm.mandarLiga(pedida.depositRequestedAt)
        assertTrue(vm.state.value.errorSinRed)
        tarda.complete(Result.success(pedida))
        assertNull(vm.state.value.reservation?.unpaidOrder)
    }

    /** Corregir el teléfono en la ficha del cliente tampoco mueve la fecha de la cita: «Enviada» hablaba del número de antes. */
    @Test fun `con otro telefono, la lectura manda - a ese no se le ha mandado`() {
        val vm = abrir(pedida.copy(guestPhone = "5512340001"))
        coEvery { api.sendDepositLink("r1", any(), any()) } returns Result.success("SENT")
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException())
        vm.mandarLiga(pedida.depositRequestedAt)
        assertNotNull(vm.state.value.reservation?.depositLinkSentAt)
        coEvery { api.get("r1", any(), any()) } returns Result.success(pedida.copy(guestPhone = "5512340002"))
        vm.refrescar()
        assertNull(vm.state.value.reservation?.depositLinkSentAt)
    }

    @Test fun `alguien pidio otro mientras se decidia - el SERVIDOR no lo toca, se dice y ya se ve el nuevo`() {
        val vm = abrir(pedida)
        val otro = pedida.copy(depositAmount = "200", depositRequestedAt = "2026-04-28T16:06:00.000Z", updatedAt = "2026-04-28T16:06:00.000Z")
        coEvery { api.removeDepositRequest("r1", any(), any()) } coAnswers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(otro)
            Result.failure(ReservationApiException(409, "El anticipo cambió. Revísalo antes de seguir.", "DEPOSIT_REQUEST_CHANGED"))
        }
        vm.quitarAnticipo(pedida.depositRequestedAt)
        assertEquals("El anticipo cambió. Revísalo antes de seguir.", vm.state.value.error)
        assertEquals("200", vm.state.value.reservation?.depositAmount)
    }

    @Test fun `la cita recien creada con el interruptor pide abrir la ventana una sola vez`() {
        repo.pedirAnticipoAlAbrir("r1")
        assertTrue(abrir().state.value.abrePedirAnticipo)
        assertFalse("volver a abrir la ficha ya no la saca", abrir().state.value.abrePedirAnticipo)
    }

    @Test fun `el importe - hasta dos decimales, entre lo que dice el SERVIDOR`() {
        val pide = AnticipoPorPedir(offered = true, ok = true, min = "10", max = "350.5")
        val sirven = mapOf("10" to "10", "350.50" to "350.5", "350.5" to "350.5", "100.00" to "100", " 20 " to "20")
        sirven.forEach { (tecleado, sale) -> assertEquals(tecleado, sale, importeDelAnticipo(tecleado, pide)) }
        listOf("", "9.99", "350.51", "100.005", "1e2", "-20", ".5", "100.", "1,000", "١٠").forEach { assertNull(it, importeDelAnticipo(it, pide)) }
        assertNull("sin tope no se adivina", importeDelAnticipo("100", pide.copy(max = null)))
    }
}
