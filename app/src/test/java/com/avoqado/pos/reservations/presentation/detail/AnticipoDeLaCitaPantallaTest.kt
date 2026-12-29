package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository.CajaParaElServidor
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.ToqueEnLaCaja
import com.avoqado.pos.reservations.data.ToquesEnLaCaja
import com.avoqado.pos.reservations.data.model.AnticipoEnLaCaja
import com.avoqado.pos.reservations.data.model.AnticipoPorPagar
import com.avoqado.pos.reservations.data.model.AnticipoPorPedir
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import io.mockk.clearMocks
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
import org.robolectric.annotation.Config

/** hz:0e9fdf20:D23 · «Pedir anticipo» en la ficha: cuándo se ve, qué dice y qué se apaga. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1600dp")
class AnticipoDeLaCitaPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val cita = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", guestPhone = "5512345678", createdAt = "...", updatedAt = "...",
        depositRequestable = AnticipoPorPedir(offered = true, ok = true, min = "10", max = "350.5"),
    )
    private val pedida = cita.copy(
        depositAmount = "100", depositStatus = DepositStatus.PENDING, depositRequestedAt = "2026-04-28T16:01:00.000Z",
        depositPayUrl = "https://x/liga", depositPayable = AnticipoPorPagar(ok = true), depositRequestable = AnticipoPorPedir(offered = true),
    )
    private val estado = MutableStateFlow(
        ReservationDetailUiState(isLoading = false, reservation = cita, capability = ReservationsCapability(true, true, true, true)),
    )
    private val enLinea = MutableStateFlow(true)
    private val reloj = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }
    private val vm = mockk<ReservationDetailViewModel>(relaxed = true) {
        every { state } returns estado
        every { cosa } returns "cita"
        every { isOnline } returns enLinea
        every { undo } returns mockk<UndoNoShowFlow>(relaxed = true) { every { ui } returns MutableStateFlow(UndoNoShowFlow.Ui()) }
        every { ofreceAnticipo(any()) } answers { firstArg<ReservationDetailUiState>().ofrecePedirAnticipo }
        every { yaSePidioAlAbrir() } answers { estado.update { it.copy(abrePedirAnticipo = false) } }
        every { ligaCopiada() } answers { estado.update { it.copy(notice = "Liga copiada") } }
    }

    private var canceladas = 0

    private fun pintar(r: Reservation = cita, abre: Boolean = false) {
        estado.update { it.copy(reservation = r, abrePedirAnticipo = abre) }
        rule.setContent {
            AvoqadoTheme {
                ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = { canceladas++ }, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
            }
        }
        rule.waitForIdle()
    }

    private fun boton(texto: String): SemanticsNodeInteraction = rule.onNode(hasText(texto) and hasClickAction())
    private fun enLaVentana(texto: String) = rule.onNode(hasText(texto) and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun importe() = rule.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))

    @Test fun `sin encenderse no se ve nada nuevo`() {
        pintar(cita.copy(depositRequestable = cita.depositRequestable!!.copy(offered = false)))
        rule.onNodeWithText("Anticipo").assertDoesNotExist()
        rule.onNodeWithText("Pedir anticipo").assertDoesNotExist()
    }

    @Test fun `pedir - el boton dice cuanto, y confirmar espera un segundo sin toques`() {
        pintar()
        clearMocks(vm, answers = false, childMocks = false) // la ficha también se relee al mostrarse
        boton("Pedir anticipo").performClick()
        verify(exactly = 1) { vm.alAbrirSuVentana() } // relee la cita (su teléfono o su precio pudieron cambiar) y la caja abierta
        importe().performTextInput("100")
        enLaVentana("Pedir anticipo de \$100.00").assertIsNotEnabled()
        rule.ventanaQuieta()
        rule.onNodeWithText("De \$10.00 a \$350.50").assertIsDisplayed()
        rule.onNodeWithText("Al 5512345678").assertIsDisplayed()
        enLaVentana("Pedir anticipo de \$100.00").performClick()
        verify(exactly = 1) { vm.pedirAnticipo("100", true) }
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun `D24 devolver sin respuesta - lo dice hasta arriba, en lugar de la pregunta que ya contesto`() {
        val dejado = cita.copy(
            status = ReservationStatus.CANCELLED, depositAmount = "300", depositStatus = DepositStatus.PAID, depositPaidWith = "CASH",
            depositDecision = DecisionDelDeposito(amount = "300", options = listOf("KEEP")), depositRequestable = null,
            depositAtRegister = AnticipoEnLaCaja("CASH", "Lupita", "2026-04-28T16:02:00.000Z", canPayBack = true),
        )
        pintar(dejado)
        rule.onNodeWithText("¿Qué hacemos con sus \$300.00?").assertIsDisplayed()

        val devolver = ToqueEnLaCaja("v", "r1", ReservationAction.DEPOSIT_PAY_BACK, "k1", "CASH", "srv-1", deQuien = "Ana (RES-ANA)", cuanto = "\$300.00", enDuda = true)
        estado.update { it.copy(enLaCaja = devolver) }
        rule.waitForIdle()
        rule.onNodeWithText("¿Qué hacemos con sus \$300.00?").assertDoesNotExist()
        val aviso = rule.onNodeWithText("No sabemos si se registró. No entregues nada todavía: toca «Revisar».").assertIsDisplayed()
        assertTrue(aviso.getUnclippedBoundsInRoot().bottom < rule.onNodeWithText("Fecha").getUnclippedBoundsInRoot().top)
        boton("Revisar").performClick()
        verify(exactly = 1) { vm.revisarSiSeRegistro() }

        enLinea.value = false
        rule.waitForIdle()
        boton("Revisar").assertIsNotEnabled()

        // Codex código r2: otra ficha lo mandó y va en camino; o ya quedó, y cerraron la ventana sin entregárselos.
        estado.update { it.copy(enLaCaja = devolver.copy(enDuda = false)) }
        rule.waitForIdle()
        rule.onNodeWithText("Se está registrando: \$300.00 en efectivo. Espera a que termine.").assertIsDisplayed()
        boton("Revisar").assertDoesNotExist()
        estado.update { it.copy(enLaCaja = devolver.copy(enDuda = false, porEntregar = true)) }
        rule.waitForIdle()
        rule.onNodeWithText("Falta entregarle \$300.00 en efectivo. La devolución ya quedó registrada.").assertIsDisplayed()
        boton("Entregar").performClick()
        verify(exactly = 1) { vm.entregarlo() }
    }

    @Test fun `D24 ya registrada la devolucion - dice cuanto y de quien, hasta tocar Listo, y solo en su sucursal`() {
        val toque = ToqueEnLaCaja("v", "r1", ReservationAction.DEPOSIT_PAY_BACK, "k1", "CASH", "srv-1", deQuien = "Ana (RES-ANA)", cuanto = "\$300.00")
        var discoAcepta = true
        val toques = ToquesEnLaCaja(guardado = null) { discoAcepta }
        toques.empezar(toque)
        var sucursal by mutableStateOf("v")
        var sesion by mutableStateOf(1L)
        rule.setContent { AvoqadoTheme { EntregarLoDevuelto(toques, sucursal, sesion) } }
        rule.onNode(isDialog()).assertDoesNotExist()

        rule.runOnIdle { toques.quedo("k1") { it.copy(porEntregar = true) } }
        rule.onNodeWithText("Entrégale \$300.00 en efectivo").assertIsDisplayed()
        rule.onNodeWithText("Es el anticipo de Ana (RES-ANA) y su devolución ya quedó registrada. Cuando se los des, toca «Listo». Si cierras esta ventana, queda pendiente en su cita.").assertIsDisplayed()
        sucursal = "otra"
        rule.onNode(isDialog()).assertDoesNotExist()
        sucursal = "v"
        // Codex código r2 #3: la ✕ la quita de enfrente, no la da por entregada. Vuelve desde su cita y al cambiar de persona.
        for (vuelve in listOf({ toques.abrirVentana("k1") }, { sesion = 2L })) {
            rule.ventanaQuieta() // la ✕ también espera
            rule.onNodeWithContentDescription("Cerrar").performClick()
            rule.onNode(isDialog()).assertDoesNotExist()
            assertTrue(toques.todos.value.single().porEntregar)
            rule.runOnIdle(vuelve)
            rule.onNode(isDialog()).assertExists()
        }
        rule.ventanaQuieta()
        discoAcepta = false
        enLaVentana("Listo").performClick()
        rule.onNodeWithText("No se pudo guardar en este aparato. Toca «Listo» otra vez.").assertIsDisplayed()
        rule.ventanaQuieta()
        discoAcepta = true
        enLaVentana("Listo").performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue(toques.todos.value.isEmpty())
    }

    /** Codex código r3 #1: cerraban la ficha con la duda y la siguiente persona no tenía cómo enterarse. */
    @Test fun `D24 la duda - con su ficha cerrada sale en una ventana, y otra vez a la siguiente persona`() {
        val toque = ToqueEnLaCaja("v", "r1", ReservationAction.DEPOSIT_PAY_BACK, "k1", "TRANSFER", null, deQuien = "Ana (RES-ANA)", cuanto = "\$300.00")
        val toques = ToquesEnLaCaja(guardado = null) { true }
        toques.empezar(toque)
        var sesion by mutableStateOf(1L)
        toques.seVe("r1")
        rule.setContent { AvoqadoTheme { EntregarLoDevuelto(toques, "v", sesion) } }
        rule.runOnIdle { toques.quedo("k1") { it.copy(enDuda = true) } }
        rule.onNode(isDialog()).assertDoesNotExist() // su ficha ya lo dice

        rule.runOnIdle { toques.yaNoSeVe("r1") }
        fun sale() {
            rule.onNodeWithText("No sabemos si se registró").assertIsDisplayed()
            rule.onNodeWithText("La devolución del anticipo de Ana (RES-ANA): \$300.00 por transferencia. No entregues nada todavía: abre su cita y toca «Revisar».").assertIsDisplayed()
        }
        sale()
        rule.ventanaQuieta()
        enLaVentana("Entendido").performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
        assertTrue("sigue pendiente", toques.todos.value.single().enDuda)
        rule.runOnIdle { sesion = 2L }
        sale()

        // La cerró, abrió la cita y «Revisar» dijo que sí había quedado: «Entrégale» sale aunque ésa se hubiera cerrado.
        rule.ventanaQuieta()
        enLaVentana("Entendido").performClick()
        rule.runOnIdle { toques.quedo("k1") { it.copy(enDuda = false, porEntregar = true) } }
        rule.onNodeWithText("Ahora transfiérele \$300.00").assertIsDisplayed()
    }

    /** Codex código r3 #4: desde el día de la cita, la pregunta de la caja escondía «Devolver», y contestarla marcaba su llegada. */
    @Test fun `D24 el dia de su cita y todavia no llega - se le puede devolver sin marcar su llegada, aunque no edite citas`() {
        val hoy = cita.copy(
            depositAmount = "300", depositStatus = DepositStatus.PAID, depositPaidWith = "CASH", depositRequestable = null,
            depositDecision = DecisionDelDeposito(amount = "300", options = listOf("NOT_CHARGED", "CHARGED_REMAINDER", "NO_SHOW")),
            depositAtRegister = AnticipoEnLaCaja("CASH", "Lupita", "2026-04-28T16:02:00.000Z", canPayBack = true),
        )
        estado.update { it.copy(capability = ReservationsCapability(true, false, false, false), caja = CajaParaElServidor.Abierta("srv-1")) }
        pintar(hoy)
        rule.onNodeWithText("Pide a un gerente que conteste").assertExists()
        boton("Devolver \$300.00").performClick()
        rule.ventanaQuieta()
        enLaVentana("Devolver \$300.00 en efectivo").performClick()
        verify(exactly = 1) { vm.devolverEnLaCaja(contesta = false) }

        // Si ya llegó, eso se contesta en su recuadro: devolverlo es decir que pagó completo.
        estado.update { it.copy(reservation = hoy.copy(status = ReservationStatus.CHECKED_IN)) }
        rule.waitForIdle()
        boton("Devolver \$300.00").assertDoesNotExist()
    }

    @Test fun `un importe que no se puede no deja pedir`() {
        pintar()
        boton("Pedir anticipo").performClick()
        for (malo in listOf("9", "350.51", "100.005")) {
            importe().performTextReplacement(malo)
            rule.ventanaQuieta()
            enLaVentana("Pedir anticipo").assertIsNotEnabled()
        }
        importe().performTextReplacement("20,5") // el teclado de algunas tabletas escribe la coma
        rule.ventanaQuieta()
        enLaVentana("Pedir anticipo de \$20.50").assertIsEnabled()
    }

    @Test fun `sin WhatsApp se pide sin mandarlo, y sin telefono el interruptor sale apagado`() {
        pintar()
        boton("Pedir anticipo").performClick()
        rule.ventanaQuieta()
        rule.onNode(isToggleable() and hasAnyAncestor(isDialog())).performClick()
        importe().performTextInput("50")
        rule.ventanaQuieta()
        enLaVentana("Pedir anticipo de \$50.00").performClick()
        verify { vm.pedirAnticipo("50", false) }

        estado.update { it.copy(reservation = cita.copy(id = "r2", guestPhone = null)) }
        rule.ventanaQuieta()
        boton("Pedir anticipo").performClick()
        rule.onNodeWithText("Sin teléfono: copia la liga y mándasela tú").assertIsDisplayed()
        rule.onNode(isToggleable() and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        importe().performTextInput("60")
        rule.ventanaQuieta()
        enLaVentana("Pedir anticipo de \$60.00").performClick()
        verify { vm.pedirAnticipo("60", false) }
    }

    @Test fun `si la cita no lo admite, en gris y con su motivo`() {
        pintar(cita.copy(depositRequestable = AnticipoPorPedir(offered = true, motivo = "Agrega un servicio con precio a la cita para poder descontarle el anticipo.")))
        boton("Pedir anticipo").assertIsNotEnabled()
        rule.onNodeWithText("Agrega un servicio con precio a la cita para poder descontarle el anticipo.").assertExists()
    }

    @Test fun `sin internet, en gris y se dice por que`() {
        enLinea.value = false
        pintar()
        boton("Pedir anticipo").assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para pedir el anticipo necesitas internet. Inténtalo cuando regrese.").assertExists()
        estado.update { it.copy(reservation = pedida) }
        rule.ventanaQuieta()
        boton("Mandar por WhatsApp").assertIsNotEnabled()
        boton("Quitar anticipo").assertIsNotEnabled()
        boton("Copiar liga").assertIsEnabled()
    }

    @Test fun `pedido y sin pagar - dice en que va y deja mandar, copiar y quitar`() {
        pintar(pedida)
        rule.onNodeWithText("Falta que lo pague").assertExists()
        rule.onNodeWithText("No se cancela sola si no paga").assertExists()
        rule.onNodeWithText("Sin enviar").assertExists()
        boton("Pedir anticipo").assertDoesNotExist()
        boton("Mandar por WhatsApp").performClick()
        verify(exactly = 1) { vm.mandarLiga(pedida.depositRequestedAt) }
        boton("Copiar liga").performClick()
        verify(exactly = 1) { vm.ligaCopiada() }

        estado.update { it.copy(notice = null, reservation = pedida.copy(depositLinkSentAt = "2026-04-28T16:02:00.000Z")) }
        rule.ventanaQuieta()
        rule.onNode(hasText("Enviada por WhatsApp el", substring = true)).assertExists()
        boton("Volver a mandar").assertIsEnabled()
        boton("Quitar anticipo").performClick()
        rule.onNodeWithText("Quitar anticipo de \$100.00").assertIsDisplayed()
        rule.onNodeWithText("La liga deja de servir. La cita no cambia.").assertIsDisplayed()
        rule.ventanaQuieta()
        enLaVentana("Quitar anticipo").performClick()
        verify(exactly = 1) { vm.quitarAnticipo(pedida.depositRequestedAt) }
    }

    @Test fun `P1 alguien pide otro importe - los mismos botones esperan un segundo y mandan el que se ve`() {
        pintar(pedida)
        val otro = pedida.copy(depositAmount = "200", depositRequestedAt = "2026-04-28T16:06:00.000Z")
        estado.update { it.copy(reservation = otro) }
        rule.waitForIdle()
        boton("Mandar por WhatsApp").assertIsNotEnabled()
        boton("Quitar anticipo").assertIsNotEnabled()
        rule.ventanaQuieta()
        boton("Mandar por WhatsApp").performClick()
        verify(exactly = 1) { vm.mandarLiga(otro.depositRequestedAt) }
        verify(exactly = 0) { vm.mandarLiga(pedida.depositRequestedAt) }
    }

    /** Al quedar pedido, «Mandar por WhatsApp» sale donde iba el dedo: cada toque de más sería otro mensaje al cliente. */
    @Test fun `P1 picando de mas al pedir no se manda otro mensaje`() {
        pintar()
        estado.update { it.copy(pendingAction = ReservationAction.DEPOSIT_REQUEST) }
        rule.waitForIdle()
        boton("Pidiendo…").assertIsNotEnabled()
        estado.update { it.copy(pendingAction = null, reservation = pedida.copy(depositLinkSentAt = "2026-04-28T16:02:00.000Z")) }
        rule.waitForIdle()
        repeat(12) { // el dedo sigue donde estaba «Pidiendo…», más de tres segundos
            boton("Volver a mandar").performTouchInput { click() }
            rule.mainClock.advanceTimeBy(300)
        }
        verify(exactly = 0) { vm.mandarLiga(any()) }
        rule.ventanaQuieta()
        boton("Volver a mandar").performClick()
        verify(exactly = 1) { vm.mandarLiga(pedida.depositRequestedAt) }
    }

    @Test fun `con la ventana abierta lo paga o alguien mas lo pide - se cierra`() {
        pintar()
        boton("Pedir anticipo").performClick()
        rule.onNode(isDialog()).assertExists()
        estado.update { it.copy(reservation = pedida) }
        rule.waitForIdle()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.ventanaQuieta()
        boton("Quitar anticipo").performClick()
        rule.onNode(isDialog()).assertExists()
        estado.update { it.copy(reservation = pedida.copy(depositStatus = DepositStatus.PAID)) }
        rule.waitForIdle()
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithText("Pagado").assertExists()
    }

    /** Con dos dedos, o con el toque que ya iba: la hoja de cancelar quedaba debajo de la ventana. */
    @Test fun `una sola ventana a la vez`() {
        pintar()
        boton("Pedir anticipo").performClick()
        boton("Cancelar").performClick()
        assertEquals(0, canceladas)
        rule.ventanaQuieta()
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        rule.ventanaQuieta()
        boton("Cancelar").performClick()
        assertEquals(1, canceladas)
    }

    @Test fun `recien creada con el interruptor sale lista para escribir, y al cerrarla no vuelve`() {
        pintar(abre = true)
        importe().assertExists()
        verify(exactly = 1) { vm.yaSePidioAlAbrir() }
        estado.update { it.copy(reservation = cita.copy(updatedAt = "....")) }
        rule.waitForIdle()
        verify(exactly = 1) { vm.yaSePidioAlAbrir() }
    }

    @Test fun `recien creada pero no se le puede pedir - sin ventana, con el motivo a la vista`() {
        pintar(cita.copy(depositRequestable = AnticipoPorPedir(offered = true, motivo = "Esta cita ya está pagada con su paquete.")), abre = true)
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithText("Esta cita ya está pagada con su paquete.").assertExists()
    }
}
