package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.model.CuentaSinAnticipo
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.ReservationStatus.CHECKED_IN
import com.avoqado.pos.reservations.data.model.ReservationStatus.COMPLETED
import com.avoqado.pos.reservations.data.model.ReservationStatus.CONFIRMED
import com.avoqado.pos.reservations.data.model.ReservationStatus.NO_SHOW
import com.avoqado.pos.reservations.data.model.ReservationStatus.PENDING
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.NO_VINO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.SOLO_LO_QUE_FALTABA
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODAVIA_NO
import com.avoqado.pos.reservations.presentation.detail.RespuestaDelAnticipo.TODO
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.coVerify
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
import java.time.Instant

/** hz:0e9fdf20:D1 · «¿Qué pasó en la caja?» en la ficha: qué se puede contestar, qué se confirma y qué se apaga mientras va en camino. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1600dp")
class PreguntaDelAnticipoPanelTest {
    @get:Rule val rule = createComposeRule()

    private val todo = ReservationsCapability(true, true, true, true)
    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...",
        depositAmount = "300", depositStatus = DepositStatus.PAID, depositRequestedAt = "2026-04-28T09:00:00.000Z",
        depositQuestion = PreguntaDelAnticipo("300"),
    )
    private fun Reservation.conCuentaSinAnticipo() = copy(depositQuestion = PreguntaDelAnticipo("300", CuentaSinAnticipo("o1", "RES-77")))

    private val estado = MutableStateFlow(ReservationDetailUiState(isLoading = false, reservation = cita, capability = todo))
    private val enLinea = MutableStateFlow(true)
    private val undoUi = MutableStateFlow(UndoNoShowFlow.Ui())
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns undoUi }
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { cosa } returns "cita"
        every { isOnline } returns enLinea
        every { undo } returns siLlego
        every { consumeJustCompleted() } answers { estado.update { it.copy(justCompletedAction = null) } }
    }

    private fun pintar(r: Reservation = cita, c: ReservationsCapability = todo, asentada: Boolean = true) {
        estado.update { it.copy(reservation = r, capability = c) }
        rule.setContent {
            AvoqadoTheme {
                ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
            }
        }
        if (asentada) rule.mainClock.advanceTimeBy(1_100) // al salir, un segundo en gris
    }

    private fun ficha(r: Reservation) {
        estado.update { it.copy(reservation = r) }
        rule.waitForIdle()
    }

    private val titulo = "Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?"
    private fun boton(texto: String): SemanticsNodeInteraction = rule.onNode(hasText(texto) and hasClickAction())
    private fun cerrarLaVentana() {
        rule.ventanaQuieta() // la ✕ también espera
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
    }
    private val SI_LE_COBRARON_TODO = "Si ya le cobraron todo, pide a un gerente que conteste."
    /** La ventana sale un segundo en gris. */
    private fun enLaVentana(texto: String): SemanticsNodeInteraction {
        rule.ventanaQuieta()
        return deLaVentana(texto)
    }
    private fun deLaVentana(texto: String) = rule.onNode(hasText(texto) and hasClickAction() and hasAnyAncestor(isDialog()))

    // MARK: - Qué se puede contestar

    @Test fun `las respuestas dependen de como va la cita y de lo que puede cada quien`() {
        fun posibles(s: ReservationStatus, c: ReservationsCapability = todo, r: Reservation = cita) = respuestasPosibles(r.copy(status = s), c)

        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO, NO_VINO), posibles(PENDING))
        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO, NO_VINO), posibles(CONFIRMED))
        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO), posibles(CHECKED_IN))
        assertEquals(listOf(SOLO_LO_QUE_FALTABA, TODO), posibles(COMPLETED))
        assertEquals(listOf(SOLO_LO_QUE_FALTABA, TODO), posibles(NO_SHOW))
        assertEquals(listOf(SOLO_LO_QUE_FALTABA, TODO), posibles(CHECKED_IN, r = cita.conCuentaSinAnticipo()))

        assertEquals(listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, NO_VINO), posibles(CONFIRMED, todo.copy(canCancel = false)))
        assertEquals(emptyList<RespuestaDelAnticipo>(), posibles(CONFIRMED, todo.copy(canUpdate = false)))
        assertEquals("el SERVIDOR no pregunta", emptyList<RespuestaDelAnticipo>(), posibles(CONFIRMED, r = cita.copy(depositQuestion = null)))
    }

    @Test fun `las cuatro con su renglon, y las dos primeras se mandan al tocarlas`() {
        pintar()
        rule.onNodeWithText(titulo).assertExists()
        rule.onNodeWithText("Se marca su llegada y su cuenta sale con el anticipo descontado").assertExists()
        rule.onNodeWithText("Se marca su llegada. No se cobra ni se devuelve nada").assertExists()
        rule.onNodeWithText("Se le regresan \$300.00 a su tarjeta").assertExists()
        rule.onNodeWithText("Se marca «No se presentó»").assertExists()

        boton("Todavía no le cobramos").performScrollTo().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(TODAVIA_NO) }
        boton("Le cobramos sólo lo que faltaba").performScrollTo().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(SOLO_LO_QUE_FALTABA) }
        verify(exactly = 0) { vm.runAction(any(), any()) }
    }

    @Test fun `P1 devolver y No vino preguntan antes, y nada sale hasta confirmar`() {
        pintar()
        boton("Le cobramos todo").performScrollTo().performClick()
        rule.onNodeWithText("Se le regresan \$300.00 a su tarjeta. Sólo si ya pagó completo.").assertExists()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
        enLaVentana("Le cobramos todo").performClick()
        verify(exactly = 1) { vm.contestarAnticipo(TODO) }
        rule.onNode(isDialog()).assertDoesNotExist()

        boton("No vino").performScrollTo().performClick()
        rule.onNodeWithText("¿Confirmas que el cliente no se presentó?").assertExists()
        verify(exactly = 0) { vm.contestarAnticipo(NO_VINO, null, cita.startsAt) }
        enLaVentana("No vino").performClick()
        verify(exactly = 1) { vm.contestarAnticipo(NO_VINO, null, cita.startsAt) }
    }

    /** Desde «No se presentó» las dos corrigen la llegada, y esa llegada ya no se deshace. */
    @Test fun `desde No se presento las dos preguntan y dicen que ya no se deshace`() {
        pintar(cita.copy(status = NO_SHOW))
        boton("Le cobramos sólo lo que faltaba").performScrollTo().performClick()
        rule.onNodeWithText("Se marca su llegada. No se cobra ni se devuelve nada. Su llegada ya no se podrá deshacer.").assertExists()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
        enLaVentana("Le cobramos sólo lo que faltaba").performClick()
        verify(exactly = 1) { vm.contestarAnticipo(SOLO_LO_QUE_FALTABA) }

        boton("Le cobramos todo").performScrollTo().performClick()
        rule.onNodeWithText("Se le regresan \$300.00 a su tarjeta. Sólo si ya pagó completo. Su llegada ya no se podrá deshacer.").assertExists()
    }

    @Test fun `su cuenta salio sin descontarlo - lo dice, y Deshacer llegada solo si esa persona tiene ese boton`() {
        val seAbrio = "Su cuenta RES-77 se abrió sin descontar el anticipo."
        val conQue = "$seAbrio Si todavía no le cobras, toca «Deshacer llegada» y vuelve a marcarla"
        pintar(cita.conCuentaSinAnticipo().copy(status = CHECKED_IN))
        rule.onNodeWithText(conQue).assertExists()
        rule.onNodeWithText("Todavía no le cobramos").assertDoesNotExist()

        ficha(cita.conCuentaSinAnticipo().copy(status = COMPLETED))
        rule.onNodeWithText(seAbrio).assertExists()
        ficha(cita.conCuentaSinAnticipo().copy(status = CHECKED_IN, checkInMethod = "PASS"))
        rule.onNodeWithText(seAbrio).assertExists()
    }

    /**
     * hz:0e9fdf20:D4: el SERVIDOR no dejó deshacer la llegada porque esa cuenta ya tiene un pago. No le sugiere «Le cobramos todo»: si ya le
     * regresaron una parte en Transacciones, el cliente recibiría dos veces su anticipo (Codex, caja r8 #1).
     */
    @Test fun `su cuenta ya tiene un pago - en vez de deshacer dice donde cobrar lo que falta, sin elegirle la respuesta`() {
        val yaTiene = "Su cuenta RES-77 se abrió sin descontar el anticipo. Ya tiene un pago y su llegada ya no se puede deshacer"
        val r = cita.conCuentaSinAnticipo().copy(status = CHECKED_IN, unpaidOrder = CuentaSinCobrar("o1", "RES-77", 20000))
        estado.update { it.copy(noSeDeshace = "o1") }
        pintar(r)
        rule.onNodeWithText("$yaTiene: cobra lo que falta en Más › Cuentas y contesta aquí qué pasó").assertExists()

        ficha(r.copy(unpaidOrder = CuentaSinCobrar("o1", "RES-77", 20000, isTableOrder = true)))
        rule.onNodeWithText("$yaTiene: cobra lo que falta en Mesas, en un aparato que esté en ese modo y contesta aquí qué pasó").assertExists()
        // Otra caja terminó de cobrarla.
        ficha(r.copy(unpaidOrder = null))
        rule.onNodeWithText("$yaTiene: contesta aquí qué pasó").assertExists()
        // Quien no puede devolver no tiene esa respuesta: abajo se lo manda con un gerente.
        ficha(r)
        estado.update { it.copy(capability = todo.copy(canCancel = false)) }
        rule.waitForIdle()
        rule.onNodeWithText("$yaTiene: cobra lo que falta en Más › Cuentas y contesta aquí qué pasó").assertExists()
        rule.onNodeWithText(SI_LE_COBRARON_TODO).assertExists()
        // Se deshizo y se marcó otra vez: es otra cuenta.
        ficha(r.copy(depositQuestion = PreguntaDelAnticipo("300", CuentaSinAnticipo("o2", "RES-78"))))
        rule.onNodeWithText("Su cuenta RES-78 se abrió sin descontar el anticipo. Si todavía no le cobras, toca «Deshacer llegada» y vuelve a marcarla").assertExists()
    }

    @Test fun `P1 Cobrar, que sale donde estaba la pregunta, no toma los toques que ya venian`() {
        val conCuenta = cita.copy(status = CHECKED_IN, depositQuestion = null, unpaidOrder = CuentaSinCobrar("o1", "RES-77", 50000))
        rule.mainClock.autoAdvance = false
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.CHECK_IN, respuestaElegida = TODAVIA_NO) }
        rule.mainClock.advanceTimeBy(3_000)
        estado.update { it.copy(pendingAction = null, reservation = conCuenta) }
        rule.mainClock.advanceTimeBy(100)
        repeat(6) {
            boton("Cobrar \$500.00").performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        coVerify(exactly = 0) { vm.sePuedeCobrar(any()) }
        rule.mainClock.advanceTimeBy(1_100)
        boton("Cobrar \$500.00").performClick()
        rule.mainClock.advanceTimeBy(100)
        coVerify(exactly = 1) { vm.sePuedeCobrar(any()) }
    }

    @Test fun `Cobrar que ya estaba al abrir la ficha no espera`() {
        rule.mainClock.autoAdvance = false
        pintar(cita.copy(status = CHECKED_IN, depositQuestion = null, unpaidOrder = CuentaSinCobrar("o1", "RES-77", 50000)), asentada = false)
        rule.mainClock.advanceTimeBy(100)
        boton("Cobrar \$500.00").assertIsEnabled()
    }

    @Test fun `sin permiso de editar no hay botones y manda con un gerente`() {
        pintar(cita.conCuentaSinAnticipo().copy(status = CHECKED_IN, unpaidOrder = CuentaSinCobrar("o1", "RES-77", 50000)), todo.copy(canUpdate = false))
        rule.onNodeWithText(titulo).assertExists()
        rule.onNodeWithText("Pide a un gerente que conteste").assertExists()
        rule.onNodeWithText("Su cuenta RES-77 se abrió sin descontar el anticipo.").assertExists()
        rule.onNodeWithText("Cobrar \$500.00").assertDoesNotExist()
        for (r in RespuestaDelAnticipo.entries) rule.onNodeWithText(r.texto).assertDoesNotExist()
        rule.onNodeWithText(SI_LE_COBRARON_TODO).assertDoesNotExist()
    }

    @Test fun `quien edita pero no puede devolver contesta lo demas, y si ya le cobraron todo lo manda con un gerente`() {
        pintar(c = todo.copy(canCancel = false))
        rule.onNodeWithText(SI_LE_COBRARON_TODO).assertExists()
        rule.onNodeWithText(TODO.texto).assertDoesNotExist()
        for (r in listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, NO_VINO)) boton(r.texto).assertIsEnabled()

        estado.update { it.copy(capability = todo) }
        rule.waitForIdle()
        rule.onNodeWithText(SI_LE_COBRARON_TODO).assertDoesNotExist()
        boton(TODO.texto).assertExists()
    }

    // MARK: - Lo que se confirma antes

    /** Pintada a 61 minutos y tocada a 60, sin que la ficha se repinte en medio (y al revés): manda el reloj del toque. */
    @Test fun `P1 a mas de una hora de su cita confirma antes, y lo decide el reloj del toque, no el de cuando se pinto`() {
        val empieza = Instant.parse(cita.startsAt)
        var ahora = empieza.minusSeconds(61 * 60)
        val contestadas = mutableListOf<RespuestaDelAnticipo>()
        rule.setContent {
            AvoqadoTheme {
                PreguntaDelAnticipoPanel(estado.collectAsState().value, isOnline = true, ocupada = false, formatter = VenueDateTimeFormatter(reloj), hayDedo = mutableStateOf(false), ahora = { ahora.toEpochMilli() }) { contestadas += it }
            }
        }
        rule.mainClock.advanceTimeBy(1_100)
        ahora = empieza.minusSeconds(60 * 60)
        boton(TODAVIA_NO.texto).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(listOf(TODAVIA_NO), contestadas)

        ahora = empieza.minusSeconds(60 * 60 + 1)
        boton(TODAVIA_NO.texto).performClick()
        rule.onNodeWithText("Se marca su llegada ahora y se abre su cuenta. Su cita es a las 10:00").assertExists()
        assertEquals("nada sale hasta confirmar", 1, contestadas.size)
        enLaVentana(TODAVIA_NO.texto).performClick()
        assertEquals(listOf(TODAVIA_NO, TODAVIA_NO), contestadas)

        // Ya llegó: no hay llegada que marcar antes de tiempo.
        estado.update { it.copy(reservation = cita.copy(status = CHECKED_IN)) }
        rule.mainClock.advanceTimeBy(1_100)
        boton(TODAVIA_NO.texto).performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(3, contestadas.size)
    }

    @Test fun `P1 la ventana dice la hora de su cita como en su renglon, y si la mueven se cierra`() {
        val en2Horas = cita.copy(status = PENDING, startsAt = Instant.now().plusSeconds(2 * 3600).toString())
        val dice = "Se marca su llegada ahora y se abre su cuenta. Su cita es a las ${VenueDateTimeFormatter(reloj).formatTime(en2Horas.startsAt)}"
        pintar(en2Horas)
        boton(TODAVIA_NO.texto).performScrollTo().performClick()
        rule.onNodeWithText(dice).assertExists()

        ficha(en2Horas.copy(startsAt = Instant.now().plusSeconds(5 * 3600).toString()))
        rule.onNode(isDialog()).assertDoesNotExist()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
    }

    @Test fun `lo que ya no tiene regreso se confirma y lo dice`() {
        pintar(cita.copy(status = COMPLETED))
        for (r in listOf(cita.copy(status = COMPLETED), cita.copy(status = CHECKED_IN, checkInMethod = "PASS"))) {
            ficha(r)
            rule.mainClock.advanceTimeBy(1_100)
            boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
            rule.onNodeWithText("No se cobra ni se devuelve nada. Esta respuesta ya no se podrá cambiar.").assertExists()
            verify(exactly = 0) { vm.contestarAnticipo(any()) }
            cerrarLaVentana()
            boton(TODO.texto).performScrollTo().performClick()
            rule.onNodeWithText("Se le regresan \$300.00 a su tarjeta. Sólo si ya pagó completo. Esta respuesta ya no se podrá cambiar.").assertExists()
            cerrarLaVentana()
        }
        // Con «Deshacer llegada» a la mano sí tiene regreso: un toque.
        ficha(cita.copy(status = CHECKED_IN))
        rule.mainClock.advanceTimeBy(1_100)
        boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(SOLO_LO_QUE_FALTABA) }
        boton(TODO.texto).performScrollTo().performClick()
        rule.onNodeWithText("Se le regresan \$300.00 a su tarjeta. Sólo si ya pagó completo.").assertExists()
    }

    @Test fun `si ya llego no promete marcar su llegada`() {
        pintar(cita.copy(status = CHECKED_IN))
        rule.onNodeWithText("Su cuenta sale con el anticipo descontado").assertExists()
        rule.onNodeWithText("No se cobra ni se devuelve nada").assertExists()
        ficha(cita.copy(status = COMPLETED))
        rule.onNodeWithText("No se cobra ni se devuelve nada").assertExists()
        ficha(cita.copy(status = NO_SHOW)) // ahí contestar sí corrige su llegada
        rule.onNodeWithText("Se marca su llegada. No se cobra ni se devuelve nada").assertExists()
    }

    /** La ventana dice lo que iba a pasar al tocar: si otro aparato movió la cita, eso ya no es cierto. */
    @Test fun `P1 otro aparato cambia la cita con la ventana abierta - se cierra aunque la respuesta siga en la lista`() {
        pintar()
        boton(TODO.texto).performScrollTo().performClick()
        rule.onNode(isDialog()).assertExists()
        ficha(cita.copy(status = NO_SHOW))
        rule.onNode(isDialog()).assertDoesNotExist()
        boton(TODO.texto).assertExists()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
    }

    @Test fun `sin el monto o con uno que no se lee la pregunta sale igual, sin inventar una cantidad`() {
        pintar(cita.copy(depositQuestion = PreguntaDelAnticipo(null)))
        rule.onNodeWithText("Anticipo sin usar · ¿Qué pasó en la caja?").assertExists()
        rule.onNodeWithText("Se le regresa a su tarjeta").assertExists()
        ficha(cita.copy(depositQuestion = PreguntaDelAnticipo("N/A")))
        rule.onNodeWithText("Anticipo sin usar · ¿Qué pasó en la caja?").assertExists()
        ficha(cita.copy(depositQuestion = PreguntaDelAnticipo("300.5")))
        rule.onNodeWithText("Anticipo sin usar: \$300.50 · ¿Qué pasó en la caja?").assertExists()
    }

    @Test fun `con un SERVIDOR anterior la ficha se ve como hoy`() {
        pintar(cita.copy(depositQuestion = null, depositRequestedAt = null))
        rule.onNodeWithText("¿Qué pasó en la caja?", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Pide a un gerente que conteste").assertDoesNotExist()
        for (r in RespuestaDelAnticipo.entries) rule.onNodeWithText(r.texto).assertDoesNotExist()
    }

    // MARK: - Mientras va en camino

    /** El hueco que se encontró en el panel: con una respuesta en vuelo, «Marcar llegada» abría una cuenta de más. */
    @Test fun `P1 con una respuesta en camino se apagan las demas y los botones que cambian la cita`() {
        pintar()
        for (cual in listOf(TODAVIA_NO, SOLO_LO_QUE_FALTABA, TODO, NO_VINO)) {
            estado.update { it.copy(pendingAction = cual.accion, respuestaElegida = cual) }
            rule.waitForIdle()
            rule.onAllNodesWithText("Guardando…").assertCountEquals(1) // la tocada, y nadie más dice que guarda
            for (otra in RespuestaDelAnticipo.entries - cual) boton(otra.texto).assertIsNotEnabled()
            boton("Guardando…").assertIsNotEnabled()
            for (deLaBarra in listOf("Marcar llegada", "No se presentó", "Reagendar", "Editar", "Cancelar")) boton(deLaBarra).assertIsNotEnabled()
        }
    }

    @Test fun `P1 con una respuesta en camino tampoco se deshace la llegada, ni se cobra, ni se corrige el No se presento`() {
        val debe = CuentaSinCobrar("o1", "RES-77", 50000)
        pintar(cita.copy(status = CHECKED_IN, unpaidOrder = debe))
        boton("↩︎ Deshacer llegada").assertIsEnabled()
        estado.update { it.copy(pendingAction = TODO.accion, respuestaElegida = TODO) }
        rule.waitForIdle()
        boton("↩︎ Deshacer llegada").assertIsNotEnabled()
        boton("Cobrar \$500.00").assertIsNotEnabled()
        boton("Completar").assertIsNotEnabled()

        ficha(cita.copy(status = NO_SHOW))
        boton("↩︎ Sí llegó").assertIsNotEnabled()
    }

    @Test fun `al reves tambien - con la barra o Si llego en camino no se contesta`() {
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.CHECK_IN) }
        rule.waitForIdle()
        for (r in RespuestaDelAnticipo.entries) boton(r.texto).assertIsNotEnabled()

        estado.update { it.copy(pendingAction = null, reservation = cita.copy(status = NO_SHOW)) }
        rule.mainClock.advanceTimeBy(1_100)
        boton(TODO.texto).assertIsEnabled()
        undoUi.update { it.copy(busyId = "r1") }
        rule.waitForIdle()
        boton(TODO.texto).assertIsNotEnabled()
    }

    /** Al irse «Todavía no…» las demás suben: un toque impaciente no debe caer en otra respuesta. */
    @Test fun `P1 si cambian las respuestas se quedan un segundo en gris`() {
        pintar(cita.copy(status = CHECKED_IN))
        boton(SOLO_LO_QUE_FALTABA.texto).assertIsEnabled()
        rule.mainClock.autoAdvance = false
        estado.update { it.copy(reservation = cita.conCuentaSinAnticipo().copy(status = CHECKED_IN)) }
        rule.mainClock.advanceTimeBy(200)
        boton(SOLO_LO_QUE_FALTABA.texto).assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(1_200)
        boton(SOLO_LO_QUE_FALTABA.texto).assertIsEnabled()
    }

    /** CPAD, 27-dic: «Cobrar» relee, su pago ya entró y la pregunta sale en ese lugar: el siguiente toque la contestó y abrió el cobro completo. */
    @Test fun `P1 la pregunta que sale donde estaba Cobrar no toma los toques que ya venian`() {
        val llego = cita.conCuentaSinAnticipo().copy(status = CHECKED_IN)
        pintar(llego.copy(depositQuestion = null))
        ficha(llego)
        repeat(12) {
            boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        verify(exactly = 0) { vm.contestarAnticipo(any()) }

        rule.mainClock.advanceTimeBy(1_100)
        boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(SOLO_LO_QUE_FALTABA) }
    }

    @Test fun `P1 al abrir la ficha con la pregunta tampoco`() {
        pintar(cita.copy(status = CHECKED_IN), asentada = false)
        boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
        rule.mainClock.advanceTimeBy(1_100)
        boton(SOLO_LO_QUE_FALTABA.texto).performScrollTo().performClick()
        verify(exactly = 1) { vm.contestarAnticipo(SOLO_LO_QUE_FALTABA) }
    }

    /** El botón de la ventana se llama igual y puede salir debajo del dedo: devuelve dinero. */
    @Test fun `P1 el toque que abre la ventana no la confirma`() {
        pintar()
        boton(TODO.texto).performScrollTo().performClick()
        repeat(6) {
            deLaVentana(TODO.texto).performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
        enLaVentana(TODO.texto).performClick()
        verify(exactly = 1) { vm.contestarAnticipo(TODO) }
    }

    /** Antes sólo contaban los toques que caían en el botón: los de al lado dejaban pasar el segundo y el último la confirmaba. */
    @Test fun `P1 una rafaga junto al boton de la ventana tampoco la confirma`() {
        pintar()
        boton(TODO.texto).performScrollTo().performClick()
        rule.rafagaQueAcabaEn(deLaVentana(TODO.texto))
        verify(exactly = 0) { vm.contestarAnticipo(any(), any(), any()) }
        enLaVentana(TODO.texto).performClick()
        verify(exactly = 1) { vm.contestarAnticipo(TODO, any(), any()) }
    }

    /** Codex ventanas r1 #3: sin red el botón sale en gris, y al volver se prendía bajo el dedo que seguía picando. */
    @Test fun `P1 vuelve el internet mientras pican la ventana - no la confirma`() {
        pintar()
        boton(TODO.texto).performScrollTo().performClick()
        rule.ventanaQuieta()
        enLinea.value = false
        rule.rafagaQueAcabaEn(deLaVentana(TODO.texto))
        enLinea.value = true
        rule.waitForIdle()
        deLaVentana(TODO.texto).performClick()
        rule.waitForIdle()
        verify(exactly = 0) { vm.contestarAnticipo(any(), any(), any()) }
        enLaVentana(TODO.texto).performClick()
        verify(exactly = 1) { vm.contestarAnticipo(TODO, any(), any()) }
    }

    /** hz:0e9fdf20:D5: una respuesta con aviso conserva la pregunta de antes, y su banco ya retiró ese dinero. */
    @Test fun `P1 lo que ya decidio su banco no se contesta aqui, aunque siga la pregunta de antes`() {
        pintar()
        ficha(cita.copy(depositStatus = DepositStatus.DISPUTED))
        rule.onNodeWithText("¿Qué pasó en la caja?", substring = true).assertDoesNotExist()
        rule.onNodeWithText(TODO.texto).assertDoesNotExist()
        for (r in listOf(cita.copy(depositStatus = DepositStatus.DISPUTED), cita.copy(depositStatus = DepositStatus.REFUNDED))) {
            assertEquals(emptyList<RespuestaDelAnticipo>(), respuestasPosibles(r, todo))
            val decide = DecisionDelDeposito("300", listOf("REFUND", "KEEP", "SETTLED"))
            assertEquals(emptyList<DestinoDelDeposito>(), destinosPosibles(r.copy(status = NO_SHOW, depositDecision = decide), todo))
        }
    }

    @Test fun `sin red salen apagadas y dicen por que`() {
        enLinea.value = false
        pintar()
        for (r in RespuestaDelAnticipo.entries) boton(r.texto).assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para contestar qué pasó con el anticipo necesitas internet. Inténtalo cuando regrese.").assertExists()
    }

    @Test fun `P1 otro aparato contesta con la pregunta abierta - el panel y su ventana se cierran solos`() {
        pintar()
        boton("No vino").performScrollTo().performClick()
        rule.onNode(isDialog()).assertExists()
        // Otro aparato marcó la llegada: «No vino» ya no aplica, aunque siga la pregunta.
        ficha(cita.copy(status = CHECKED_IN))
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithText(titulo).assertExists()

        rule.mainClock.advanceTimeBy(1_100)
        boton("Le cobramos todo").performScrollTo().performClick()
        rule.onNode(isDialog()).assertExists()
        // Otro aparato ya contestó.
        ficha(cita.copy(status = CHECKED_IN, depositQuestion = null, depositSettledAt = "2026-04-29T18:00:00.000Z"))
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithText(titulo).assertDoesNotExist()
        verify(exactly = 0) { vm.contestarAnticipo(any()) }
        // Codex ventanas r4 #1: la ventana se iba con el recuadro sin avisar, y «Cobrar» y «Deshacer llegada» quedaban prendidos sin hacer nada.
        boton("↩︎ $DESHACER_LLEGADA").performScrollTo().performClick()
        rule.onNode(isDialog()).assertExists()
    }

    // MARK: - Al terminar

    @Test fun `al terminar dice en que quedo el dinero, nunca un listo a secas`() {
        val contestada = cita.copy(status = CHECKED_IN, depositQuestion = null, depositSettledAt = "2026-04-29T18:00:00.000Z")
        fun termina(cual: RespuestaDelAnticipo, r: Reservation, dice: String) {
            estado.update { it.copy(reservation = r, justCompletedAction = cual.accion) }
            rule.waitForIdle()
            rule.onAllNodesWithText(dice).assertCountEquals(2) // el aviso y el renglón «Estado» de la ficha
        }
        pintar()
        termina(SOLO_LO_QUE_FALTABA, contestada, "Ya se descontó en la caja")
        termina(TODO, contestada.copy(refundStatus = "PENDING"), "Devolución en proceso")
        termina(TODO, contestada.copy(refundStatus = "SUCCEEDED"), "Devuelto")
    }
}

