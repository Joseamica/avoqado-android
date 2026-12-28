package com.avoqado.pos.designsystem.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.InventoryTransfer
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.purchaseorders.ReceiveStockSheet
import com.avoqado.pos.inventory.presentation.transfers.CreateTransferSheet
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.presentation.classsessions.CreateClassSessionDraft
import com.avoqado.pos.reservations.presentation.classsessions.CreateClassSessionScreen
import com.avoqado.pos.reservations.presentation.classsessions.CreateClassSessionViewModel
import com.avoqado.pos.reservations.presentation.detail.CancelReservationSheet
import com.avoqado.pos.reservations.presentation.detail.ReservationDetailUiState
import com.avoqado.pos.reservations.presentation.detail.ReservationDetailViewModel
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import kotlin.time.Duration

/**
 * hz:94a235df:D15: cuatro pantallas se podían cerrar con el envío en camino; el alta quedaba hecha sin que nadie lo viera y, si fallaba,
 * el motivo se perdía. En WINDOWS la ✕, Esc y tocar fuera se prueban en `HojaQueEnviaEnLaEscenaTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class NoSeCierraMientrasGuardaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var abierta by mutableStateOf(true)

    // Una corrutina que truena en el ViewModel se reporta en la prueba SIGUIENTE: aqui sale en la suya.
    @After fun soltar() {
        PantallaDelPos.guardandoAlta.value = false
        kotlinx.coroutines.test.runTest { }
    }

    private fun pintar(contenido: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { AvoqadoTheme { if (abierta) contenido() } }
        rule.waitForIdle()
    }

    private fun arrastrar(titulo: String) {
        rule.onNodeWithText(titulo).performTouchInput { swipeDown(startY = 0f, endY = 500f, durationMillis = 100) }
        rule.waitForIdle()
    }

    /** En horizontal la hoja mide 640 dp al centro: el borde izquierdo es fondo. */
    private fun tocarElFondo() {
        rule.onNodeWithContentDescription("Close sheet").performTouchInput { click(Offset(10f, height / 2f)) }
        rule.waitForIdle()
    }

    private fun atrasDeLaHoja() {
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun noSeCierra(titulo: String) {
        fun sigue(como: String) {
            assertTrue("la hoja se cerro al $como", abierta)
            rule.onNodeWithText(titulo).assertIsDisplayed()
        }
        arrastrar(titulo); sigue("arrastrar")
        tocarElFondo(); sigue("tocar el fondo")
        atrasDeLaHoja(); sigue("ir atras")
        assertTrue("las pestanas y el cambio de persona esperan", PantallaDelPos.guardandoAlta.value)
    }

    private fun seCierraComoSiempre(como: () -> Unit) {
        assertFalse("sin envio las pestanas quedan libres", PantallaDelPos.guardandoAlta.value)
        como()
        assertFalse("sin envio la hoja se cierra", abierta)
    }

    // --- Nueva transferencia ---

    private val creando = MutableStateFlow(false)

    private fun transferencia() {
        val vm = mockk<InventoryViewModel>(relaxed = true) {
            every { isSaving } returns creando
            every { creandoTransferencia } returns creando
            every { stockItems } returns MutableStateFlow(emptyList())
        }
        pintar { CreateTransferSheet(viewModel = vm, onDismiss = { abierta = false }) }
    }

    private fun guardar(si: Boolean) {
        rule.runOnIdle { creando.value = si }
        rule.waitForIdle()
    }

    @Test fun `transferencia no se cierra mientras se crea y despues si arrastrando`() {
        transferencia()
        guardar(true)
        noSeCierra("Nueva transferencia")
        guardar(false)
        seCierraComoSiempre { arrastrar("Nueva transferencia") }
    }

    @Test fun `transferencia sin envio se cierra tocando el fondo`() {
        transferencia()
        seCierraComoSiempre { tocarElFondo() }
    }

    @Test fun `transferencia sin envio se cierra con atras`() {
        transferencia()
        seCierraComoSiempre { atrasDeLaHoja() }
    }

    // --- La bandera de la transferencia, con su ViewModel real ---

    private val repository = mockk<InventoryRepository>(relaxed = true)

    private fun inventario(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.purchaseOrders } returns MutableStateFlow(listOf(orden))
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.transfers } returns MutableStateFlow(emptyList())
        every { repository.venueIdActual() } returns "venue-a"
        coEvery { repository.fetchTransfers() } returns Result.success(Unit)
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
            refreshGateFactory = factory,
            borradores = mockk<BorradorDeConteoStore>(relaxed = true) {
                every { leer() } returns null
                every { cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor>().also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
            },
            inventoryCountSyncCoordinator = null,
        )
    }

    private fun bandera(resultado: Result<InventoryTransfer>) {
        val respuesta = CompletableDeferred<Result<InventoryTransfer>>()
        val vm = inventario()
        coEvery { repository.createTransfer(any(), any(), any(), any()) } coAnswers { respuesta.await() }
        rule.runOnUiThread { vm.createTransfer("A", "B") }
        rule.waitForIdle()
        assertTrue(vm.creandoTransferencia.value)
        respuesta.complete(resultado)
        rule.waitForIdle()
        assertFalse("la bandera se apaga siempre", vm.creandoTransferencia.value)
        assertEquals("el resultado llego como lo que es", resultado.isFailure, vm.errorDeTransferencia.value != null)
    }

    @Test fun `la bandera de la transferencia se apaga cuando se crea`() =
        bandera(Result.success(InventoryTransfer("t-1", "venue-a", "A", "B", "DRAFT", createdAt = "2026-12-24", createdByName = "")))

    @Test fun `la bandera de la transferencia se apaga cuando falla`() =
        bandera(Result.failure(java.net.ConnectException("sin red")))

    // --- Recibir mercancia, con su ViewModel real ---

    private val orden = PurchaseOrder(
        id = "po-1", venueId = "venue-a", supplierName = "Proveedor", status = "SENT",
        items = listOf(PurchaseOrderItem(id = "item-1", productName = "Harina", orderedQuantity = 20.0, receivedQuantity = 0.0)),
        createdAt = "2026-12-08", createdByName = "",
    )
    private val recepcion = CompletableDeferred<Result<Unit>>()

    private fun recibir(): InventoryViewModel {
        val vm = inventario()
        coEvery { repository.receivePurchaseOrder("po-1", any(), any()) } coAnswers { recepcion.await() }
        pintar { ReceiveStockSheet(order = orden, viewModel = vm, onDismiss = { abierta = false }) }
        return vm
    }

    /** El toque va por su acción: en una hoja de Robolectric el dedo no siempre alcanza el botón mientras la hoja se acomoda. */
    private fun confirmarRecepcion(vm: InventoryViewModel) {
        rule.onNodeWithText("Confirmar recepcion").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue("la recepcion no salio", vm.recibiendo.value)
    }

    @Test fun `recibir mercancia no se cierra mientras envia y si falla se ve el motivo y ya se puede salir`() {
        val vm = recibir()
        confirmarRecepcion(vm)
        noSeCierra("Recibir mercancia")

        recepcion.complete(Result.failure(Exception("Esa orden ya no acepta entregas")))
        rule.waitForIdle()
        assertFalse("la recepcion sigue en camino", vm.recibiendo.value)
        rule.onNodeWithText("Esa orden ya no acepta entregas").assertIsDisplayed()
        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
        // Arrastrando: tras la ventana del motivo, el «ultimo dialogo» de Robolectric es ella y no la hoja.
        seCierraComoSiempre { arrastrar("Recibir mercancia") }
    }

    @Test fun `recibir mercancia se cierra sola cuando entra`() {
        confirmarRecepcion(recibir())
        recepcion.complete(Result.success(Unit))
        rule.waitForIdle()
        assertFalse(abierta)
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }

    // --- Cancelar reserva ---

    private val cita = MutableStateFlow(ReservationDetailUiState())

    private fun cancelacion() {
        val vm = mockk<ReservationDetailViewModel>(relaxed = true) { every { state } returns cita; every { cosa } returns "cita" }
        pintar { CancelReservationSheet(onDismiss = { abierta = false }, formatter = VenueDateTimeFormatter(mockk(relaxed = true)), viewModel = vm) }
    }

    private fun cancelando() {
        rule.runOnIdle { cita.update { it.copy(pendingAction = ReservationAction.CANCEL) } }
        rule.waitForIdle()
    }

    @Test fun `cancelar reserva no se cierra mientras guarda`() {
        cancelacion()
        cancelando()
        noSeCierra("Cancelar cita")
    }

    @Test
    @Config(qualifiers = "w900dp-h300dp-land")
    fun `si la cancelacion falla el motivo y el boton se ven aun con poco alto`() {
        cancelacion()
        cancelando()
        rule.runOnIdle { cita.update { it.copy(pendingAction = null, error = "La reserva ya esta en otro estado") } }
        rule.waitForIdle()

        rule.onNodeWithText("La reserva ya esta en otro estado").assertIsDisplayed()
        rule.onNodeWithText("Confirmar cancelación").assertIsDisplayed()
        seCierraComoSiempre { atrasDeLaHoja() }
    }

    @Test fun `al cancelarse la hoja se cierra sola`() {
        cancelacion()
        cancelando()
        rule.runOnIdle { cita.update { it.copy(pendingAction = null, justCompletedAction = ReservationAction.CANCEL) } }
        rule.waitForIdle()
        assertFalse(abierta)
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }

    // --- Crear clase ---

    private val enviandoClase = MutableStateFlow(false)
    private val resultado = MutableStateFlow<Result<String>?>(null)
    private var salidas = 0
    private var atrasDeQuienLaAbre = 0

    private fun clase() {
        val vm = mockk<CreateClassSessionViewModel>(relaxed = true) {
            every { draft } returns MutableStateFlow(CreateClassSessionDraft(productId = "p", productName = "Yoga"))
            every { isSubmitting } returns enviandoClase
            every { result } returns resultado
            every { products } returns MutableStateFlow(emptyList())
            every { staff } returns MutableStateFlow(emptyList())
        }
        pintar {
            androidx.activity.compose.BackHandler { atrasDeQuienLaAbre++ }   // como el navegador, registrado antes
            CreateClassSessionScreen(onClose = { salidas++ }, viewModel = vm)
        }
    }

    private fun atras() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun enviar(si: Boolean) {
        rule.runOnIdle { enviandoClase.value = si }
        rule.waitForIdle()
    }

    @Test fun `crear clase no se sale mientras guarda ni con la X ni atras ni las pestanas`() {
        clase()
        enviar(true)

        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        atras()
        assertEquals("atras no llega a quien la abrio", 0, atrasDeQuienLaAbre)
        assertTrue(PantallaDelPos.guardandoAlta.value)
        // Otra hoja encima podria soltar el candado (la de «Crear producto» lo escribe): mientras guarda no se abre ninguna.
        rule.onNodeWithText("10 plazas").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Capacidad").assertDoesNotExist()

        enviar(false)
        assertFalse(PantallaDelPos.guardandoAlta.value)
        rule.onNodeWithContentDescription("Cerrar").assertIsEnabled().performClick()
        assertEquals(1, salidas)
        atras()
        assertEquals(1, atrasDeQuienLaAbre)
    }

    @Test fun `si la clase falla el motivo queda arriba junto a Crear`() {
        clase()
        enviar(true)
        rule.runOnIdle { resultado.value = Result.failure(Exception("Ese horario ya esta ocupado")); enviandoClase.value = false }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(20_000)   // un aviso de abajo ya se habria ido

        rule.onNodeWithText("Ese horario ya esta ocupado").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cerrar").assertIsEnabled()
    }
}
