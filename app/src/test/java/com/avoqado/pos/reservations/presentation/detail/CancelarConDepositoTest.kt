package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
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
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.NO_VINO
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import com.avoqado.pos.settings.domain.PosMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D4 · cancelar y marcar «No se presentó» preguntan qué se hace con lo que el cliente ya pagó en línea. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1600dp")
class CancelarConDepositoTest {
    @get:Rule val rule = createComposeRule()

    private val todo = ReservationsCapability(true, true, true, true)
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "2026-04-29T16:00:00.000Z",
        depositAmount = "300", depositStatus = DepositStatus.PAID,
    )
    private fun decide(onCancel: String?, vararg opciones: String) = DecisionDelDeposito("300", onCancel = onCancel, cancelOptions = opciones.toList())
    private val seDevuelve = cita.copy(depositDecision = decide("REFUND"))
    private val pregunta = cita.copy(depositDecision = decide("ASK", "REFUND", "KEEP"))
    private val alNoVenir = cita.copy(
        depositDecision = DecisionDelDeposito("300", listOf("NOT_CHARGED", "NO_SHOW"), "ASK", listOf("REFUND", "KEEP"), listOf("REFUND", "KEEP")),
    )

    /** Como la dice la ficha: la fecha y las horas. */
    private val dia = VenueDateTimeFormatter(reloj).formatDate(cita.startsAt)
    private val A_LAS_DIEZ = "$dia · 10:00 – 11:00"
    private val A_LAS_DOCE = "$dia · 12:00 – 13:00"

    private val queHacemos = "¿Qué hacemos con sus \$300.00?"
    private val seLeDevuelven = "Se le devuelven \$300.00 a su tarjeta."
    private val DEVOLVER = "Se le devuelven"
    private val QUEDARSELOS = "El negocio se los queda"
    private val CONFIRMAR = "Confirmar cancelación"
    private val NO_SE_PRESENTO = "No se presentó"
    private val NO_PUDIMOS = "No pudimos leer la cita."

    private fun sale(texto: String) = rule.onNodeWithText(texto).assertExists()
    private fun noSale(texto: String) = rule.onNodeWithText(texto).assertDoesNotExist()
    private fun boton(texto: String) = rule.onNode(hasText(texto) and hasClickAction())
    private fun nadaMarcado(cuantos: Int) {
        rule.onAllNodes(isSelectable()).assertCountEquals(cuantos)
        repeat(cuantos) { rule.onAllNodes(isSelectable())[it].assertIsNotSelected() }
    }

    // MARK: - La hoja de cancelar, con su modelo y su repositorio de verdad

    private val api = mockk<ReservationApi>()
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { isOnline() } returns true
    }
    private var abierta by mutableStateOf(true)
    private val mandados = mutableListOf<CancelReservationRequest>()
    private val cancelada = cita.copy(status = ReservationStatus.CANCELLED, updatedAt = "2026-04-29T16:01:00.000Z")

    /** [leida]: lo que contesta la lectura corta. La general (30 s) nunca contesta: la hoja no la espera. */
    private fun hoja(leida: Reservation, contesta: suspend () -> Result<Reservation?> = { Result.success(null) }): ReservationDetailViewModel {
        coEvery { api.releer("r1") } returns Result.success(leida)
        coEvery { api.cancel("r1", capture(mandados), any()) } coAnswers { contesta() }
        return pintarLaHoja()
    }

    private val repo by lazy { ReservationRepository(api, mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }, red) }
    private var giro: String? = null
    private fun modelo(horaDeLaFicha: String? = null) = ReservationDetailViewModel(
        repo, { todo }, mockk<SecureStorage>(relaxed = true) { every { venueType } answers { giro } }, mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), SavedStateHandle(mapOf("reservationId" to "r1", "startsAt" to horaDeLaFicha)), red,
            mockk { every { currentMode } returns MutableStateFlow(PosMode.RETAIL) }, mockk(),
        mockk(relaxed = true),
    )

    private fun pintarLaHoja(asentada: Boolean = true): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } coAnswers { awaitCancellation() }
        val vm = modelo()
        rule.setContent { AvoqadoTheme { if (abierta) CancelReservationSheet({ abierta = false }, VenueDateTimeFormatter(reloj), vm) } }
        rule.waitForIdle()
        if (asentada) rule.mainClock.advanceTimeBy(1_100) // al salir, un segundo en gris
        return vm
    }

    private fun confirmar() {
        rule.ventanaQuieta()
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
    }

    @Test fun `P1 si se devuelve sin preguntar lo dice, y eso es lo que manda`() {
        hoja(seDevuelve)
        sale(A_LAS_DIEZ)
        sale(seLeDevuelven)
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        noSale(queHacemos)
        confirmar()
        assertEquals(listOf(CancelReservationRequest(null, "REFUND", cita.startsAt)), mandados)
        assertEquals("salió bien: se cierra", false, abierta)
    }

    @Test fun `P1 si pregunta no deja confirmar hasta elegir, y dos toques son un envio`() {
        val respuesta = CompletableDeferred<Result<Reservation?>>()
        hoja(pregunta) { respuesta.await() }
        sale(queHacemos)
        noSale(seLeDevuelven)
        nadaMarcado(2)
        boton(CONFIRMAR).assertIsNotEnabled().performClick()
        assertTrue(mandados.isEmpty())

        rule.onNodeWithText("Motivo (opcional)").performTextInput("Ya no puede")
        boton(QUEDARSELOS).performScrollTo().performClick()
        confirmar()
        boton(GUARDANDO).assertIsNotEnabled().performClick()
        boton(DEVOLVER).assertIsNotEnabled()
        assertEquals(listOf(CancelReservationRequest("Ya no puede", "KEEP", cita.startsAt)), mandados)
        respuesta.complete(Result.success(cancelada.copy(depositStatus = DepositStatus.FORFEITED)))
        rule.waitForIdle()
        assertEquals(false, abierta)
    }

    /** Codex ventanas r4 #3: el teclado flotante no tapa el botón rojo ni lo mueve, y sus toques no pasan por la hoja. */
    @Test fun `P1 mientras se escribe el motivo no se confirma, y lo elegido se queda`() {
        hoja(pregunta)
        boton(DEVOLVER).performScrollTo().performClick()
        rule.ventanaQuieta()
        boton(CONFIRMAR).assertIsEnabled()
        rule.onNodeWithText("Motivo (opcional)").performTextInput("Ya no puede")
        rule.waitForIdle()
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(listOf(CancelReservationRequest("Ya no puede", "REFUND", cita.startsAt)), mandados)
    }

    @Test fun `si solo hay respuestas desconocidas se cancela sin mandar ninguna`() {
        hoja(cita.copy(depositDecision = decide("ASK", "UNA_NUEVA")))
        noSale(queHacemos)
        noSale(seLeDevuelven)
        boton(CONFIRMAR).assertIsEnabled()
        confirmar()
        assertEquals(listOf(CancelReservationRequest(null, null)), mandados)
    }

    /** Con un SERVIDOR sin D4, o sin dinero de por medio. */
    @Test fun `sin nada que decidir es la hoja y la llamada de siempre`() {
        hoja(cita)
        noSale(queHacemos)
        noSale(seLeDevuelven)
        noSale("Cargando…")
        confirmar()
        assertEquals(listOf(CancelReservationRequest(null, null)), mandados)
        assertEquals(false, abierta)
    }

    @Test fun `P1 eligio quedarselos y al releer solo queda devolver - se le vuelve a preguntar`() {
        hoja(pregunta) { Result.failure(ReservationApiException(409, "Esto cambió. Revisa la reserva.")) }
        coEvery { api.get("r1", any(), any()) } returns Result.success(seDevuelve.copy(updatedAt = "2026-04-29T16:02:00.000Z"))
        boton(QUEDARSELOS).performClick()
        confirmar()

        sale("Esto cambió. Revisa la reserva.")
        sale(queHacemos)
        nadaMarcado(1)
        noSale(QUEDARSELOS)
        boton(CONFIRMAR).assertIsNotEnabled()
        boton(DEVOLVER).performClick()
        confirmar()
        assertEquals(listOf("KEEP", "REFUND"), mandados.map { it.deposit })
    }

    private val LAS_DOCE = "2026-04-29T18:00:00.000Z"
    private val CAMBIO_DE_HORA = "Esta cita cambió de horario. Revísala antes de decidir."
    private fun Reservation.aLasDoce() = copy(startsAt = LAS_DOCE, endsAt = "2026-04-29T19:00:00.000Z", updatedAt = "2026-04-29T16:02:00.000Z")
    private val yaCambioDeHora = ReservationApiException(409, CAMBIO_DE_HORA, code = "APPOINTMENT_TIME_CHANGED")

    private val ANTES_DEL_DINERO = "La cita cambió de hora. Revísala antes de decir qué hacemos con su dinero."
    private val ANTES_DE_CANCELAR = "La cita cambió de hora. Revísala antes de cancelarla."

    /** Como en la app: la ficha, con su propio modelo y el mismo repositorio, y la hoja encima. */
    private fun hojaSobreLaFicha(r: Reservation, leida: Reservation = r, contesta: suspend () -> Result<Reservation?> = { Result.success(null) }) {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        coEvery { api.releer("r1") } returns Result.success(leida)
        coEvery { api.cancel("r1", capture(mandados), any()) } coAnswers { contesta() }
        val deLaFicha = modelo()
        coEvery { api.get("r1", any(), any()) } returns Result.success(leida) // la hoja lee después que la ficha
        val deLaHoja = modelo(r.startsAt)
        rule.setContent {
            AvoqadoTheme {
                if (abierta) CancelReservationSheet({ abierta = false; cierres++ }, VenueDateTimeFormatter(reloj), deLaHoja)
                else ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = deLaFicha)
            }
        }
        rule.waitForIdle()
        assertEquals("la primera lectura sólo la cierra si ya era otra hora", leida.startsAt == r.startsAt, abierta)
        rule.mainClock.advanceTimeBy(1_100)
    }
    private var cierres = 0

    private fun cambiaEnElServidor(r: Reservation) {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        coEvery { api.releer("r1") } returns Result.success(r)
        repo.notifyChanged()
        rule.waitForIdle()
    }

    /** El aviso sale una vez, en la ficha, y ahí ya está la hora nueva. */
    private fun laFichaDice(aviso: String) {
        rule.waitForIdle()
        assertEquals("se cerró una vez", 1, cierres)
        rule.onAllNodesWithText(aviso).assertCountEquals(1)
        noSale(CAMBIO_DE_HORA)
        sale("12:00 – 13:00")
        noSale("10:00 – 11:00")
        rule.mainClock.advanceTimeBy(15_000)
        rule.waitForIdle()
        noSale(aviso)
    }

    @Test fun `P1 la reagendan con la hoja abierta - se cierra y la ficha lo dice una vez, con la hora nueva`() {
        hojaSobreLaFicha(pregunta)
        boton(QUEDARSELOS).performClick()
        cambiaEnElServidor(pregunta.aLasDoce())
        laFichaDice(ANTES_DEL_DINERO)
        assertTrue(mandados.isEmpty())
    }

    @Test fun `P1 al confirmar le dicen que cambio de hora - se cierra, no se repite sola y la ficha lo dice`() {
        hojaSobreLaFicha(pregunta) { Result.failure(yaCambioDeHora) }
        // La lectura general puede tardar 30 s: el aviso y la hora nueva salen juntos sin esperarla.
        coEvery { api.get("r1", any(), any()) } coAnswers { awaitCancellation() }
        coEvery { api.releer("r1") } returns Result.success(pregunta.aLasDoce())
        boton(QUEDARSELOS).performClick()
        confirmar()
        laFichaDice(ANTES_DEL_DINERO)
        assertEquals(listOf(cita.startsAt), mandados.map { it.expectedStartsAt })
    }

    /** La hoja lee por su cuenta: si ya la habían movido, la persona decidió cancelar mirando la otra hora. */
    @Test fun `P1 la movieron antes de que la hoja la leyera - se cierra sin confirmar nada`() {
        hojaSobreLaFicha(seDevuelve, leida = seDevuelve.aLasDoce())
        laFichaDice(ANTES_DE_CANCELAR)
        assertTrue(mandados.isEmpty())
    }

    /** El botón rojo sale abajo, donde estaba «Cancelar». Aquí devuelve dinero sin preguntar nada. */
    @Test fun `P1 el toque que abre la hoja no la confirma`() {
        coEvery { api.releer("r1") } returns Result.success(seDevuelve)
        coEvery { api.cancel("r1", capture(mandados), any()) } returns Result.success(cancelada)
        coEvery { api.get("r1", any(), any()) } coAnswers { awaitCancellation() }
        val vm = modelo()
        rule.setContent { AvoqadoTheme { CancelReservationSheet({}, VenueDateTimeFormatter(reloj), vm) } }
        rule.waitForIdle()
        repeat(6) {
            boton(CONFIRMAR).performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(1, mandados.size)
    }

    /** Se cae la red justo después del rechazo: no se queda con la hora vieja y el botón prendido. */
    @Test fun `P1 una rafaga junto al boton de la hoja no la confirma, y lo que ya se eligio no se pierde`() {
        coEvery { api.releer("r1") } returns Result.success(pregunta)
        coEvery { api.cancel("r1", capture(mandados), any()) } returns Result.success(cancelada)
        pintarLaHoja(asentada = false)
        boton(QUEDARSELOS).assertIsNotEnabled().performClick() // recién salida, picar tampoco elige por la persona
        rule.ventanaQuieta()
        nadaMarcado(2)
        boton(QUEDARSELOS).performScrollTo().performClick()
        rule.rafagaQueAcabaEn(boton(CONFIRMAR))
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(listOf(CancelReservationRequest(null, "KEEP", cita.startsAt)), mandados)
    }

    /** Codex ventanas r1 #1: con el dedo puesto pasaba el segundo, y el botón se prendía sin soltarlo. */
    @Test fun `P1 el dedo sostenido en la orilla de la hoja tampoco deja pasar el segundo`() {
        coEvery { api.releer("r1") } returns Result.success(seDevuelve)
        coEvery { api.cancel("r1", capture(mandados), any()) } returns Result.success(cancelada)
        pintarLaHoja(asentada = false)
        rule.dedoSostenidoJuntoA(boton(CONFIRMAR))
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(1, mandados.size)
    }

    /** Codex ventanas r2 #2: la franja de arriba no es de la columna de la hoja, y ahí tampoco contaba. */
    @Test fun `P1 el dedo en la cabecera de la hoja tampoco`() {
        coEvery { api.releer("r1") } returns Result.success(seDevuelve)
        coEvery { api.cancel("r1", capture(mandados), any()) } returns Result.success(cancelada)
        pintarLaHoja(asentada = false)
        val titulo = rule.onNodeWithText("Cancelar cita").fetchSemanticsNode()
        val pantalla = rule.onNode(isRoot() and hasAnyDescendant(SemanticsMatcher("el título") { it.id == titulo.id }))
        rule.ventanaQuieta()
        pantalla.performTouchInput { click(Offset(titulo.boundsInRoot.center.x, titulo.boundsInRoot.top - 40f)) }
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(1, mandados.size)
    }

    @Test fun `P1 en la hoja, picar una opcion sin parar tampoco confirma con el toque que se resbala`() {
        hoja(pregunta)
        repeat(9) {
            boton(QUEDARSELOS).performClick()
            rule.mainClock.advanceTimeBy(300)
        }
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
        assertTrue(mandados.isEmpty())
        confirmar()
        assertEquals(listOf("KEEP"), mandados.map { it.deposit })
    }

    /** Codex ventanas r2 #1: falló sin internet, pasó el segundo, y siguen picando junto al botón cuando la red vuelve. */
    @Test fun `P1 picar junto al boton ya quieto tambien vuelve a empezar la espera`() {
        hoja(seDevuelve) { Result.failure(ReservationApiException(409, "Esto cambió. Revisa la reserva.")) }
        confirmar()
        rule.ventanaQuieta()
        boton(CONFIRMAR).assertIsEnabled()
        rule.rafagaQueAcabaEn(boton(CONFIRMAR))
        assertEquals(1, mandados.size)
        confirmar()
        assertEquals(2, mandados.size)
    }

    /** Codex ventanas r1 #2: el fallo vuelve a prender el botón debajo del dedo que sigue picando «Guardando…». */
    @Test fun `P1 una cancelacion que falla no se repite con el toque que sigue`() {
        val respuesta = CompletableDeferred<Result<Reservation?>>()
        hoja(seDevuelve) { respuesta.await() }
        confirmar()
        rule.mainClock.advanceTimeBy(3_000)
        boton(GUARDANDO).performClick()
        respuesta.complete(Result.failure(ReservationApiException(409, "Esto cambió. Revisa la reserva.")))
        rule.waitForIdle()
        boton(CONFIRMAR).performClick()
        rule.waitForIdle()
        assertEquals(1, mandados.size)
        confirmar()
        assertEquals("quien espera un segundo sí puede repetirla", 2, mandados.size)
    }

    @Test fun `P1 le dicen que cambio de hora y la relectura no llega - se cierra igual y la ficha lo dice`() {
        hojaSobreLaFicha(pregunta) { Result.failure(yaCambioDeHora) }
        coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        boton(QUEDARSELOS).performClick()
        confirmar()
        assertEquals(1, cierres)
        rule.onAllNodesWithText("La cita cambió de hora, pero no pudimos leer la nueva. Ciérrala y vuelve a abrirla.").assertCountEquals(1)
    }

    @Test fun `sin dinero que decidir el aviso no habla de dinero`() {
        hojaSobreLaFicha(cita)
        cambiaEnElServidor(cita.aLasDoce())
        laFichaDice(ANTES_DE_CANCELAR)
    }

    /** «Se le devuelven $300.00 a su tarjeta.»: ahí no se elige nada. */
    @Test fun `si se devuelve sin preguntar el aviso tampoco pide decidir, y en un restaurante dice reserva`() {
        giro = "RESTAURANT"
        hojaSobreLaFicha(seDevuelve)
        cambiaEnElServidor(seDevuelve.aLasDoce())
        laFichaDice("La reserva cambió de hora. Revísala antes de cancelarla.")
    }

    @Test fun `P1 cambia de hora a media cancelacion - espera la respuesta, y si se cancelo no avisa nada`() {
        val respuesta = CompletableDeferred<Result<Reservation?>>()
        hojaSobreLaFicha(pregunta) { respuesta.await() }
        boton(QUEDARSELOS).performClick()
        confirmar()
        cambiaEnElServidor(pregunta.aLasDoce())
        assertEquals("sigue abierta mientras va", true, abierta)
        boton(GUARDANDO).assertIsNotEnabled()

        respuesta.complete(Result.success(null)) // sin la reserva: no se sabe por ella que ya se canceló
        rule.waitForIdle()
        assertEquals("se cerró una vez", 1, cierres)
        rule.onNodeWithText("cambió de hora", substring = true).assertDoesNotExist()
    }

    @Test fun `P1 cambia de hora a media cancelacion y el SERVIDOR la rechaza - entonces se cierra y avisa`() {
        val respuesta = CompletableDeferred<Result<Reservation?>>()
        hojaSobreLaFicha(pregunta) { respuesta.await() }
        boton(QUEDARSELOS).performClick()
        confirmar()
        cambiaEnElServidor(pregunta.aLasDoce())
        respuesta.complete(Result.failure(yaCambioDeHora))
        laFichaDice(ANTES_DEL_DINERO)
    }

    /** Ya no hay nada que revisar antes de cancelarla: la hoja dice por qué no se puede. */
    @Test fun `la movieron y ademas ya llego - la hoja sigue abierta y dice por que`() {
        hojaSobreLaFicha(pregunta)
        cambiaEnElServidor(pregunta.aLasDoce().copy(status = ReservationStatus.CHECKED_IN))
        assertEquals(true, abierta)
        sale("El cliente ya llegó: ya no se puede cancelar.")
        boton(CONFIRMAR).assertIsNotEnabled()
    }

    @Test fun `si ya no se puede cancelar la hoja dice por que`() {
        rule.setContent { AvoqadoTheme { CancelReservationSheet({}, VenueDateTimeFormatter(reloj), vm) } }
        val textos = mapOf(
            ReservationStatus.CHECKED_IN to "El cliente ya llegó: ya no se puede cancelar.",
            ReservationStatus.CANCELLED to "Ya está cancelada.",
            ReservationStatus.COMPLETED to "Ya está completada.",
            ReservationStatus.NO_SHOW to "Ya está en «No se presentó».",
            ReservationStatus.PENDING to null,
            ReservationStatus.CONFIRMED to null,
        )
        for ((status, texto) in textos) {
            estado.update { it.copy(reservation = cita.copy(status = status)) }
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(1_100)
            boton(CONFIRMAR).run { if (texto == null) assertIsEnabled() else assertIsNotEnabled() }
            textos.values.filterNotNull().forEach { if (it == texto) sale(it) else noSale(it) }
        }
        // La acaba de cancelar ella misma: la hoja se está cerrando.
        estado.update { it.copy(reservation = cancelada, justCompletedAction = ReservationAction.CANCEL) }
        rule.waitForIdle()
        noSale("Ya está cancelada.")
    }

    @Test fun `P1 mientras lee no se puede confirmar, y si no se pudo leer lo dice y deja reintentar`() {
        val lectura = CompletableDeferred<Result<Reservation>>()
        coEvery { api.releer("r1") } coAnswers { lectura.await() }
        coEvery { api.cancel("r1", capture(mandados), any()) } returns Result.success(null)
        pintarLaHoja()
        sale("Cargando…")
        noSale(NO_PUDIMOS)
        boton(CONFIRMAR).assertIsNotEnabled().performClick()

        lectura.complete(Result.failure(SocketTimeoutException("timeout")))
        rule.waitForIdle()
        noSale("Cargando…")
        sale(NO_PUDIMOS)
        boton(CONFIRMAR).assertIsNotEnabled().performClick()
        assertTrue(mandados.isEmpty())

        coEvery { api.releer("r1") } returns Result.success(seDevuelve)
        boton("Reintentar").performClick()
        rule.waitForIdle()
        noSale(NO_PUDIMOS)
        sale(seLeDevuelven)
        boton(CONFIRMAR).assertIsNotEnabled().performClick() // recién leída: ese toque ya venía
        assertTrue(mandados.isEmpty())
        rule.ventanaQuieta()
        boton(CONFIRMAR).assertIsEnabled()
    }

    @Test fun `sin red, ademas de que no pudo leerla, dice que hace falta internet`() {
        val sinRed = "Sin conexión: para cancelarla necesitas internet. Inténtalo cuando regrese."
        val conectado = MutableStateFlow(true)
        every { red.isConnected } returns conectado
        coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
        pintarLaHoja()
        sale(NO_PUDIMOS)
        noSale(sinRed)

        conectado.value = false
        rule.waitForIdle()
        sale(NO_PUDIMOS)
        sale("Reintentar")
        sale(sinRed)
    }

    @Test fun `P1 se cancelo pero no se guardo que hacer con su dinero - la hoja lo dice y no se cierra`() {
        hoja(pregunta) { Result.success(cancelada) }
        boton(DEVOLVER).performClick()
        confirmar()
        assertEquals(true, abierta)
        sale("Reserva cancelada. No se guardó qué hacer con su dinero. Revisa cómo quedó.")
        boton(CONFIRMAR).assertIsNotEnabled()
    }

    @Test fun `que se manda al cancelar y al no venir`() {
        assertEquals(QueSeManda(), depositoAlCancelar(null, null))
        assertEquals(QueSeManda(), depositoAlCancelar(decide(null), KEEP))
        assertEquals(QueSeManda(), depositoAlCancelar(decide("UNO_NUEVO"), null))
        assertEquals(QueSeManda(REFUND), depositoAlCancelar(decide("REFUND"), null))
        assertEquals(QueSeManda(null, falta = true, listOf(REFUND)), depositoAlCancelar(decide("REFUND"), KEEP))
        assertEquals(QueSeManda(REFUND, falta = false, listOf(REFUND)), depositoAlCancelar(decide("REFUND"), REFUND))
        assertEquals(QueSeManda(null, falta = true, listOf(REFUND, KEEP)), depositoAlCancelar(pregunta.depositDecision, null))
        assertEquals(QueSeManda(KEEP, falta = false, listOf(REFUND, KEEP)), depositoAlCancelar(pregunta.depositDecision, KEEP))

        assertEquals(QueSeManda(), depositoAlNoVenir(null, null, puedeCancelar = true))
        assertEquals("sin permiso no se decide", QueSeManda(), depositoAlNoVenir(alNoVenir.depositDecision, KEEP, puedeCancelar = false))
        assertEquals(QueSeManda(null, falta = true, listOf(REFUND, KEEP)), depositoAlNoVenir(alNoVenir.depositDecision, null, puedeCancelar = true))
        assertEquals(QueSeManda(KEEP, falta = false, listOf(REFUND, KEEP)), depositoAlNoVenir(alNoVenir.depositDecision, KEEP, puedeCancelar = true))
        assertEquals(QueSeManda(), depositoAlNoVenir(DecisionDelDeposito(noShowOptions = listOf("UNO_NUEVO")), null, puedeCancelar = true))
    }

    // MARK: - «No se presentó» y «No vino», en la ficha

    private val estado = MutableStateFlow(ReservationDetailUiState(isLoading = false, reservation = cita, capability = todo))
    private val enLinea = MutableStateFlow(true)
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { isOnline } returns enLinea
        every { undo } returns siLlego
    }

    private fun ficha(r: Reservation, c: ReservationsCapability = todo) {
        estado.update { it.copy(reservation = r, capability = c) }
        rule.setContent {
            AvoqadoTheme {
                ReservationDetailScreen(
                    onClose = {}, onReschedule = {}, onCancel = { hojas++; encima = false }, formatter = VenueDateTimeFormatter(reloj), viewModel = vm,
                    estaEncima = { encima },
                )
            }
        }
    }
    private var hojas = 0
    private var encima = true

    private fun cambia(r: Reservation) {
        estado.update { it.copy(reservation = r) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_100)
        rule.waitForIdle()
    }

    private fun enVentana(texto: String) = hasText(texto) and hasAnyAncestor(isDialog())
    private fun botonDeLaVentana(texto: String) = rule.onNode(enVentana(texto) and hasClickAction())
    private fun sinVentana() = rule.onNode(isDialog()).assertDoesNotExist()

    @Test fun `sin dinero de por medio No se presento se marca con un toque, como hoy`() {
        ficha(cita)
        boton(NO_SE_PRESENTO).performClick()
        sinVentana()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW) }
    }

    @Test fun `P1 con dinero No se presento pregunta antes, y manda lo elegido una vez`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.onNode(enVentana("¿Confirmas que el cliente no se presentó?")).assertExists()
        rule.onNode(enVentana(A_LAS_DIEZ)).assertExists()
        rule.onNode(enVentana(queHacemos)).assertExists()
        nadaMarcado(2)
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).assertIsNotEnabled()

        botonDeLaVentana(QUEDARSELOS).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        sinVentana()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", contestaElAnticipo = false, cita.startsAt)) }
    }

    @Test fun `P1 una rafaga en la ventana de No se presento no la marca`() {
        ficha(alNoVenir, todo.copy(canCancel = false))
        boton(NO_SE_PRESENTO).performClick() // sin permiso de devolver no hay nada que elegir: un toque la confirma
        rule.rafagaQueAcabaEn(botonDeLaVentana(NO_SE_PRESENTO))
        verify(exactly = 0) { vm.runAction(any(), any()) }
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, any()) }
    }

    /** Codex ventanas r1 #3 y #4: el botón vuelve a prenderse, o la ventana ya dice otra cosa, y el toque que sigue era de antes. */
    @Test fun `P1 vuelve el internet o cambia su hora de fin con la ventana de No se presento abierta - espera otra vez`() {
        ficha(alNoVenir, todo.copy(canCancel = false))
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        enLinea.value = false
        rule.rafagaQueAcabaEn(botonDeLaVentana(NO_SE_PRESENTO))
        enLinea.value = true
        rule.waitForIdle()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.runAction(any(), any()) }

        rule.ventanaQuieta()
        estado.update { it.copy(reservation = it.reservation!!.copy(endsAt = "2026-04-29T17:30:00.000Z")) }
        rule.waitForIdle()
        rule.onNode(enVentana("$dia · 10:00 – 11:30")).assertExists()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.runAction(any(), any()) }

        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, any()) }
    }

    /** Codex ventanas r3 #1: elegir no renovaba la espera, y picar una opción sin parar dejaba el botón prendido. */
    @Test fun `P1 picar una opcion sin parar tampoco confirma con el toque que se resbala`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        repeat(9) {
            botonDeLaVentana(QUEDARSELOS).performClick()
            rule.mainClock.advanceTimeBy(300)
        }
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.runAction(any(), any()) }
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, cita.startsAt)) }
    }

    /** Lo que hace el botón al tocarlo, para tocar dos sin que la pantalla se pinte en medio. */
    private fun SemanticsNodeInteraction.alTocar() = fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    /** Codex ventanas r3 #2: el botón mandaba lo que estaba elegido al pintarse. */
    @Test fun `P1 se manda lo ultimo que eligio aunque la pantalla no se haya vuelto a pintar`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(DEVOLVER).performClick()
        rule.ventanaQuieta()
        val elegirOtra = botonDeLaVentana(QUEDARSELOS).alTocar()
        val confirmarla = botonDeLaVentana(NO_SE_PRESENTO).assertIsEnabled().alTocar()
        rule.runOnUiThread { elegirOtra(); confirmarla() }
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, cita.startsAt)) }
    }

    /** Codex ventanas r3 #3: con dos dedos salían las dos, y al cerrar una la otra ya estaba lista debajo. */
    @Test fun `P1 No vino y No se presento a la vez abren una sola ventana`() {
        ficha(alNoVenir)
        rule.ventanaQuieta()
        val noVino = boton(NO_VINO.texto).alTocar()
        val noSePresento = boton(NO_SE_PRESENTO).alTocar()
        rule.runOnUiThread { noVino(); noSePresento() }
        rule.waitForIdle()
        rule.onAllNodes(isDialog()).assertCountEquals(1)
        rule.ventanaQuieta()
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        sinVentana()
    }

    /** Codex ventanas r4 #2: con dos dedos salían la ventana y la hoja; la hoja se abre en otra pantalla, con la ficha todavía tomando toques. */
    @Test fun `P1 No se presento y Cancelar a la vez abren una sola, la del primer toque`() {
        ficha(alNoVenir)
        rule.ventanaQuieta()
        val cancelar = boton("Cancelar").alTocar()
        val noSePresento = boton(NO_SE_PRESENTO).alTocar()
        rule.runOnUiThread { cancelar(); noSePresento() }
        rule.waitForIdle()
        sinVentana()
        assertEquals("sólo la hoja", 1, hojas)

        encima = true // regresó de la hoja
        rule.runOnUiThread { noSePresento(); cancelar() }
        rule.waitForIdle()
        rule.onAllNodes(isDialog()).assertCountEquals(1)
        assertEquals("sólo la ventana", 1, hojas)
    }

    /** Codex ventanas r2 #3: el toque se descartaba en silencio y se mandaba lo elegido antes. */
    @Test fun `P1 cambiar de opinion justo al volver el internet cuenta, y se manda lo nuevo`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(DEVOLVER).performClick()
        enLinea.value = false
        rule.waitForIdle()
        enLinea.value = true
        rule.waitForIdle()
        botonDeLaVentana(QUEDARSELOS).performClick()
        rule.waitForIdle()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.runAction(any(), any()) }
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, cita.startsAt)) }
    }

    /** Codex ventanas r2 #4: decía «avísale tú», otra persona le puso su correo y ya dice «Se le avisa por correo». */
    @Test fun `P1 si cambia cualquier cosa de la reserva espera otra vez`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(QUEDARSELOS).performClick()
        estado.update { it.copy(reservation = it.reservation!!.copy(guestEmail = "ana@example.test")) }
        rule.waitForIdle()
        rule.onNode(enVentana("Se le avisa por correo")).assertExists()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.runAction(any(), any()) }
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, cita.startsAt)) }
    }

    @Test fun `en la ventana la fecha va separada de la pregunta, como en la hoja de cancelar`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        val fecha = rule.onNode(enVentana(A_LAS_DIEZ)).getUnclippedBoundsInRoot()
        val pregunta = rule.onNode(enVentana(queHacemos)).getUnclippedBoundsInRoot()
        assertEquals(16f, (pregunta.top - fecha.bottom).value, 1f)
    }

    @Test fun `P1 la reagendan con la ventana abierta - dice la hora nueva, borra lo elegido y manda esa`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(QUEDARSELOS).performClick()
        cambia(alNoVenir.aLasDoce())
        rule.onNode(enVentana(A_LAS_DOCE)).assertExists()
        rule.onNode(enVentana(A_LAS_DIEZ)).assertDoesNotExist()
        nadaMarcado(2)
        botonDeLaVentana(NO_SE_PRESENTO).assertIsNotEnabled()
        botonDeLaVentana(QUEDARSELOS).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        sinVentana()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento("KEEP", false, LAS_DOCE)) }
    }

    @Test fun `P1 No vino usa la misma ventana, y sin dinero que decidir la de siempre`() {
        ficha(alNoVenir)
        rule.mainClock.advanceTimeBy(1_100) // la pregunta sale un segundo en gris
        boton(NO_VINO.texto).performScrollTo().performClick()
        rule.onNode(enVentana(A_LAS_DIEZ)).assertExists()
        nadaMarcado(2)
        cambia(alNoVenir.aLasDoce()) // la movieron: se cierra, como las otras respuestas de la caja
        sinVentana()

        boton(NO_VINO.texto).performScrollTo().performClick()
        rule.onNode(enVentana(A_LAS_DOCE)).assertExists()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_VINO.texto).assertIsNotEnabled()
        botonDeLaVentana(DEVOLVER).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_VINO.texto).performClick()
        rule.waitForIdle()
        sinVentana()
        verify(exactly = 1) { vm.contestarAnticipo(NO_VINO, REFUND, LAS_DOCE) }

        cambia(alNoVenir.copy(depositDecision = alNoVenir.depositDecision!!.copy(noShowOptions = emptyList())))
        boton(NO_VINO.texto).performScrollTo().performClick()
        rule.onNode(enVentana(queHacemos)).assertDoesNotExist()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_VINO.texto).assertIsEnabled().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(NO_VINO, null, cita.startsAt) }
    }

    /** hz:0e9fdf20:D24, Codex código r1 #4: lo de la caja se decide después, pero la falta se marca sólo en la hora que se vio. */
    @Test fun `P1 No vino con lo que dejo en la caja dice que sigue, y lleva la hora que se vio`() {
        ficha(alNoVenir.copy(depositPaidWith = "CASH", depositDecision = alNoVenir.depositDecision!!.copy(noShowOptions = emptyList())))
        rule.mainClock.advanceTimeBy(1_100) // la pregunta sale un segundo en gris
        boton(NO_VINO.texto).performScrollTo().performClick()
        rule.onNode(enVentana(A_LAS_DIEZ)).assertExists()
        rule.onNode(enVentana("Dejó \$300.00 en efectivo. Después eliges si se le devuelven.")).assertExists()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_VINO.texto).assertIsEnabled().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(NO_VINO, null, cita.startsAt) }
    }

    @Test fun `P1 sin permiso de cancelar se marca y su dinero queda sin decidir`() {
        ficha(alNoVenir, todo.copy(canCancel = false))
        boton(NO_SE_PRESENTO).performClick()
        rule.onNode(enVentana("Sus \$300.00 quedan sin decidir: pide a un gerente que conteste en la reserva.")).assertExists()
        rule.onNode(enVentana(queHacemos)).assertDoesNotExist()
        rule.onAllNodes(isSelectable()).assertCountEquals(0)
        rule.ventanaQuieta()
        botonDeLaVentana(NO_SE_PRESENTO).assertIsEnabled().performClick()
        verify(exactly = 1) { vm.runAction(ReservationAction.NO_SHOW, ActionPayload.NoSePresento(null, contestaElAnticipo = false, cita.startsAt)) }
    }

    @Test fun `P1 No vino sin permiso de cancelar tambien lleva la hora que se vio`() {
        ficha(alNoVenir, todo.copy(canCancel = false))
        rule.mainClock.advanceTimeBy(1_100) // la pregunta sale un segundo en gris
        boton(NO_VINO.texto).performScrollTo().performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(NO_VINO.texto).assertIsEnabled().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(NO_VINO, null, cita.startsAt) }
    }

    /** Otra persona contestó con la ventana abierta: ya no queda nada sin decidir. */
    @Test fun `sin permiso de cancelar y ya sin nada que decidir no dice que queda sin decidir`() {
        ficha(alNoVenir, todo.copy(canCancel = false))
        boton(NO_SE_PRESENTO).performClick()
        cambia(alNoVenir.copy(depositStatus = DepositStatus.FORFEITED, depositDecision = DecisionDelDeposito("300")))
        botonDeLaVentana(NO_SE_PRESENTO).assertIsEnabled()
        rule.onNodeWithText("sin decidir", substring = true).assertDoesNotExist()
    }

    @Test fun `P1 abrir, marcar, cerrar y abrir - nada marcado`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        botonDeLaVentana(DEVOLVER).performClick()
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick() // la ficha tiene la suya
        rule.waitForIdle()
        sinVentana()
        boton(NO_SE_PRESENTO).performClick()
        rule.ventanaQuieta()
        nadaMarcado(2)
        botonDeLaVentana(NO_SE_PRESENTO).assertIsNotEnabled()
        verify(exactly = 0) { vm.runAction(any(), any()) }
    }

    @Test fun `P1 con la ventana abierta otro aparato marca la llegada - se cierra y no reaparece`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.onNode(isDialog()).assertExists()
        cambia(alNoVenir.copy(status = ReservationStatus.CHECKED_IN))
        sinVentana()
        cambia(alNoVenir) // allá deshicieron la llegada
        sinVentana()
    }

    @Test fun `sin red la ventana lo dice y no deja marcar`() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        botonDeLaVentana(QUEDARSELOS).performClick()
        enLinea.value = false
        rule.waitForIdle()
        rule.onNode(enVentana("Sin conexión: para marcar «No se presentó» necesitas internet. Inténtalo cuando regrese.")).assertExists()
        botonDeLaVentana(NO_SE_PRESENTO).assertIsNotEnabled()
    }

    // MARK: - Cabe

    private fun cabe(boton: String, dentroDe: SemanticsMatcher, botonFijo: Boolean) {
        val alBoton = rule.onNode(hasText(boton) and hasClickAction() and dentroDe)
        if (botonFijo) alBoton.seVeEntero(boton) // a la vista sin deslizar
        mapOf(DEVOLVER to "A su tarjeta. No se puede deshacer", QUEDARSELOS to "No tiene correo: avísale tú").forEach { (texto, detalle) ->
            val renglon = rule.onNode(hasText(texto) and isSelectable() and dentroDe)
            renglon.performScrollTo()
            renglon.seVeEntero(texto)
            rule.textoCompleto(texto, dentroDe)
            rule.textoCompleto(detalle, dentroDe)
        }
        if (!botonFijo) alBoton.performScrollTo()
        alBoton.seVeEntero(boton)
        rule.textoCompleto(boton, dentroDe and hasAnyAncestor(hasClickAction())) // el título de la ventana dice lo mismo
    }

    private val enCualquiera = SemanticsMatcher("en la pantalla") { true }

    /** Sin deslizar: lo que se decide es de esa hora. */
    private fun seVeLaHora(dentroDe: SemanticsMatcher) {
        rule.onNode(hasText(A_LAS_DIEZ) and dentroDe).seVeEntero(A_LAS_DIEZ)
        rule.textoCompleto(A_LAS_DIEZ, dentroDe)
    }

    private fun cabeLaHoja() { hoja(pregunta); seVeLaHora(enCualquiera); cabe(CONFIRMAR, enCualquiera, botonFijo = true) }
    private fun cabeLaVentana() {
        ficha(alNoVenir)
        boton(NO_SE_PRESENTO).performClick()
        rule.waitForIdle()
        seVeLaHora(hasAnyAncestor(isDialog()))
        cabe(NO_SE_PRESENTO, hasAnyAncestor(isDialog()), botonFijo = true)
    }
    private fun cabeLaFicha() {
        ficha(cita.copy(status = ReservationStatus.NO_SHOW, depositDecision = DecisionDelDeposito("300", listOf("REFUND", "KEEP", "NOT_CHARGED"))))
        cabe("Guardar respuesta", enCualquiera, botonFijo = false)
    }

    @Test @Config(qualifiers = "w1005dp-h552dp-land") fun `cabe la hoja en la PC`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaHoja() }
    @Test @Config(qualifiers = "w1005dp-h552dp-land") fun `cabe la ventana en la PC`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaVentana() }
    @Test @Config(qualifiers = "w1005dp-h552dp-land") fun `cabe la ficha en la PC`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaFicha() }
    @Test @Config(qualifiers = "w360dp-h640dp") fun `cabe la hoja en un telefono`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaHoja() }
    @Test @Config(qualifiers = "w360dp-h640dp") fun `cabe la ventana en un telefono`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaVentana() }
    @Test @Config(qualifiers = "w360dp-h640dp") fun `cabe la ficha en un telefono`() { RuntimeEnvironment.setFontScale(1.3f); cabeLaFicha() }
    @Test @Config(qualifiers = "w800dp-h360dp-land") fun `cabe la hoja acostada`() = cabeLaHoja()
    @Test @Config(qualifiers = "w800dp-h360dp-land") fun `cabe la ventana acostada`() = cabeLaVentana()
    @Test @Config(qualifiers = "w800dp-h360dp-land") fun `cabe la ficha acostada`() = cabeLaFicha()
}