/** Un segundo sin toques. Adelantar el reloj no le avisa a la pantalla del último toque: por eso espera antes y después. */
internal fun ComposeTestRule.ventanaQuieta() {
    waitForIdle()
    mainClock.advanceTimeBy(1_100)
    waitForIdle()
}

/** Pica junto a [boton], sin parar, y el último toque cae en él. En la ventana o la hoja donde esté. */
internal fun ComposeTestRule.rafagaQueAcabaEn(boton: SemanticsNodeInteraction) {
    val nodo = boton.fetchSemanticsNode()
    val donde = nodo.boundsInRoot
    val pantalla = onNode(isRoot() and hasAnyDescendant(SemanticsMatcher("el botón") { it.id == nodo.id }))
    repeat(8) {
        pantalla.performTouchInput { click(Offset(donde.left - 4f, donde.center.y)) }
        mainClock.advanceTimeBy(300)
    }
    pantalla.performTouchInput { click(donde.center) }
    waitForIdle()
}

/** Baja el dedo junto a [boton], lo deja más de un segundo y lo levanta. */
internal fun ComposeTestRule.dedoSostenidoJuntoA(boton: SemanticsNodeInteraction) {
    val nodo = boton.fetchSemanticsNode()
    val donde = nodo.boundsInRoot
    val pantalla = onNode(isRoot() and hasAnyDescendant(SemanticsMatcher("el botón") { it.id == nodo.id }))
    pantalla.performTouchInput { down(Offset(donde.left - 4f, donde.center.y)) }
    ventanaQuieta()
    pantalla.performTouchInput { up() }
    waitForIdle()
}
