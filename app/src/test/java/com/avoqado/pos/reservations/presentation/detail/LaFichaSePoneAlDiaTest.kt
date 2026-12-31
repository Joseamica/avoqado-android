package com.avoqado.pos.reservations.presentation.detail

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.settings.domain.PosMode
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * hz:0e9fdf20:D1 · con la ficha a la vista, el pago del cliente y lo que contestó otro aparato llegan solos. La ficha, su ViewModel y el
 * repositorio son los de verdad: las pruebas sólo cambian lo que contesta la API.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1600dp")
class LaFichaSePoneAlDiaTest {
    @get:Rule val rule = createComposeRule()

    private val pregunta = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-ANA", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Ana López", createdAt = "...", updatedAt = "2026-04-29T16:00:00.000Z",
        depositAmount = "300", depositStatus = DepositStatus.PAID, depositRequestedAt = "2026-04-28T09:00:00.000Z",
        depositQuestion = PreguntaDelAnticipo("300"),
    )
    private val sinPagar = pregunta.copy(depositStatus = DepositStatus.PENDING, depositQuestion = null)
    private val contestada = pregunta.copy(
        status = ReservationStatus.CHECKED_IN, updatedAt = "2026-04-29T16:01:00.000Z", depositQuestion = null, depositSettledAt = "2026-04-29T16:01:00.000Z",
    )

    private var enElServidor: suspend () -> Result<Reservation> = { Result.success(pregunta) }
    private val api = mockk<ReservationApi> {
        coEvery { get("r1", any(), any()) } coAnswers { enElServidor() }
        coEvery { releer("r1") } coAnswers { enElServidor() }
    }
    private val conRed = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns conRed
        every { isServerReachable } returns MutableStateFlow(true)
        every { isFullyConnected } returns true
        every { isOnline() } answers { conRed.value }
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v"
        every { venueTimezone } returns "America/Mexico_City"
    }
    private val vida = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    private lateinit var vm: ReservationDetailViewModel

    private fun abrir(r: Reservation) {
        enElServidor = { Result.success(r) }
        vida.lifecycle.currentState = Lifecycle.State.RESUMED
        val dao = mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }
        vm = ReservationDetailViewModel(
            ReservationRepository(api, dao, red), { ReservationsCapability(true, true, true, true) }, almacen, mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), SavedStateHandle(mapOf("reservationId" to "r1")), red,
            mockk { every { currentMode } returns MutableStateFlow(PosMode.RETAIL) }, mockk(relaxed = true),
            mockk(relaxed = true),
        )
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides vida) {
                AvoqadoTheme {
                    ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(almacen), viewModel = vm)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun pasan(segundos: Long) {
        rule.mainClock.advanceTimeBy(segundos * 1_000) // el repaso corre dentro de la pantalla: su reloj es el de Compose
        rule.waitForIdle()
    }

    private fun repasos(cuantos: Int) = coVerify(exactly = cuantos) { api.releer("r1") }
    private fun sale(texto: String) = rule.onNodeWithText(texto).assertExists()
    private fun toca(texto: String) = rule.onNode(hasText(texto) and hasClickAction()).performScrollTo().performClick()
    private val titulo = "Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?"

    /** En la CPAD: el anticipo quedó pedido, y la ficha seguía ofreciendo pedirlo. */
    @Test fun `D23 al pedir el anticipo se pierde la respuesta - vuelve el internet y la ficha ya dice que quedo pedido`() {
        abrir(pregunta.copy(
            depositAmount = null, depositStatus = null, depositRequestedAt = null, depositQuestion = null,
            depositRequestable = com.avoqado.pos.reservations.data.model.AnticipoPorPedir(offered = true, ok = true, min = "10", max = "800"),
        ))
        sale("Pedir anticipo")
        enElServidor = { Result.failure(java.net.SocketTimeoutException()) }
        coEvery { api.requestDeposit("r1", any(), any(), any()) } returns Result.failure(java.net.SocketTimeoutException())
        rule.runOnUiThread { vm.pedirAnticipo("300", true) }
        rule.waitForIdle()
        rule.runOnUiThread { conRed.value = false }
        rule.waitForIdle()
        enElServidor = { Result.success(sinPagar.copy(updatedAt = "2026-04-29T16:00:20.000Z")) }
        rule.runOnUiThread { conRed.value = true }
        rule.waitForIdle()
        sale("Falta que lo pague")
        coVerify(exactly = 1) { api.requestDeposit(any(), any(), any(), any()) }
    }

    @Test fun `el pago del cliente aparece solo, y ya sin nada que esperar deja de preguntar`() {
        abrir(sinPagar)
        sale("Falta que lo pague")
        enElServidor = { Result.success(sinPagar.copy(depositStatus = DepositStatus.PAID, updatedAt = "2026-04-29T16:00:20.000Z")) }
        pasan(29)
        sale("Falta que lo pague")
        repasos(0)
        pasan(1)
        sale("Pagado")
        pasan(120)
        repasos(1)
    }

    @Test fun `P1 otro aparato contesta - un repaso igual no cierra la ventana, y con la respuesta se cierran sola ella y la pregunta`() {
        abrir(pregunta)
        rule.mainClock.advanceTimeBy(1_100) // la pregunta sale un segundo en gris
        toca("Le cobramos todo")
        rule.onNode(isDialog()).assertExists()
        pasan(30)
        repasos(1)
        rule.onNode(isDialog()).assertExists()

        enElServidor = { Result.success(contestada) }
        pasan(30)
        rule.onNode(isDialog()).assertDoesNotExist()
        rule.onNodeWithText(titulo).assertDoesNotExist()
        sale("Ya se descontó en la caja")
        pasan(120)
        repasos(2)
        coVerify(exactly = 0) { api.depositRefund(any(), any()) }
    }

    @Test fun `P1 una respuesta en camino no se pisa, ni con un repaso que salio antes de ella`() {
        val repaso = CompletableDeferred<Result<Reservation>>()
        val respuesta = CompletableDeferred<Result<Reservation>>()
        coEvery { api.depositSettled("r1", any()) } coAnswers { respuesta.await() }
        abrir(pregunta)
        enElServidor = { repaso.await() }
        pasan(30)
        repasos(1)

        toca("Le cobramos sólo lo que faltaba")
        repaso.complete(Result.success(pregunta.copy(status = ReservationStatus.NO_SHOW, updatedAt = "2026-04-29T16:00:30.000Z")))
        pasan(90)
        assertEquals(ReservationStatus.CONFIRMED, vm.state.value.reservation?.status)
        sale("Guardando…")
        repasos(1)

        respuesta.complete(Result.success(contestada))
        pasan(0)
        rule.onAllNodesWithText("Ya se descontó en la caja").assertCountEquals(2) // la palomita y la ficha
        coVerify(exactly = 1) { api.depositSettled("r1", any()) }
    }

    @Test fun `un repaso que falla o que trae lo de antes no dice nada, y el siguiente la pone al dia`() {
        abrir(pregunta)
        for (nada in listOf(
            Result.failure(IOException("timeout")),
            Result.failure(ReservationApiException(403, "Permission 'reservations:read' required", required = "reservations:read", overridable = true)),
            Result.failure(ReservationApiException(500, "x")),
            Result.success(contestada.copy(updatedAt = "2026-04-29T15:00:00.000Z")),
        )) {
            enElServidor = { nada }
            pasan(30)
            assertNull(vm.state.value.error)
            assertFalse(vm.state.value.isLoading)
            sale(titulo)
        }
        repasos(4)
        enElServidor = { Result.success(contestada) }
        pasan(30)
        rule.onNodeWithText(titulo).assertDoesNotExist()
    }

    @Test fun `fuera de la vista y sin internet no corre, y al volver el internet relee sin esperar`() {
        abrir(pregunta)
        rule.runOnUiThread { vida.lifecycle.currentState = Lifecycle.State.STARTED }
        pasan(90)
        repasos(0)

        rule.runOnUiThread { vida.lifecycle.currentState = Lifecycle.State.RESUMED }
        rule.runOnUiThread { conRed.value = false }
        enElServidor = { Result.success(contestada) }
        pasan(90)
        repasos(0)
        sale(titulo)

        rule.runOnUiThread { conRed.value = true }
        pasan(0)
        repasos(1)
        rule.onNodeWithText(titulo).assertDoesNotExist()
    }

    @Test fun `sin nada del anticipo por esperar no corre, tampoco al volver el internet, y con la devolucion en proceso si`() {
        abrir(pregunta.copy(depositQuestion = null))
        for (r in listOf(
            sinPagar.copy(depositRequestedAt = null), // el depósito de la reserva en línea, o un SERVIDOR anterior
            sinPagar.copy(status = ReservationStatus.CANCELLED),
            contestada.copy(refundStatus = "SUCCEEDED"),
        )) {
            enElServidor = { Result.success(r.copy(updatedAt = "2026-04-29T16:05:00.000Z")) }
            rule.runOnUiThread { vm.refrescar() }
            pasan(60)
            rule.runOnUiThread { conRed.value = false }
            pasan(1)
            rule.runOnUiThread { conRed.value = true }
            pasan(60)
            repasos(0)
        }
        enElServidor = { Result.success(contestada.copy(refundStatus = "PENDING", updatedAt = "2026-04-29T16:06:00.000Z")) }
        rule.runOnUiThread { vm.refrescar() }
        pasan(0)
        sale("Devolución en proceso")
        enElServidor = { Result.success(contestada.copy(refundStatus = "SUCCEEDED", updatedAt = "2026-04-29T16:07:00.000Z")) }
        pasan(30)
        sale("Devuelto")
        repasos(1)
    }
}
