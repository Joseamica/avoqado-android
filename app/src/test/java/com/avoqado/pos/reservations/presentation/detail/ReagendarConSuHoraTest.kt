package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.ReservationRepository.ActionPayload.Reschedule
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:b0318b41:D5: «Reagendar» abría con hoy de 10:00 a 11:00, y cambiar sólo el día le cambiaba a la reserva la hora y la duración. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // el reloj de Material elige la hora por su posición
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xhdpi")
class ReagendarConSuHoraTest {

    @get:Rule val rule = createComposeRule()

    /** Sábado 26 de 20:00 a 21:30 en México. `duration` no coincide a propósito: mandan las dos horas. */
    private val sabado = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.PENDING, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-12-27T02:00:00.000Z", endsAt = "2026-12-27T03:30:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...",
    )
    private val deNoche = sabado.copy(startsAt = "2026-12-27T05:00:00.000Z", endsAt = "2026-12-27T06:30:00.000Z")

    private val estado = MutableStateFlow(ReservationDetailUiState(capability = ReservationsCapability(true, true, true, true)))
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { overCapacityConfirmation } returns MutableStateFlow(null)
        every { cosa } returns "reserva"
        every { consumeError() } answers { estado.update { it.copy(error = null, errorSinRed = false) } }
    }

    private fun llega(reserva: Reservation) = estado.update { it.copy(isLoading = false, reservation = reserva) }

    private fun abrir(reserva: Reservation? = sabado, zona: String = "America/Mexico_City") {
        reserva?.let(::llega)
        rule.setContent { AvoqadoTheme { RescheduleSheet(ZoneId.of(zona), onDismiss = {}, viewModel = vm) } }
    }

    /** Codex r1 #4 y r2 #4: en la frontera, el 14-mar-2027 de las 2:00 se pasa a las 3:00. Dos horas desde la 1:30 acaban a las 4:30. */
    @Test
    fun `la noche del cambio de horario el fin es el del reloj del negocio, y corregirlo si se manda`() {
        abrir(sabado.copy(startsAt = "2027-03-14T09:30:00.000Z", endsAt = "2027-03-14T11:30:00.000Z"), zona = "America/Tijuana")
        rule.onNodeWithText("Inicio: 01:30").assertExists()
        rule.onNodeWithText("Fin: 04:30").assertExists()

        eligeHora("Fin", 3)
        rule.onNodeWithText("Fin: 03:30").assertExists()
        assertManda("2027-03-14T09:30:00Z", "2027-03-14T10:30:00Z")
    }

    /** Codex r3 #4: el 7-nov-2027 la 1:30 pasa dos veces. Aceptar la misma hora no le quita una hora a la reserva. */
    @Test
    fun `la noche que se atrasa el reloj, aceptar el mismo fin no acorta la reserva`() {
        abrir(sabado.copy(startsAt = "2027-11-07T06:30:00.000Z", endsAt = "2027-11-07T09:30:00.000Z"), zona = "America/Tijuana")
        rule.onNodeWithText("Fin: 01:30 (día siguiente)").performClick()
        rule.onNodeWithText("Aceptar").performClick()
        rule.onNodeWithText("Fin: 01:30 (día siguiente)").assertExists()
        rule.onNodeWithText("Continuar").assertIsNotEnabled()
    }

    /** Codex, ronda de dirección #4: con el inicio en la segunda 1:30, cambiar sólo el fin lo regresaba a la primera. */
    @Test
    fun `la noche que se atrasa el reloj, cambiar el fin no mueve el inicio`() {
        abrir(sabado.copy(startsAt = "2027-11-07T09:30:00.000Z", endsAt = "2027-11-07T10:30:00.000Z"), zona = "America/Tijuana")
        eligeHora("Fin", 3)
        assertManda("2027-11-07T09:30:00Z", "2027-11-07T11:30:00Z")
    }

    /** hz:4088e050:D3: donde se agenda por profesionista el SERVIDOR ignoraba el fin. Con la duración que eligió la persona, la respeta. */
    @Test
    fun `alargar una cita manda cuanto va a durar`() {
        every { vm.cosa } returns "cita"
        abrir()
        rule.onNodeWithText("Reagendar cita").assertExists()
        eligeHora("Fin", 10) // 20:00 a 22:30
        assertManda("2026-12-27T02:00:00Z", "2026-12-27T04:30:00Z", minutos = 150, boton = "Reprogramar cita")
    }

    /** Codex r2 #7: una «sin cita» empieza con segundos: elegir 22:30 enseñaba 22:29. */
    @Test
    fun `una cita que empieza con segundos termina en el minuto que se eligio, y su duracion es exacta`() {
        abrir(sabado.copy(startsAt = "2026-12-27T02:00:45.000Z")) // 20:00:45 a 21:30:00
        assertDice(26, "20:00", "21:30")
        eligeHora("Fin", 10)
        assertDice(26, "20:00", "22:30")
        assertManda("2026-12-27T02:00:45Z", "2026-12-27T04:30:45Z", minutos = 150)
    }

    @Test
    fun `mover una cita manda lo que ya duraba`() {
        abrir()
        eligeHora("Inicio", 7)
        assertManda("2026-12-27T01:00:00Z", "2026-12-27T02:30:00Z", minutos = 90)
    }

    /** Codex r1 #10: el tope no es el mismo en todos los negocios (con agenda por profesionista cabe más de 8 h): lo dice el SERVIDOR. */
    @Test
    fun `una cita de todo el dia se manda, y si no cabe lo dice el SERVIDOR`() {
        abrir(sabado.copy(startsAt = "2026-12-26T14:00:00.000Z", endsAt = "2026-12-26T15:00:00.000Z")) // 08:00 a 09:00
        eligeHora("Inicio", 1)
        eligeHora("Fin", 11) // 01:00 a 11:00
        assertManda("2026-12-26T07:00:00Z", "2026-12-26T17:00:00Z", minutos = 600)
    }

    /** En la tablet, el 26-dic: al elegir otra hora, la confirmación seguía diciendo el error de la hora anterior. */
    @Test
    fun `elegir otra hora quita el error de la anterior`() {
        abrir()
        eligeHora("Fin", 10)
        estado.update { it.copy(error = "El profesionista no está disponible en ese horario") }
        eligeHora("Fin", 9)
        rule.onNodeWithText("El profesionista no está disponible en ese horario").assertDoesNotExist()
    }

    private fun assertDice(dia: Int, inicio: String, fin: String) {
        val fecha = LocalDate.of(2026, 12, dia).format(DateTimeFormatter.ofPattern("EEE, dd MMM yyyy"))
        val enPantalla = listOf("Fecha: ", "Inicio: ", "Fin: ").map {
            rule.onNodeWithText(it, substring = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("")
        }
        assertEquals(listOf("Fecha: $fecha", "Inicio: $inicio", "Fin: $fin"), enPantalla)
    }

    private fun eligeDia(dia: Int) {
        rule.onNodeWithText("Fecha: ", substring = true).performClick()
        rule.onNodeWithText("December $dia, 2026", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Aceptar").performClick()
    }

    /** En el reloj de 12 horas: mueve la hora y deja los minutos y el a. m./p. m. como estaban. */
    private fun eligeHora(boton: String, hora: Int) {
        rule.onNodeWithText("$boton: ", substring = true).performClick()
        rule.onNodeWithContentDescription("$hora o'clock").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Aceptar").performClick()
    }

    private fun assertManda(startsAt: String, endsAt: String, minutos: Int? = null, boton: String = "Reprogramar reserva") {
        rule.onNodeWithText("Continuar").performClick()
        rule.onNode(hasText(boton) and hasClickAction()).performClick()
        val mandado = slot<Reschedule>()
        verify(exactly = 1) { vm.runAction(ReservationAction.RESCHEDULE, capture(mandado)) }
        assertEquals(startsAt to endsAt, mandado.captured.startsAt to mandado.captured.endsAt)
        minutos?.let { assertEquals(it, mandado.captured.duration) }
    }

    @Test
    fun `cambiar solo el dia conserva la hora y la duracion`() {
        abrir()
        assertDice(26, "20:00", "21:30")

        eligeDia(19)
        assertDice(19, "20:00", "21:30")
        assertManda("2026-12-20T02:00:00Z", "2026-12-20T03:30:00Z")
    }

    @Test
    fun `mientras no llega la reserva no ensena una hora inventada`() {
        abrir(null)
        rule.onAllNodesWithText(":00", substring = true).assertCountEquals(0)
        rule.onNodeWithText("Continuar").assertIsNotEnabled()

        llega(sabado)
        assertDice(26, "20:00", "21:30")
        rule.onNodeWithText("Continuar").assertIsNotEnabled() // sin moverla no hay nada que avisarle al cliente
        eligeDia(19)
        rule.onNodeWithText("Continuar").assertIsEnabled()
        eligeDia(26)
        rule.onNodeWithText("Continuar").assertIsNotEnabled()
    }

    @Test
    fun `el fin se mueve con el inicio, y cambiar el fin cambia la duracion`() {
        abrir()
        eligeHora("Inicio", 7)
        assertDice(26, "19:00", "20:30")

        eligeHora("Fin", 10)
        assertDice(26, "19:00", "22:30")
        eligeHora("Inicio", 9)
        assertDice(26, "21:00", "00:30 (día siguiente)")
        assertManda("2026-12-27T03:00:00Z", "2026-12-27T06:30:00Z")
    }

    @Test
    fun `una recarga no pisa lo que ya se cambio`() {
        abrir()
        eligeHora("Inicio", 7)

        llega(sabado.copy(status = ReservationStatus.CONFIRMED, startsAt = deNoche.startsAt, endsAt = deNoche.endsAt))
        assertDice(26, "19:00", "20:30")
    }

    private fun mandados(): List<Reschedule> = mutableListOf<Reschedule>().also {
        verify { vm.runAction(ReservationAction.RESCHEDULE, capture(it)) }
    }

    /** hz:4088e050:D6: el SERVIDOR sólo puede saber que otra persona la movió si la hoja le dice de qué horario partió. */
    @Test
    fun `manda el horario del que se partio, aunque una recarga ya traiga otro`() {
        abrir()
        eligeHora("Fin", 10)
        llega(sabado.copy(startsAt = "2026-12-27T02:15:00.000Z", endsAt = "2026-12-27T03:45:00.000Z"))
        assertManda("2026-12-27T02:00:00Z", "2026-12-27T04:30:00Z")
        assertEquals(sabado.startsAt to sabado.endsAt, mandados().single().let { it.expectedStartsAt to it.expectedEndsAt })
    }

    /** Codex r4 #1: tras una respuesta perdida la confirmación enseñaba las 23:00 y mandaba que se veían las 20:00. */
    @Test
    fun `la confirmacion ensena como Original el mismo horario que manda`() {
        abrir()
        eligeHora("Inicio", 7)
        llega(deNoche)
        rule.onNodeWithText("Continuar").performClick()
        rule.onNodeWithText("20:00 a 21:30", substring = true).assertExists()
        rule.onNodeWithText("23:00", substring = true).assertDoesNotExist()
    }

    /** Codex r4 #1: si mientras confirmaba se supo que ya está en otra hora, al cancelar se vuelve a elegir desde ésa. */
    @Test
    fun `cancelar la confirmacion cuando ya se sabe otra hora regresa a la hoja con la de hoy`() {
        abrir()
        eligeHora("Inicio", 7)
        rule.onNodeWithText("Continuar").performClick()
        llega(deNoche)
        rule.onNodeWithText("Cancelar").performClick()
        assertDice(26, "23:00", "00:30 (día siguiente)")
        rule.onNodeWithText("Continuar").assertIsNotEnabled()

        eligeDia(19)
        assertManda("2026-12-20T05:00:00Z", "2026-12-20T06:30:00Z")
        assertEquals(deNoche.startsAt to deNoche.endsAt, mandados().single().let { it.expectedStartsAt to it.expectedEndsAt })
    }

    /** Codex r4 #3 y dirección: con la llave de antes, el SERVIDOR contestaba el éxito viejo a una decisión nueva. */
    @Test
    fun `cancelar conserva lo elegido, y confirmar otra vez es otra decision - volver a tocar sin cerrar es la misma`() {
        abrir()
        eligeHora("Inicio", 7)
        val reprogramar = { rule.onNode(hasText("Reprogramar reserva") and hasClickAction()).performClick() }
        rule.onNodeWithText("Continuar").performClick()
        reprogramar()
        reprogramar() // sin respuesta: la confirmación sigue abierta
        rule.onNodeWithText("Cancelar").performClick()
        assertDice(26, "19:00", "20:30")
        rule.onNodeWithText("Continuar").performClick()
        reprogramar()

        val (uno, dos, tres) = mandados().map { it.intento }
        assertEquals(uno, dos)
        org.junit.Assert.assertNotEquals(uno, tres)
    }

    @Test
    fun `ya la habian movido - regresa a la hoja con el horario de hoy, y lo que se elija parte de ahi`() {
        abrir()
        eligeHora("Fin", 10)
        assertManda("2026-12-27T02:00:00Z", "2026-12-27T04:30:00Z")

        val hoy = sabado.copy(startsAt = "2026-12-27T01:00:00.000Z", endsAt = "2026-12-27T02:30:00.000Z")
        estado.update { it.copy(reservation = hoy, error = "Ya la habían movido: ahora es sáb 26 de dic, 19:00 a 20:30.", errorSinRed = true, yaLaMovieron = true) }
        rule.waitForIdle()
        rule.onNodeWithText("Reprogramar reserva").assertDoesNotExist()
        rule.onNodeWithText("Ya la habían movido", substring = true).assertExists()
        assertDice(26, "19:00", "20:30")
        rule.onNodeWithText("Continuar").assertIsNotEnabled() // un toque impaciente no la regresa

        eligeHora("Fin", 9)
        rule.onNodeWithText("Continuar").performClick()
        rule.onNodeWithText("Ya la habían movido", substring = true).assertDoesNotExist() // ya se eligió otra vez
        rule.onNode(hasText("Reprogramar reserva") and hasClickAction()).performClick()
        val segundo = mandados().last()
        assertEquals(hoy.startsAt to hoy.endsAt, segundo.expectedStartsAt to segundo.expectedEndsAt)
        assertEquals("2026-12-27T01:00:00Z" to "2026-12-27T03:30:00Z", segundo.startsAt to segundo.endsAt)
    }

    @Test
    fun `sin haber tocado nada, la recarga ensena como quedo`() {
        abrir()
        llega(deNoche)
        assertDice(26, "23:00", "00:30 (día siguiente)")
    }

    @Test
    fun `una reserva que cruza la medianoche se reagenda`() {
        abrir(deNoche)
        assertDice(26, "23:00", "00:30 (día siguiente)")

        eligeDia(19)
        assertDice(19, "23:00", "00:30 (día siguiente)")
        assertManda("2026-12-20T05:00:00Z", "2026-12-20T06:30:00Z")
    }

    @Test
    fun `un fin antes del inicio sigue siendo error`() {
        abrir()
        eligeHora("Fin", 7)
        assertDice(26, "20:00", "19:30")
        rule.onNodeWithText("La hora de fin debe ser posterior a la hora de inicio").assertExists()
        rule.onNodeWithText("Continuar").assertIsNotEnabled()

        // Quien elige primero el fin y luego adelanta el inicio se queda con el fin que eligió.
        eligeHora("Inicio", 5)
        assertDice(26, "17:00", "19:30")
        rule.onNodeWithText("Continuar").assertIsEnabled()
    }
}
