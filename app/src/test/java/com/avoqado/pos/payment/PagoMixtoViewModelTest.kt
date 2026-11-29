package com.avoqado.pos.payment

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.RepartoDeParte
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PagoMixtoViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val almacen = ViewModelStore()
    private val conectado = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns servidor
    }
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { userId } returns "staff-1"
    }
    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val mesas = mockk<TableServiceRepository>()
    private val terminal = mockk<TerminalPaymentService>(relaxed = true) {
        every { pendienteDeLaVenta(any()) } returns null
        coEvery { fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
    }
    private val sesion = TableSession()
    private val ajustes = mockk<TpvSettingsRepository>()
    private val area = mockk<AreaTicketRepository>(relaxed = true) {
        every { session.current() } returns null
    }
    private val reservas = linkedMapOf<String, PendingPaymentEntity>()
    private var antesDeInsertar: () -> Unit = {}
    private val dao = mockk<PendingPaymentDao>(relaxed = true) {
        coEvery { findForVenue(any(), any()) } coAnswers { reservas[secondArg()] }
        coEvery { insert(any(), any()) } coAnswers {
            antesDeInsertar()
            secondArg<(() -> Unit)?>()?.invoke()
            val fila = firstArg<PendingPaymentEntity>()
            reservas[fila.id] = fila
        }
    }

    private fun modelo(pideRevision: Boolean = false, pidePropina: Boolean = false): PaymentFlowViewModel {
        every { ajustes.getCurrentSettings() } returns TpvSettings(
            showReviewScreen = pideRevision,
            showTipScreen = pidePropina,
        )
        return PaymentFlowViewModel(
            orderRepository = ordenes,
            cashPaymentRepository = CashPaymentRepository(storage, dao),
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminal,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = storage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = sesion,
            syncOutbox = mockk(relaxed = true),
            customerDisplay = CustomerDisplayState(),
            areaTicketRepository = area,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            connectivityMonitor = red,
            tableServiceRepository = mesas,
        ).also { almacen.put("cobro", it) }
    }

    @After fun cerrar() { almacen.clear() }

    private fun cuenta(
        total: Int = 100_000,
        pagado: Int = 0,
        falta: Int = 100_000,
        propina: Int = 0,
        estado: String = if (pagado > 0) "PARTIAL" else "PENDING",
    ) = OrderDetail(
        id = "orden-1",
        status = "PENDING",
        paymentStatus = estado,
        preBillBalance = PreBillBalance(total, pagado, falta, propina),
    )

    private fun abrir(
        modelo: PaymentFlowViewModel,
        semilla: Int = 100_000,
        detalle: OrderDetail = cuenta(),
        tipo: CartItemType = CartItemType.CustomAmount,
        split: String = "FULLPAYMENT",
        desdeMesa: Boolean = true,
        obtenerDetalle: suspend () -> Result<OrderDetail> = { Result.success(detalle) },
    ) {
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { obtenerDetalle() }
        sesion.start(TableSession.Active(
            tableId = "mesa-1",
            tableNumber = "1",
            areaName = null,
            orderId = "orden-1",
            orderNumber = "M-1",
            version = 1,
            totalCents = semilla,
            mode = TableSession.Mode.PAYING,
        ))
        modelo.setSplitConfig(split, customAmountCents = if (split == "CUSTOMAMOUNT") 30_000 else null)
        modelo.startPaymentFlow(
            CartState(items = listOf(CartItem(type = tipo, name = "Cuenta Mesa 1", unitPrice = semilla))),
            habilitarPagoMixtoDeMesa = desdeMesa,
        )
    }

    @Test fun `P1 la mesa cobra 400 con una reserva de 400 antes del pay`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val post = CompletableDeferred<Unit>()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val reserva = reservas.getValue(arg<String>(5))
            assertEquals("EN_VUELO", reserva.syncStatus)
            assertEquals("orden-1", reserva.orderId)
            assertEquals(40_000, reserva.amountCents)
            assertEquals(0, reserva.tipCents)
            assertEquals("CUSTOMAMOUNT", reserva.splitType)
            post.await()
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        vm.confirmCashPreset(40_000)
        runCurrent()
        try {
            coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                    reservas.values.single().id, null, null, "venue-1", any(), any(), any(), any())
            }
        } finally { post.complete(Unit); runCurrent() }
    }

    @Test fun `P1 la tarjeta lleva la base de la parte la propina y el saldo completo de la lectura`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.fijarMontoDeLaParte(40_000, true, false))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 30_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 la ultima parte usa el importe leido aunque el carrito diga 50 centavos mas`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_050, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        assertEquals(RepartoDeParte.Ok(60_000, 0, 0), vm.fijarMontoDeLaParte(60_000, true, false))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 60_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 60_000)
        }
    }

    @Test fun `P1 tarjeta rechazada y despues preset de efectivo por todo cobran todo sin cambio`() = runTest {
        comprobarEfectivoTrasRechazo { confirmCashPreset(100_000) }
    }

    @Test fun `P1 tarjeta rechazada y despues efectivo tecleado por todo cobran todo sin cambio`() = runTest {
        comprobarEfectivoTrasRechazo { confirmCashCustom(100_000) }
    }

    private fun TestScope.comprobarEfectivoTrasRechazo(
        confirmar: PaymentFlowViewModel.() -> Unit,
    ) {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        vm.confirmar()
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 elegir otra vez tarjeta tras rechazo usa un monto nuevo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-2")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-2", 100_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 reintentar la tarjeta en duda conserva la llave y el monto de la misma parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val duda = TerminalPaymentResult.Undetermined("Sin respuesta", "solicitud-1")
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns duda
        coEvery { terminal.resolveOutcome("solicitud-1", any(), any()) } returns duda
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()

        vm.retry()
        runCurrent()
        assertEquals(40_000, (vm.state.value as PaymentFlowState.Undetermined).totalAmount)
        coVerify(exactly = 1) { terminal.resolveOutcome("solicitud-1", false, false) }
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 40_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 teclear efectivo recibido no aumenta la parte en efectivo que se eligio`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        vm.fijarMontoDeLaParte(40_000, true, true)
        vm.confirmCashCustom(100_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(60_000, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 la cuenta que cambio relee lo que falta y no reintenta cobrar`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta cambió", requestId = "solicitud-1",
                noSeCreo = true, cuentaCambio = true, remainingCents = 60_000)
        vm.fijarMontoDeLaParte(100_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 el porcentaje toma la cuenta entera sin sumar otra vez propina ya pagada`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, semilla = 60_000, detalle = cuenta(total = 110_000, pagado = 50_000, falta = 60_000, propina = 10_000))
        runCurrent()
        assertEquals(100_000, vm.currentTipPercentageBaseCents())
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
    }

    @Test fun `P1 si se perdio el 412 su lapida usa el saldo estructurado de la orden`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("Sin respuesta", "solicitud-1")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coEvery { terminal.resolveOutcome("solicitud-1", any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta cambió", requestId = "solicitud-1", cuentaCambio = true)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000))
        vm.recheckCardCharge()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        assertEquals(60_000, vm.estadoDeLaCuenta.value?.faltaCents)
        coVerify(exactly = 1) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 caer la red al confirmar efectivo no reserva ni envia la parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        servidor.value = false
        vm.confirmCashPreset(40_000)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 caer la red en el selector de terminal no envia la parte`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        conectado.value = false
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 perder la conexion al guardar en Room deja el monto completo sin registrar dinero`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        vm.fijarMontoDeLaParte(40_000, true, true)
        antesDeInsertar = { servidor.value = false }
        vm.confirmCashPreset(40_000)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P2 efectivo exacto configura una sola parte por todo el saldo confirmado`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        vm.confirmCashPreset(100_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 vales sin propina no guardan ni cobran si la propina sigue puesta`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertEquals(10_000, vm.buildPaymentContext().tipCents)
    }

    @Test fun `P1 un medio incompatible borra el reparto anterior antes de volver a elegir forma y monto`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)
        assertEquals("FULLPAYMENT", vm.splitType.value)
        assertTrue(reservas.isEmpty())
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        assertEquals(RepartoDeParte.Ok(60_000, 10_000, 0), vm.fijarMontoDeLaParte(70_000, true, true))
        vm.confirmCashPreset(70_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 10_000, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
    }

    @Test fun `P1 elegir tarjeta tras el aviso de vales reparte el monto con la propina`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.fijarMontoDeLaParte(40_000, true, false)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)

        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La tarjeta fue rechazada")
        vm.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), vm.repartoDeParte.value)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 30_000, 10_000, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 elegir efectivo tras el aviso de vales reparte lo recibido con la propina`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm)
        runCurrent()
        vm.submitTip(10_000)
        vm.fijarMontoDeLaParte(40_000, true, false)
        val vale = TenderTypeOption("pago-vale", 1, "Vale", false, "OTHER", false, "MORE", 0)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.repartoDeParte.value)

        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        vm.confirmCashPreset(110_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 10_000, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(0, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test fun `P1 quitar la propina de un monto sugerido deja justo el saldo que aceptan los vales`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.fijarMontoDeLaParte(35_000, false, false))
        assertEquals(RepartoDeParte.Ok(25_000, 0, 0), vm.quitarPropina())
    }

    @Test fun `P1 quitar la propina conserva el monto tecleado que ya cabe`() = runTest {
        val vm = modelo(pidePropina = true)
        abrir(vm, semilla = 25_000, detalle = cuenta(total = 25_000, falta = 25_000))
        runCurrent()
        vm.submitTip(10_000)
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), vm.fijarMontoDeLaParte(25_000, false, false))
        assertEquals(RepartoDeParte.Ok(25_000, 0, 0), vm.quitarPropina())
    }

    @Test fun `P1 abrir sin red conserva el cobro de siempre y no ofrece parcial`() = runTest {
        conectado.value = false
        val vm = modelo()
        abrir(vm)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
        conectado.value = true
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(RepartoDeParte.MontoInvalido, vm.fijarMontoDeLaParte(40_000, true, true))
        assertTrue(reservas.isEmpty())
    }

    @Test fun `P1 abrir dentro de Dividir no cambia como cobra esa parte`() = runTest {
        val vm = modelo()
        abrir(vm, split = "CUSTOMAMOUNT")
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30_000), vm.state.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    @Test fun `P1 pagar un paquete no ofrece parcial ni convierte el pago a CUSTOMAMOUNT`() = runTest {
        val vm = modelo()
        abrir(vm, tipo = CartItemType.CreditPack("paquete-1"))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals("FULLPAYMENT", vm.splitType.value)
    }

    @Test fun `P1 una cuenta de tarjetas detectada en el GET no ofrece capturar un importe parcial`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta().copy(esCuentaDeTarjetas = true))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
    }

    @Test fun `P1 un pedido de plataforma detectado en el GET no ofrece capturar un importe parcial`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta().copy(source = "RAPPI"))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
    }

    @Test fun `P1 una cuenta cancelada con saldo no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta().copy(status = "CANCELLED"), "cancelada")
    }

    @Test fun `P1 una cuenta cancelada en cero no registra un cierre de cero`() = runTest {
        comprobarCuentaCerrada(cuenta(total = 0, falta = 0).copy(status = "CANCELLED"), "cancelada")
    }

    @Test fun `P1 una cuenta borrada no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta().copy(status = "DELETED"), "cerrada")
    }

    @Test fun `P1 una cuenta con pago reembolsado no permite cobrar ni reservar`() = runTest {
        comprobarCuentaCerrada(cuenta(estado = "REFUNDED"), "cerrada")
    }

    private fun TestScope.comprobarCuentaCerrada(detalle: OrderDetail, aviso: String) {
        val vm = modelo()
        abrir(vm, detalle = detalle)
        runCurrent()
        val alAbrir = vm.state.value
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Prueba de la barrera antes del envío")
        val importe = requireNotNull(detalle.preBillBalance).remainingBalanceCents
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        vm.confirmCashPreset(importe)
        runCurrent()
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        runCurrent()
        assertTrue(alAbrir is PaymentFlowState.Error && alAbrir.message.contains(aviso))
        assertFalse(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 una cuenta en cero no se convierte en pago mixto aunque el carrito mostrara saldo`() = runTest {
        val vm = modelo()
        abrir(vm, detalle = cuenta(total = 0, falta = 0))
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(0), vm.state.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(OrderRepository.CashPayResult("p-1", null))
        vm.confirmCashPreset(0)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 0, "staff-1", 0, "FULLPAYMENT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
    }

    @Test fun `P1 un caller que no habilito pago mixto conserva la entrada anterior`() = runTest {
        val vm = modelo(pideRevision = true)
        abrir(vm, desdeMesa = false)
        runCurrent()
        assertFalse(vm.pagoMixtoDisponible.value)
        assertEquals(PaymentFlowState.CollectingRating(100_000), vm.state.value)
        coVerify(exactly = 0) { mesas.getOrderDetail(any(), any()) }
    }

    @Test fun `P1 sin lectura se reintenta el GET sin enviar dinero`() = runTest {
        val vm = modelo()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        abrir(vm, obtenerDetalle = { lectura.await() })
        runCurrent()
        vm.confirmCashPreset(100_000)
        runCurrent()
        lectura.complete(Result.failure(IOException("servidor colgado")))
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta())
        vm.retry()
        runCurrent()
        assertTrue(vm.pagoMixtoDisponible.value)
        assertTrue(reservas.isEmpty())
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