/** Se ve entero: ni la pantalla ni lo que se desliza le quitan un pedazo. */
internal fun SemanticsNodeInteraction.seVeEntero(que: String) {
    val nodo = fetchSemanticsNode()
    val visto = nodo.boundsInRoot
    val raiz = nodo.layoutInfo.coordinates.findRootCoordinates().size
    assertEquals("$que: alto", nodo.size.height.toFloat(), visto.height, 1f)
    assertEquals("$que: ancho", nodo.size.width.toFloat(), visto.width, 1f)
    assertTrue("$que se sale: $visto de $raiz", visto.top >= -1 && visto.left >= -1 && visto.bottom <= raiz.height + 1 && visto.right <= raiz.width + 1)
}

/** `hasVisualOverflow` no sirve (ver `BotonesDeLaCitaPantallaTest`). Puede bajar de renglón, pero no partir una palabra ni perder alto. */
internal fun ComposeTestRule.textoCompleto(texto: String, dentroDe: SemanticsMatcher) {
    val medidas = mutableListOf<TextLayoutResult>()
    onNode(hasText(texto) and dentroDe, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medidas) }
    val m = medidas.single()
    assertTrue("«$texto» sale cortado", m.size.width >= m.multiParagraph.intrinsics.minIntrinsicWidth && m.size.height >= m.multiParagraph.height - 1)
}
