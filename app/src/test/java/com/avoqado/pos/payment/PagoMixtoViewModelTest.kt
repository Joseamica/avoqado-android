package com.avoqado.pos.payment

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EstadoDeCancelacion
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.ConsultaDeEstado
import com.avoqado.pos.payment.data.ContextoDeCobro
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.DesenlaceDeCancelacion
import com.avoqado.pos.payment.domain.RepartoDeParte
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PagoMixtoViewModelTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())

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
    private val impresora = mockk<PrinterService>(relaxed = true)
    private lateinit var pantallaDelCliente: CustomerDisplayState
    private val terminal = mockk<TerminalPaymentService>(relaxed = true) {
        every { pendienteDeLaVenta(any()) } returns null
        coEvery { fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
    }
    private val sesion = TableSession()
    private val cancelacion = mockk<CancelacionDeCobroCoordinator>(relaxed = true)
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

    private val efectivo = CashPaymentRepository(storage, dao)

    // El repositorio del POST persiste una captura comprobada como SYNCED antes de devolver éxito.
    private fun marcarConciliado(llave: String) {
        val reserva = reservas.getValue(llave)
        assertEquals("EN_VUELO", reserva.syncStatus)
        reservas[llave] = reserva.copy(syncStatus = "SYNCED")
    }

    private fun abono(id: String, centavos: Int) =
        OrderDetailPayment(id = id, amount = centavos / 100.0, status = "COMPLETED", method = "CASH")

    private fun modelo(pideRevision: Boolean = false, pidePropina: Boolean = false): PaymentFlowViewModel {
        every { ajustes.getCurrentSettings() } returns TpvSettings(
            showReviewScreen = pideRevision,
            showTipScreen = pidePropina,
        )
        return PaymentFlowViewModel(
            orderRepository = ordenes,
            cashPaymentRepository = efectivo,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminal,
            tpvSettingsRepository = ajustes,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = impresora,
            secureStorage = storage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true),
            tableSession = sesion,
            syncOutbox = mockk(relaxed = true),
            customerDisplay = CustomerDisplayState().also { pantallaDelCliente = it },
            areaTicketRepository = area,
            cancelacionDeCobro = cancelacion,
            savedStateHandle = SavedStateHandle(),
            connectivityMonitor = red,
            tableServiceRepository = mesas,
        ).also { almacen.put("cobro", it) }
    }

    @After fun cerrar() {
        almacen.clear()
        if (::pantallaDelCliente.isInitialized) pantallaDelCliente.idle()
    }

    private fun cuenta(
        total: Int = 100_000,
        pagado: Int = 0,
        falta: Int = 100_000,
        propina: Int = 0,
        estado: String = if (pagado > 0) "PARTIAL" else "PENDING",
        pagos: List<OrderDetailPayment> = emptyList(),
    ) = OrderDetail(
        id = "orden-1",
        status = "PENDING",
        paymentStatus = estado,
        preBillBalance = PreBillBalance(total, pagado, falta, propina),
        payments = pagos,
    )

    private fun abrir(
        modelo: PaymentFlowViewModel,
        semilla: Int = 100_000,
        detalle: OrderDetail = cuenta(),
        tipo: CartItemType = CartItemType.CustomAmount,
        split: String = "FULLPAYMENT",
        desdeMesa: Boolean = true,
        apertura: String? = null,
        continuacion: Boolean = false,
        cliente: String? = null,
        orderId: String = "orden-1",
        obtenerDetalle: suspend () -> Result<OrderDetail> = { Result.success(detalle.copy(id = orderId)) },
    ) {
        coEvery { mesas.getOrderDetail("venue-1", orderId) } coAnswers { obtenerDetalle() }
        sesion.start(TableSession.Active(
            tableId = if (orderId == "orden-1") "mesa-1" else "mesa-2",
            tableNumber = if (orderId == "orden-1") "1" else "2",
            areaName = null,
            orderId = orderId,
            orderNumber = "M-1",
            version = 1,
            totalCents = semilla,
            mode = TableSession.Mode.PAYING,
        ))
        modelo.setSplitConfig(split, customAmountCents = if (split == "CUSTOMAMOUNT") 30_000 else null)
        modelo.startPaymentFlow(
            CartState(items = listOf(CartItem(type = tipo, name = "Cuenta Mesa 1", unitPrice = semilla))),
            customerId = cliente,
            apertura = apertura,
            habilitarPagoMixtoDeMesa = desdeMesa,
            continuacionDePagoMixto = continuacion,
        )
    }

    @Test fun `P1 una tarjeta heredada que se aprueba durante el GET no se reconoce con una foto anterior`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val fotoTomada = CompletableDeferred<Unit>()
        val devolverFoto = CompletableDeferred<Unit>()
        var cobrado = false
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } answers { cobrado }
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-heredado", orderId = "orden-1"),
            sinRespuesta = false,
        )
        var lecturas = 0
        var fotoNueva: Result<OrderDetail> = Result.failure(IOException("respuesta perdida"))
        abrir(vm, obtenerDetalle = {
            lecturas++
            if (lecturas == 1) {
                val vieja = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-otro", 40_000)))
                fotoTomada.complete(Unit)
                devolverFoto.await()
                Result.success(vieja)
            } else fotoNueva
        })

        try {
            runCurrent()
            assertTrue(fotoTomada.isCompleted)
            cobrado = true
            devolverFoto.complete(Unit)
            runCurrent()

            assertNull(vm.estadoDeLaCuenta.value)
            assertFalse(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
            vm.confirmCashPreset(60_000)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            runCurrent()
            assertEquals(2, lecturas)
            coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }
            coVerify(exactly = 0) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            coVerify(exactly = 0) {
                terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }

            fotoNueva = Result.success(cuenta(pagado = 80_000, falta = 20_000, pagos = listOf(
                abono("p-otro", 40_000), abono("p-heredado", 40_000).copy(method = "CREDIT_CARD"),
            )))
            vm.retry()
            runCurrent()
            assertEquals(3, lecturas)
            assertEquals(PaymentFlowState.SelectingPaymentMethod(20_000), vm.state.value)
            assertEquals(listOf("p-otro", "p-heredado"), vm.estadoDeLaCuenta.value?.pagos?.map { it.paymentId })
            coVerify(exactly = 1) { terminal.reconocerCobro(solicitud) }
            coVerify(atLeast = 1) { terminal.consultarEstado(solicitud, "venue-1", any()) }
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            devolverFoto.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 la lectura de una tarjeta heredada sin identidad comprobable conserva su marca`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = "p-otro", orderId = "otra-orden"),
            sinRespuesta = false,
        )
        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-otro", 40_000))))
        runCurrent()

        assertFalse(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertNull(vm.estadoDeLaCuenta.value)
        assertEquals("El cobro anterior sí se había realizado", vm.previousChargeResolved.value)
        vm.reconocerCobroAnteriorResuelto()
        coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }
    }

    @Test fun `P1 si cae el GET de la tarjeta heredada se queda en la cuenta y solo consulta de nuevo`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val pago = abono("p-heredado", 40_000).copy(method = "CREDIT_CARD")
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns
            ConsultaDeEstado(ChargeStatusProbe.Unreachable, sinRespuesta = true)
        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(pago)))
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR), vm.state.value)
        assertNull(vm.previousChargeResolved.value)
        assertNull(vm.estadoDeLaCuenta.value)
        coVerify(exactly = 0) { terminal.reconocerCobro(solicitud) }

        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } returns ConsultaDeEstado(
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = pago.id, orderId = "orden-1"),
            sinRespuesta = false,
        )
        vm.retry()
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        coVerify(exactly = 1) { terminal.reconocerCobro(solicitud) }
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 2) { terminal.consultarEstado(solicitud, "venue-1", any()) }
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 la tarjeta heredada en 404 o pendiente conserva la marca y deja reintentar solo GET`() = runTest {
        val vm = modelo()
        val solicitud = "solicitud-heredada"
        val pago = abono("p-heredado", 40_000).copy(method = "CREDIT_CARD")
        every { terminal.pendienteDeLaVenta("orden-1") } returns solicitud
        every { terminal.yaCobrado(solicitud) } returns true
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        var probe: ChargeStatusProbe = ChargeStatusProbe.NotFound
        coEvery { terminal.consultarEstado(solicitud, "venue-1", any()) } coAnswers {
            ConsultaDeEstado(probe, sinRespuesta = false)
        }

        abrir(vm, detalle = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(pago)))
        runCurrent()
        for (sinVeredicto in listOf(
            ChargeStatusProbe.Known("UNKNOWN", inProgress = false, orderId = "orden-1"),
            ChargeStatusProbe.Known("IN_PROGRESS", inProgress = true, orderId = "orden-1"),
            ChargeStatusProbe.Known("COMPLETED", inProgress = false, paymentId = pago.id, orderId = "orden-1"),
        )) {
            assertEquals(PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR), vm.state.value)
            assertNull(vm.previousChargeResolved.value)
            assertNull(vm.estadoDeLaCuenta.value)
            verify(exactly = 0) { terminal.reconocerCobro(solicitud) }
            probe = sinVeredicto
            vm.retry()
            runCurrent()
        }

        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        verify(exactly = 1) { terminal.reconocerCobro(solicitud) }
        coVerify(exactly = 4) { terminal.consultarEstado(solicitud, "venue-1", any()) }
        coVerify(exactly = 4) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 sin red antes de elegir efectivo total conserva la cola y el recibo de siempre`() = runTest {
        comprobarRutaLegadaSinRed(cuenta())
    }

    @Test fun `P1 sin red antes de elegir efectivo total conserva la salida aun con un abono historico`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-de-otra-caja", 40_000))))
    }

    @Test fun `P1 efectivo por importe exacto seleccionado conserva ruta legada si cae la red antes del intento`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(), elegirTotalAntes = true)
    }

    @Test fun `P1 transferencia por importe exacto seleccionado conserva ruta legada si cae la red antes del intento`() = runTest {
        comprobarRutaLegadaSinRed(cuenta(), elegirTotalAntes = true,
            forma = ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
    }

    @Test fun `P1 vale por el saldo completo conserva ruta legada si cae la red antes del intento`() = runTest {
        val vale = TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        comprobarRutaLegadaSinRed(cuenta(), forma = ManualPaymentChoice.Tender(vale))
    }

    private fun TestScope.comprobarRutaLegadaSinRed(
        detalle: OrderDetail,
        elegirTotalAntes: Boolean = false,
        forma: ManualPaymentChoice? = null,
    ) {
        val vm = modelo()
        val saldo = requireNotNull(detalle.preBillBalance).remainingBalanceCents
        // Es una apertura normal de Pagar, sin continuación de una parte de este flujo.
        abrir(vm, semilla = saldo, detalle = detalle)
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(saldo), vm.state.value)
        if (elegirTotalAntes) {
            assertEquals(RepartoDeParte.Ok(saldo, 0, 0), vm.fijarMontoDeLaParte(saldo, true, forma == null))
        }
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(IOException("sin conexión"))

        conectado.value = false
        val cambio = if (forma == null) 10_000 else 0
        if (forma == null) {
            vm.selectPaymentMethod(PaymentMethod.CASH)
            vm.confirmCashPreset(saldo + cambio)
        } else {
            vm.confirmManualChoice(forma)
        }
        runCurrent()

        val exito = vm.state.value as PaymentFlowState.Success
        assertTrue(exito.isQueued)
        assertEquals(cambio, exito.changeAmount)
        val reserva = reservas.values.single()
        assertEquals("PENDING", reserva.syncStatus)
        assertEquals("FULLPAYMENT", reserva.splitType)
        assertEquals("orden-1", reserva.orderId)
        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals(reserva.id, completion.parteEnCola)
        assertNull(completion.saldoConfirmado)
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", saldo, "staff-1", 0, "FULLPAYMENT", reserva.id,
                (forma as? ManualPaymentChoice.Fixed)?.method, (forma as? ManualPaymentChoice.Tender)?.option,
                "venue-1", any(), any(), any(), any())
        }
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 reintentar efectivo con la reserva y la misma llave conserva la ruta legada inicial`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val llaves = mutableListOf<String>()
        coEvery {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            llaves += arg<String>(5)
            assertEquals("EN_VUELO", reservas.getValue(llaves.last()).syncStatus)
            if (llaves.size == 1) Result.failure(OrderRepository.ServerException(409, "Conflicto de la orden"))
            else Result.failure(IOException("sin respuesta"))
        }

        conectado.value = false
        vm.confirmCashPreset(110_000)
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Error)
        assertEquals(1, llaves.size)
        assertEquals(llaves.single(), reservas.values.single().id)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

        conectado.value = true
        vm.retry()
        runCurrent()

        assertEquals(2, llaves.size)
        assertEquals(llaves.first(), llaves.last())
        assertEquals("PENDING", reservas.values.single().syncStatus)
        assertTrue((vm.state.value as PaymentFlowState.Success).isQueued)
        assertEquals(llaves.first(), vm.consumeCompletion()?.parteEnCola)
        coVerify(exactly = 2) {
            ordenes.recordCashPayment("orden-1", 100_000, "staff-1", 0, "FULLPAYMENT", llaves.first(), null, null,
                "venue-1", any(), any(), any(), any())
        }
        coVerify(exactly = 1) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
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
        vm.volverAMetodosTrasRechazoMixto()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(100_000), vm.state.value)
        assertEquals("La tarjeta fue rechazada", vm.avisoPagoMixto.value)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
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

        vm.confirmCashPreset(100_000)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        assertTrue(vm.state.value is PaymentFlowState.Undetermined)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        vm.recheckCardCharge()
        runCurrent()
        assertEquals(40_000, (vm.state.value as PaymentFlowState.Undetermined).totalAmount)
        vm.retry()
        runCurrent()
        assertEquals(40_000, (vm.state.value as PaymentFlowState.Undetermined).totalAmount)
        coVerify(exactly = 2) { terminal.resolveOutcome("solicitud-1", false, false) }
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal("terminal-1", 40_000, 0, null, "orden-1", "staff-1",
                any(), any(), null, 100_000)
        }
    }

    @Test fun `P1 teclear efectivo recibido no aumenta la parte en efectivo que se eligio`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000))))
        vm.fijarMontoDeLaParte(40_000, true, true)
        vm.confirmCashCustom(100_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 40_000, "staff-1", 0, "CUSTOMAMOUNT",
                any(), null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(60_000, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).cambioCents)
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
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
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

        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(total = 110_000, pagado = 110_000, falta = 0, propina = 10_000,
                estado = "PAID", pagos = listOf(abono("p-1", 100_000).copy(tipAmount = 100.0))))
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
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }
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

    @Test fun `P1 una parte cierra su reserva antes de releer y no muestra resultado intermedio`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }

        try {
            assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
            vm.confirmCashPreset(40_000)
            runCurrent()

            coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            assertEquals("SYNCED", reservas.values.single().syncStatus)
            assertFalse(vm.state.value is PaymentFlowState.Success)
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

            lectura.complete(Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000)))))
            runCurrent()
            assertFalse(vm.state.value is PaymentFlowState.Success)
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 si falla la lectura tras un efectivo solo se reintenta el GET`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("respuesta perdida"))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }

        vm.confirmCashPreset(110_000)
        runCurrent()

        assertEquals(
            PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, cambioCents = 10_000),
            vm.state.value,
        )
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 1, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        vm.retry()
        runCurrent()

        assertEquals(10_000, (vm.state.value as PaymentFlowState.Success).changeAmount)
        assertEquals(true, vm.consumeCompletion()?.saldoConfirmado)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 3) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
    }

    @Test fun `P1 una lectura que no contesta pasa a reintento sin repetir el cobro`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val sinRespuesta = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { sinRespuesta.await() }
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null))
        }

        try {
            vm.confirmCashPreset(110_000)
            runCurrent()
            assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO,
                (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
            advanceTimeBy(5_001)
            runCurrent()

            assertEquals(
                PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, cambioCents = 10_000),
                vm.state.value,
            )
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            sinRespuesta.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 no consulta sellos ni imprime hasta el ultimo saldo confirmado`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        abrir(vm, apertura = "parte-1", cliente = "cliente")
        runCurrent()
        vm.submitRating(null)
        vm.submitTip(0)
        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            if (arg<Int>(1) == 40_000) {
                Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
            } else {
                Result.success(OrderRepository.CashPayResult("p-2", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
            }
        }
        coEvery { ordenes.consultarSelloDeLaVenta(any()) } returns null
        val conAbono = cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-1", 40_000)))
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(conAbono)

        vm.confirmCashPreset(40_000)
        runCurrent()

        assertFalse(vm.state.value is PaymentFlowState.Success)
        assertFalse(pantallaDelCliente.content.value is CustomerContent.Done)
        val completion = requireNotNull(vm.consumeCompletion())
        assertEquals("orden-1", completion.orderId)
        assertEquals(60_000, completion.remainingBalanceCents)
        assertEquals(true, completion.saldoConfirmado)
        assertNull(vm.consumeCompletion())
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        // Simular sólo la nueva apertura que hace la Mesa. TableSiguienteParteTest cubre
        // el salto automático, la continuidad al girar y el cheque que lo recibe.
        abrir(vm, semilla = 60_000, detalle = conAbono, apertura = "parte-2", continuacion = true, cliente = "cliente")
        runCurrent()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(60_000), vm.state.value)
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID",
                pagos = listOf(abono("p-1", 40_000), abono("p-2", 60_000))))

        vm.confirmCashPreset(60_000)
        runCurrent()

        assertEquals("p-2", (vm.state.value as PaymentFlowState.Success).paymentId)
        assertTrue(pantallaDelCliente.content.value is CustomerContent.Done)
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta("p-1") }
        coVerify(exactly = 1) { ordenes.consultarSelloDeLaVenta("p-2") }
        coVerify(exactly = 1) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment("orden-1", 60_000, "staff-1", 0, "CUSTOMAMOUNT", any(),
                null, null, "venue-1", any(), any(), any(), any())
        }
        assertEquals(listOf(40_000, 60_000), reservas.values.map { it.amountCents })
        assertTrue(reservas.values.all { it.syncStatus == "SYNCED" })
    }

    @Test fun `P1 el ultimo efectivo en cola no muestra la cuenta pagada ni reintenta el cobro`() = runTest {
        val vm = modelo()
        abrir(vm, semilla = 60_000, detalle = cuenta(pagado = 40_000, falta = 60_000))
        runCurrent()
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            assertEquals("EN_VUELO", reservas.getValue(arg<String>(5)).syncStatus)
            conectado.value = false
            Result.failure(IOException("se perdió la respuesta del pago"))
        }

        vm.confirmCashPreset(60_000)
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        assertEquals("PENDING", reservas.values.single().syncStatus)
        vm.salirDeLaLecturaMixta()
        val completion = requireNotNull(vm.consumirSalida())
        assertEquals(false, completion.saldoConfirmado)
        assertEquals(0, completion.remainingBalanceCents)
        assertEquals(reservas.values.single().id, completion.parteEnCola)
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 0) { ordenes.consultarSelloDeLaVenta(any()) }
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 un acuse de efectivo no habilita avanzar antes de soltar la reserva del flujo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val roomPuedeTerminar = CompletableDeferred<Unit>()
        val roomEmpezo = CompletableDeferred<String>()
        coEvery { dao.borrarSiEnVuelo(any()) } coAnswers {
            val llave = firstArg<String>()
            roomEmpezo.complete(llave)
            roomPuedeTerminar.await()
            0 // El SQL de Q15 (AND 0) conserva la captura conciliada.
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 100_000, falta = 0, estado = "PAID", pagos = listOf(abono("p-1", 100_000))))
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }

        try {
            vm.confirmCashPreset(100_000)
            runCurrent()

            assertTrue(roomEmpezo.isCompleted)
            assertEquals("SYNCED", reservas.getValue(roomEmpezo.await()).syncStatus)
            assertTrue(roomEmpezo.await() in efectivo.salesNoticeReservedIds())
            assertFalse(vm.state.value is PaymentFlowState.Success)
            assertNull(vm.consumeCompletion())

            roomPuedeTerminar.complete(Unit)
            runCurrent()

            assertEquals("SYNCED", reservas.values.single().syncStatus)
            assertTrue(efectivo.salesNoticeReservedIds().isEmpty())
            assertEquals(true, vm.consumeCompletion()?.saldoConfirmado)
            coVerify(exactly = 1) { dao.borrarSiEnVuelo(any()) }
            coVerify(exactly = 1) {
                ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            roomPuedeTerminar.complete(Unit)
            runCurrent()
        }
    }

    @Test fun `P1 una cuenta reembolsada en cero despues del abono no confirma otro cobro ni liquida la mesa`() = runTest {
        comprobarCierreTrasAbono(cuenta(pagado = 40_000, falta = 0, estado = "REFUNDED"))
    }

    @Test fun `P1 una cuenta cancelada con saldo despues del abono no habilita la parte siguiente`() = runTest {
        comprobarCierreTrasAbono(cuenta(pagado = 40_000, falta = 60_000).copy(status = "CANCELLED"))
    }

    private fun TestScope.comprobarCierreTrasAbono(cierre: OrderDetail) {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cierre)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-1", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }

        assertEquals(RepartoDeParte.Ok(40_000, 0, 0), vm.fijarMontoDeLaParte(40_000, true, true))
        vm.confirmCashPreset(40_000)
        runCurrent()

        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertFalse(vm.state.value is PaymentFlowState.Success)
        assertFalse(vm.consumeCompletion()?.saldoConfirmado == true)
        assertEquals(RepartoDeParte.MontoInvalido, vm.fijarMontoDeLaParte(60_000, true, true))
        vm.confirmCashPreset(60_000)
        runCurrent()
        coVerify(exactly = 1) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals("SYNCED", reservas.values.single().syncStatus)
    }

    @Test fun `P1 una apertura de continuacion sin red exige su GET antes de volver a cobrar`() = runTest {
        val vm = modelo(pideRevision = true, pidePropina = true)
        conectado.value = false
        abrir(vm, semilla = 60_000, continuacion = true, obtenerDetalle = { Result.failure(IOException("sin red")) })
        runCurrent()

        assertEquals(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR, (vm.state.value as PaymentFlowState.LeyendoLaCuenta).paso)
        vm.confirmCashPreset(60_000)
        coVerify(exactly = 0) {
            ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue(reservas.isEmpty())

        conectado.value = true
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 75_000, falta = 25_000))
        vm.retry()
        runCurrent()
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        assertEquals(PaymentFlowState.SelectingPaymentMethod(25_000), vm.state.value)
    }

    // El fake entrega la llave en la misma costura que usa el servicio antes del POST.
    private fun seguirLlavesDeTerminal(): (String) -> Unit {
        var antesDeEnviar: ((String) -> Boolean)? = null
        every { terminal.antesDelProximoEnvio = any() } answers { antesDeEnviar = firstArg() }
        return { solicitud ->
            antesDeEnviar?.let { assertTrue(it(solicitud)) }
            antesDeEnviar = null
        }
    }

    @Test fun `P1 Cancelar desde el selector no toma la solicitud tardia de otra mesa`() = runTest {
        comprobarCancelarConResultadoTardio(mismaOrden = false)
    }

    @Test fun `P1 Cancelar desde el selector no toma la solicitud tardia de otra parte de la misma mesa`() = runTest {
        comprobarCancelarConResultadoTardio(mismaOrden = true)
    }

    private fun TestScope.comprobarCancelarConResultadoTardio(mismaOrden: Boolean) {
        val vm = modelo()
        val entregarLlave = seguirLlavesDeTerminal()
        val solicitudVieja = "solicitud-vieja"
        val pagoViejo = "p-viejo"
        val solicitudNueva = "solicitud-nueva"
        val ordenVieja = if (mismaOrden) "orden-1" else "orden-2"
        val respuestaVieja = CompletableDeferred<TerminalPaymentResult>()
        every { terminal.contextoDe(solicitudVieja) } returns
            ContextoDeCobro(solicitudVieja, "venue-1", "terminal-1", ordenVieja, 40_000, 0)
        every { terminal.contextoDe(solicitudNueva) } returns
            ContextoDeCobro(solicitudNueva, "venue-1", "terminal-1", "orden-1", 20_000, 0)
        every { terminal.aplicarDesenlaceTardio(solicitudVieja, any(), any()) } returns true
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(solicitudVieja) } returns MutableStateFlow(null)
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            if (arg<Int>(1) == 40_000) {
                entregarLlave(solicitudVieja)
                respuestaVieja.await()
            } else {
                assertEquals(20_000, arg<Int>(1))
                entregarLlave(solicitudNueva)
                TerminalPaymentResult.Error("La tarjeta fue rechazada", requestId = solicitudNueva)
            }
        }

        try {
            abrir(vm, apertura = "anterior", orderId = ordenVieja)
            runCurrent()
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SentToTerminal)
            vm.salirDejandoPendiente()
            vm.consumirSalida()
            every { cancelacion.desenlaceConocido(solicitudVieja) } returns DesenlaceDeCancelacion.SeCobro(pagoViejo)

            val saldo = if (mismaOrden) 60_000 else 100_000
            val detalle = if (mismaOrden) cuenta(pagado = 40_000, falta = saldo, pagos = listOf(
                abono(pagoViejo, 40_000).copy(method = "CREDIT_CARD"),
            )) else cuenta()
            abrir(vm, semilla = saldo, detalle = detalle, apertura = "nueva")
            runCurrent()
            assertEquals(saldo, vm.estadoDeLaCuenta.value?.faltaCents)
            vm.fijarMontoDeLaParte(20_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.Error)
            vm.volverAMetodosTrasRechazoMixto()
            vm.selectPaymentMethod(PaymentMethod.CARD)
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SelectingTerminal)

            respuestaVieja.complete(TerminalPaymentResult.Success(paymentId = pagoViejo, requestId = solicitudVieja))
            runCurrent()
            verify(exactly = 1) {
                terminal.aplicarDesenlaceTardio(solicitudVieja, CardChargeOutcome.Charged(pagoViejo), aunSiFueDeclarado = true)
            }
            assertTrue(vm.state.value is PaymentFlowState.SelectingTerminal)

            vm.cancelarVenta()
            runCurrent()
            verify(exactly = 0) { cancelacion.registrar(any()) }
            verify(exactly = 0) { terminal.marcarCancelacionPedida(any()) }
            assertTrue(vm.debeSalir.value)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            respuestaVieja.complete(TerminalPaymentResult.Undetermined("limpiar prueba", solicitudVieja))
            runCurrent()
        }
    }

    @Test fun `P1 si la tarjeta cobra al cancelar conserva la parte y relee el saldo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()

        val solicitud = "solicitud-1"
        val pago = "p-tarjeta"
        val entregarLlave = seguirLlavesDeTerminal()
        every { terminal.contextoDe(solicitud) } returns
            ContextoDeCobro(solicitud, "venue-1", "terminal-1", "orden-1", 40_000, 0)
        val cancelacionEnCurso = MutableStateFlow<EstadoDeCancelacion?>(null)
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(solicitud) } returns cancelacionEnCurso
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            entregarLlave(solicitud)
            TerminalPaymentResult.Undetermined("Sin respuesta", solicitud)
        }
        coEvery { terminal.resolveOutcome(solicitud, false, false) } returns
            TerminalPaymentResult.Success(paymentId = pago, requestId = solicitud)

        vm.fijarMontoDeLaParte(40_000, true, false)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("terminal-1")
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.Undetermined)
        vm.cancelarVenta()
        runCurrent()
        assertTrue(vm.state.value is PaymentFlowState.CancelandoCobro)

        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
            pagado = 40_000, falta = 60_000, pagos = listOf(abono(pago, 40_000).copy(method = "CREDIT_CARD")),
        ))
        cancelacionEnCurso.value = EstadoDeCancelacion.SeCobro(pago)
        runCurrent()

        assertEquals(
            PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR,
                aviso = "El cobro sí se realizó"),
            vm.state.value,
        )
        assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
        assertNull(vm.consumeCompletion())
        verify(exactly = 1) { cancelacion.cobroAplicado(solicitud) }
        verify(exactly = 1) { terminal.reconocerCobro(solicitud) }
        verify(exactly = 1) {
            cancelacion.registrar(match { it.requestId == solicitud && it.orderId == "orden-1" && !it.borrarOrden })
        }
        coVerify(exactly = 1) { terminal.resolveOutcome(solicitud, false, false) }
        coVerify(exactly = 2) { mesas.getOrderDetail("venue-1", "orden-1") }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        coVerify(exactly = 1) {
            terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `P1 la tarjeta ya enviada conserva su ruta si se corta la red en vuelo`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            respuesta.await()
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.failure(IOException("sin conexión"))

        try {
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()
            assertTrue(vm.state.value is PaymentFlowState.SentToTerminal)
            conectado.value = false
            respuesta.complete(TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1"))
            runCurrent()

            assertEquals(PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR), vm.state.value)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }

            conectado.value = true
            coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns Result.success(cuenta(
                pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-tarjeta", 40_000).copy(method = "CREDIT_CARD")),
            ))
            vm.retry()
            runCurrent()

            assertEquals(PaymentFlowState.LeyendoLaCuenta(PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR), vm.state.value)
            assertEquals(60_000, vm.consumeCompletion()?.remainingBalanceCents)
            assertNull(vm.consumeCompletion())
            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal("terminal-1", 40_000, 0, null, "orden-1", "staff-1",
                    any(), any(), null, 100_000)
            }
            coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        } finally {
            respuesta.complete(TerminalPaymentResult.Undetermined("limpiar prueba", "solicitud-1"))
            runCurrent()
        }
    }

    @Test fun `P1 una tarjeta aprobada solo cierra cuando el GET confirma el resto pagado por otra caja`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val lectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } coAnswers { lectura.await() }
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "p-tarjeta", requestId = "solicitud-1", cardLastFour = "4821")

        try {
            vm.fijarMontoDeLaParte(40_000, true, false)
            vm.selectPaymentMethod(PaymentMethod.CARD)
            vm.selectTerminalAndPay("terminal-1")
            runCurrent()

            assertTrue(vm.state.value is PaymentFlowState.LeyendoLaCuenta)
            assertNull(vm.consumeCompletion())
            lectura.complete(Result.success(cuenta(pagado = 100_000, falta = 1, estado = "PAID", pagos = listOf(
                abono("p-tarjeta", 40_000).copy(method = "CREDIT_CARD"),
                abono("otra-caja", 60_000).copy(method = "CREDIT_CARD"),
            ))))
            runCurrent()

            assertTrue(vm.state.value is PaymentFlowState.Success)
            assertEquals(0, vm.consumeCompletion()?.remainingBalanceCents)
            assertEquals(listOf("Tarjeta ····4821", "Tarjeta"), vm.estadoDeLaCuenta.value?.pagos?.map { it.etiqueta })
            coVerify(exactly = 1) {
                terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            lectura.complete(Result.failure(IOException("limpiar prueba")))
            runCurrent()
        }
    }

    @Test fun `P1 un abono con vale fisico abre el cajon y deja el recibo para el final`() = runTest {
        val vm = modelo()
        abrir(vm)
        runCurrent()
        val integrada = mockk<SavedPrinter> { every { autoOpenCashDrawer } returns true }
        every { impresora.getDefaultPrinter(PrinterRole.RECEIPT) } returns integrada
        val vale = TenderTypeOption("vale", 1, "Vale de prueba", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)
        coEvery { ordenes.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            marcarConciliado(arg(5))
            Result.success(OrderRepository.CashPayResult("p-vale", null, remainingBalanceCents = 60_000, orderPaymentStatus = "PARTIAL"))
        }
        coEvery { mesas.getOrderDetail("venue-1", "orden-1") } returns
            Result.success(cuenta(pagado = 40_000, falta = 60_000, pagos = listOf(abono("p-vale", 40_000).copy(method = "OTHER"))))

        vm.fijarMontoDeLaParte(40_000, false, false)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(vale))
        runCurrent()

        coVerify(exactly = 1) { impresora.openCashDrawer(integrada) }
        coVerify(exactly = 0) { impresora.autoPrintReceipt(any()) }
        assertEquals("Vale de prueba", vm.estadoDeLaCuenta.value?.pagos?.single()?.etiqueta)
    }
}
