package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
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

/** hz:b7281909:D1 · Los botones de abajo en la ficha de la cita: en un teléfono o una terminal (360 dp) salían en blanco, sin su texto. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales: con el modo viejo nada se corta
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class BotonesDeLaCitaPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val todas = listOf("Confirmar", "Marcar llegada", "Completar", "No se presentó", "Reagendar", "Editar", "Cancelar")
    private val pendiente = listOf("Confirmar", "Marcar llegada", "No se presentó", "Reagendar", "Editar", "Cancelar")
    private val confirmada = pendiente - "Confirmar"
    private val llego = listOf("Completar") // «Editar» no: el SERVIDOR ya no deja (hz:b0318b41:D6)

    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.PENDING, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "...",
    )
    private val estado = MutableStateFlow(
        ReservationDetailUiState(isLoading = false, reservation = cita, capability = ReservationsCapability(true, true, true, true)),
    )
    private val siLlego = mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { isOnline } returns MutableStateFlow(true)
        every { undo } returns siLlego
        every { consumeJustCompleted() } answers { estado.update { it.copy(justCompletedAction = null) } }
    }
    private val tocados = mutableListOf<String>()

    private fun pintar(status: ReservationStatus = ReservationStatus.PENDING, clase: String? = null) {
        conEstado(status, clase)
        rule.setContent {
            AvoqadoTheme {
                ReservationDetailScreen(
                    onClose = {}, onEdit = { tocados += "Editar" }, onReschedule = { tocados += "Reagendar" }, onCancel = { tocados += "Cancelar" },
                    formatter = VenueDateTimeFormatter(reloj), viewModel = vm,
                )
            }
        }
    }

    private fun conEstado(status: ReservationStatus, clase: String? = null) =
        estado.update { it.copy(reservation = cita.copy(status = status, classSessionId = clase)) }

    private fun medida(texto: String): TextLayoutResult {
        val medidas = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(texto, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medidas) }
        return medidas.single()
    }

    /** Completo = tiene todo el ancho que pide en un renglón. `hasVisualOverflow` no sirve: compara con el espacio disponible, no con el texto. */
    private fun assertSalenCompletos(textos: List<String>) = textos.forEach {
        rule.onNodeWithText(it).assertIsDisplayed()
        val (pide, tiene) = medida(it).run { multiParagraph.intrinsics.maxIntrinsicWidth to size.width }
        assertTrue("«$it» sale cortado: pide $pide px y tiene $tiene", tiene >= pide)
    }

    /** Sólo botones: «No se presentó» también es el estado que la ficha enseña arriba. */
    private fun assertSoloSalen(textos: List<String>) = todas.forEach {
        val boton = rule.onNode(hasText(it) and hasClickAction())
        if (it in textos) boton.assertExists() else boton.assertDoesNotExist()
    }

    @Test
    fun `en una pantalla angosta cada boton dice su texto completo`() {
        pintar()
        assertSalenCompletos(pendiente)

        conEstado(ReservationStatus.CHECKED_IN)
        assertSalenCompletos(llego)
    }

    /** hz:b0318b41:D4: en un restaurante la ficha decía «Cita» y el canal «Sin cita». */
    @Test
    fun `la ficha y reprogramar usan la palabra del giro`() {
        val deMesa = cita.copy(channel = ReservationChannel.WALK_IN)
        estado.update { it.copy(reservation = deMesa) }
        val cosa = mutableStateOf("reserva")
        every { vm.cosa } answers { cosa.value }
        val reprogramando = mutableStateOf(false)
        rule.setContent {
            AvoqadoTheme {
                if (reprogramando.value) {
                    val inicio = java.time.ZonedDateTime.parse(cita.startsAt)
                    RescheduleConfirmSheet(cita, cosa.value, inicio, inicio.plusHours(1), inicio.zone, false, { _, _ -> }, {})
                } else {
                    ReservationDetailScreen(
                        onClose = {}, onEdit = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm,
                    )
                }
            }
        }
        rule.onNodeWithText("Sin reserva").assertExists()
        cosa.value = "cita"
        rule.onNodeWithText("Sin cita").assertExists()
        reprogramando.value = true
        rule.onAllNodesWithText("Reprogramar cita").assertCountEquals(2)
        cosa.value = "reserva"
        rule.onAllNodesWithText("Reprogramar reserva").assertCountEquals(2)
        rule.onNodeWithText("¿Confirmas que deseas cambiar la reserva para Ana López?").assertExists()
    }

    @Test
    fun `con la letra grande del aparato tambien`() {
        RuntimeEnvironment.setFontScale(1.5f)
        pintar()
        assertSalenCompletos(pendiente)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun `en una tablet van en una sola fila`() {
        pintar()
        assertSalenCompletos(pendiente)
        assertEquals(1, pendiente.map { rule.onNodeWithText(it).getUnclippedBoundsInRoot().top }.distinct().size)
    }

    @Test
    fun `solo salen los que aplican a como va la cita`() {
        pintar()
        assertSoloSalen(pendiente)

        conEstado(ReservationStatus.CONFIRMED)
        assertSoloSalen(confirmada)

        conEstado(ReservationStatus.CHECKED_IN)
        assertSoloSalen(llego)

        listOf(ReservationStatus.COMPLETED, ReservationStatus.CANCELLED, ReservationStatus.NO_SHOW).forEach {
            conEstado(it)
            assertSoloSalen(emptyList())
        }
    }

    /** hz:4088e050:D4: el SERVIDOR siempre lo rechaza («muévela a otra clase»); eso hoy se hace en el panel, y la ficha lo dice. */
    @Test
    fun `la reserva de una clase no ofrece reagendar y dice donde se cambia`() {
        pintar(clase = "clase-1")
        assertSoloSalen(pendiente - "Reagendar")
        assertSalenCompletos(pendiente - "Reagendar")
        rule.onNodeWithText(LA_CLASE_SE_CAMBIA_EN_EL_PANEL).assertExists()

        conEstado(ReservationStatus.CHECKED_IN, clase = "clase-1")
        rule.onNodeWithText(LA_CLASE_SE_CAMBIA_EN_EL_PANEL).assertDoesNotExist()
        conEstado(ReservationStatus.PENDING)
        assertSoloSalen(pendiente)
        rule.onNodeWithText(LA_CLASE_SE_CAMBIA_EN_EL_PANEL).assertDoesNotExist()
    }

    @Test
    fun `sin permiso de editar ni de cancelar no sale ninguno, y con uno de los dos sale lo suyo`() {
        estado.update { it.copy(capability = ReservationsCapability(canRead = true, canCreate = false, canUpdate = false, canCancel = false)) }
        pintar()
        assertSoloSalen(emptyList())

        estado.update { it.copy(capability = it.capability.copy(canCancel = true)) }
        assertSoloSalen(listOf("Cancelar"))
    }

    /** D6 · A. El que se tocó no se va aunque a media espera otro aparato haya movido la cita: es quien dice «Guardando…». */
    @Test
    fun `mientras espera al servidor el que se toco dice Guardando y todos van en gris`() {
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.CHECK_IN) }
        rule.onNodeWithText("Marcar llegada").assertDoesNotExist()
        (pendiente - "Marcar llegada" + GUARDANDO).forEach { rule.onNodeWithText(it).assertIsNotEnabled() }

        conEstado(ReservationStatus.CHECKED_IN)
        (llego + GUARDANDO).forEach { rule.onNodeWithText(it).assertIsNotEnabled() }
    }

    /** «Marcar llegada» queda donde estaba «Confirmar»: un segundo toque no debe caer en otro, tampoco si la respuesta se perdió y no hay palomita. */
    @Test
    fun `al cambiar de lugar quedan un segundo en gris, con palomita o sin ella`() {
        rule.mainClock.autoAdvance = false
        pintar()

        estado.update { it.copy(reservation = cita.copy(status = ReservationStatus.CONFIRMED), error = "Sin conexión: no sabemos si se guardó.") }
        assertEnGrisYLuegoNo(seVa = "Confirmar", quedan = confirmada)

        estado.update { it.copy(reservation = cita.copy(status = ReservationStatus.CHECKED_IN), justCompletedAction = ReservationAction.CHECK_IN) }
        assertEnGrisYLuegoNo(seVa = "Marcar llegada", quedan = llego)
    }

    /** Quien pica «Confirmar» con la red lenta sigue picando en gris: «Marcar llegada» abre su cuenta y descuenta lo que pagó. */
    @Test
    fun `los toques que siguen cayendo en gris no marcan la llegada`() {
        rule.mainClock.autoAdvance = false
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.CONFIRM) }
        rule.mainClock.advanceTimeBy(3_000)
        estado.update { it.copy(pendingAction = null, reservation = cita.copy(status = ReservationStatus.CONFIRMED)) }
        rule.mainClock.advanceTimeBy(100)
        repeat(6) {
            rule.onNodeWithText("Marcar llegada").performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        verify(exactly = 0) { vm.runAction(ReservationAction.CHECK_IN, any()) }
        rule.mainClock.advanceTimeBy(1_100)
        rule.onNodeWithText("Marcar llegada").performClick()
        rule.mainClock.advanceTimeBy(100)
        verify(exactly = 1) { vm.runAction(ReservationAction.CHECK_IN, any()) }
    }

    /** «Guardando…» mide distinto que el botón que se tocó: al fallar, los demás regresan a su lugar aunque la cita siga igual. */
    @Test
    fun `si falla tambien quedan un segundo en gris`() {
        rule.mainClock.autoAdvance = false
        pintar(ReservationStatus.CONFIRMED)
        estado.update { it.copy(pendingAction = ReservationAction.NO_SHOW) }
        rule.mainClock.advanceTimeBy(3_000)

        estado.update { it.copy(pendingAction = null, error = "Sin conexión: no sabemos si se guardó.") }
        assertEnGrisYLuegoNo(seVa = GUARDANDO, quedan = confirmada)
    }

    /** El dedo se queda puesto en la orilla de «Guardando…» y se levanta cuando ahí ya está «Marcar llegada», que lo espera en gris. En una sola fila: se recorren. */
    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun `un dedo que se queda puesto no aprieta el boton que llego a su lugar`() {
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.CONFIRM) }
        val dedo = rule.onNodeWithText(GUARDANDO).fetchSemanticsNode().boundsInRoot.centerRight - Offset(8f, 0f)
        rule.onRoot().performTouchInput { down(dedo) }

        estado.update { it.copy(pendingAction = null, reservation = cita.copy(status = ReservationStatus.CONFIRMED)) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNodeWithText("Marcar llegada").assertIsNotEnabled() // el segundo empieza al levantarlo (hz:0e9fdf20:D4)
        assertTrue("el dedo ya no queda sobre «Marcar llegada»", dedo in rule.onNodeWithText("Marcar llegada").fetchSemanticsNode().boundsInRoot)
        rule.onRoot().performTouchInput { up() }

        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_100)
        rule.onNodeWithText("Marcar llegada").assertIsEnabled()
        verify(exactly = 0) { vm.runAction(any()) }
    }

    private fun assertEnGrisYLuegoNo(seVa: String, quedan: List<String>) {
        repeat(50) { // 0.8 s, cuadro por cuadro
            rule.mainClock.advanceTimeByFrame()
            val yaCambio = rule.onAllNodesWithText(seVa).fetchSemanticsNodes().isEmpty()
            if (yaCambio) quedan.forEach { rule.onNodeWithText(it).assertIsNotEnabled() }
        }
        assertSoloSalen(quedan)
        rule.mainClock.advanceTimeBy(5_000)
        quedan.forEach { rule.onNodeWithText(it).assertIsEnabled() }
    }

    @Test
    fun `cada boton hace lo suyo`() {
        pintar()
        listOf("Confirmar", "Marcar llegada", "No se presentó", "Reagendar", "Editar", "Cancelar").forEach { rule.onNodeWithText(it).performClick() }
        conEstado(ReservationStatus.CHECKED_IN)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNodeWithText("Completar").performClick()

        listOf(ReservationAction.CONFIRM, ReservationAction.CHECK_IN, ReservationAction.NO_SHOW, ReservationAction.COMPLETE)
            .forEach { verify(exactly = 1) { vm.runAction(it) } }
        assertEquals(listOf("Reagendar", "Editar", "Cancelar"), tocados)
    }
}
