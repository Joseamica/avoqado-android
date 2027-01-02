package com.avoqado.pos.payment

import com.avoqado.pos.payment.data.model.ObjetivoDeLaDeclaracion
import com.avoqado.pos.payment.data.model.OrigenDeLaDeclaracion
import com.avoqado.pos.payment.data.ContextoDeCobro
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.data.ResultadoDeDeclaracion
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.CardChargeOutcome
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EntregaPorWifi
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentErrorSource
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.payment.presentation.AVISO_SALDO_SIN_CONFIRMAR
import com.avoqado.pos.payment.presentation.COBRO_SIN_RESPUESTA_SOLO_CON_RED
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.cobraLosValesDeLaSesion
import com.avoqado.pos.payment.presentation.evidenciaDelCobro
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.payment.presentation.tipCentsForPercent
import com.avoqado.pos.payment.presentation.textoDeCuentaCambiada
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.data.model.KitchenItem
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.ProductOverride
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentFlowViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val paymentSyncService = mockk<PaymentSyncService>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val kdsRepository = mockk<KDSRepository>(relaxed = true)
    private val kdsOrderBus = mockk<KDSOrderBus>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
    private val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)

    /** Visible para poder comprobar CUÁNDO se persiste una comanda que no salió. */
    private val almacenDePendientes = AlmacenEnMemoria()
    /** Con el empuje por WiFi (KDS 3.5): así «Ya la canté» cierra —o NO cierra— las entregas de su comanda. */
    private val storeDePendientes by lazy { ComandasPendientesStore(almacenDePendientes, entregaPorWifi) }
    /** Etapa 3 del KDS (3.4): la cola donde el despachador deja la marca del papel de respaldo. */
    private val colaDeMarcas = mockk<SyncOutbox>(relaxed = true)
    /**
     * Etapa 3 del KDS (3.5): la pantalla de Barra ACUSA — sin acuse D6 la sacaría de respaldo y la marcaría. Lo que
     * estas pruebas miden es el reparto del ViewModel, no D6 (D6 vive en `ComandaDispatcherTest`). Una prueba que
     * simula que la pantalla NO contesta lo re-stubbea (`P1 venta en efectivo SIN RED`).
     */
    private val entregaPorWifi = mockk<EntregaPorWifi>(relaxed = true) {
        coEvery { entregar(any(), any()) } returns setOf("st_barra")
        every { deviceId } returns "tablet-1"
    }
    /** «La libreta»: visible para comprobar qué se le reporta al servidor (y al gerente) — Codex código r2. */
    private val reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)
    /** D6 de Flautas: para el servidor, toda estación con pantalla lo sigue siendo (una prueba puede decir que ya no). */
    private val estadoDePantallas = mockk<com.avoqado.pos.kds.data.EstadoDePantallasDeCocina> {
        every { esPantallaDelServidor(any()) } returns true
    }
    /** El MISMO dispatcher que ve el ViewModel y el reintento periódico — ver más abajo. */
    private val comandaDispatcherReal by lazy {
        ComandaDispatcher(
            printConfigRepository,
            ReintentoDeComanda(comandaPrinter, reporteDeComandas = reporteDeComandas),
            printerService,
            colaDeMarcas,
            entregaPorWifi,
            estadoDePantallas,
            // El ámbito de la app, sobre el reloj de la prueba: los reintentos no duermen de verdad.
        ).also { it.fondo = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main) }
    }

    /** Un negocio sin estaciones con UNA impresora de cocina automática. */
    private fun conImpresoraDeCocina() {
        val cocina = com.avoqado.pos.printing.data.model.SavedPrinter(
            id = "k1", name = "Cocina", connectionType = "wifi", address = "192.168.1.50", port = 9100,
            roles = listOf("kitchen"), autoPrintKitchenTickets = true,
        )
        every { printerService.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(listOf(cocina))
        every { printerService.getPrinters(com.avoqado.pos.printing.data.model.PrinterRole.KITCHEN) } returns listOf(cocina)
    }

    private lateinit var viewModel: PaymentFlowViewModel

    /** Final fix (F1, I-2): la copia de «Pedidos», REAL sobre un disco de memoria. Sin filas, ninguna venta la reescribe. */
    private val discoDeLaCopia = mutableMapOf<String, com.avoqado.pos.core.data.local.PayloadCache.Cached>()
    /** D12 · Opción D: la puerta de la cuenta; por default no hay cuenta que coordinar (como hoy). */
    private val cuentasEntreCajas = mockk<com.avoqado.pos.core.data.lan.CuentasEntreCajas>(relaxed = true).also {
        coEvery { it.puerta(any(), any(), any(), any(), any(), any(), any(), any()) } returns com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Libre
        every { it.autorizacionVigente(any()) } returns true
    }

    private val copiaDeCuentas = com.avoqado.pos.orders.data.CopiaDeCuentas(mockk<com.avoqado.pos.core.data.local.PayloadCache> {
        coEvery { loadDurable(any(), any()) } answers { discoDeLaCopia["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            discoDeLaCopia["${firstArg<String>()}|${secondArg<String>()}"] = com.avoqado.pos.core.data.local.PayloadCache.Cached(thirdArg(), 0)
        }
    }).also { it.io = kotlinx.coroutines.Dispatchers.Unconfined }

    /** La sesión de mesa REAL que ve el ViewModel (A5: una mesa en PAYING no puede capturar el cobro de un pedido web). */
    private val sesionDeMesa = com.avoqado.pos.tables.data.TableSession()

    /** El espejo REAL de la pantalla del cliente: se guarda para leer lo que el ViewModel le empuja. */
    private lateinit var customerDisplay: com.avoqado.pos.customerdisplay.CustomerDisplayState

    /**
     * El coordinador de la cancelación durable, REAL, con disco en memoria y transporte falso: si
     * fuera un mock relajado, «Cancelar» no registraría nada y estas pruebas pasarían sin ejercitar
     * una sola línea del camino que dicen guardar.
     */
    private val almacenDeCancelaciones = AlmacenQuePuedeFallar()
    private val storeDeCancelaciones = com.avoqado.pos.payment.data.CancelacionesDeCobroEnTexto(almacenDeCancelaciones)
    private val transporteDeCancelacion = CancelacionTransportFalso()
    private lateinit var cancelacionDeCobro: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator

    @Before
    fun setup() {
        // hz:f32fb920:D1: el mock relajado inventaría un pago encontrado por su llave; por default el SERVIDOR no lo tiene.
        coEvery { orderRepository.pagoDeValesPorLlave(any(), any(), any()) } returns null
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(showReviewScreen = false, showTipScreen = false)

        coEvery {
            // `any()` cubre las dos rutas: la sonda automática la pide marcada como
            // de fondo, y elegir "Cobrar con terminal" la pide sin marcar.
            terminalPaymentService.fetchOnlineTerminals(any())
        } returns TerminalListResult.Success(
            listOf(
                OnlineTerminal(
                    terminalId = "t1",
                    name = "Terminal 1",
                    isOnline = true,
                    hasSocket = true,
                ),
            ),
        )

        every {
            cashPaymentRepository.processCashPayment(any(), any())
        } returns CashPaymentResult.Success(changeCents = 0)

        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "fast-pay-1", receiptAccessKey = null))

        coEvery {
            cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any())
        } returns null

        coEvery {
            kdsRepository.createOrder(any(), any(), any(), any())
        } returns Result.success(Unit)

        coEvery { kdsOrderBus.publish(any()) } returns Unit
        coEvery { printerService.autoPrintReceipt(any()) } returns Unit
        coEvery { printerService.manualPrintReceipt(any()) } returns PrinterService.PrintOutcome.Printed(1)
        // D2 (Codex código r1 #2): el despachador lee las impresoras guardadas de la caja; un mock relajado no da una lista.
        every { printerService.savedPrinters } returns kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-456"
        every { secureStorage.venueId } returns "venue-1"
        every { areaTicketRepository.session.current() } returns null
        // Entradas del camino del dinero: se fijan explícitas, nunca al valor por defecto de un
        // mock relajado. Sin cobro en vuelo y sin contexto guardado, salvo donde la prueba diga.
        every { terminalPaymentService.intentoEnVuelo() } returns null
        every { terminalPaymentService.contextoDe(any()) } returns null
        // Desde el 25-sep la tarjeta pregunta por el pendiente de ESTA venta y avisa de los de las demás. Sin pendientes,
        // salvo donde la prueba diga: un mock relajado devolvería "" como si hubiera uno.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns emptyList()
        // H6: el lote de la revisión de fondo lo elige el servicio (rota por turnos). Aquí, los más nuevos, como antes; la
        // rotación de verdad se prueba con el servicio REAL (`AvisoDuraderoDeOtrasVentasTest`).
        every { terminalPaymentService.loteDeRevision(any(), any()) } answers {
            firstArg<List<ContextoDeCobro>>().take(secondArg())
        }

        // PRINT_STATIONS — default to "no stations configured" so existing tests keep
        // exercising the legacy single-ticket path unless a test overrides this.
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        coEvery { printConfigRepository.savedConfig(any()) } coAnswers { printConfigRepository.getCurrentConfig() }
        every { printerService.getPrinters(any()) } returns emptyList()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        // Sin `start()`: sin reloj de fondo que haga girar a `advanceUntilIdle`.
        cancelacionDeCobro = com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator(
            store = storeDeCancelaciones,
            transporte = transporteDeCancelacion,
            conectado = kotlinx.coroutines.flow.MutableStateFlow(true),
            servidorAlcanzable = kotlinx.coroutines.flow.MutableStateFlow(true),
            scope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main,
            ),
            reloj = { 0L },
            esperasDeSondeo = listOf(1_000L, 2_000L),
        )

        viewModel = nuevoViewModel()
    }

    /** D12 · arreglo final: el MISMO ViewModel, con otra puerta de cuentas (la REAL, en las pruebas de dos cajas). */
    private fun nuevoViewModel(
        cuentas: com.avoqado.pos.core.data.lan.CuentasEntreCajas = cuentasEntreCajas,
        /** hz:a5bfa5e4:D7: la MISMA pantalla del cliente para un segundo cobro, como en la app (es un singleton). */
        pantalla: com.avoqado.pos.customerdisplay.CustomerDisplayState? = null,
        /** hz:d97109a2:D2: de dónde relee la cuenta el ticket final; null = sin relectura. */
        mesas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    ) =
        PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = paymentSyncService,
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = kdsRepository,
            kdsOrderBus = kdsOrderBus,
            printerService = printerService,
            secureStorage = secureStorage,
            comandasPendientesStore = storeDePendientes,
            // 🔴 El REAL, con el mismo almacén y el mismo dispatcher: si aquí fuera un mock
            // relajado, «Volver a imprimir» no mandaría nada y las pruebas del botón pasarían
            // sin ejercitar una sola línea del camino que dicen guardar.
            replayDeComandas = ReplayDeComandasPendientes(storeDePendientes, comandaDispatcherReal),
            // 🔴 NO REGRESIÓN: el despachador va REAL, armado con los mismos mocks de siempre.
            // Mockearlo escondería justo lo que hay que probar — los tests de abajo siguen
            // verificando `printerService.autoPrintKitchenTicket` y `comandaPrinter.printComandas`
            // tal cual los verificaban antes de que ComandaDispatcher existiera, así que si la
            // extracción cambiara UNA llamada del camino post-pago, truenan.
            //
            // Task 4 + ronda de arreglo 1: `ReintentoDeComanda` también va REAL, construido con el
            // MISMO `comandaPrinter` de siempre (su default `esperar = { delay(it) }`; ya es
            // inyectable por Hilt de punta a punta, pero aquí se sigue construyendo a mano, igual
            // que `ComandaDispatcher`, para poder controlarlo desde el mismo mock). Bajo
            // `UnconfinedTestDispatcher` + `advanceUntilIdle()` los `delay()` del reintento se
            // saltan en tiempo virtual; sin `advanceUntilIdle()` la coroutine queda SUSPENDIDA ahí,
            // que es justo lo que exige "el cobro nunca se frena".
            comandaDispatcher = comandaDispatcherReal,
            tableSession = sesionDeMesa,
            syncOutbox = mockk(relaxed = true),
            customerDisplay = pantalla ?: com.avoqado.pos.customerdisplay.CustomerDisplayState().also { customerDisplay = it },
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = cancelacionDeCobro,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            copiaDeCuentas = copiaDeCuentas,
            cuentasEntreCajas = cuentas,
            tableServiceRepository = mesas,
        )

    @Test
    fun `mixed cart includes custom amount in create order request`() = runTest {
        val requestSlot = slot<CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(requestSlot), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(
            CreateOrderResponse(success = true, data = OrderData(id = "order-1")),
        )
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        val productItem = CartItem(
            id = "line-product",
            type = CartItemType.ProductItem("prod-1"),
            name = "Hamburguesa",
            unitPrice = 1000,
        )
        val customAmount = CartItem(
            id = "line-custom",
            type = CartItemType.CustomAmount,
            name = "Cargo servicio",
            unitPrice = 300,
        )
        val cart = CartState(items = listOf(productItem, customAmount))

        viewModel.startPaymentFlow(cart)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val request = requestSlot.captured
        assertEquals(2, request.items.size)
        assertTrue(request.items.any { it.productId == "prod-1" })
        assertTrue(request.items.any { it.productId == null && it.name == "Cargo servicio" && it.unitPrice == 300 })
        assertEquals(1300, request.subtotal)
        assertEquals(1300, request.total)
    }

    @Test
    fun `retry on card error reuses existing order and does not create a second one`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(
            CreateOrderResponse(success = true, data = OrderData(id = "order-1")),
        )
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal offline")

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-product",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Pizza",
                    unitPrice = 1500,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.retry()
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) { orderRepository.createOrder(any(), "user-456", any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 2) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1",
                amountCents = 1500,
                tipCents = 0,
                rating = null,
                orderId = "order-1",
                processedByStaffId = "user-456",
            )
        }
        assertTrue(viewModel.state.value is PaymentFlowState.Error)
    }

    // MARK: - Doble cobro con tarjeta (incidente 2026-08-10, Sunmi D3)

    /** Carrito mínimo con un producto, para los casos de tarjeta. */
    private fun cardCart() = CartState(
        items = listOf(
            CartItem(
                id = "line-product",
                type = CartItemType.ProductItem("prod-1"),
                name = "Pizza",
                unitPrice = 1500,
            ),
        ),
    )

    private fun stubOrderCreation() {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1")))
    }

    // MARK: - Cancelar es una PETICIÓN, no una garantía

    /**
     * Deja el envío EN VUELO para poder cancelar en medio, como el cajero de verdad: manda el
     * cobro, el cliente empieza a pagar, y la cancelación sale antes de que la terminal conteste.
     */
    private fun terminalRespondsLate(result: TerminalPaymentResult) {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } coAnswers {
            kotlinx.coroutines.delay(60_000)
            result
        }
        // La venta arranca SIN cobro pendiente propio, como en producción. Explícito a propósito: es
        // una entrada del camino del dinero y no puede depender del valor por defecto de un mock relajado.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        // Con el POST en vuelo, «Cancelar» apunta a ESA solicitud: es lo que el servicio real
        // devuelve desde antes del POST y hasta que el intento termina.
        every { terminalPaymentService.intentoEnVuelo() } returns
            com.avoqado.pos.payment.data.IntentoDeCobroEnVuelo("req-1", "t1", "venue-1")
        // Y el envío le dice a su venta con qué solicitud salió (hz:f240839f:D15).
        every { terminalPaymentService.antesDelProximoEnvio = any() } answers { firstArg<((String) -> Boolean)?>()?.invoke("req-1") }
    }

    @Test
    fun `si la terminal cobro DESPUES de cancelar, el cobro no desaparece`() = runTest {
        // 🔴 El hueco: cancelar es una PETICIÓN, no una garantía. Si la tarjeta ya se pasó, la
        // terminal cobra igual y avisa TARDE. El guard de resultado obsoleto tiraba ese
        // desenlace ENTERO —incluido el cobro exitoso—: el dinero salía, la venta quedaba
        // marcada como impaga y el cajero cobraba otra vez.
        stubOrderCreation()
        terminalRespondsLate(TerminalPaymentResult.Success(paymentId = "pay-tarde", requestId = "req-1"))

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000) // el envío sigue en vuelo: el cliente está pagando
        viewModel.cancel() // el cajero cancela desde el POS
        advanceUntilIdle() // …y la terminal contesta "cobrado", tarde

        // La referencia queda en la lista DURABLE: la próxima venta se topa con ella
        // y el cajero puede resolverla desde "Cobro sin confirmar".
        // 🔴 `aunSiFueDeclarado = true`: el cobro SÍ pasó. Un éxito tardío manda sobre una
        // declaración ya aceptada — si no, la app silenciaría dinero real (P2 de Codex, 20-sep).
        verify {
            terminalPaymentService.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Charged("pay-tarde"), aunSiFueDeclarado = true)
        }
        // Pero NO se secuestra la pantalla de la que el cajero ya se fue.
        assertFalse(
            "cancelar significa que la pantalla no se toca",
            viewModel.state.value is PaymentFlowState.Success,
        )
    }

    @Test
    fun `un desenlace tardio que sigue sin saberse tambien queda pendiente`() = runTest {
        stubOrderCreation()
        terminalRespondsLate(
            TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1"),
        )

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        viewModel.cancel()
        advanceUntilIdle()

        // Sigue sin saberse: NO se pisa una declaración aceptada con un desenlace incierto.
        verify {
            terminalPaymentService.aplicarDesenlaceTardio(
                "req-1", CardChargeOutcome.Undetermined("No pudimos confirmar el cobro."), aunSiFueDeclarado = false,
            )
        }
    }

    @Test
    fun `cancelar antes de que la terminal haga nada sigue cancelando limpio`() = runTest {
        // El camino feliz. El server contesta 409 'Cancelado' ⇒ consta que NO hubo cargo:
        // ni referencia colgada ni pantalla de "Cobro sin confirmar" fantasma en la venta
        // siguiente. Si esto se rompe, cada cancelación normal deja un fantasma.
        stubOrderCreation()
        terminalRespondsLate(TerminalPaymentResult.Error("Cancelado"))

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        viewModel.cancel()
        advanceUntilIdle()

        // Consta que no hubo cargo (y el servicio ya soltó su entrada al contestar): nada que re-armar.
        verify(exactly = 0) { terminalPaymentService.aplicarDesenlaceTardio(any(), any(), any()) }
        assertFalse(
            "una cancelación limpia no deja pantalla de cobro sin confirmar",
            viewModel.state.value is PaymentFlowState.Undetermined,
        )
    }

    @Test
    fun `un desenlace tardio sólo toca SU cobro y conserva la entrada del que el cajero mando despues`() = runTest {
        // La venta ya avanzó a otra cosa: hay un cobro POSTERIOR sin confirmar. 🔴 Desde el 25-sep
        // cada cobro conserva su entrada: el rezagado deja la SUYA (con dinero encima) y no toca
        // la del otro. Antes la ranura era una sola y el rezagado se quedaba sin lugar.
        stubOrderCreation()
        terminalRespondsLate(TerminalPaymentResult.Success(paymentId = "pay-viejo", requestId = "req-viejo"))
        // La venta arranca sin pendiente propio (si no, la tarjeta ni siquiera saldría) y el otro cobro
        // aparece mientras el rezagado sigue en vuelo.
        var armada: String? = null
        every { terminalPaymentService.pendienteDeLaVenta(any()) } answers { armada }

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(1_000)
        armada = "req-nuevo" // el cajero ya mandó OTRO cobro y ése quedó sin confirmar
        viewModel.cancel()
        advanceUntilIdle()

        verify {
            terminalPaymentService.aplicarDesenlaceTardio("req-viejo", CardChargeOutcome.Charged("pay-viejo"), aunSiFueDeclarado = true)
        }
        verify(exactly = 0) { terminalPaymentService.aplicarDesenlaceTardio("req-nuevo", any(), any()) }
    }

    @Test
    fun `un desenlace no confirmado NO se pinta como Error`() = runTest {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        // Ni Success ni Error: el estado honesto.
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)
    }

    @Test
    fun `retry con un cobro sin resolver NO cobra — primero consulta`() = runTest {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")
        coEvery {
            terminalPaymentService.resolveOutcome("req-1")
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.retry()
        advanceUntilIdle()

        // 🔴 Lo que produjo el doble cobro: retry() mandaba a cobrar de nuevo a ciegas.
        // Ahora sólo se consulta — el cargo sigue siendo UNO solo.
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("req-1") }
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)
    }

    @Test
    fun `si la re-consulta dice que SI se cobro, el cajero ve exito y no un error`() = runTest {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")
        // El escenario exacto del incidente: la terminal SÍ cobró, la app se enteró tarde.
        coEvery {
            terminalPaymentService.resolveOutcome("req-1")
        } returns TerminalPaymentResult.Success(paymentId = "pay-tarde")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.recheckCardCharge()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertTrue("debe terminar en éxito, sin error a la vista", state is PaymentFlowState.Success)
        assertEquals("pay-tarde", (state as PaymentFlowState.Success).paymentId)
        assertEquals(PaymentMethod.CARD, state.method)
        // Y jamás un segundo cargo.
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `si consta que NO se cobro, recien ahi se ofrece cobrar`() = runTest {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")
        coEvery {
            terminalPaymentService.resolveOutcome("req-1")
        } returns TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.")
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(
            listOf(OnlineTerminal(terminalId = "t1", name = "Caja 1")),
        )

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.retry()
        advanceUntilIdle()

        // Rechazo confirmado ⇒ consta que no hubo cargo ⇒ es seguro volver a cobrar.
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `un cobro sin resolver de ESTA venta frena su TARJETA, nunca el efectivo`() = runTest {
        // 🔴 El agujero que esta prueba cierra: el cajero ve "Cobro sin confirmar", se va a
        // Transacciones a comprobar si el pago entró, vuelve y cobra — pantalla nueva, cero
        // advertencia, SEGUNDO CARGO. La llave vive en DISCO justo para eso, y sigue vigente.
        //
        // 🔴 Lo que cambió el 21-sep (founder, viéndolo en la D3): antes esto cortaba la venta
        // ENTERA y el negocio no podía cobrar ni en efectivo. Un cargo de tarjeta no se duplica
        // con efectivo: son instrumentos distintos. Se bloquea lo que de verdad puede duplicarlo.
        //
        // 🔴 Y el 25-sep (founder): sólo espera la MISMA venta. El pendiente de otra venta avisa y no frena.
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-1"

        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()

        // La caja NO se cierra: se puede llegar a elegir cómo cobrar.
        assertFalse(
            "el pendiente no puede dejar al negocio sin vender (fue ${viewModel.state.value})",
            viewModel.state.value is PaymentFlowState.Undetermined,
        )

        // Pero mandar ESTA venta a una terminal sí obliga a resolver su cobro pendiente.
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val state = viewModel.state.value
        assertTrue("con TARJETA sí se topa con el cobro pendiente", state is PaymentFlowState.Undetermined)
        // Controlador (26-sep): no lo mandó ESTE flujo ⇒ se revisa sin adoptarlo, y se dice de quién es.
        assertTrue("no lo mandó ESTE flujo: se revisa", (state as PaymentFlowState.Undetermined).fromPreviousSale)
        assertEquals("Quedó un cobro sin confirmar de esta venta. ${CardChargeDecision.UNDETERMINED_MESSAGE}", state.message)
        // Y nadie cobró nada por el camino.
        coVerify(exactly = 0) {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `confirmar el cobro de la venta ANTERIOR no marca como pagada la venta actual`() = runTest {
        // Distinción crítica: la llave pendiente era de otra venta. Que aquel cobro sí haya
        // pasado NO paga la venta que el cajero tiene ahora en el carrito.
        // 🔴 Desde el 25-sep ese pendiente ya no frena la tarjeta: se llega a él con «Revisar», desde el aviso
        // de la selección de terminal.
        stubOrderCreation()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("req-vieja", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("req-vieja") } returnsMany listOf(
            // La revisión de fondo todavía no sabe nada: el aviso ofrece «Revisar».
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-vieja"),
            TerminalPaymentResult.Success(paymentId = "pay-vieja"),
        )

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()

        assertFalse(
            "jamás dar por pagada la venta actual con el cobro de otra",
            viewModel.state.value is PaymentFlowState.Success,
        )
        // El desenlace se anuncia por el canal que CIERRA el flujo: el cajero vino a resolver
        // un pendiente, no a cobrar, así que vuelve a su carrito con el mensaje en pantalla.
        // Antes se quedaba dentro del flujo y el aviso se desvanecía mientras ya le pedían la
        // calificación de la venta nueva — el desenlace de un cobro real pasaba volando.
        assertNotNull(
            "resolver un cobro ajeno tiene que avisar y devolver al cajero a donde estaba",
            viewModel.previousChargeResolved.value,
        )
    }

    @Test
    fun `old POST joining current recovery cannot rearm resolved previous sale`() = runTest {
        stubOrderCreation()
        var pendientes: String? = null
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.pendingCardChargesJson } answers { pendientes }
        every { secureStorage.persistPendingCardCharge(any(), any(), any()) } answers {
            pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg()); true
        }
        every { secureStorage.persistCobroQueSiPaso(any(), any(), any(), any()) } answers {
            pendientes = PendientesDeTarjeta.agregar(pendientes, firstArg(), secondArg(), thirdArg(), cobrado = true, cobradoEn = arg(3)); true
        }
        every { secureStorage.removePendingCardCharge(any()) } answers {
            pendientes = PendientesDeTarjeta.quitar(pendientes, firstArg())
        }
        val server = okhttp3.mockwebserver.MockWebServer()
        val postStarted = java.util.concurrent.CountDownLatch(1)
        val getStarted = java.util.concurrent.CountDownLatch(1)
        val releasePost = java.util.concurrent.CountDownLatch(1)
        val releaseGet = java.util.concurrent.CountDownLatch(1)
        val gets = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                if (request.method == "POST") {
                    postStarted.countDown()
                    releasePost.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    return okhttp3.mockwebserver.MockResponse().setBody("""{"status":"unknown"}""")
                }
                gets.incrementAndGet()
                getStarted.countDown()
                releaseGet.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return okhttp3.mockwebserver.MockResponse().setBody("""{"status":"COMPLETED","inProgress":false,"paymentId":"old-payment"}""")
            }
        }
        server.start()
        val realService = TerminalPaymentService(secureStorage, okhttp3.OkHttpClient())
        realService.baseUrl = server.url("/api/v1").toString().trimEnd('/')
        every { terminalPaymentService.pendienteDeLaVenta(any()) } answers { realService.pendienteDeLaVenta(firstArg()) }
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } answers { realService.pendientesDeOtrasVentas(firstArg()) }
        every { terminalPaymentService.aplicarDesenlaceTardio(any(), any(), any()) } answers {
            realService.aplicarDesenlaceTardio(firstArg(), secondArg(), thirdArg())
        }
        every { terminalPaymentService.reconocerCobro(any()) } answers { realService.reconocerCobro(firstArg()) }
        // El cobro en vuelo lo conoce el servicio REAL: es a quien apunta «Cancelar».
        every { terminalPaymentService.intentoEnVuelo() } answers { realService.intentoEnVuelo() }
        every { terminalPaymentService.antesDelProximoEnvio = any() } answers { realService.antesDelProximoEnvio = firstArg() }
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } coAnswers {
            realService.sendPaymentToTerminal("t1", 1500)
        }
        coEvery { terminalPaymentService.resolveOutcome(any()) } coAnswers { realService.resolveOutcome(firstArg()) }
        try {
            viewModel.startPaymentFlow(cardCart())
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            viewModel.selectTerminalAndPay("t1")
            runCurrent()
            assertTrue(postStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            viewModel.cancel()
            viewModel.startPaymentFlow(cardCart().copy(items = cardCart().items.map { it.copy(id = "B", unitPrice = 9900) }))
            // 🔴 25-sep: el pendiente de la venta A ya no frena la tarjeta de B. Elegirla lanza la revisión de fondo
            // (su GET es EL ÚNICO) y «Revisar» se une a esa misma consulta. Sólo `runCurrent`: avanzar el reloj
            // vencería los plazos del dinero mientras el HTTP real espera.
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            runCurrent()
            assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
            viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
            runCurrent()
            assertTrue(getStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            releasePost.countDown()
            // Pump only ready work; never advance virtual financial deadlines while real HTTP waits.
            repeat(20) { Thread.sleep(10); runCurrent() }
            releaseGet.countDown()
            repeat(50) { Thread.sleep(10); runCurrent() }
            assertEquals(1, gets.get())
            assertNotNull(viewModel.previousChargeResolved.value)
            // H2 (26-sep): el cobro probado de la venta A queda MARCADO —no vuelve a la duda— hasta su «Entendido».
            assertEquals(listOf(true), PendientesDeTarjeta.leer(pendientes).map { it.cobrado })
            viewModel.reconocerCobroAnteriorResuelto()
            assertTrue(PendientesDeTarjeta.leer(pendientes).isEmpty())
            assertFalse(viewModel.state.value is PaymentFlowState.Success)
        } finally {
            releasePost.countDown()
            releaseGet.countDown()
            server.shutdown()
        }
    }

    @Test
    fun `P1 un pendiente de ESTA orden que frena el envio con el MISMO importe tampoco se adopta`() = runTest {
        // 🔴 Founder, 25-sep: la guarda del servicio frena sólo el pendiente de ESTA venta (la orden `order-1` que
        // crea `stubOrderCreation`), así que el pendiente se siembra para ella y la orden viaja tal cual. La orden
        // nace DESPUÉS de elegir tarjeta, así que la puerta de la pantalla no lo ve: lo frena el servicio
        // (`inherited`). Nunca «de otra venta». Y controlador (26-sep): aunque registró el MISMO importe ($15.00), no lo
        // mandó ESTE flujo ⇒ se revisa: si pasó, se dice, sin dar por pagada esta venta.
        stubOrderCreation()
        val realGuard = TerminalPaymentService(secureStorage, okhttp3.OkHttpClient())
        every { secureStorage.pendingCardChargesJson } returns PendientesDeTarjeta.agregar(
            null, "old-request", "order-1", """{"requestId":"old-request","orderId":"order-1","amountCents":1500,"tipCents":0}""",
        )
        every { terminalPaymentService.pendienteDeLaVenta(any()) } answers { realGuard.pendienteDeLaVenta(firstArg()) }
        // El importe registrado queda a la vista: ni así se adopta.
        every { terminalPaymentService.contextoDe(any()) } answers { realGuard.contextoDe(firstArg()) }
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } coAnswers {
            realGuard.sendPaymentToTerminal("t1", 1500, orderId = arg<String?>(4))
        }
        coEvery { terminalPaymentService.resolveOutcome("old-request") } returns TerminalPaymentResult.Success(paymentId = "old-payment")
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("es de ESTA orden, pero no lo mandó este flujo: se revisa", espera.fromPreviousSale)
        assertEquals("Quedó un cobro sin confirmar de esta venta. ${CardChargeDecision.UNDETERMINED_MESSAGE}", espera.message)
        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
    }

    @Test
    fun `two recovery callbacks share one current cycle`() = runTest {
        // 25-sep: la tarjeta sólo espera el pendiente de ESTA venta, así que la doble consulta se prueba sobre él. Sin
        // importe registrado no se adopta (controlador, 26-sep): se revisa, y el desenlace se anuncia sin pagar esta venta.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "pending"
        val result = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("pending") } coAnswers { result.await() }
        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()
        // 🔴 La puerta del pendiente ya no es arrancar la venta —el efectivo dejó de bloquearse
        // (founder, 21-sep)—: es elegir TARJETA, que es lo único que puede duplicar el cargo.
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.recheckCardCharge()
        viewModel.recheckCardCharge()
        advanceTimeBy(1)
        result.complete(TerminalPaymentResult.Success(paymentId = "paid", requestId = "pending"))
        advanceUntilIdle()
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("pending") }
        assertNotNull(viewModel.previousChargeResolved.value)
    }

    @Test
    fun `retained checkout never adopts an inherited request after reopening`() = runTest {
        stubOrderCreation()
        // 25-sep: el pendiente de la venta anterior no frena la tarjeta de ésta; se abre con «Revisar».
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("old-request", "orden-vieja", haceMin = 1))
        coEvery { terminalPaymentService.resolveOutcome("old-request") } returnsMany listOf(
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "old-request"),
            TerminalPaymentResult.Success(paymentId = "old-payment"),
        )
        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()
        viewModel.cancel()
        viewModel.startPaymentFlow(cardCart().copy(items = cardCart().items.map { it.copy(id = "other-line", unitPrice = 9900) }))
        advanceUntilIdle()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        assertNotNull(viewModel.previousChargeResolved.value)
    }

    @Test
    fun `recovery completing after cancel cannot pay the new checkout`() = runTest {
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Undetermined("Pending", "req-1")
        val result = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1") } coAnswers { result.await() }
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.recheckCardCharge()
        advanceTimeBy(1)
        viewModel.cancel()
        viewModel.startPaymentFlow(cardCart().copy(items = cardCart().items.map { it.copy(id = "other-line", unitPrice = 9900) }))
        advanceTimeBy(1)
        val stateBeforeResult = viewModel.state.value
        result.complete(TerminalPaymentResult.Success(paymentId = "old-payment", requestId = "req-1"))
        advanceUntilIdle()
        assertEquals(stateBeforeResult, viewModel.state.value)
        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        // El cobro se aplicó: el dinero manda sobre la declaración.
        verify {
            terminalPaymentService.aplicarDesenlaceTardio("req-1", CardChargeOutcome.Charged("old-payment"), aunSiFueDeclarado = true)
        }
    }

    @Test
    fun `inherited ACTIVE recovery preserves terminal confirmation instruction`() = runTest {
        // 25-sep: el cobro de otra venta se abre con «Revisar» desde el aviso; la pantalla de hoy conserva la instrucción.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("old-request", "orden-vieja", haceMin = 1))
        val instruction = "El cobro sigue activo. Confirma en la terminal antes de intentar otro cobro."
        coEvery { terminalPaymentService.resolveOutcome("old-request") } returns TerminalPaymentResult.Undetermined(instruction, "old-request")
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        val state = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue(state.fromPreviousSale)
        assertTrue(state.message.contains(instruction))
    }

    @Test
    fun `el aviso de la venta anterior no repite la frase del cobro sin confirmar`() = runTest {
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("old-request", "orden-vieja", haceMin = 1))
        coEvery { terminalPaymentService.resolveOutcome("old-request") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "old-request")
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        val state = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue(state.fromPreviousSale)
        // 25-sep: «de otra venta», el mismo vocabulario que el aviso que llevó hasta aquí.
        assertTrue(state.message, state.message.startsWith("Quedó un cobro sin confirmar de otra venta."))
        val veces = Regex(Regex.escape(CardChargeDecision.UNDETERMINED_MESSAGE)).findAll(state.message).count()
        assertEquals("la instrucción se lee UNA vez: ${state.message}", 1, veces)
    }

    @Test
    fun `cobrar de todos modos conserva la llave y no permite otra autorizacion`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-1"

        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()
        viewModel.chargeAgainDespiteUndetermined()
        advanceUntilIdle()

        // El cajero asumió el riesgo tras la advertencia: la llave deja de gobernar.
        verify(exactly = 0) { terminalPaymentService.forgetUnresolvedCharge() }
    }

    @Test
    fun `start payment flow resets previous tip before next custom payment`() = runTest {
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "fast-pay-2", receiptAccessKey = null))

        val firstCart = CartState(
            items = listOf(
                CartItem(
                    id = "custom-1",
                    type = CartItemType.CustomAmount,
                    name = "Importe 1",
                    unitPrice = 1000,
                ),
            ),
        )
        val secondCart = CartState(
            items = listOf(
                CartItem(
                    id = "custom-2",
                    type = CartItemType.CustomAmount,
                    name = "Importe 2",
                    unitPrice = 500,
                ),
            ),
        )

        viewModel.startPaymentFlow(firstCart)
        viewModel.submitTip(200)

        viewModel.startPaymentFlow(secondCart)
        viewModel.confirmCashCustom(500)
        advanceUntilIdle()

        verify(exactly = 1) { cashPaymentRepository.processCashPayment(500, 500) }
        coVerify(exactly = 1) { orderRepository.recordFastCashPayment(500, "user-456", 0, "FULLPAYMENT", any(), capturedVenueId = any()) }
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    /** El efectivo que no alcanza soltaba el cobro a medias: el siguiente intento se ignoraba en silencio (atajos, Codex r4 #3). */
    @Test
    fun `P2 un efectivo que no alcanza no atora el siguiente intento`() = runTest {
        val cart = CartState(
            items = listOf(CartItem(id = "custom-1", type = CartItemType.CustomAmount, name = "Importe", unitPrice = 1000)),
        )
        every { cashPaymentRepository.processCashPayment(1000, 500) } returns CashPaymentResult.InsufficientFunds(shortfall = 500)

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(500)
        advanceUntilIdle()
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        verify(exactly = 1) { cashPaymentRepository.processCashPayment(1000, 1000) }
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    @Test
    fun `area checkout propagates delivery code to paid receipt`() = runTest {
        val openCheckout = AreaTicketCheckout(
            id = "checkout-area-1",
            status = "OPEN",
            version = 1,
            expiresAt = "2026-07-30T00:00:00.000Z",
            createdAt = "2026-07-29T00:00:00.000Z",
            totals = AreaTicketCheckoutTotals(
                subtotal = "1.00",
                discountAmount = "0.00",
                total = "1.00",
            ),
        )
        val deliveryCode = "8427993264"
        val materializedCheckout = openCheckout.copy(
            status = "MATERIALIZED",
            order = AreaTicketCheckoutOrder(
                id = "order-area-1",
                orderNumber = "AREA-101",
                paymentStatus = "PENDING",
                status = "OPEN",
                total = "1.00",
                remainingBalance = "1.00",
                areaDeliveryCode = deliveryCode,
            ),
            // El servidor manda los vales de la sesión con cada respuesta: el cobro los compara con el carrito.
            tickets = listOf(valeDeArea("ticket-line-1", "1.00")),
        )
        every { areaTicketRepository.session.current() } returns openCheckout
        coEvery {
            areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns materializedCheckout
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(
                paymentId = "payment-area-1",
                receiptAccessKey = null,
            ),
        )
        val printedReceipt = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(printedReceipt)) } returns Unit

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "area-line-1",
                    type = CartItemType.ProductItem("product-1"),
                    name = "Jamón",
                    unitPrice = 100,
                    areaTicketId = "ticket-1",
                    areaTicketLineId = "ticket-line-1",
                    locked = true,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        assertEquals(deliveryCode, printedReceipt.captured.areaDeliveryCode)
        coVerify(exactly = 0) { kdsRepository.createOrder(any(), any(), any(), any()) }
    }

    // MARK: - Vales: lo que se cobra es lo que tiene el servidor (pendientes del 19-oct, Codex r5 y r6)

    private fun valeDeArea(lineaId: String, total: String) = AreaTicket(
        id = "vale-$lineaId",
        code = "947$lineaId",
        status = "CLAIMED",
        fulfillmentArea = AreaTicketArea(id = "cocina", name = "Cocina", fulfillmentMode = "PICKUP"),
        subtotal = total,
        total = total,
        issuedAt = "2026-10-20T00:00:00.000Z",
        lines = listOf(
            AreaTicketLine(id = lineaId, clientLineId = "c-$lineaId", productNameSnapshot = "Torta", quantity = "1", unitPrice = total, total = total),
        ),
    )

    private fun sesionDeVales(pagado: String, vararg vales: AreaTicket, debe: String = "3.00") = AreaTicketCheckout(
        id = "checkout-vales",
        status = "MATERIALIZED",
        version = 2,
        expiresAt = "2026-10-21T00:00:00.000Z",
        createdAt = "2026-10-20T00:00:00.000Z",
        order = AreaTicketCheckoutOrder(
            id = "order-vales",
            orderNumber = "AREA-77",
            paymentStatus = "PENDING",
            status = "OPEN",
            paidAmount = pagado,
            total = debe,
            remainingBalance = debe,
        ),
        tickets = vales.toList(),
        totals = AreaTicketCheckoutTotals(subtotal = debe, discountAmount = "0.00", total = debe),
    )

    private fun lineaDeVale(lineaId: String, centavos: Int) = CartItem(
        id = "area-ticket:vale-$lineaId:$lineaId",
        type = CartItemType.CustomAmount,
        name = "Torta",
        unitPrice = centavos,
        areaTicketId = "vale-$lineaId",
        areaTicketLineId = lineaId,
        locked = true,
    )

    private fun cobroDeEfectivoRegistrado() {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pago-vales", receiptAccessKey = null))
    }

    // MARK: - D53 (hz:e9ce0be7): el cobro con tarjeta de vales lleva el saldo que la caja vio al armar la venta

    private fun conAbono(sesion: AreaTicketCheckout, pagado: String, saldo: String) =
        sesion.copy(order = sesion.order!!.copy(paidAmount = pagado, remainingBalance = saldo, paymentStatus = "PARTIAL"))

    private fun tarjetaQueFalla() {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal offline")
    }

    @Test
    fun `P1 D53 el cobro con tarjeta de vales manda el saldo que dio el SERVIDOR al armar la venta`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        tarjetaQueFalla()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 300, tipCents = any(), rating = any(), orderId = "order-vales",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = 300,
            )
        }
    }

    @Test
    fun `P1 D53 un reintento del MISMO cobro conserva el saldo del primer armado aunque la cuenta ya tenga un abono`() = runTest {
        // Codex r5: abono de $0.50 en el panel entre el primer intento (la terminal no estaba) y el reintento. La segunda
        // materialización ya trae el abono, pero la orden es la «que continúa» y se salta `tieneAbono()`. Si el saldo esperado se
        // tomara de ahí, el SERVIDOR aceptaría $3.00 sobre $2.50; con el primero, contesta «la cuenta cambió».
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returnsMany
            listOf(sesion, conAbono(sesion, pagado = "0.50", saldo = "2.50"))
        tarjetaQueFalla()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.retry()
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 2) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 2) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 300, tipCents = any(), rating = any(), orderId = "order-vales",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = 300,
            )
        }
    }

    @Test
    fun `P1 D53 la primera parte en partes iguales manda la parte como importe y la cuenta entera como saldo esperado`() = runTest {
        // Codex r5: con un abono de $35 sobre $80 la parte de $40 dejaba $5 sin pedir. Aquí se distingue «saldo» de «importe».
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        tarjetaQueFalla()

        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 150, tipCents = any(), rating = any(), orderId = "order-vales",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = 300,
            )
        }
    }

    @Test
    fun `P1 D4 la parte 2 de una venta de vales dividida manda el Saldo pendiente que ve la cajera`() = runTest {
        // hz:bdd815fd:D4: la continuación compara lo que la caja cree que falta (su «Saldo pendiente», de donde sale el importe) con
        // el saldo del SERVIDOR. Si un abono entró en medio, el 412 ya tiene salida (la caja relee y deja el saldo nuevo en el carrito).
        val sesion = conAbono(sesionDeVales("0.00", valeDeArea("a", "3.00")), pagado = "1.50", saldo = "1.50")
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        tarjetaQueFalla()
        val saldoPendiente = CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 150)

        viewModel.startPaymentFlow(CartState(items = listOf(saldoPendiente)), resumeOrderId = "order-vales")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 150, tipCents = any(), rating = any(), orderId = "order-vales",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = 150,
            )
        }
    }

    @Test
    fun `D4 la parte 2 de una cuenta que no es la de los vales no manda saldo esperado`() = runTest {
        val sesion = conAbono(sesionDeVales("0.00", valeDeArea("a", "3.00")), pagado = "1.50", saldo = "1.50")
        every { areaTicketRepository.session.current() } returns sesion
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "otra-orden")))
        tarjetaQueFalla()
        val saldoPendiente = CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 150)

        viewModel.startPaymentFlow(CartState(items = listOf(saldoPendiente)), resumeOrderId = "otra-orden")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 150, tipCents = any(), rating = any(), orderId = "otra-orden",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = null,
            )
        }
    }

    // MARK: - hz:bdd815fd:D4 · «la cuenta cambió»: la caja relee los vales y vuelve al carrito con el saldo nuevo

    private val textoDelServidor = "La cuenta AREA-80 cambió mientras se cobraba: ahora falta \$2.50. No se cobró la tarjeta."

    private fun tarjetaQueChocaConLaCuentaCambiada() {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error(textoDelServidor, requestId = "req-412", noSeCreo = true, cuentaCambio = true)
    }

    @Test
    fun `P1 D4 el 412 de la cuenta que cambio relee los vales y sale al carrito con el saldo nuevo, sin pantalla de error`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns conAbono(sesion, pagado = "0.40", saldo = "2.60")
        tarjetaQueChocaConLaCuentaCambiada()
        val cart = CartState(items = listOf(lineaDeVale("a", 300)))

        viewModel.startPaymentFlow(cart)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue("regresa al carrito", viewModel.debeSalir.value)
        assertFalse("no es una pantalla de error", viewModel.state.value is PaymentFlowState.Error)
        val aviso = requireNotNull(viewModel.cuentaDeValesCambio.value)
        assertEquals("order-vales", aviso.orderId)
        assertEquals("manda la relectura (lo más nuevo)", 260, aviso.saldoCents)
        assertTrue("la relectura confirmó el abono", aviso.conAbono)
        assertEquals(cart.identidadDeVenta, aviso.venta)
        coVerify(exactly = 1) { areaTicketRepository.refresh(any(), any()) }
        coVerify(exactly = 1) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 D4 si la relectura falla sale igual pero no se toca el carrito (sin saldo confirmado)`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } throws java.io.IOException("sin red")
        tarjetaQueChocaConLaCuentaCambiada()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue(viewModel.debeSalir.value)
        val aviso = requireNotNull(viewModel.cuentaDeValesCambio.value)
        assertNull("sin relectura no hay saldo confirmado", aviso.saldoCents)
        assertFalse("ni abono confirmado: el carrito no se toca", aviso.conAbono)
        assertEquals(textoDelServidor, textoDeCuentaCambiada(aviso, carritoAlDia = false))
    }

    @Test
    fun `P1 D4 si la respuesta del 412 se perdio, la consulta del cobro lleva a la misma salida`() = runTest {
        // Codex D53 r3 #1: tras un corte largo la consulta volvía al selector con el importe viejo y sin el texto.
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns conAbono(sesion, pagado = "0.50", saldo = "2.50")
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")
        coEvery { terminalPaymentService.resolveOutcome("req-1", any(), any()) } returns
            TerminalPaymentResult.Error(textoDelServidor, requestId = "req-1", cuentaCambio = true)

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)

        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertTrue("regresa al carrito", viewModel.debeSalir.value)
        assertEquals(250, viewModel.cuentaDeValesCambio.value?.saldoCents)
        assertTrue(viewModel.cuentaDeValesCambio.value!!.conAbono)
        assertFalse("no vuelve al selector con el importe viejo", viewModel.state.value is PaymentFlowState.SelectingTerminal)
    }

    @Test
    fun `D4 la cuenta que cambio fuera de vales (Pedidos, D5) sigue con su pantalla de siempre`() = runTest {
        // D5 (hz:bdd815fd) usa el mismo 412 ORDER_BALANCE_CHANGED en «Pedidos → Cobrar»: la salida de vales no lo toma.
        every { areaTicketRepository.session.current() } returns null
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error(textoDelServidor, requestId = "req-412", noSeCreo = true, cuentaCambio = true)
        val saldoPendiente = CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 8000)

        viewModel.startPaymentFlow(CartState(items = listOf(saldoPendiente)), resumeOrderId = "orden-de-pedidos")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertFalse(viewModel.debeSalir.value)
        assertNull(viewModel.cuentaDeValesCambio.value)
        assertEquals(textoDelServidor, (viewModel.state.value as PaymentFlowState.Error).message)
    }

    @Test
    fun `D4 un rechazo de saldo que no es la cuenta que cambio sigue en su pantalla de error de siempre`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("La cuenta ya tiene un abono: falta \$2.50.", requestId = "req-1")

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertFalse(viewModel.debeSalir.value)
        assertNull(viewModel.cuentaDeValesCambio.value)
        assertTrue(viewModel.state.value is PaymentFlowState.Error)
    }

    @Test
    fun `P1 D4 si otro cobro ya liquido la cuenta, el aviso lo dice y no hay saldo que poner`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns
            conAbono(sesion, pagado = "3.00", saldo = "0.00").let { it.copy(status = "PAID", order = it.order!!.copy(paymentStatus = "PAID")) }
        tarjetaQueChocaConLaCuentaCambiada()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val aviso = requireNotNull(viewModel.cuentaDeValesCambio.value)
        assertTrue(aviso.pagada)
        assertEquals(0, aviso.saldoCents)
        assertFalse("pagada: el carrito no se toca solo", aviso.conAbono)
        val texto = textoDeCuentaCambiada(aviso, carritoAlDia = false)
        assertTrue(texto, texto.contains("ya pagó esta cuenta"))
    }

    @Test
    fun `P1 D4 la consulta relee el apartado del envio aunque un latido ya haya soltado la sesion`() = runTest {
        // Codex D4 r3 #1: se perdió el 412, otra caja liquidó la cuenta y el latido soltó la sesión antes de «Volver a consultar».
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        var vigente: AreaTicketCheckout? = sesion
        every { areaTicketRepository.session.current() } answers { vigente }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns
            conAbono(sesion, pagado = "3.00", saldo = "0.00").let { it.copy(status = "PAID", order = it.order!!.copy(paymentStatus = "PAID")) }
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1")
        coEvery { terminalPaymentService.resolveOutcome("req-1", any(), any()) } returns
            TerminalPaymentResult.Error(textoDelServidor, requestId = "req-1", cuentaCambio = true)

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        vigente = null
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        coVerify { areaTicketRepository.refresh(match { it.id == sesion.id }, any()) }
        assertTrue("la relectura vio que ya está pagada", viewModel.cuentaDeValesCambio.value?.pagada == true)
    }

    @Test
    fun `D4 un cambio sin pagos (un cargo agregado) no toca el carrito`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion.copy(order = sesion.order!!.copy(remainingBalance = "3.30", total = "3.30"))
        tarjetaQueChocaConLaCuentaCambiada()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val aviso = requireNotNull(viewModel.cuentaDeValesCambio.value)
        assertEquals(330, aviso.saldoCents)
        assertFalse("sin pagos no se marca abono", aviso.conAbono)
    }

    @Test
    fun `P1 D4 si la cajera cancelo con el envio en vuelo, el desenlace tardio no se le aplica a ningun carrito`() = runTest {
        // Codex D4 r2 #1 y #3: un aviso tardío podía caer sobre otro cobro o religar una orden ya soltada. Queda como hoy:
        // `handleStaleCardResult` lo registra y el siguiente «Cobrar» lleva a la salida de siempre.
        val sesion = sesionDeVales("0.00", valeDeArea("a", "3.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns conAbono(sesion, pagado = "0.50", saldo = "2.50")
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers { respuesta.await() }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.cancelarVenta()
        advanceUntilIdle()
        respuesta.complete(TerminalPaymentResult.Error(textoDelServidor, requestId = "req-412", noSeCreo = true, cuentaCambio = true))
        advanceUntilIdle()

        assertNull(viewModel.cuentaDeValesCambio.value)
    }

    @Test
    fun `D4 el aviso dice el saldo nuevo si el carrito ya lo trae y si no el texto del servidor`() {
        val aviso = PaymentFlowViewModel.CuentaDeValesCambio("order-vales", 7950, textoDelServidor, "venta-1")
        val alDia = textoDeCuentaCambiada(aviso, carritoAlDia = true)
        assertTrue(alDia, alDia.contains("No se cobró la tarjeta") && alDia.contains("79.50") && alDia.contains("el carrito ya trae"))
        assertEquals(textoDelServidor, textoDeCuentaCambiada(aviso, carritoAlDia = false))
        assertEquals(textoDelServidor, textoDeCuentaCambiada(aviso.copy(saldoCents = null), carritoAlDia = true))
    }

    @Test
    fun `D53 un cobro con tarjeta que no es de vales no manda saldo esperado`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1")))
        tarjetaQueFalla()

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = any(), tipCents = any(), rating = any(), orderId = "order-1",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = null,
            )
        }
    }

    @Test
    fun `los vales del carrito se comparan con los de la sesion renglon por renglon y en centavos`() {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.50"))
        val otro = CartItem(id = "taco", type = CartItemType.ProductItem("taco"), name = "Taco", unitPrice = 3000)

        assertTrue(cobraLosValesDeLaSesion(listOf(lineaDeVale("b", 250), otro, lineaDeVale("a", 100)), sesion))
        assertFalse("falta un vale", cobraLosValesDeLaSesion(listOf(lineaDeVale("a", 100)), sesion))
        assertFalse(
            "sobra un vale",
            cobraLosValesDeLaSesion(listOf(lineaDeVale("a", 100), lineaDeVale("b", 250), lineaDeVale("c", 100)), sesion),
        )
        assertFalse("otro importe", cobraLosValesDeLaSesion(listOf(lineaDeVale("a", 100), lineaDeVale("b", 200)), sesion))
        assertFalse("el mismo vale dos veces", cobraLosValesDeLaSesion(listOf(lineaDeVale("a", 100), lineaDeVale("a", 100)), sesion))
    }

    // D1 (20-oct, pendientes de atajos, Codex r7 AJENO 2): el apartado de los vales ya no existe (venció, o un «Cancelar» lo
    // soltó) pero el carrito conserva sus renglones. Antes el cobro los vendía como importe libre: entraba el dinero y el vale
    // quedaba sin pagar, así que el área no lo entregaba. Ahora el cobro se detiene sin tocar la caja ni el servidor.
    @Test
    fun `P1 un vale sin apartado no se cobra en efectivo como venta normal`() = runTest {
        every { areaTicketRepository.session.current() } returns null

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        verify(exactly = 0) { cashPaymentRepository.processCashPayment(any(), any()) }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && "vuelve a escanear" in estado.message)
    }

    @Test
    fun `P1 un vale sin apartado no se cobra con terminal como venta normal`() = runTest {
        every { areaTicketRepository.session.current() } returns null

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && "vuelve a escanear" in estado.message)
    }

    // Codex r1 #1/#2 (20-oct): «Cancelar» tras un cobro de vales que falló SUELTA su apartado (y la orden armada). Conservarlo
    // dejaba la orden congelada: lo que se agregaba después no entraba al cobro. Cuando el servidor confirma, el carrito saca
    // los vales (lo prueba CartViewModelWeightTest); sin red el cancel falla y todo se queda para reintentar.
    @Test
    fun `cancelar un cobro de vales que fallo suelta su apartado`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("AREA_TICKETS_REQUIRE_CONNECTION", "Sin conexión", true)

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)

        viewModel.cancelarVenta()
        advanceUntilIdle()

        coVerify(exactly = 1) { areaTicketRepository.cancel(any()) }
        assertTrue("regresa al carrito", viewModel.debeSalir.value)
    }

    // Codex r1 #3 (20-oct): el servidor dice «la sesión cambió o venció» con el mismo código. Si sólo CAMBIÓ (un latido a la
    // vez), sigue viva con sus vales apartados: no se olvida. Antes se olvidaba siempre y el vale quedaba apartado a ciegas.
    @Test
    fun `una sesion de vales que solo cambio no se olvida`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_SESSION_STALE", "La sesión cambió o venció.", false)
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion.copy(status = "OPEN", order = null, expiresAt = "2099-01-01T00:00:00.000Z")

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Error)
        val apartadoLocal = areaTicketRepository.session
        verify(exactly = 0) { apartadoLocal.clear() }
    }

    @Test
    fun `una sesion de vales que de verdad vencio si se olvida`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_SESSION_STALE", "La sesión cambió o venció.", false)
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion.copy(status = "OPEN", order = null, expiresAt = "2020-01-01T00:00:00.000Z")

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        // Quién la olvida (o la suelta, si tenía la cuenta armada) es `restore`, con la regla 2: lo prueba
        // `AreaTicketVidaDelApartadoTest`. Aquí sólo que se le pide tras releer.
        coVerify(exactly = 1) { areaTicketRepository.refresh(any(), any()) }
        coVerify(exactly = 1) { areaTicketRepository.restore() }
    }

    // Codex r4 #7 (founder: «arréglalo de una vez»): un importe tecleado junto con los vales viaja en la orden de los vales,
    // con su nombre y su precio en centavos. Antes se quedaba fuera y se perdía al cobrar.
    @Test
    fun `P1 un importe libre junto con vales entra en la orden de los vales`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        val enviados = slot<List<com.avoqado.pos.areatickets.data.NormalCheckoutItem>>()
        coEvery { areaTicketRepository.materialize(capture(enviados), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()
        val bolsa = CartItem(id = "bolsa", type = CartItemType.CustomAmount, name = "Bolsa", unitPrice = 2000)

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), bolsa)))
        viewModel.confirmCashCustom(2100)
        advanceUntilIdle()

        assertEquals(
            listOf(com.avoqado.pos.areatickets.data.NormalCheckoutItem(productId = null, name = "Bolsa", unitPrice = 2000, quantity = 1)),
            enviados.captured,
        )
    }

    @Test
    fun `P1 un importe libre de cortesia junto con vales viaja como cortesia, con lo que se regalo`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        val enviados = slot<List<com.avoqado.pos.areatickets.data.NormalCheckoutItem>>()
        coEvery { areaTicketRepository.materialize(capture(enviados), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()
        val regalo = CartItem(id = "regalo", type = CartItemType.CustomAmount, name = "Regalo", unitPrice = 2000, isCortesia = true, cortesiaReason = "Regalo")

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), regalo)))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        // hz:afea9bc6:D2: antes viajaba en $0 y el regalo no quedaba en ningún lado; ahora el SERVIDOR lo registra, como en Cobrar.
        val renglon = enviados.captured.single()
        assertEquals(Triple(2000, true, "Regalo"), Triple(renglon.unitPrice, renglon.isCortesia, renglon.cortesiaReason))
    }

    // D2 (20-oct, Codex r7 AJENO 4): efectivo con vales y «Cancelar» mientras se arma la orden. Desde el 29-dic (hz:afea9bc6:D2, Codex r3 #1)
    // es como en Cobrar: con el billete en la mano no hay «Cancelar»; quien salía ya no veía el cambio correcto si la cuenta salía por otro
    // total. El efectivo se registra una vez.
    @Test
    fun `P1 con el efectivo en la mano no se cancela mientras se arma la orden de vales`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        val armando = CompletableDeferred<Unit>()
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { armando.await(); sesion }
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        runCurrent()
        viewModel.cancelarVenta()
        armando.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
        assertFalse(viewModel.debeSalir.value)
    }

    // MARK: - hz:afea9bc6:D2 (Codex r4 #1 y r5 #1): la cuenta que armó otro cobro y no se pudo soltar no recibe dinero otra vez

    private fun hayValesArmados(sesion: AreaTicketCheckout, por: String? = "otro-cobro") {
        every { areaTicketRepository.session.current() } returns sesion
        every { areaTicketRepository.session.cobroQueLaArmo } returns por
    }

    private fun TestScope.abrirCobroDeVales(resumeOrderId: String? = null, items: List<CartItem> = listOf(lineaDeVale("a", 100))) {
        viewModel.startPaymentFlow(CartState(items = items), resumeOrderId = resumeOrderId, apertura = "ap-${java.util.UUID.randomUUID()}")
        advanceUntilIdle()
    }

    /** El carrito con su vale, «Dividir cuenta» y «Pedidos → Cobrar» de esa cuenta entran por la misma puerta. */
    @Test
    fun `P1 los vales que armo otro cobro se sueltan antes de ofrecer como pagar, por cualquier entrada`() = runTest {
        val entradas = listOf<() -> Unit>(
            { abrirCobroDeVales() },
            { viewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 50); abrirCobroDeVales() },
            {
                viewModel.setSplitConfig(type = "FULLPAYMENT")
                abrirCobroDeVales("order-vales", listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 100)))
            },
        )
        entradas.forEachIndexed { i, entrar ->
            hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00"))
            entrar()

            val estado = viewModel.state.value as PaymentFlowState.Error
            assertEquals(com.avoqado.pos.pos.presentation.cart.COBRO_DE_VALES_SOLTADO, estado.message)
            assertTrue("sólo «Volver al carrito»", estado.soloVolverAlCarrito)
            coVerify(exactly = i + 1) { areaTicketRepository.cancel(soloSi = "checkout-vales") }
        }
        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin internet para soltarlos tampoco se cobra, y dice por que`() = runTest {
        hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00")))
        coEvery { areaTicketRepository.cancel(any()) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("AREA_TICKETS_REQUIRE_CONNECTION", "Sin conexión", true)
        abrirCobroDeVales()
        assertEquals("Sin conexión", (viewModel.state.value as PaymentFlowState.Error).message)
    }

    /**
     * Codex r6 #1: la tarjeta sigue viva en la terminal y el SERVIDOR no suelta la cuenta. Si el cobro abría «para consultarla», la terminal
     * rechazaba, el cliente transfería y ahí se cancelaba la cuenta con el dinero ya recibido. Consultarla ya lo hace «Cobrar» antes de abrir.
     */
    @Test
    fun `P1 con una tarjeta sin resolver de esa venta no se ofrece otra forma de pago, y al rechazarse se suelta`() = runTest {
        hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00")))
        every { terminalPaymentService.pendienteDeLaVenta("order-vales") } returns "req-1"
        coEvery { areaTicketRepository.cancel(any()) } throws com.avoqado.pos.areatickets.data.AreaTicketException(
            CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE, "Hay un cobro en curso en la terminal para esta orden.", false,
        )
        abrirCobroDeVales()

        val esperando = viewModel.state.value as PaymentFlowState.Error
        assertEquals(CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA, esperando.message)
        assertTrue("sólo «Volver al carrito»", esperando.soloVolverAlCarrito)
        viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()
        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }

        coEvery { areaTicketRepository.cancel(any()) } returns null // la terminal contestó «rechazada»
        abrirCobroDeVales()
        assertEquals(com.avoqado.pos.pos.presentation.cart.COBRO_DE_VALES_SOLTADO, (viewModel.state.value as PaymentFlowState.Error).message)
    }

    /**
     * Otra caja le abonó y esta copia no lo sabía: se relee y se dice. «Pedidos» tampoco sigue: traía el importe de antes del abono y habría
     * recibido de más (Codex r7 #2). Su siguiente «Cobrar» vuelve a leer la cuenta y ya pasa por lo que falta.
     */
    @Test
    fun `P1 si otra caja ya le abono no se cobra con el importe viejo, y el siguiente Cobrar pasa por el saldo`() = runTest {
        val saldo = { falta: Int -> listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = falta)) }
        for ((orden, renglones) in listOf("order-vales" to saldo(300), null to listOf(lineaDeVale("a", 300)))) {
            var copia = sesionDeVales("0.00", valeDeArea("a", "3.00"))
            hayValesArmados(copia)
            every { areaTicketRepository.session.current() } answers { copia }
            coEvery { areaTicketRepository.cancel(any()) } throws
                com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_HAS_PAYMENT", "La venta ya tiene abonos", false)
            coEvery { areaTicketRepository.refresh(any(), any()) } answers { sesionDeVales("2.00", valeDeArea("a", "3.00"), debe = "1.00").also { copia = it } }
            abrirCobroDeVales(orden, renglones)
            assertEquals(com.avoqado.pos.payment.presentation.VALES_CON_ABONO, (viewModel.state.value as PaymentFlowState.Error).message)
        }
        abrirCobroDeVales("order-vales", saldo(100))
        assertFalse("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Error)
    }

    /**
     * Codex r7 #1: la app se reinició con la cuenta armada y «Pedidos» abrió el cobro antes de que terminaran de restaurarse los vales. Con la
     * transferencia ya recibida, los tomaba como suyos, los veía armados por otro cobro y cancelaba la cuenta sin registrar el dinero.
     */
    @Test
    fun `P1 los vales que se restauran con el cobro de Pedidos ya abierto no lo cancelan, y el dinero se registra en su cuenta`() = runTest {
        every { areaTicketRepository.session.current() } returns null
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pago", receiptAccessKey = null, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        abrirCobroDeVales("order-vales", listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 100)))

        hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00")))
        viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
        coVerify(exactly = 1) { orderRepository.recordCashPayment("order-vales", any(), any(), any(), any(), any(), ManualPaymentMethod.TRANSFER, any(), capturedVenueId = any(), lineasDelTicket = any()) }
    }

    /** Visto en la D3: con el aviso «saldo pendiente $100» a la vista, el carrito cobraba los $150 y al registrar la transferencia los rechazaba. */
    @Test
    fun `P1 una venta de vales con abono solo se cobra por su saldo, y lo dice antes de ofrecer como pagar`() = runTest {
        hayValesArmados(sesionDeVales("1.00", valeDeArea("a", "1.00")), por = null)
        abrirCobroDeVales()
        assertEquals(com.avoqado.pos.payment.presentation.VALES_CON_ABONO, (viewModel.state.value as PaymentFlowState.Error).message)

        abrirCobroDeVales("order-vales", listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 100)))
        assertFalse("su saldo sí se cobra", viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
    }

    @Test
    fun `P1 con el pago de esa cuenta en confirmacion no se ofrece como pagar, tampoco desde Pedidos`() = runTest {
        for (orden in listOf(null, "order-vales")) {
            hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00")).copy(status = "PAYMENT_PENDING"), por = null)
            abrirCobroDeVales(orden)
            assertTrue((viewModel.state.value as PaymentFlowState.Error).message.startsWith("Este cobro sigue en confirmación"))
        }
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
    }

    @Test
    fun `una venta de vales sin armar abre el cobro como siempre`() = runTest {
        hayValesArmados(sesionDeVales("0.00", valeDeArea("a", "1.00")).copy(status = "OPEN", order = null), por = null)
        abrirCobroDeVales()
        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
    }

    // Regla 9 (rediseño r7, Codex r6 #5): las tareas de salida soltaban «el apartado vigente», que pudo ser ya otra venta.
    // Ahora sueltan sólo el de ESTE cobro.
    @Test
    fun `regla 9 salir sin cobrar suelta solo el apartado de este cobro`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.cancelarVenta()
        advanceUntilIdle()

        coVerify(exactly = 1) { areaTicketRepository.cancel(soloSi = "checkout-vales") }
    }

    // Codex r7 #1: el cobro marca el abono en la copia del apartado con el saldo que dio el servidor, aunque la pantalla ya no
    // lo marque (el carrito cambió de venta a media cobranza). Así el aviso «Cobrar saldo» sale con el saldo real.
    @Test
    fun `r7 un abono de vales se marca en el apartado desde el cobro con el saldo del servidor`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(paymentId = "pago-vales", receiptAccessKey = null, remainingBalanceCents = 200, orderPaymentStatus = "PARTIAL"),
        )

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), lineaDeVale("b", 200))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        verify { areaTicketRepository.session.marcarConAbono("order-vales", 200) }
        val apartado = areaTicketRepository.session
        verify(exactly = 0) { apartado.clearIf(any()) }
    }

    // Regla 9: un error de armar que llega cuando el cajero ya canceló no tapa «Cancelando»: se suelta y se sale.
    @Test
    fun `regla 9 un error tardio de armar tras cancelar no pinta un error y suelta`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        val armando = CompletableDeferred<Unit>()
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            armando.await()
            throw com.avoqado.pos.areatickets.data.AreaTicketException("AREA_TICKETS_REQUIRE_CONNECTION", "Sin conexión", true)
        }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        runCurrent()
        viewModel.cancelarVenta()
        armando.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 1) { areaTicketRepository.cancel(soloSi = "checkout-vales") }
        assertTrue("regresa al carrito", viewModel.debeSalir.value)
    }

    /** Codex r5: la otra mitad de la de arriba. La cuenta SÍ se armó, pero la cajera ya había cancelado: nada llega a la terminal. */
    @Test
    fun `P1 con tarjeta, la cuenta que se arma tras cancelar no llega a la terminal y suelta sus vales`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        val armando = CompletableDeferred<Unit>()
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { armando.await(); sesion }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        runCurrent()
        viewModel.cancelarVenta()
        armando.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { areaTicketRepository.cancel(soloSi = "checkout-vales") }
        assertTrue("regresa al carrito", viewModel.debeSalir.value)
    }

    @Test
    fun `P1 materializar A tarde no cancela ni cierra el cobro B que ya se abrio`() = runTest {
        // Dos ventas recién escaneadas: ninguna cuenta está armada todavía (una ya armada por otro cobro se suelta al abrir).
        val sesionA = sesionDeVales("0.00", valeDeArea("a", "3.00")).copy(status = "OPEN", order = null)
        val sesionB = sesionDeVales("0.00", valeDeArea("b", "3.00")).copy(id = "checkout-b", status = "OPEN", order = null)
        every { areaTicketRepository.session.cobroQueLaArmo } returns null
        var sesionActual: AreaTicketCheckout? = sesionA
        val armandoA = CompletableDeferred<Unit>()
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            armandoA.await()
            // El repositorio real rechaza A si el apartado vigente ya es B.
            throw com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_SESSION_STALE", "Cambió el apartado", false)
        }
        coEvery { areaTicketRepository.cancel(any()) } coAnswers {
            val cancelada = sesionActual?.takeIf { it.id == firstArg<String?>() }
            if (cancelada != null) sesionActual = null
            cancelada
        }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 300))), apertura = "A")
        viewModel.confirmCashCustom(300)
        runCurrent()
        viewModel.cancelarVenta()
        viewModel.salirDejandoPendiente()

        sesionActual = sesionB
        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("b", 300))), apertura = "B")
        runCurrent()
        val pantallaDeB = viewModel.state.value
        armandoA.complete(Unit)
        advanceUntilIdle()

        assertEquals("el apartado de B sigue vivo", "checkout-b", sesionActual?.id)
        assertEquals("la respuesta de A no cambia la pantalla de B", pantallaDeB, viewModel.state.value)
        assertFalse("B sigue abierto", viewModel.debeSalir.value)
        coVerify(exactly = 0) { areaTicketRepository.cancel(soloSi = "checkout-b") }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `P1 refrescar A tarde no cierra el cobro B que ya se abrio`() = runTest {
        val sesionA = sesionDeVales("0.00", valeDeArea("a", "1.50"), valeDeArea("x", "1.50"))
        val sesionB = sesionDeVales("0.00", valeDeArea("b", "3.00")).copy(id = "checkout-b")
        var sesionActual = sesionA
        val refrescandoA = CompletableDeferred<Unit>()
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesionA
        coEvery { areaTicketRepository.refresh(any(), any()) } coAnswers {
            refrescandoA.await()
            sesionActual
        }

        // Se perdió la respuesta que agregaba x: el carrito sólo trae a y debe releer antes de cobrar.
        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 150))), apertura = "A")
        viewModel.confirmCashCustom(150)
        runCurrent()
        viewModel.cancelarVenta()
        viewModel.salirDejandoPendiente()

        sesionActual = sesionB
        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("b", 300))), apertura = "B")
        runCurrent()
        val pantallaDeB = viewModel.state.value
        refrescandoA.complete(Unit)
        advanceUntilIdle()

        assertEquals("la relectura de A no cambia la pantalla de B", pantallaDeB, viewModel.state.value)
        assertFalse("B sigue abierto", viewModel.debeSalir.value)
        assertFalse("A no marca una diferencia de vales en B", viewModel.valesNoCoincidian.value)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    // Codex r6 #1: el servidor agregó el vale B pero su respuesta se perdió; el carrito sólo trae A. Antes se cobraba A en pago
    // completo y B quedaba en la orden sin cobrar. Ahora el cobro se detiene sin cobrar y el carrito toma los vales del servidor.
    @Test
    fun `P1 si el carrito no trae los vales del servidor el cobro se detiene sin cobrar`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertTrue(viewModel.valesNoCoincidian.value)
        assertTrue("sale del cobro sin cancelar la sesión de vales", viewModel.debeSalir.value)
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
    }

    // Con el carrito ya al día, el mismo cobro pasa: lo que se cobra es lo que la orden tiene.
    @Test
    fun `con los mismos vales que el servidor el cobro sigue`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), lineaDeVale("b", 200))))
        viewModel.confirmCashCustom(300)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-vales", 300, any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { areaTicketRepository.refresh(any(), any()) }
        assertFalse(viewModel.valesNoCoincidian.value)
    }

    // 🔴 hz:nube0000:nabcea1a (18-nov): un vale con descuento por producto. El SERVIDOR arma la venta con el neto (bruto − descuento);
    // la caja mandaba a la terminal el bruto ($30 por una venta de $27). El renglón sale del mismo mapeo que usa el carrito.
    @Test
    fun `P1 un vale con descuento manda a la terminal el neto que cobra el servidor`() = runTest {
        val linea = AreaTicketLine(
            id = "l-cafe", clientLineId = "c-cafe", productNameSnapshot = "Café", quantity = "1",
            unitPrice = "30.00", discountAmount = "3.00", total = "30.00",
        )
        val vale = valeDeArea("cafe", "30.00").copy(discountAmount = "3.00", total = "27.00", lines = listOf(linea))
        val base = sesionDeVales("0.00", vale)
        val sesion = base.copy(order = base.order?.copy(total = "27.00", remainingBalance = "27.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null

        viewModel.startPaymentFlow(CartState(items = listOf(com.avoqado.pos.pos.presentation.cart.renglonDelVale(vale, linea))))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1",
                amountCents = 2700,
                tipCents = 0,
                rating = any(),
                orderId = "order-vales",
                processedByStaffId = any(),
                customerId = any(),
                deLaBandeja = any(),
                // D53: el vale con descuento declara su neto como saldo esperado (el mismo que cobra).
                expectedBalanceBeforeCents = 2700,
            )
        }
        assertFalse(viewModel.valesNoCoincidian.value)
    }

    // Codex r2: mismos vales y mismo bruto, pero el SERVIDOR dice otro descuento. Se cobraría otro neto: se detiene sin cobrar.
    @Test
    fun `P1 un vale con otro descuento que el del servidor detiene el cobro sin cobrar`() = runTest {
        val linea = AreaTicketLine(
            id = "l-cafe", clientLineId = "c-cafe", productNameSnapshot = "Café", quantity = "1.000",
            unitPrice = "30.00", discountAmount = "3.00", total = "30.00",
        )
        val vale = valeDeArea("cafe", "30.00").copy(discountAmount = "3.00", total = "27.00", lines = listOf(linea))
        val enElServidor = vale.copy(discountAmount = "6.00", total = "24.00", lines = listOf(linea.copy(discountAmount = "6.00")))
        val sesion = sesionDeVales("0.00", enElServidor)
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(com.avoqado.pos.pos.presentation.cart.renglonDelVale(vale, linea))))
        viewModel.confirmCashCustom(2700)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertTrue(viewModel.valesNoCoincidian.value)
    }

    // 🔴 hz:310453f8:D2: se bajaron piezas y la respuesta se perdió. El cobro manda lo que la caja tiene en pantalla y el SERVIDOR no arma
    // la venta con otros renglones: se relee y se vuelve a la cuenta sin cobrar.
    @Test
    fun `P1 el servidor no arma la venta con otros renglones de vale y la caja vuelve a la cuenta sin cobrar`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        val enPantalla = mutableListOf<List<com.avoqado.pos.areatickets.data.RenglonEnPantalla>?>()
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), captureNullable(enPantalla)) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_TICKETS_CHANGED", "Los vales de esta venta cambiaron.", false)
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), lineaDeVale("b", 200))))
        viewModel.confirmCashCustom(300)
        advanceUntilIdle()

        assertEquals(listOf("a" to 100, "b" to 200), enPantalla.single()!!.map { it.lineId to it.totalCents })
        assertTrue(viewModel.valesNoCoincidian.value)
        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    // Y si tampoco se pueden releer, se queda en el cobro y lo dice: «ya se actualizó» sería mentira.
    @Test
    fun `P1 si los vales cambiaron y no se pueden releer, dice que no se cobro nada`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws
            com.avoqado.pos.areatickets.data.AreaTicketException("CHECKOUT_TICKETS_CHANGED", "Los vales de esta venta cambiaron.", false)
        coEvery { areaTicketRepository.refresh(any(), any()) } throws java.io.IOException("sin red")
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100), lineaDeVale("b", 200))))
        viewModel.confirmCashCustom(300)
        advanceUntilIdle()

        assertFalse(viewModel.valesNoCoincidian.value)
        assertEquals(com.avoqado.pos.payment.presentation.VALES_CAMBIARON_SIN_RELEER, (viewModel.state.value as PaymentFlowState.Error).message)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    // «Saldo pendiente» de una venta con abono: el carrito no trae vales y no hay renglones que comparar.
    @Test
    fun `sin vales en el carrito no se mandan renglones al armar la venta`() = runTest {
        val sesion = sesionDeVales("1.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(
            CartState(items = listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 200))),
            resumeOrderId = "order-vales",
        )
        viewModel.confirmCashCustom(200)
        advanceUntilIdle()

        coVerify(exactly = 1) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), isNull()) }
    }

    // Codex r1 #3 y r4 #1: el carrito trae el vale A, el SERVIDOR también tiene el B (la respuesta del escaneo se perdió) y entre armar
    // la venta y releerla alguien registró un abono. El importe salió de los vales del carrito, no del saldo: no se cobra.
    @Test
    fun `P1 un abono que aparece al releer con vales en el carrito detiene el cobro sin cobrar`() = runTest {
        val linea = AreaTicketLine(
            id = "a", clientLineId = "c-a", productNameSnapshot = "Torta", quantity = "1.000",
            unitPrice = "100.00", discountAmount = "20.00", total = "100.00",
        )
        val valeA = valeDeArea("a", "100.00").copy(discountAmount = "20.00", total = "80.00", lines = listOf(linea))
        val armada = sesionDeVales("0.00", valeA, valeDeArea("b", "30.00"))
        every { areaTicketRepository.session.current() } returns armada
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns armada
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesionDeVales("20.00", valeA, valeDeArea("b", "30.00"))
        cobroDeEfectivoRegistrado()

        viewModel.startPaymentFlow(CartState(items = listOf(com.avoqado.pos.pos.presentation.cart.renglonDelVale(valeA, linea))))
        viewModel.confirmCashCustom(8000)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertTrue(viewModel.valesNoCoincidian.value)
    }

    // Un split que continúa (ya hubo un abono): el carrito es «Saldo pendiente» y lo que falta lo dice el servidor. Nada que
    // comparar; sigue como siempre.
    @Test
    fun `un split de vales que continua no se compara y sigue como siempre`() = runTest {
        val sesion = sesionDeVales("1.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()
        val saldo = CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 200)

        viewModel.startPaymentFlow(CartState(items = listOf(saldo)), resumeOrderId = "order-vales")
        viewModel.confirmCashCustom(200)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-vales", 200, any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertFalse(viewModel.valesNoCoincidian.value)
    }

    // Codex r7 #1: una venta dividida por productos SIN vales deja un producto pendiente en su orden; luego se escanea un vale y
    // su respuesta se pierde. Antes el cobro iba por la ruta de vales (bastaba una sesión viva) y materializar armaba OTRA orden
    // (producto + vale). Desde la pasada del 20-oct la ruta la decide el carrito (regla 1, como iOS): sin vales en el carrito y
    // continuando OTRA orden, el taco se cobra contra su orden y el vale apartado no se toca (D4 ya no deja escanearlo así).
    @Test
    fun `P1 continuar una orden normal con una sesion de vales ajena cobra contra su orden y no arma vales`() = runTest {
        val sesion = sesionDeVales("0.00", valeDeArea("a", "0.50"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesion
        cobroDeEfectivoRegistrado()
        val pendiente = CartItem(id = "taco-2", type = CartItemType.ProductItem("taco"), name = "Taco", unitPrice = 100)

        viewModel.startPaymentFlow(CartState(items = listOf(pendiente)), resumeOrderId = "orden-anterior")
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment("order-vales", any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
        assertFalse(viewModel.valesNoCoincidian.value)
    }

    // La copia del aparato decía «nada cobrado» pero ya hubo un abono (su relectura falló tras el pago anterior): se relee
    // antes de detener, y con el abono la venta sigue por el saldo del servidor, como siempre.
    @Test
    fun `con un abono que la copia del aparato no tenia el cobro sigue como siempre`() = runTest {
        val vieja = sesionDeVales("0.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns vieja
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns vieja
        coEvery { areaTicketRepository.refresh(any(), any()) } returns sesionDeVales("1.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        cobroDeEfectivoRegistrado()
        val saldo = CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 200)

        // El carrito continúa esa orden (`chargingAgainstOrderId`): por eso este cobro es de vales aunque no traiga vales (D5).
        viewModel.startPaymentFlow(CartState(items = listOf(saldo)), resumeOrderId = "order-vales")
        viewModel.confirmCashCustom(200)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("order-vales", 200, any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
        assertFalse(viewModel.valesNoCoincidian.value)
    }

    // MARK: - B3 (IVA B2b): un rechazo de negocio del cobro se dice tal cual, sin prefijo y sin encolar

    private val textoDeCuentaCancelada = "Esta cuenta está cancelada, abre una nueva."

    @Test
    fun `B3 efectivo de una orden ya creada rechazado por el servidor muestra su texto tal cual`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-cancelada")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.failure(OrderRepository.ServerException(400, textoDeCuentaCancelada))

        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        // El estado Error sólo se alcanza en la rama que NO encola (la que encola pinta Success en cola).
        assertEquals(
            PaymentFlowState.Error(message = textoDeCuentaCancelada, source = PaymentErrorSource.SERVER),
            viewModel.state.value,
        )
    }

    @Test
    fun `B3 efectivo de un vale de area rechazado por el servidor muestra su texto tal cual`() = runTest {
        val openCheckout = AreaTicketCheckout(
            id = "checkout-area-b3",
            status = "OPEN",
            version = 1,
            expiresAt = "2026-07-30T00:00:00.000Z",
            createdAt = "2026-07-29T00:00:00.000Z",
            totals = AreaTicketCheckoutTotals(subtotal = "1.00", discountAmount = "0.00", total = "1.00"),
        )
        val materializedCheckout = openCheckout.copy(
            status = "MATERIALIZED",
            order = AreaTicketCheckoutOrder(
                id = "order-area-b3",
                orderNumber = "AREA-B3",
                paymentStatus = "PENDING",
                status = "OPEN",
                total = "1.00",
                remainingBalance = "1.00",
            ),
            tickets = listOf(valeDeArea("ticket-line-b3", "1.00")),
        )
        every { areaTicketRepository.session.current() } returns openCheckout
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns materializedCheckout
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.failure(OrderRepository.ServerException(400, textoDeCuentaCancelada))

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "area-line-b3",
                    type = CartItemType.ProductItem("product-1"),
                    name = "Jamón",
                    unitPrice = 100,
                    areaTicketId = "ticket-b3",
                    areaTicketLineId = "ticket-line-b3",
                    locked = true,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        assertEquals(
            PaymentFlowState.Error(message = textoDeCuentaCancelada, source = PaymentErrorSource.SERVER),
            viewModel.state.value,
        )
    }

    // hz:f32fb920:D1 (D3, 7-dic): el pago de vales en efectivo se quedó sin respuesta, pero el SERVIDOR sí lo registró. Mientras la
    // CAJERA leía el error, el latido vio el apartado PAID y lo olvidó; su «Reintentar» decía «ya no están apartados» y nunca
    // reenviaba el pago. Ahora el aviso dice que no se sabe y «Reintentar» manda el MISMO pago con su llave: el SERVIDOR lo
    // contesta sin cobrar otra vez y la caja enseña «Cobrado».
    private fun pagoDeValesSinRespuestaYLuegoRegistrado(llaves: MutableList<String>, sesion: () -> Unit) {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } answers {
            if (llaves.size == 1) {
                sesion()
                Result.failure(java.io.IOException("unexpected end of stream on http://192.168.100.70:3006/..."))
            } else {
                Result.success(OrderRepository.CashPayResult(paymentId = "pago-vales", receiptAccessKey = null, orderPaymentStatus = "PAID"))
            }
        }
    }

    @Test
    fun `P1 D1 el pago de vales sin respuesta se reintenta con la misma llave aunque el latido ya olvido el apartado`() = runTest {
        var sesionActual: AreaTicketCheckout? = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { sesionActual!! }
        val llaves = mutableListOf<String>()
        pagoDeValesSinRespuestaYLuegoRegistrado(llaves) { sesionActual = null }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        assertEquals(
            PaymentFlowState.Error(message = COBRO_SIN_RESPUESTA_SOLO_CON_RED, source = PaymentErrorSource.SERVER),
            viewModel.state.value,
        )

        viewModel.retry()
        advanceUntilIdle()

        assertEquals("el mismo pago, dos envíos", 2, llaves.size)
        assertEquals("con la misma llave", llaves[0], llaves[1])
        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Success)
        coVerify(exactly = 1) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 D1 si el reenvio recibe un error temporal, el siguiente Reintentar vuelve a mandar el mismo pago`() = runTest {
        // Codex r4 #1: un 429 de un intermediario gastaba el reenvío y el siguiente toque decía «ya no están apartados».
        var sesionActual: AreaTicketCheckout? = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { sesionActual!! }
        val llaves = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } answers {
            when (llaves.size) {
                1 -> { sesionActual = null; Result.failure(java.io.IOException("unexpected end of stream")) }
                2 -> Result.failure(RuntimeException("Error al registrar pago (429)"))
                else -> Result.success(OrderRepository.CashPayResult(paymentId = "pago-vales", receiptAccessKey = null, orderPaymentStatus = "PAID"))
            }
        }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()
        viewModel.retry()
        advanceUntilIdle()
        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Error)

        viewModel.retry()
        advanceUntilIdle()

        assertEquals("tres envíos del mismo pago", 3, llaves.size)
        assertEquals("con la misma llave", 1, llaves.toSet().size)
        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Success)
    }

    /** El primer envío se queda sin respuesta (y el latido olvida el apartado); cada reenvío recibe [rechazo]. */
    private fun reenvioDeValesRechazado(llaves: MutableList<String>, rechazo: Throwable): () -> Unit {
        var sesionActual: AreaTicketCheckout? = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { sesionActual!! }
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } answers {
            if (llaves.size == 1) {
                sesionActual = null
                Result.failure(java.io.IOException("unexpected end of stream"))
            } else {
                Result.failure(rechazo)
            }
        }
        return {
            viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
            viewModel.confirmCashCustom(100)
        }
    }

    @Test
    fun `D1 si el reenvio es rechazado y el SERVIDOR no tiene el pago, se ensena el rechazo y el reenvio sigue`() = runTest {
        // Codex r5 y r7 #2: un «no lo tengo» puede ser un primer envío lento que todavía no se guarda; borrar el reenvío perdía la
        // confirmación. La cuenta cancelada desde el panel repite su rechazo y «Cancelar» sale (como en `develop`).
        val llaves = mutableListOf<String>()
        val cobrar = reenvioDeValesRechazado(llaves, OrderRepository.ServerException(409, "La sesión está en estado CANCELLED.", codigo = "CHECKOUT_PAYMENT_NOT_ALLOWED"))
        coEvery { orderRepository.pagoDeValesPorLlave(any(), any(), any()) } returns null

        cobrar()
        advanceUntilIdle()
        viewModel.retry()
        advanceUntilIdle()
        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Error)
        viewModel.retry()
        advanceUntilIdle()

        assertEquals("cada «Reintentar» manda el mismo pago", 3, llaves.size)
        assertEquals(1, llaves.toSet().size)
        coVerify(exactly = 2) { orderRepository.pagoDeValesPorLlave(any(), llaves[0], any()) }
    }

    @Test
    fun `P1 D1 si el reenvio es rechazado pero el SERVIDOR si tiene el pago, la venta se cierra con lo que el registro`() = runTest {
        // Codex r6 #1: un 413 de nuestra API sale antes de buscar la llave; el primer envío sí había entrado.
        // Codex r7 #1: el SERVIDOR recortó el efectivo a $0.80 (otro precio): el cambio sale de lo que él registró, no de lo local.
        val llaves = mutableListOf<String>()
        val cobrar = reenvioDeValesRechazado(llaves, OrderRepository.ServerException(413, "Payload too large", codigo = "PAYLOAD_TOO_LARGE"))
        coEvery { orderRepository.pagoDeValesPorLlave(any(), any(), any()) } returns OrderRepository.CashPayResult(
            paymentId = "pago-vales", receiptAccessKey = null, remainingBalanceCents = 0, orderPaymentStatus = "PAID",
            recordedAmountCents = 80, recordedTipCents = 0, cashRetainedCents = 80, cashRoundingCents = 0,
        )

        cobrar()
        advanceUntilIdle()
        viewModel.retry()
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Success)
        estado as PaymentFlowState.Success
        assertEquals("lo que registró el SERVIDOR", 80, estado.totalAmount)
        assertEquals("cambio = recibido − registrado", 20, estado.changeAmount)
        assertEquals("pago-vales", estado.paymentId)
        assertEquals("dos envíos con la misma llave", listOf(llaves[0], llaves[0]), llaves)
    }

    @Test
    fun `D1 el primer rechazo sin un envio perdido antes no pregunta por la llave`() = runTest {
        // Sólo el REENVÍO pregunta: un rechazo al primer envío se decide como siempre.
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.failure(OrderRepository.ServerException(409, "La sesión está en estado CANCELLED.", codigo = "CHECKOUT_PAYMENT_NOT_ALLOWED"))

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()

        assertTrue("${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 0) { orderRepository.pagoDeValesPorLlave(any(), any(), any()) }
    }

    @Test
    fun `D1 el reenvio del pago de vales no sobrevive a cancelar la venta`() = runTest {
        var sesionActual: AreaTicketCheckout? = sesionDeVales("0.00", valeDeArea("a", "1.00"), debe = "1.00")
        every { areaTicketRepository.session.current() } answers { sesionActual }
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { sesionActual!! }
        val llaves = mutableListOf<String>()
        pagoDeValesSinRespuestaYLuegoRegistrado(llaves) { }

        viewModel.startPaymentFlow(CartState(items = listOf(lineaDeVale("a", 100))))
        viewModel.confirmCashCustom(100)
        advanceUntilIdle()
        viewModel.cancelarVenta()
        advanceUntilIdle()
        viewModel.salirDejandoPendiente()
        viewModel.startPaymentFlow(CartState(items = listOf(CartItem(id = "x", type = CartItemType.CustomAmount, name = "Otro", unitPrice = 50))), apertura = "B")
        viewModel.retry()
        advanceUntilIdle()

        assertEquals("el pago de la venta cancelada no se reenvía en la venta nueva", 1, llaves.size)
    }

    @Test
    fun `no print stations configured falls back to the legacy single kitchen ticket`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-legacy")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-legacy", receiptAccessKey = null))
        // Default from setup(): printConfigRepository.getCurrentConfig() returns PrintConfig() (no stations)
        conImpresoraDeCocina()

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) {
            comandaPrinter.printComandas(match { it.single().stationId == "impresora:k1" }, any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * 🔴 NO REGRESIÓN del ticket legado, renglón por renglón. El de arriba prueba QUE se imprime;
     * este prueba QUÉ se imprime — encabezado "En el local", número de orden, y cada [KitchenItem]
     * con su cantidad, sus modificadores, su nota y su `category` (que sale del `subtitle` del
     * carrito y el ruteo por estaciones NO lleva). Es el renglón que se pierde primero si alguien
     * "simplifica" la extracción.
     */
    @Test
    fun `el ticket legado sale identico renglon por renglon, con categoria y modificadores`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-abcd1234")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-legacy-2", receiptAccessKey = null))

        conImpresoraDeCocina()
        val planes = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), "1234", "En el local", any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Taco",
                    subtitle = "Antojitos",
                    unitPrice = 1000,
                    quantity = 2,
                    selectedModifiers = listOf(
                        SelectedModifier(
                            groupId = "g1",
                            groupName = "Extras",
                            modifierId = "m1",
                            modifierName = "Sin cebolla",
                            priceInCents = 0,
                        ),
                    ),
                    itemNote = "bien dorado",
                ),
                // Un importe personalizado NUNCA va a cocina — no es un producto.
                CartItem(id = "line-2", type = CartItemType.CustomAmount, name = "Propina de la casa", unitPrice = 500),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(2500)
        advanceUntilIdle()

        // «1234»: últimos 4 del orderId. El importe libre no va a cocina.
        val renglon = planes.captured.single().lines.single()
        assertEquals(listOf("Taco", 2, listOf("Sin cebolla"), "bien dorado"), listOf(renglon.productName, renglon.quantity, renglon.modifiers, renglon.notes))
    }

    /** hz:0dc01bdd:D1: la cajera eligió «Para llevar» y la comanda decía «En el local»: la cocina no empacaba. */
    @Test
    fun `D1 la comanda dice el tipo que eligio la cajera`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-abcd1234")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-tipo", receiptAccessKey = null))
        conImpresoraDeCocina()
        val tipos = mutableListOf<String>()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), capture(tipos), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        viewModel.startPaymentFlow(CartState(orderType = "TAKEOUT", items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000))))
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertEquals(listOf("Para llevar"), tipos)
    }

    @Test
    fun `active print stations route the kitchen ticket through the comanda printer instead of the legacy fan-out`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-routed")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-routed", receiptAccessKey = null))

        val station = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st_cocina")
        every { printConfigRepository.getCurrentConfig() } returns config

        val plansSlot = slot<List<TicketPlan>>()
        coEvery {
            comandaPrinter.printComandas(capture(plansSlot), config, any(), any(), any())
        } returns ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) { printConfigRepository.refreshConTope("venue-1", any()) }
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), config, any(), any(), any()) }
        assertEquals(listOf("Taco"), plansSlot.captured.single().lines.map { it.productName })
    }

    /**
     * 🔴 El cobro NUNCA se frena por una impresora — pero callar el fallo deja al barista
     * sin enterarse del pedido. Testarudo (2026-08-31) cobró cafés durante días sin que
     * saliera la comanda de barra y nadie vio un solo error: el camino automático tiraba
     * el Result del ruteo.
     */
    @Test
    fun `cuando la comanda de una estacion no sale, el cajero recibe el aviso con la estacion`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-aviso")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-aviso", receiptAccessKey = null))

        val station = StationInfo(id = "st_barra", name = "Barra", printerId = "pr_1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st_barra")
        every { printConfigRepository.getCurrentConfig() } returns config
        coEvery { comandaPrinter.printComandas(any(), config, any(), any(), any()) } returns
            ComandaPrinter.Result(
                attempted = 1,
                printed = 0,
                skippedNoPrinter = 0,
                lastError = "printer offline",
                failedStations = listOf("Barra"),
            )

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Chai", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        // El cobro salió bien — el aviso es informativo, jamás bloquea el dinero.
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        val aviso = avisoEnPantalla()
        assertTrue(
            "el aviso debe nombrar la estación: $aviso",
            aviso is EstadoDeComanda.NoSalio && aviso.estaciones.contains("Barra"),
        )
    }

    @Test
    fun `cuando todas las comandas salen no hay aviso`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-ok")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-ok", receiptAccessKey = null))

        val station = StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st_cocina")
        every { printConfigRepository.getCurrentConfig() } returns config
        coEvery { comandaPrinter.printComandas(any(), config, any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertTrue(avisoEnPantalla() == null)
    }

    /**
     * «No lleva comanda» (10-nov, La Galeterie): cobrar un Takis de una categoría asignada a la estación «Tienda» (creada
     * sin comanda) no imprime nada ni avisa. Hoy salía por la impresora de cocina de la caja, o avisaba «No salió».
     */
    @Test
    fun cobrar_solo_tienda_sin_aviso() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-tienda")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-tienda", receiptAccessKey = null))
        val config = PrintConfig(
            stations = listOf(StationInfo(id = "st_tienda", name = "Tienda", active = true, sendsComanda = false)),
            categoryRouting = listOf(com.avoqado.pos.printing.routing.CategoryRoute("cat_tienda", "st_tienda")),
        )
        every { printConfigRepository.getCurrentConfig() } returns config
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 1, lastError = null, skippedStations = listOf("Tienda"))

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-takis"), name = "Takis", unitPrice = 2500, categoryId = "cat_tienda"),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(2500)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertNull("lo de una estación sin comanda no avisa", avisoEnPantalla())
    }

    /**
     * Codex código r1 #2: una tienda sin cocina (D2) que crea su primera estación, «Sin comanda», y deja un producto sin
     * asignar. Ya no entra al ticket legado (hay una estación activa): el producto cae en «SIN ESTACIÓN», no hay impresora
     * de cocina que lo saque, y el cobro NO puede volver a avisar «No salió la comanda» como antes de D2. Codex código r2:
     * tampoco se le reporta a la libreta, que le avisaría al gerente «comanda(s) no se imprimieron».
     */
    @Test
    fun tienda_sin_cocina_con_solo_sin_comanda_cero_reportes() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-tienda")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-tienda", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns
            PrintConfig(stations = listOf(StationInfo(id = "st_tienda", name = "Tienda", active = true, sendsComanda = false)))
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 1, lastError = null, skippedStations = listOf("SIN ESTACIÓN"))

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-jabon"), name = "Jabón", unitPrice = 4500, categoryId = "cat_sin_asignar"),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(4500)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertNull("una tienda sin cocina no debe ver aviso de comanda", avisoEnPantalla())
        coVerify(exactly = 0) { reporteDeComandas.reportar(any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * El reverso de la de arriba, con una falla REAL de impresora: la cocina del restaurante sigue llegando a la libreta como
     * FAILED (el aviso al gerente), aunque el negocio tenga además una estación «Sin comanda» y esta caja no tenga impresora
     * de cocina guardada.
     */
    @Test
    fun restaurante_con_cocina_sigue_reportando() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-resto")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-resto", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
            stations = listOf(
                StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true),
                StationInfo(id = "st_tienda", name = "Tienda", active = true, sendsComanda = false),
            ),
            defaultStationId = "st_cocina",
        )
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(attempted = plans.size, printed = 0, skippedNoPrinter = 0, lastError = "printer offline",
                failedStations = listOf("Cocina"), failedPlans = plans)
        }

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        coVerify(atLeast = 1) {
            reporteDeComandas.reportar(any(), any(), any(), match { it is EstadoDeComanda.NoSalio && !it.sinImpresoraDeCocina }, any(), any(), any())
        }
        assertTrue("la cocina que falló se avisa", avisoEnPantalla() is EstadoDeComanda.NoSalio)
    }

    /** D6 de Flautas (20-nov): COCINA 1 «sólo pantalla», sin impresoras y la pantalla sin acuse por el WiFi. */
    private fun cocinaSoloPantallaSinImpresoras(saldo: Int?, estado: String?) {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-flautas")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(paymentId = "pago-flautas", receiptAccessKey = null, remainingBalanceCents = saldo, orderPaymentStatus = estado),
        )
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
            stations = listOf(StationInfo(id = "st_cocina", name = "COCINA 1", printerId = null, active = true, hasKitchenDisplay = true)),
            defaultStationId = "st_cocina",
        )
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(attempted = plans.size, printed = 0, skippedNoPrinter = plans.size, lastError = null,
                skippedStations = listOf("COCINA 1"), skippedPlans = plans)
        }
    }

    /** D6 de Flautas (opción B): venta liquidada y COCINA 1 sólo pantalla sin impresoras: la pantalla la toma del servidor. */
    @Test
    fun `D6 venta liquidada con su cocina solo pantalla y sin impresoras no avisa No salio`() = runTest {
        cocinaSoloPantallaSinImpresoras(saldo = 0, estado = "PAID")

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Flautas Papa", unitPrice = 1000),
        )))
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        coVerify(atLeast = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertNull("la pantalla la toma del servidor", avisoEnPantalla())
    }

    /** D6 (Codex r2 #1): con el saldo desconocido (p. ej. tarjeta, servidor que no lo manda) no es un abono: no se avisa. */
    @Test
    fun `D6 sin saldo conocido no es abono - no avisa No salio`() = runTest {
        cocinaSoloPantallaSinImpresoras(saldo = null, estado = null)

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Flautas Papa", unitPrice = 1000),
        )))
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        coVerify(atLeast = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertNull(avisoEnPantalla())
    }

    /** D6 (Codex r8 #3): el dueño apagó la pantalla en el panel y la caja sigue con su config vieja: se avisa. */
    @Test
    fun `D6 si el servidor ya no tiene a la estacion como pantalla SI avisa No salio`() = runTest {
        cocinaSoloPantallaSinImpresoras(saldo = 0, estado = "PAID")
        every { estadoDePantallas.esPantallaDelServidor("st_cocina") } returns false

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Flautas Papa", unitPrice = 1000),
        )))
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertTrue(avisoEnPantalla() is EstadoDeComanda.NoSalio)
    }

    /** hz:fb02e3e1:D7: el SERVIDOR arma la comanda de pantalla con el primer pago, así que un ABONO tampoco avisa. */
    @Test
    fun `D7 un abono con su cocina solo pantalla no avisa No salio`() = runTest {
        cocinaSoloPantallaSinImpresoras(saldo = 500, estado = "PARTIAL")

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Flautas Papa", unitPrice = 1000),
        )))
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        coVerify(atLeast = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertNull("la pantalla la toma del servidor, también con el abono", avisoEnPantalla())
    }

    /** hz:fb02e3e1:D7 (auditoría r1 #3): con vales por área el SERVIDOR espera a que se liquide; ahí el abono SÍ avisa. */
    @Test
    fun `D7 un abono de una venta con vales y su cocina solo pantalla SI avisa No salio`() = runTest {
        cocinaSoloPantallaSinImpresoras(saldo = 200, estado = "PARTIAL")
        val sesion = sesionDeVales("0.00", valeDeArea("a", "1.00"))
        every { areaTicketRepository.session.current() } returns sesion
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns sesion

        viewModel.startPaymentFlow(CartState(items = listOf(
            lineaDeVale("a", 100),
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Flautas Papa", unitPrice = 200),
        )))
        viewModel.confirmCashCustom(300)
        advanceUntilIdle()

        coVerify(atLeast = 1) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        assertTrue("el servidor aún no arma la de los sueltos", avisoEnPantalla() is EstadoDeComanda.NoSalio)
    }

    /**
     * D6 de Flautas (Codex r2 #3): los tiempos de Mostrador comparten folio. El «salió» del segundo tiempo no borra el aviso
     * final del primero, que no salió (sin trabajo: sólo se ve); antes la cocina se quedaba sin ese tiempo y sin aviso.
     */
    @Test
    fun `D6 el salio de un tiempo no borra el aviso final de otro tiempo de la misma venta`() = runTest {
        val primerTiempo = EstadoDeComanda.NoSalio(estaciones = listOf("COCINA 1"), causa = "sin impresora", orderNumber = "AAAA")

        viewModel.aplicarEstadoDeComanda(primerTiempo, "AAAA")
        viewModel.aplicarEstadoDeComanda(EstadoDeComanda.Salio, "AAAA")
        advanceUntilIdle()

        assertEquals(primerTiempo, avisoEnPantalla())
    }

    /**
     * D6 de Flautas (Codex r3 #4): el primer tiempo no salió (veredicto final, sin trabajo); el segundo reintenta y luego sale.
     * Su «reintentando» no pisa el aviso del primero, y su «salió» tampoco lo borra.
     */
    @Test
    fun `D6 el reintentando y el salio de otro tiempo no borran el aviso final del primero`() = runTest {
        val primerTiempo = EstadoDeComanda.NoSalio(estaciones = listOf("COCINA 1"), causa = "sin impresora", orderNumber = "AAAA")

        viewModel.aplicarEstadoDeComanda(primerTiempo, "AAAA")
        viewModel.aplicarEstadoDeComanda(EstadoDeComanda.Insistiendo(2, 3, listOf("Barra"), "AAAA"), "AAAA")
        assertEquals(primerTiempo, avisoEnPantalla())
        viewModel.aplicarEstadoDeComanda(EstadoDeComanda.Salio, "AAAA")
        advanceUntilIdle()

        assertEquals(primerTiempo, avisoEnPantalla())
    }

    /**
     * hz:d97109a2:D6 (Codex r1 #3): el tiempo sin impresora da su veredicto ANTES que el que insiste. El fallo final de éste va a la
     * libreta y no borra el único aviso de aquél, que no tiene nada que reimprimir.
     */
    @Test
    fun `P1 D6 el fallo final de un tiempo no borra el aviso sin trabajo de otro de la misma venta`() = runTest {
        val sinImpresora = EstadoDeComanda.NoSalio(estaciones = listOf("Postres"), causa = "sin impresora", orderNumber = comandaX.orderNumber)

        viewModel.aplicarEstadoDeComanda(sinImpresora, comandaX.orderNumber)
        assertTrue(storeDePendientes.guardar(comandaX)) // la deja el despachador, antes de avisar
        viewModel.aplicarEstadoDeComanda(comandaX, comandaX.orderNumber)
        advanceUntilIdle()

        assertEquals(sinImpresora, avisoEnPantalla())
        assertEquals("el otro sigue en la libreta", comandaX, storeDePendientes.pendiente.value)
        yaLaCante() // el que se pintó
        advanceUntilIdle()
        assertEquals("al atenderlo se ve el que faltaba", comandaX, avisoEnPantalla())
    }

    /** El reverso: el «salió» SÍ borra el «reintentando» de su propia venta (lo de hoy no cambia). */
    @Test
    fun `D6 el salio sigue borrando el reintentando de su venta`() = runTest {
        viewModel.aplicarEstadoDeComanda(EstadoDeComanda.Insistiendo(2, 3, listOf("Barra"), "AAAA"), "AAAA")
        viewModel.aplicarEstadoDeComanda(EstadoDeComanda.Salio, "AAAA")
        advanceUntilIdle()

        assertNull(avisoEnPantalla())
    }

    /**
     * El reverso de la de arriba: un restaurante CON cocina configurada (estación con comanda) cuya comanda no sale se sigue
     * avisando, aunque esta caja no tenga impresora de cocina y el negocio también tenga una estación «Sin comanda».
     */
    @Test
    fun restaurante_con_cocina_sigue_avisando() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-resto")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-resto", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig(
            stations = listOf(
                StationInfo(id = "st_cocina", name = "Cocina", active = true),
                StationInfo(id = "st_tienda", name = "Tienda", active = true, sendsComanda = false),
            ),
            defaultStationId = "st_cocina",
        )
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 1, lastError = null, skippedStations = listOf("Cocina"))

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        val aviso = avisoEnPantalla()
        assertTrue("la cocina que no recibió el pedido se avisa: $aviso", aviso is EstadoDeComanda.NoSalio && aviso.estaciones.contains("Cocina"))
    }

    /**
     * D2 (founder, 28-oct): una tienda sin cocina (sin estaciones y sin ninguna impresora de cocina) veía «No salió la
     * comanda de: Cocina» después de CADA venta (demo de Healthy Boutique en la D3). Sin cocina no hay comanda que avisar.
     */
    @Test
    fun `P2 un negocio sin impresora de cocina ni estaciones no recibe aviso de comanda al cobrar`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-tienda")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-tienda", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Jicafits", unitPrice = 10500),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(10500)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertNull("una tienda sin cocina no debe ver aviso de comanda", avisoEnPantalla())
    }

    @Test
    fun `P1 sin estaciones pero con impresora de cocina que falla el aviso sigue`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-resto")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-resto", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        conImpresoraDeCocina()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "sin papel",
                failedStations = listOf("Cocina"), failedPlans = firstArg(),
            )
        }

        val cart = CartState(
            items = listOf(
                CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Taco", unitPrice = 1000),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        val aviso = avisoEnPantalla()
        assertTrue("una impresora de cocina que falla se sigue avisando: $aviso", aviso is EstadoDeComanda.NoSalio)
    }

    // MARK: - Task 4: el aviso trae la causa REAL del server y no frena el cobro

    /** Config con UNA estación activa ("Cocina") — fuerza el camino de ruteo, no el legado. */
    private val cocinaActivaConfig = PrintConfig(
        stations = listOf(StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true)),
        defaultStationId = "st_cocina",
    )

    /** Un carrito DISTINTO del de [cartConUnProducto] — sirve para probar que el reintento NO
     *  lee el carrito vigente. */
    private fun cartConOtroProducto() = CartState(
        items = listOf(
            CartItem(id = "line-9", type = CartItemType.ProductItem("prod-9"), name = "Concha", unitPrice = 2500),
        ),
    )

    private fun cartConUnProducto() = CartState(
        items = listOf(
            CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Café", unitPrice = 1000),
        ),
    )

    /** Cobra [cartConUnProducto] con lo que elija [elegir] y devuelve el recibo que llegó a la impresora. */
    private fun TestScope.reciboDelCobro(elegir: () -> Unit): ReceiptData {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-recibo")))
        // 🔴 Los OCHO argumentos: con seis, Kotlin rellena `manualMethod` y `tenderType` con su default
        // (null) y el stub sólo atrapa el efectivo — la transferencia y el catálogo caerían al mock relajado.
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-recibo", receiptAccessKey = null))
        val impreso = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit
        viewModel.startPaymentFlow(cartConUnProducto())
        elegir()
        advanceUntilIdle()
        return impreso.captured
    }

    @Test
    fun `efectivo imprime Efectivo con el billete recibido`() = runTest {
        val recibo = reciboDelCobro { viewModel.confirmCashCustom(2000) }
        assertEquals("Efectivo", recibo.paymentMethod)
        assertEquals(2000, recibo.cashTendered)
        assertEquals("pay-recibo", recibo.transactionId)
    }

    @Test
    fun `un metodo manual fijo imprime su nombre y sin billete recibido`() = runTest {
        val recibo = reciboDelCobro { viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER)) }
        coVerify { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), ManualPaymentMethod.TRANSFER, null, capturedVenueId = any(), lineasDelTicket = any()) }
        assertEquals("Transferencia", recibo.paymentMethod)
        assertNull(recibo.cashTendered)
        assertEquals("pay-recibo", recibo.transactionId)
    }

    @Test
    fun `P1 un metodo del catalogo del negocio imprime SU nombre - no Efectivo con Recibido`() = runTest {
        val uber = TenderTypeOption(
            id = "t-uber", revision = 1, name = "Uber Eats", isSystem = false,
            baseMethod = "OTHER", captureTip = false, posSection = "PRIMARY", displayOrder = 1,
        )
        val recibo = reciboDelCobro { viewModel.confirmManualChoice(ManualPaymentChoice.Tender(uber)) }
        coVerify { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), null, uber, capturedVenueId = any(), lineasDelTicket = any()) }
        assertEquals("Uber Eats", recibo.paymentMethod)
        assertNull(recibo.cashTendered)
        assertFalse(recibo.isCashPayment)
        assertEquals("pay-recibo", recibo.transactionId)
    }

    // MARK: - Cajón de dinero (Sunmi D3 + NC010, 2026-09-17)

    private fun conImpresoraDeTickets(autoOpenCashDrawer: Boolean = true): SavedPrinter {
        val integrada = SavedPrinter(
            name = "Impresora integrada",
            connectionType = "internal",
            address = "internal",
            autoOpenCashDrawer = autoOpenCashDrawer,
        )
        every { printerService.getDefaultPrinter(PrinterRole.RECEIPT) } returns integrada
        coEvery { printerService.openCashDrawer(any()) } returns Unit
        return integrada
    }

    private fun cartConImporteTecleado() = CartState(
        items = listOf(
            CartItem(id = "custom-1", type = CartItemType.CustomAmount, name = "Importe personalizado", unitPrice = 1000),
        ),
    )

    /** El defecto medido en la D3: el importe tecleado cobrado en efectivo no abría el cajón. */
    @Test
    fun `efectivo de un importe tecleado abre el cajon`() = runTest {
        val integrada = conImpresoraDeTickets()

        viewModel.startPaymentFlow(cartConImporteTecleado())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) { printerService.openCashDrawer(integrada) }
    }

    /** Sin red el cajón también se abre: el pulso sale del aparato, no del servidor. */
    @Test
    fun `efectivo de un importe tecleado sin red abre el cajon`() = runTest {
        val integrada = conImpresoraDeTickets()
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.failure(java.net.UnknownHostException("sin red"))

        viewModel.startPaymentFlow(cartConImporteTecleado())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue(estado is PaymentFlowState.Success && estado.isQueued)
        coVerify(exactly = 1) { printerService.openCashDrawer(integrada) }
    }

    @Test
    fun `efectivo con productos abre el cajon`() = runTest {
        val integrada = conImpresoraDeTickets()
        reciboDelCobro { viewModel.confirmCashCustom(2000) }
        coVerify(exactly = 1) { printerService.openCashDrawer(integrada) }
    }

    // MARK: - Etapa 3 del KDS (fase 3.3): la comanda de pantalla la arma el SERVIDOR al cobrar

    @Test
    fun `P1 un cobro con productos ya no crea la comanda de pantalla desde la app y el ticket sale igual`() = runTest {
        val recibo = reciboDelCobro { viewModel.confirmCashCustom(2000) }

        assertEquals("el ticket sale como siempre", "Efectivo", recibo.paymentMethod)
        coVerify(exactly = 0) { kdsRepository.createOrder(any(), any(), any(), any()) }
        coVerify(exactly = 0) { kdsOrderBus.publish(any()) }
    }

    // MARK: - Etapa 3 del KDS (fase 3.4): la caja decide por estación

    private val configConBarraSoloPantalla = PrintConfig(
        stations = listOf(
            StationInfo(id = "st_cocina", name = "Cocina", printerId = "pr_1", active = true),
            StationInfo(id = "st_barra", name = "Barra", printerId = null, active = true, hasKitchenDisplay = true),
        ),
        productOverrides = listOf(ProductOverride(productId = "prod-cafe", printStationId = "st_barra")),
        defaultStationId = "st_cocina",
    )
    private val cartConCafe = CartState(
        items = listOf(CartItem(id = "line-cafe", type = CartItemType.ProductItem("prod-cafe"), name = "Café", unitPrice = 3000)),
    )

    @Test
    fun `P1 venta en efectivo EN LINEA - la estacion solo pantalla no se imprime ni se marca`() = runTest {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-en-linea")))
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pay-en-linea", receiptAccessKey = null))
        every { printConfigRepository.getCurrentConfig() } returns configConBarraSoloPantalla

        viewModel.startPaymentFlow(cartConCafe)
        viewModel.confirmCashCustom(3000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { colaDeMarcas.enqueue(any(), "KDS_TICKET_MARK", any(), any(), any()) }
    }

    @Test
    fun `P1 venta en efectivo SIN RED - respaldo en papel y marca con el externalId de la orden`() = runTest {
        // Etapa 3 del KDS (3.5, D6): el papel lo decide el ACUSE, no el internet. Aquí la pantalla tampoco contesta por
        // el WiFi del local, que es el caso en que la caja imprime el respaldo.
        coEvery { entregaPorWifi.entregar(any(), any()) } returns emptySet()
        val llave = slot<String>()
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), capture(llave), capturedVenueId = any()) } returns
            Result.failure(java.net.UnknownHostException("sin red"))
        every { printConfigRepository.getCurrentConfig() } returns configConBarraSoloPantalla
        val planes = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(planes), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val marca = slot<JsonObject>()
        coEvery { colaDeMarcas.enqueue("venue-1", "KDS_TICKET_MARK", capture(marca), any(), any()) } returns "m-1"

        viewModel.startPaymentFlow(cartConCafe)
        viewModel.confirmCashCustom(3000)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue(estado is PaymentFlowState.Success && estado.isQueued)
        assertEquals(listOf("st_barra"), planes.captured.map { it.stationId })
        assertEquals("sale:${llave.captured}:st_barra", marca.captured["sourceKey"]!!.jsonPrimitive.content)

        // m-6 de la revisión final: el folio es POR VENTA. Una segunda venta que NO crea orden (retoma "order-2") y
        // cuyo efectivo también se encola no puede heredar el folio de la anterior: su marca escondería la comanda
        // de OTRA venta en la pantalla. Sin folio propio, el papel sale igual pero sin marca.
        coEvery { orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any()) } returns
            Result.failure(java.net.UnknownHostException("sin red"))
        viewModel.startPaymentFlow(cartConCafe, resumeOrderId = "order-2")
        viewModel.confirmCashCustom(3000)
        advanceUntilIdle()

        val segunda = viewModel.state.value
        assertTrue(segunda is PaymentFlowState.Success && segunda.isQueued)
        coVerify(exactly = 2) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { colaDeMarcas.enqueue(any(), "KDS_TICKET_MARK", any(), any(), any()) }
    }

    @Test
    fun `un pago declarado como transferencia no abre el cajon`() = runTest {
        conImpresoraDeTickets()
        reciboDelCobro { viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER)) }
        coVerify(exactly = 0) { printerService.openCashDrawer(any()) }
    }

    @Test
    fun `un importe tecleado declarado como transferencia no abre el cajon`() = runTest {
        conImpresoraDeTickets()
        // Los OCHO argumentos: el stub de setup() sólo atrapa manualMethod = null.
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "fast-transfer", receiptAccessKey = null))
        viewModel.startPaymentFlow(cartConImporteTecleado())
        viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 0) { printerService.openCashDrawer(any()) }
    }

    @Test
    fun `con el cajon automatico apagado el efectivo no lo abre`() = runTest {
        conImpresoraDeTickets(autoOpenCashDrawer = false)
        viewModel.startPaymentFlow(cartConImporteTecleado())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()
        coVerify(exactly = 0) { printerService.openCashDrawer(any()) }
    }

    /** Un cajón que falla nunca tumba un cobro que ya ocurrió. */
    @Test
    fun `si el cajon falla el cobro sigue siendo exitoso`() = runTest {
        conImpresoraDeTickets()
        coEvery { printerService.openCashDrawer(any()) } throws RuntimeException("impresora sin respuesta")

        viewModel.startPaymentFlow(cartConImporteTecleado())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    /**
     * Ronda de arreglo 1 (revisión de Task 10): un cobro con TARJETA heredaba el método
     * manual/catálogo de la venta ANTERIOR porque `startPaymentFlow` nunca limpiaba
     * `manualMethod`/`selectedTender` — el ViewModel sobrevive a más de una venta (split, o
     * dos ventas seguidas del mismo turno). Cobra la venta 1 con un tipo del catálogo y,
     * SIN volver a pasar por `confirmCashCustom`/`confirmManualChoice`, cobra la venta 2 con
     * tarjeta: el ticket debe decir «Tarjeta» y conservar la marca y los últimos 4 que la
     * terminal sí entregó — las dos mitades importan, la segunda es la consecuencia nueva
     * que esta tarea introdujo al leer `lastCardBrand`/`lastCardLastFour` sólo cuando
     * `manualMethodLabel == null`.
     */
    @Test
    fun `P1 tarjeta despues de un metodo del catalogo NO hereda el metodo de la venta anterior`() = runTest {
        // Venta 1: un tipo del catálogo, sin llegar a ella con `advanceUntilIdle` del helper
        // (no importa su recibo, sólo que `manualMethod`/`selectedTender` quedaron puestos).
        val uber = TenderTypeOption(
            id = "t-uber", revision = 1, name = "Uber Eats", isSystem = false,
            baseMethod = "OTHER", captureTip = false, posSection = "PRIMARY", displayOrder = 1,
        )
        reciboDelCobro { viewModel.confirmManualChoice(ManualPaymentChoice.Tender(uber)) }

        // Venta 2, MISMO ViewModel: tarjeta directa, sin tocar `confirmCash*`/`confirmManualChoice`.
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-tarjeta")))
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-tarjeta", cardBrand = "VISA", cardLastFour = "4242")
        val impreso = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val recibo = impreso.captured
        assertEquals("Tarjeta", recibo.paymentMethod)
        assertEquals("VISA", recibo.cardBrand)
        assertEquals("4242", recibo.cardLastFour)
        assertNull(recibo.cashTendered)
    }

    /**
     * Arreglo final (I1, revisión de conjunto de la Fase 3): «Atendió: X» = el vendedor
     * elegido en «Vendiendo» cuando lo hay, con respaldo a quien inició sesión — decisión de
     * producto ya tomada. Antes `buildReceiptSnapshot` no ponía `cashierName` en absoluto, así
     * que el bloque `staff` de la receta salía vacío en Android para toda venta de mostrador,
     * aunque el iPad SÍ lo imprimiera para la misma venta.
     */
    @Test
    fun `P1 el ticket imprime a quien atendio - el vendedor elegido en Vendiendo`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-atendio")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-atendio", receiptAccessKey = null))
        val impreso = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        val carritoConVendedor = CartState(
            items = listOf(CartItem(id = "line-1", type = CartItemType.ProductItem("prod-1"), name = "Café", unitPrice = 1000)),
            selectedStaffId = "staff-ana",
            selectedStaffName = "Ana",
        )
        viewModel.startPaymentFlow(carritoConVendedor)
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertEquals("Ana", impreso.captured.cashierName)
    }

    /** D4 (mesas40): un carrito sin vendedor (`selectedStaffId` vacío) no imprime el literal «Staff»: atendió la sesión. */
    @Test
    fun `D4 sin vendedor elegido el ticket dice la sesion, nunca Staff`() = runTest {
        every { secureStorage.userFirstName } returns "Luis"
        every { secureStorage.userLastName } returns "Cajero"
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-sesion")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-sesion", receiptAccessKey = null))
        val impreso = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        // Así llega un carrito armado a mano (el de «Pagar» en la mesa): sin vendedor, con el nombre por defecto.
        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertEquals("Luis Cajero", impreso.captured.cashierName)
    }

    /** D4: el tipo de orden del ticket sale del cumplimiento del carrito, con las mismas etiquetas que la cuenta. */
    @Test
    fun `D4 una venta de mostrador para llevar imprime Para llevar`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-llevar")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-llevar", receiptAccessKey = null))
        val impreso = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        viewModel.startPaymentFlow(cartConUnProducto().copy(orderType = "TAKEOUT"))
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertEquals("Para llevar", impreso.captured.orderType)
    }

    @Test
    fun `P1 imprimir otra vez desde la pantalla de exito conserva la fecha de la venta`() = runTest {
        val primero = reciboDelCobro { viewModel.confirmCashCustom(1000) }
        val otraVez = slot<ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(otraVez)) } returns PrinterService.PrintOutcome.Printed(1)
        Thread.sleep(5) // un `Date()` nuevo ya sería distinto
        viewModel.reprintReceipt()
        advanceUntilIdle()
        assertEquals(primero.date, otraVez.captured.date)
    }

    /**
     * Arranca el cobro en efectivo de [cartConUnProducto] — a propósito SIN `advanceUntilIdle()`,
     * para que quien llama decida si deja avanzar el reloj virtual (y con él, el reintento de
     * la comanda) o si comprueba el estado justo como quedó al volver de este método.
     */
    private fun completarCobroEnEfectivo() {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-task4")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-task4", receiptAccessKey = null))

        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(1000)
    }

    /**
     * La impresora de "Cocina" TRUENA siempre — cada intento (el primero y los cinco
     * reintentos) devuelve la MISMA causa que reportaría el server real, así que
     * [com.avoqado.pos.printing.data.ReintentoDeComanda] agota los 6 intentos de
     * [com.avoqado.pos.printing.data.PoliticaDeReintento] y se rinde con esa causa.
     */
    private fun laImpresoraFallaSiempre() {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(
                attempted = plans.size,
                printed = 0,
                skippedNoPrinter = 0,
                lastError = "failed to connect to /192.168.1.141 (port 9100)",
                failedStations = listOf("Cocina"),
                failedPlans = plans,
            )
        }
    }

    @Test
    fun `el aviso lleva la causa REAL del servidor, no un texto generico`() = runTest {
        laImpresoraFallaSiempre()

        completarCobroEnEfectivo()
        advanceUntilIdle()

        val aviso = avisoEnPantalla() as EstadoDeComanda.NoSalio
        assertEquals(listOf("Cocina"), aviso.estaciones)
        assertEquals("failed to connect to /192.168.1.141 (port 9100)", aviso.causa)
    }

    /**
     * 🔴 El corazón de la Tarea 4: con `ReintentoDeComanda` una comanda que no sale puede tardar
     * hasta ~1 minuto en rendirse. Si esa espera viviera en la coroutine del cobro, el cajero
     * vería la caja congelada con el cliente enfrente. Por eso esta prueba NO llama a
     * `advanceUntilIdle()`: verifica el estado tal como queda al volver de
     * `confirmCashCustom(...)`, con el reintento genuinamente SUSPENDIDO a media espera (bajo
     * `UnconfinedTestDispatcher`, el primer `delay()` real del reintento es lo único que puede
     * devolver el control aquí sin que la prueba lo pida).
     */
    @Test
    fun `el cobro NUNCA se frena porque la comanda este reintentando`() = runTest {
        laImpresoraFallaSiempre()

        completarCobroEnEfectivo()

        // El cobro ya es Success...
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        // ...y la prueba de que no fue casualidad: la comanda sigue insistiendo en este
        // instante exacto, no ha terminado. Si `dispatch` se hubiera esperado desde el camino
        // del cobro, `state` seguiría en Loading/Processing y esto ni se alcanzaría a leer.
        assertTrue(avisoEnPantalla() is EstadoDeComanda.Insistiendo)
    }

    /** hz:ffa5d034:D2: antes el reintento vivía en la pantalla del cobro: salir de ella lo cancelaba y la comanda se perdía. */
    @Test
    fun `salir del cobro mientras insiste no pierde la comanda`() = runTest {
        laImpresoraFallaSiempre()
        completarCobroEnEfectivo()
        assertTrue(avisoEnPantalla() is EstadoDeComanda.Insistiendo)

        viewModel.viewModelScope.cancel()
        advanceUntilIdle()

        val hoja = storeDePendientes.pendiente.value?.trabajo
        assertEquals(listOf("st_cocina"), hoja?.planes?.map { it.stationId })
        assertTrue("la cocina tiene que leer que va tarde: ${hoja?.encabezado}", hoja?.encabezado.orEmpty().single().contains("ATRASADA · se pidió a las "))
    }

    /** hz:ffa5d034:D2: la impresora de recibos no contesta y la app se cierra: la comanda ya estaba en el disco. */
    @Test
    fun `la comanda queda en disco antes de que salga el recibo`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery { printerService.autoPrintReceipt(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }

        completarCobroEnEfectivo()
        testScheduler.runCurrent()

        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        val alReabrir = ComandasPendientesStore(almacenDePendientes).also { it.cargar("venue-1") }
        assertEquals(listOf("st_cocina"), alReabrir.pendiente.value?.trabajo?.planes?.map { it.stationId })
    }

    @Test
    fun `una comanda que salio no deja aviso`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } returns ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        completarCobroEnEfectivo()
        advanceUntilIdle()

        assertNull(avisoEnPantalla())
    }

    /**
     * P1: el despacho de la comanda corre en un `viewModelScope.launch` suelto. Si `dispatch` lanzaba
     * (una lectura de disco, el bind de la impresora, el propio aviso), la excepción no tenía quién la
     * atrapara y tumbaba la caja justo después de cobrar. `runTest` falla con cualquier excepción no
     * atrapada de una coroutine (medido: sin el arreglo esta prueba truena con «disco lleno»).
     */
    @Test
    fun `P1 si el despacho de la comanda lanza, la caja no se cae y el cajero ve No salio la comanda`() = runTest {
        every { printConfigRepository.getCurrentConfig() } throws IllegalStateException("disco lleno")

        completarCobroEnEfectivo()
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        val aviso = avisoEnPantalla() as EstadoDeComanda.NoSalio
        assertEquals("disco lleno", aviso.causa)
    }

    // MARK: - Ronda de arreglo 1: dos ventas en vuelo a la vez (el reintento estiró la ventana)

    /**
     * P1 nuevo del revisor: con el reintento la ventana en la que DOS ventas pueden estar
     * reintentando a la vez subió de segundos a ~50s. Simula el caso real: la venta A falla y
     * queda esperando su reintento; ANTES de que resuelva, el cajero ya cobró la venta B (que
     * también falla y queda esperando). Cuando el reintento de A —programado ANTES— por fin
     * resuelve y sale bien, ese `Salio` NO debe borrar el aviso de B, que sigue sin resolver.
     */
    @Test
    fun `un Salio tardio de una venta no limpia el aviso de OTRA venta que sigue reintentando`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig

        var intentoA = 0
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, "AAAA", any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            intentoA++
            if (intentoA == 1) {
                ComandaPrinter.Result(
                    attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                    lastError = "timeout A", failedStations = listOf("Cocina"), failedPlans = plans,
                )
            } else {
                ComandaPrinter.Result(attempted = plans.size, printed = plans.size, skippedNoPrinter = 0, lastError = null)
            }
        }
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, "BBBB", any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "timeout B", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        // Venta A: falla en el primer intento y queda esperando su reintento (a los 2s virtuales).
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-AAAA")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-A", receiptAccessKey = null))
        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(1000)
        val avisoTrasA = avisoEnPantalla() as EstadoDeComanda.Insistiendo
        assertEquals("AAAA", avisoTrasA.orderNumber)

        // Antes de que A reintente, el cajero ya cobró la venta B. Avanza el reloj un poco para
        // que las dos esperas de 2s NO caigan en el mismo instante virtual.
        advanceTimeBy(500)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-BBBB")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-B", receiptAccessKey = null))
        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(1000)
        val avisoTrasB = avisoEnPantalla() as EstadoDeComanda.Insistiendo
        assertEquals("BBBB", avisoTrasB.orderNumber)

        // Avanza hasta DESPUÉS de que el reintento de A (programado antes, a los 2000ms) resuelve
        // — y sale bien. `advanceTimeBy` no ejecuta lo agendado EXACTO en el nuevo límite (hace
        // falta pasarse un poco o llamar `runCurrent()`), así que se avanza con margen — sin
        // llegar a los 2500ms en que despierta el propio reintento de B.
        advanceTimeBy(1600)

        val avisoFinal = avisoEnPantalla()
        assertTrue(
            "un Salio de A no debe limpiar el aviso de B, que sigue reintentando: $avisoFinal",
            avisoFinal is EstadoDeComanda.Insistiendo && avisoFinal.orderNumber == "BBBB",
        )
    }

    // MARK: - Ronda de arreglo 1: doble toque en "Volver a imprimir" no duplica el ticket

    /**
     * P2 del revisor: un doble tap sobre "Volver a imprimir" mientras el primero sigue en vuelo
     * podía disparar DOS ciclos de reintento en paralelo — y ambos imprimirían la misma comanda.
     */
    @Test
    fun `un segundo toque de Volver a imprimir mientras el primero sigue en vuelo no dispara otro ciclo`() = runTest {
        var llamadas = 0
        val puertaDelManual = CompletableDeferred<Unit>()
        var enManual = false
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            llamadas++
            // 🔴 La puerta es lo que hace que esta prueba SIGA guardando algo. El reintento
            // manual hace UN intento, así que sin un punto de suspensión terminaría antes del
            // segundo toque y el guard nunca se ejercitaría — la prueba pasaría por el motivo
            // equivocado.
            if (enManual) puertaDelManual.await()
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "sigue caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        completarCobroEnEfectivo()
        advanceUntilIdle() // agota los 6 intentos automáticos y se rinde con NoSalio
        val llamadasTrasElAutomatico = llamadas
        assertTrue(avisoEnPantalla() is EstadoDeComanda.NoSalio)

        enManual = true
        viewModel.avisosDeComanda.volverAImprimir() // entra y se queda esperando en la puerta
        viewModel.avisosDeComanda.volverAImprimir() // NO-OP: el primero sigue en vuelo
        assertEquals("el segundo toque disparó otro ciclo", llamadasTrasElAutomatico + 1, llamadas)

        puertaDelManual.complete(Unit)
        advanceUntilIdle()
        assertEquals("tras soltar la puerta se coló un ciclo de más", llamadasTrasElAutomatico + 1, llamadas)
    }

    @Test
    fun `reintentandoComandaManualmente refleja si el reintento manual sigue en vuelo`() = runTest {
        val puertaDelManual = CompletableDeferred<Unit>()
        var enManual = false
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            if (enManual) puertaDelManual.await()
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "sigue caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        completarCobroEnEfectivo()
        advanceUntilIdle()
        assertFalse(viewModel.avisosDeComanda.reintentando.value)

        enManual = true
        viewModel.avisosDeComanda.volverAImprimir()
        assertTrue("no marcó 'en vuelo' con el reintento suspendido", viewModel.avisosDeComanda.reintentando.value)

        puertaDelManual.complete(Unit)
        advanceUntilIdle()
        assertFalse("quedó marcado 'en vuelo' tras terminar", viewModel.avisosDeComanda.reintentando.value)
    }

    /**
     * P1 #2/#3 de la auditoría de Codex (2026-09-07). El botón «Volver a imprimir» leía
     * `cartState` y reconstruía la comanda desde el carrito que el cajero tuviera ENFRENTE.
     *
     * 🔴 Esta prueba lo caza por donde duele: se BORRA el aviso y se deja el carrito intacto.
     * Con el defecto, el botón seguía teniendo "algo que imprimir" y mandaba la comanda otra
     * vez — la de una venta que nadie reclamó. Con el arreglo, sin aviso no hay trabajo
     * pendiente, y sin trabajo pendiente no se manda NADA.
     */
    @Test
    fun `P1 sin aviso de fallo, Volver a imprimir NO manda nada aunque el carrito siga cargado`() = runTest {
        var llamadas = 0
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            llamadas++
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        completarCobroEnEfectivo()
        advanceUntilIdle()
        assertTrue(avisoEnPantalla() is EstadoDeComanda.NoSalio)

        yaLaCante()
        val antes = llamadas
        viewModel.avisosDeComanda.volverAImprimir()
        advanceUntilIdle()

        assertEquals("reimprimió leyendo el carrito en vez del aviso", antes, llamadas)
    }

    /**
     * P1 #3. Lo que se reenvía sale del AVISO —su folio y sus planes— y de ningún otro lado.
     * Si esto se rompiera, el botón del aviso de la venta A imprimiría la venta que el cajero
     * tenga abierta, con el folio de ESA venta, y A se quedaría igual de pendiente.
     */
    @Test
    fun `P1 Volver a imprimir manda el folio y los planes del AVISO`() = runTest {
        val foliosMandados = mutableListOf<String>()
        val planesMandados = mutableListOf<List<TicketPlan>>()
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            foliosMandados += thirdArg<String>()
            planesMandados += plans
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        completarCobroEnEfectivo()
        advanceUntilIdle()
        val aviso = avisoEnPantalla() as EstadoDeComanda.NoSalio

        // 🔴 Lo que hace que esta prueba GUARDE algo: el cajero empieza otra venta, con OTRO
        // producto. A partir de aquí el carrito vigente y el trabajo congelado son DISTINTOS —
        // antes eran idénticos, así que una regresión que volviera a leer `cartState` habría
        // pasado igual de verde (P2 #15 de la 2ª auditoría de Codex, 2026-09-07).
        viewModel.startPaymentFlow(cartConOtroProducto())
        assertEquals("el aviso de la venta anterior se perdió", aviso, avisoEnPantalla())
        foliosMandados.clear()
        planesMandados.clear()

        viewModel.avisosDeComanda.volverAImprimir()
        advanceUntilIdle()

        assertEquals("no se mandó ni un lote", 1, planesMandados.size)
        assertEquals("el folio salió del carrito vigente, no del aviso", listOf(aviso.orderNumber), foliosMandados)
        assertEquals("los planes salieron del carrito vigente", aviso.trabajo?.planes, planesMandados.single())
        // Y la prueba definitiva de que NO vino del carrito de B:
        assertTrue(
            "se imprimió el producto de la venta NUEVA",
            planesMandados.single().flatMap { it.lines }.none { it.productName == "Concha" },
        )
    }

    /**
     * P1 #6 de la auditoría de Codex (2026-09-07). El reintento tarda hasta ~1 minuto y el
     * cajero cierra el cobro en cuanto entrega el cambio, así que el caso NORMAL es que el
     * fallo llegue después. Empezar la venta siguiente BORRABA el aviso: la comanda que no
     * salió quedaba fuera del alcance de nadie, para siempre.
     *
     * Un `NoSalio` sin resolver sobrevive; se va con «Ya la canté», que es una persona
     * decidiendo — no un efecto secundario de cobrar otra cosa.
     */
    @Test
    fun `P1 empezar otra venta NO borra una comanda que no salio`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }

        completarCobroEnEfectivo()
        advanceUntilIdle()
        val aviso = avisoEnPantalla() as EstadoDeComanda.NoSalio

        // El cajero empieza la venta siguiente.
        viewModel.startPaymentFlow(cartConUnProducto())

        assertEquals(
            "la comanda que no salió se volvió inalcanzable al empezar otra venta",
            aviso,
            avisoEnPantalla(),
        )

        // Y sí se va cuando una PERSONA lo decide.
        yaLaCante()
        assertNull(avisoEnPantalla())
    }

    /**
     * P2 #16 de la 2ª auditoría de Codex: las pruebas del almacén se guardaban a sí mismas, así
     * que nadie comprobaba CUÁNDO se persiste. Esto lo fija donde vive la decisión.
     */
    @Test
    fun `P1 una comanda que no salio queda guardada en el aparato, sin que nadie la guarde a mano`() = runTest {
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery {
            comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val plans = firstArg<List<TicketPlan>>()
            ComandaPrinter.Result(
                attempted = plans.size, printed = 0, skippedNoPrinter = 0,
                lastError = "caída", failedStations = listOf("Cocina"), failedPlans = plans,
            )
        }
        assertNull("el almacén no arrancó vacío", almacenDePendientes.leer())

        completarCobroEnEfectivo()
        advanceUntilIdle()

        assertNotNull(
            "el fallo no se persistió: si la app muere aquí, la comanda desaparece",
            almacenDePendientes.leer(),
        )
    }

    @Test
    fun `buildCompletion for split by product returns remaining balance and paid item ids`() {
        val paidItem = CartItem(
            id = "paid-1",
            type = CartItemType.ProductItem("prod-1"),
            name = "Cafe",
            unitPrice = 600,
        )
        val remainingItem = CartItem(
            id = "remain-1",
            type = CartItemType.CustomAmount,
            name = "Saldo",
            unitPrice = 400,
        )
        val cart = CartState(items = listOf(paidItem, remainingItem))

        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("paid-1"))
        viewModel.startPaymentFlow(cart)

        val completion = viewModel.buildCompletion()

        assertEquals("BYPRODUCT", completion.splitType)
        assertEquals(setOf("paid-1"), completion.paidItemIds)
        assertEquals(400, completion.remainingBalanceCents)
    }

    @Test
    fun `successful payment exposes completion once before receipt screen is dismissed`() = runTest {
        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "paid-line-1",
                    type = CartItemType.CustomAmount,
                    name = "Venta",
                    unitPrice = 500,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashCustom(500)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertNotNull(
            "El checkout debe consumir el carrito al confirmarse el pago, no al salir del recibo",
            viewModel.consumeCompletion(),
        )
        assertNull("La misma venta no debe consumirse dos veces", viewModel.consumeCompletion())
    }

    @Test
    fun `send receipt email uses receiptAccessKey fallback when paymentId is null`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(
            transactionId = "tx-1",
            paymentId = null,
            receiptAccessKey = "rak-123",
        )
        coEvery {
            orderRepository.sendReceiptEmail(
                paymentId = any(),
                email = any(),
                receiptAccessKey = any(),
            )
        } returns Result.success(Unit)

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "custom-1",
                    type = CartItemType.CustomAmount,
                    name = "Pago rapido",
                    unitPrice = 1000,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.sendReceiptEmail("cliente@correo.com")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.sendReceiptEmail(
                paymentId = null,
                email = "cliente@correo.com",
                receiptAccessKey = "rak-123",
            )
        }
        assertEquals("Ticket enviado por correo", viewModel.emailResult.value)
    }

    @Test
    fun `send receipt whatsapp sends both paymentId and receiptAccessKey when available`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(
            transactionId = "tx-2",
            paymentId = "pay-2",
            receiptAccessKey = "rak-456",
        )
        coEvery {
            orderRepository.sendReceiptWhatsApp(
                paymentId = any(),
                phone = any(),
                receiptAccessKey = any(),
            )
        } returns Result.success(Unit)

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "custom-2",
                    type = CartItemType.CustomAmount,
                    name = "Pago rapido",
                    unitPrice = 1500,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        viewModel.sendReceiptWhatsApp("+525511112222")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.sendReceiptWhatsApp(
                paymentId = "pay-2",
                phone = "+525511112222",
                receiptAccessKey = "rak-456",
            )
        }
        assertEquals("Ticket enviado por WhatsApp", viewModel.whatsAppResult.value)
    }

    @Test
    fun `tip percentage base excludes tax when includeTaxInTipBase is disabled`() {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(
            showReviewScreen = false,
            showTipScreen = true,
            includeTaxInTipBase = false,
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Producto",
                    unitPrice = 1000,
                ),
            ),
            orderTaxPercent = 16,
        )

        viewModel.startPaymentFlow(cart)

        assertEquals(1000, viewModel.currentTipPercentageBaseCents())
    }

    /**
     * P1 · La base de la propina no lleva el impuesto cobrado APARTE (`orderTaxPercent`). Con el precio con IVA incluido
     * la base es el total, como en el mercado mexicano (founder, 18-oct-2026; antes, 18-sep, se había dicho «sin IVA»).
     *
     * El ajuste `includeTaxInTipBase` se retiro: era una convencion fiscal de EE.UU. (alla el
     * impuesto se suma aparte y el cliente lo ve), no de Mexico, donde el precio en pantalla ya
     * lo incluye. Fudo, el POS nativo de LatAm, ni siquiera ofrece esa opcion. Ademas se guardaba
     * solo en la memoria del aparato: dos cajas del mismo negocio podian sugerir propinas
     * distintas y el dashboard no lo veia.
     *
     * Esta prueba es el candado: aunque llegue un ajuste viejo en `true` —de un cache en disco de
     * una version anterior, o del servidor algun dia— la base no suma el impuesto aparte.
     */
    @Test
    fun `P1 la base de propina excluye el IVA aunque venga el ajuste viejo encendido`() {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(
            showReviewScreen = false,
            showTipScreen = true,
            includeTaxInTipBase = true,
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Producto",
                    unitPrice = 1000,
                ),
            ),
            orderTaxPercent = 16,
        )

        viewModel.startPaymentFlow(cart)

        assertEquals(1000, viewModel.currentTipPercentageBaseCents())
    }

    /**
     * P1 · El «10 %» del cliente es el mismo que el del cajero: una sola base (`currentTipPercentageBaseCents`) y una
     * sola fórmula. Antes la pantalla del cliente calculaba `amountCents * percent / 100` con su propia base, y con
     * impuesto cobrado aparte el mismo toque cobraba distinto. Ahora el ViewModel manda los montos ya calculados y la
     * pantalla no hace aritmética.
     */
    @Test
    fun `P1 el 10 por ciento del cliente es el del cajero con IVA en el carrito`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = true, tipSuggestions = listOf(10, 15))
        val cart = CartState(
            items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Producto", unitPrice = 8621)),
            orderTaxPercent = 16,
        )
        viewModel.startPaymentFlow(cart)

        val tip = customerDisplay.content.value as CustomerContent.Tip
        val base = viewModel.currentTipPercentageBaseCents()
        assertNotEquals("el carrito debe llevar IVA", tip.amountCents, base)
        assertEquals(listOf(10, 15), tip.options.map { it.percent })
        assertEquals(tipCentsForPercent(base, 10), tip.options[0].tipCents)
        assertEquals(tipCentsForPercent(base, 15), tip.options[1].tipCents)

        // El toque del cliente llega a submitTip (CustomerDisplayState.onTipPicked → submitTip) con el monto del ViewModel.
        viewModel.submitTip(tip.options[0].tipCents)
        val next = viewModel.state.value as PaymentFlowState.SelectingPaymentMethod
        assertEquals(tip.amountCents + tipCentsForPercent(base, 10), next.amount)
    }

    /**
     * hz:a5bfa5e4:D7 (un café, 14-dic): al abrir una cuenta en «Cuentas abiertas», «Regresar saldo» crea su propio cobro
     * (`hiltViewModel(key = "regreso-<orden>")`). Ese cobro nuevo se quedaba con los toques de la pantalla del cliente y,
     * como nunca pide propina, el toque del cliente no hacía nada hasta reiniciar la app. Los toques son del cobro a la vista.
     */
    @Test
    fun `P1 la propina del cliente llega al cobro aunque otra pantalla haya creado su propio cobro`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = true, tipSuggestions = listOf(10, 15))
        val pantalla = customerDisplay
        viewModel.alAparecer() // la pantalla de cobro de la caja está a la vista
        nuevoViewModel(pantalla = pantalla) // el cobro de «Regresar saldo», creado DESPUÉS del de la caja, nunca a la vista
        val cart = CartState(items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 10_000)))
        viewModel.startPaymentFlow(cart)

        val tip = pantalla.content.value as CustomerContent.Tip
        pantalla.onTipPicked!!.invoke(tip.options[0].tipCents)

        val next = viewModel.state.value as? PaymentFlowState.SelectingPaymentMethod
        assertEquals("el toque del cliente pone la propina en ESTE cobro", 10_000 + tip.options[0].tipCents, next?.amount)
    }

    /** hz:a5bfa5e4:D7 (Codex r4): unos centavos calculados para OTRA venta (otro cobro repintó tarde la pantalla) no se cobran aquí. */
    @Test
    fun `P1 la propina del cliente con centavos de otra venta no se aplica a este cobro`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = true, tipSuggestions = listOf(10, 15))
        // Sin pantalla de cobro, como «Consultar saldo» (Codex r6): empezar el cobro ya toma los toques del cliente.
        viewModel.startPaymentFlow(CartState(items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 10_000))))

        customerDisplay.onTipPicked!!.invoke(1_850) // el 15 % de una venta de $123.33: no es opción de ésta ($10.00 / $15.00)
        assertTrue("una propina ajena no avanza el cobro", viewModel.state.value is PaymentFlowState.CollectingTip)

        customerDisplay.onTipPicked!!.invoke(0) // «Sin propina» siempre vale
        assertEquals(10_000, (viewModel.state.value as? PaymentFlowState.SelectingPaymentMethod)?.amount)
    }

    // MARK: - hz:7fab3d27:D1 · un cobro cuya pantalla ya se fue no pinta encima del que la cajera tiene a la vista

    private fun ventaDe(cents: Int) =
        CartState(items = listOf(CartItem(id = "l$cents", type = CartItemType.ProductItem("p$cents"), name = "Café", unitPrice = cents)))

    private fun conPropina() = every { tpvSettingsRepository.getCurrentSettings() } returns
        TpvSettings(showReviewScreen = false, showTipScreen = true, tipSuggestions = listOf(10, 15))

    private fun laTerminalAprueba(cobro: PaymentFlowViewModel, pago: String = "pay-1") {
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = pago, requestId = "req-$pago")
        cobro.startPaymentFlow(cardCart(), apertura = "A")
        cobro.selectPaymentMethod(PaymentMethod.CARD)
        cobro.selectTerminalAndPay("t1")
    }

    private fun propinaDe() = (customerDisplay.content.value as? CustomerContent.Tip)?.amountCents

    /** La cajera sale de A (aviso «Ver», otra pestaña) y cobra B: A responde tarde y el cliente sigue viendo lo de B; al volver a A, lo de A. */
    @Test
    fun `P1 un cobro escondido no pinta encima del cobro a la vista y al volver enseña lo suyo`() = runTest {
        conPropina()
        val pantalla = customerDisplay
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        viewModel.alDesaparecer()
        val b = nuevoViewModel(pantalla = pantalla)
        b.alAparecer()
        b.startPaymentFlow(ventaDe(15_000), apertura = "B")

        viewModel.submitTip(0) // A avanza escondido (como una respuesta tardía)
        assertEquals("el cliente sigue con lo de B", 15_000, propinaDe())

        b.alDesaparecer()
        viewModel.alAparecer()
        viewModel.volverALaVista() // la misma apertura: el cobro no vuelve a empezar
        assertEquals("el cliente ve la venta A", 10_000, (pantalla.content.value as? CustomerContent.Total)?.totalCents)
    }

    /** «Cobro con saldo recuperado» se abre encima de «Cobrar»: al cerrarlo, la venta de abajo recupera pantalla y toques. */
    @Test
    fun `P1 al cerrar un cobro abierto encima el de abajo vuelve a pedir su propina y recibe el toque`() = runTest {
        conPropina()
        val pantalla = customerDisplay
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        val b = nuevoViewModel(pantalla = pantalla) // nace con A a la vista: no le quita su pantalla
        assertEquals(10_000, propinaDe())
        b.alAparecer()
        assertEquals("mientras B no pinte, el cliente sigue con A y sus toques", 10_000, propinaDe())
        val propinaDeA = pantalla.content.value
        b.startPaymentFlow(ventaDe(10_000), apertura = "C")
        assertFalse("la propina de otra venta por lo mismo no es la misma (Codex r5 #1)", pantalla.sigueEnPantalla(propinaDeA))
        b.startPaymentFlow(ventaDe(15_000), apertura = "B")
        viewModel.volverALaVista() // un acuse relanza el arranque de A, que sigue debajo: no le gana a B (Codex r2 #4)
        assertEquals(15_000, propinaDe())

        b.alSalirSinCobrar()
        b.quitarBotonesDelCliente()
        b.alDesaparecer()
        val tip = pantalla.content.value as CustomerContent.Tip
        assertEquals(10_000, tip.amountCents)
        pantalla.onTipPicked!!.invoke(tip.options[0].tipCents)
        assertEquals(11_000, (viewModel.state.value as? PaymentFlowState.SelectingPaymentMethod)?.amount)
    }

    /** Codex r2 #3: dos pantallas pueden compartir el mismo cobro y la que se va puede irse DESPUÉS de que apareció la nueva. */
    @Test
    fun `P1 la salida tardia de otra pantalla del mismo cobro no le quita la propina al cliente`() = runTest {
        conPropina()
        viewModel.alAparecer()
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        viewModel.alDesaparecer()
        val otro = nuevoViewModel(pantalla = customerDisplay) // «Regresar saldo» nace y nunca está a la vista
        assertEquals(10_000, propinaDe())
        otro.startPaymentFlow(ventaDe(15_000))
        assertEquals("A sigue a la vista", 10_000, propinaDe())
    }

    /** Codex r2 #2: sin nada de otra venta en la pantalla todo sigue como siempre, también lo que responde tarde. */
    @Test
    fun `P1 sin otro cobro a la vista el cobro escondido sigue pintando como siempre`() = runTest {
        conPropina()
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        viewModel.alDesaparecer()
        assertEquals("salir de la pantalla no quita nada", 10_000, propinaDe())
        viewModel.submitTip(0)
        assertEquals(10_000, (customerDisplay.content.value as? CustomerContent.Total)?.totalCents)
    }

    /** En Mesas, «Pedidos en línea» y cuentas nadie repinta al cerrar con la X: los botones se quedaban vivos. */
    @Test
    fun `P2 al cerrar el cobro con la X el cliente deja de ver sus botones`() = runTest {
        conPropina()
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        viewModel.alSalirSinCobrar()
        viewModel.quitarBotonesDelCliente()
        assertEquals(CustomerContent.Idle, customerDisplay.content.value)
    }

    /** Codex r3 #2: en «Cobrar» la X vuelve al carrito; pasar por la marca estrenaba el diseño nuevo a media venta. */
    @Test
    fun `P1 la X de Cobrar regresa al carrito sin pasar por el reposo`() = runTest {
        conPropina()
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000), apertura = "A")
        val nuevo = com.avoqado.pos.customerdisplay.AppliedDesign(mockk(relaxed = true), logoFile = null)
        customerDisplay.offerDesign(nuevo)
        viewModel.alSalirSinCobrar()
        customerDisplay.showCart(ventaDe(10_000)) // `onCancel` de «Cobrar»
        viewModel.quitarBotonesDelCliente()
        assertTrue(customerDisplay.content.value is CustomerContent.Cart)
        assertNull("el diseño nuevo espera al reposo", customerDisplay.design.value)
    }

    /** B ya se cobró y su cliente sigue viendo su «Gracias»; la terminal de A (su pantalla ya se fue) contesta tarde. */
    @Test
    fun `P1 un cobro escondido no tapa el Gracias de otra venta ni el carrito de la siguiente`() = runTest {
        val b = nuevoViewModel(pantalla = customerDisplay)
        b.alAparecer()
        laTerminalAprueba(b, pago = "pay-2")
        advanceTimeBy(5_000)
        b.alDesaparecer()
        val graciasDeB = customerDisplay.content.value
        laTerminalAprueba(viewModel, pago = "pay-1")
        advanceTimeBy(5_000)
        assertEquals(graciasDeB, customerDisplay.content.value)

        customerDisplay.showCart(ventaDe(7_000)) // la cajera ya captura otra venta
        b.startPaymentFlow(ventaDe(15_000)) // «Consultar saldo»: arranca sin su pantalla
        assertTrue(customerDisplay.content.value is CustomerContent.Cart)
    }

    /** Codex r4 #1: A se aprueba debajo de B: no le cambia el «Gracias» ni el «Enviar» a B; al cerrar B, sale el suyo. */
    @Test
    fun `P1 el cobro de abajo que se aprueba tarde no le cambia el ticket al cliente del de arriba`() = runTest {
        viewModel.alAparecer()
        val b = nuevoViewModel(pantalla = customerDisplay)
        b.alAparecer()
        laTerminalAprueba(b, pago = "pay-2")
        advanceTimeBy(5_000)
        val graciasDeB = customerDisplay.content.value
        assertTrue(graciasDeB is CustomerContent.Done)

        laTerminalAprueba(viewModel, pago = "pay-1")
        advanceTimeBy(5_000)
        assertTrue(customerDisplay.sigueEnPantalla(graciasDeB))
        coEvery { orderRepository.sendReceiptWhatsApp(any(), any(), any()) } returns Result.success(Unit)
        customerDisplay.onWhatsAppSubmit!!.invoke("5512345678")
        advanceTimeBy(1_000)
        coVerify(exactly = 1) { orderRepository.sendReceiptWhatsApp(paymentId = "pay-2", phone = any(), receiptAccessKey = any()) }
        b.alDesaparecer()
        customerDisplay.onWhatsAppSubmit!!.invoke("5500000000")
        advanceTimeBy(1_000)
        coVerify(exactly = 1) { orderRepository.sendReceiptWhatsApp(paymentId = "pay-1", phone = any(), receiptAccessKey = any()) }
    }

    /** Codex r3 #1: B se cobró encima del recibo de A; el cliente sigue viendo el «Gracias» de B y su «Enviar» manda el ticket de B. */
    @Test
    fun `P1 el ticket que pide el cliente es el de la venta que tiene enfrente`() = runTest {
        viewModel.alAparecer()
        laTerminalAprueba(viewModel)
        advanceTimeBy(5_000)
        val b = nuevoViewModel(pantalla = customerDisplay)
        b.alAparecer()
        laTerminalAprueba(b, pago = "pay-2")
        advanceTimeBy(5_000)
        val graciasDeB = customerDisplay.content.value
        b.alDesaparecer() // «Sin ticket»: debajo sigue el recibo de A
        assertEquals(graciasDeB, customerDisplay.content.value)
        // «Agregar cliente» de A contesta después de volver y cambia su resultado (Codex r6 #2; sólo lo hace con el aviso de cliente).
        val estadoDeA = PaymentFlowViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(viewModel)
        @Suppress("UNCHECKED_CAST")
        (estadoDeA as kotlinx.coroutines.flow.MutableStateFlow<PaymentFlowState>).let { it.value = (it.value as PaymentFlowState.Success).copy(customerLinkWarning = "Revisa el cliente") }
        advanceTimeBy(1_000)
        assertEquals(graciasDeB, customerDisplay.content.value)
        coEvery { orderRepository.sendReceiptWhatsApp(any(), any(), any()) } returns Result.success(Unit)
        customerDisplay.onWhatsAppSubmit!!.invoke("5512345678")
        advanceTimeBy(1_000)
        coVerify(exactly = 1) { orderRepository.sendReceiptWhatsApp(paymentId = "pay-2", phone = any(), receiptAccessKey = any()) }
        coVerify(exactly = 0) { orderRepository.sendReceiptWhatsApp(paymentId = "pay-1", phone = any(), receiptAccessKey = any()) }
    }

    /** Codex r2 #5: girar la tablet con el recibo abierto y el «Gracias» ya vencido no revive el «Enviar». */
    @Test
    fun `P1 volver a un cobro terminado no revive un Gracias que el cliente ya vio`() = runTest {
        viewModel.alAparecer()
        laTerminalAprueba(viewModel)
        advanceTimeBy(5_000)
        assertTrue(customerDisplay.content.value is CustomerContent.Done)
        advanceUntilIdle() // pasan los 30 s: vuelve la marca del negocio
        assertEquals(CustomerContent.Idle, customerDisplay.content.value)
        viewModel.alDesaparecer() // la cajera gira la tablet
        viewModel.alAparecer()
        viewModel.volverALaVista()
        assertEquals(CustomerContent.Idle, customerDisplay.content.value)
    }

    /** Un «Gracias» que llegó escondido detrás de otro cobro se enseña al volver. */
    @Test
    fun `P1 el Gracias que llego escondido detras de otro cobro se ve al volver`() = runTest {
        viewModel.alAparecer()
        viewModel.alDesaparecer()
        val b = nuevoViewModel(pantalla = customerDisplay)
        b.alAparecer()
        laTerminalAprueba(viewModel)
        advanceUntilIdle()
        assertFalse("el cliente de B no ve el Gracias de A", customerDisplay.content.value is CustomerContent.Done)
        b.alDesaparecer()
        viewModel.alAparecer()
        viewModel.volverALaVista()
        assertTrue(customerDisplay.content.value is CustomerContent.Done)
    }

    /** Mesas: al volver al plano el cobro se destruye; el «Enviar» del cliente ya no mandaba nada. */
    @Test
    fun `P2 al destruirse el cobro el Gracias conserva el QR sin el formulario que ya no envia`() = runTest {
        val almacen = androidx.lifecycle.ViewModelStore()
        val mesa = nuevoViewModel(pantalla = customerDisplay).also { almacen.put("mesa", it) }
        mesa.alAparecer()
        customerDisplay.show(CustomerContent.Done(totalCents = 11_500, receiptUrl = "https://recibo"), de = mesa)
        mesa.alDesaparecer()
        almacen.clear()
        assertEquals(CustomerContent.Done(totalCents = 11_500, receiptUrl = "https://recibo", conFormulario = false), customerDisplay.content.value)
        assertNull(customerDisplay.onWhatsAppSubmit)

        // A medio cobro no queda pegado «Sigue las instrucciones…»: ya nadie lo quitaría.
        val otra = nuevoViewModel(pantalla = customerDisplay).also { almacen.put("mesa", it) }
        customerDisplay.show(CustomerContent.Charging(totalCents = 5_000, message = "Sigue las instrucciones en la terminal"), de = otra)
        almacen.clear()
        assertEquals(CustomerContent.Idle, customerDisplay.content.value)

        // Con otro cobro ya dueño de los toques, destruir el viejo no le quita nada.
        val vieja = nuevoViewModel(pantalla = customerDisplay).also { almacen.put("mesa", it) }
        vieja.alAparecer(); vieja.startPaymentFlow(ventaDe(8_000)); vieja.alDesaparecer()
        viewModel.alAparecer()
        viewModel.startPaymentFlow(ventaDe(10_000))
        almacen.clear()
        assertNotNull(customerDisplay.onWhatsAppSubmit)
    }

    @Test
    fun `tipCentsForPercent trunca igual que el cajero de hoy`() {
        assertEquals(862, tipCentsForPercent(8621, 10)) // 862.1 → 862
        assertEquals(1293, tipCentsForPercent(8621, 15)) // 1293.15 → 1293
        assertEquals(0, tipCentsForPercent(0, 20))
    }

    @Test
    fun `tipCentsForPercent no se desborda en una venta grande`() {
        // Valores escritos a mano. Antes: 50,000,000 × 90 se desbordaba en Int y daba 2,050,327 ($20,503.27).
        assertEquals(45_000_000, tipCentsForPercent(50_000_000, 90)) // $500,000.00 × 90 % = $450,000.00
        // Primer monto (en centavos) cuyo × 100 ya no cabe en Int: antes daba una propina NEGATIVA.
        assertEquals(21_474_837, tipCentsForPercent(21_474_837, 100))
        assertEquals(21_474_836, tipCentsForPercent(21_474_836, 100)) // el último que sí cabía: sigue igual
    }

    @Test
    fun `tipCentsForPercent cerca del maximo de Int trunca y nunca da negativo`() {
        val max = Int.MAX_VALUE // 2,147,483,647
        assertEquals(1_932_735_282, tipCentsForPercent(max, 90)) // 1,932,735,282.3 → trunca
        assertEquals(1_073_741_823, tipCentsForPercent(max, 50)) // 1,073,741,823.5 → trunca
        assertEquals(max, tipCentsForPercent(max, 100))
        // El editor del cajero deja capturar hasta 999 %: lo que ya no cabe topa en Int.MAX_VALUE, no se envuelve.
        assertEquals(max, tipCentsForPercent(max, 999))
    }

    @Test
    fun `tipCentsForPercent en montos normales da lo mismo que siempre`() {
        assertEquals(1851, tipCentsForPercent(12_345, 15)) // $123.45 × 15 % = $18.5175 → $18.51
        assertEquals(1234, tipCentsForPercent(12_345, 10)) // 1234.5 → 1234
        assertEquals(0, tipCentsForPercent(1, 10)) // 0.1 → 0
        assertEquals(10_000_000, tipCentsForPercent(100_000_000, 10)) // $1,000,000 × 10 %
    }

    @Test
    fun `tip percentage base removes proportional tax for equal parts split when disabled`() {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(
            showReviewScreen = false,
            showTipScreen = true,
            includeTaxInTipBase = false,
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Producto",
                    unitPrice = 1000,
                ),
            ),
            orderTaxPercent = 16,
        )

        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        viewModel.startPaymentFlow(cart)

        assertEquals(500, viewModel.currentTipPercentageBaseCents())
    }

    /**
     * Un cobro con terminal ajena NO entró al cajón. Si se registra como venta en
     * efectivo, al cerrar el turno el cajero aparece con un faltante por ese monto
     * — el descuadre exacto que el método manual vino a evitar. Se vio en hardware:
     * la caja decía "Venta en efectivo +$8.00" tras cobrar con tarjeta externa.
     */
    @Test
    fun `cobro declarado a mano NO entra al arqueo de efectivo`() = runTest {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(showReviewScreen = false, showTipScreen = false)

        // El stub del setup cubre la sobrecarga sin manualMethod (5 args); el cobro
        // manual la llama con 6.
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "manual-1", receiptAccessKey = null))

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.CustomAmount,
                    name = "Venta rápida",
                    unitPrice = 800,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        // `confirmManualMethod` se renombró a `confirmManualChoice` (commit ajeno 09b3ef6):
        // ahora la elección puede ser una de las 3 fijas o un tipo del catálogo. La
        // intención del test no cambia — sigue siendo "tarjeta de terminal ajena".
        viewModel.confirmManualChoice(
            com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(ManualPaymentMethod.CARD_EXTERNAL),
        )
        advanceUntilIdle()

        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
    }

    /** El efectivo real SÍ tiene que seguir entrando al arqueo. */
    @Test
    fun `cobro en efectivo si entra al arqueo`() = runTest {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(showReviewScreen = false, showTipScreen = false)

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.CustomAmount,
                    name = "Venta rápida",
                    unitPrice = 800,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 800)
        advanceUntilIdle()

        // Rediseño r9: con apartado de efectivo puro (el repositorio de cobros de esta prueba lo acepta) la venta entra al arqueo
        // por su salida de `EN_VUELO` (`SalidaDelApartadoRoomTest`), no por el ViewModel.
        coVerify(exactly = 1) { cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), lineasDelTicket = any()) }
        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
    }

    @Test
    fun `una carrera de cobro usa importe y cambio autoritativos del server`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-race")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(
                paymentId = "payment-race",
                receiptAccessKey = null,
                recordedAmountCents = 350,
                recordedTipCents = 50,
                authoritativeChangeCents = 100,
                remainingBalanceCents = 0,
                orderPaymentStatus = "PAID",
            ),
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-race",
                    type = CartItemType.ProductItem("prod-race"),
                    name = "Venta con carrera",
                    unitPrice = 500,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 500)
        advanceUntilIdle()

        val success = viewModel.state.value as PaymentFlowState.Success
        assertEquals(100, success.changeAmount)
        assertEquals(400, success.totalAmount)
        // Rediseño r9: el cajón lo anota la salida de `EN_VUELO` con la MISMA función (`OrderRepository.importeCobradoEnEfectivo`),
        // fijada con su 2xx en `CashDrawerVentaDadaPorCobradaTest`.
        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
    }

    @Test
    fun `un resultado autoritativo desbordado conserva el total local seguro`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-overflow")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(
                paymentId = "payment-overflow",
                receiptAccessKey = null,
                recordedAmountCents = Int.MAX_VALUE,
                recordedTipCents = Int.MAX_VALUE,
                authoritativeChangeCents = 0,
                remainingBalanceCents = 0,
                orderPaymentStatus = "PAID",
            ),
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-overflow",
                    type = CartItemType.ProductItem("prod-overflow"),
                    name = "Venta segura",
                    unitPrice = 500,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 500)
        advanceUntilIdle()

        val success = viewModel.state.value as PaymentFlowState.Success
        assertEquals(500, success.totalAmount)
        assertEquals("la misma función que usa la anotación del cajón", 500, OrderRepository.importeCobradoEnEfectivo(Int.MAX_VALUE, Int.MAX_VALUE, 500))
    }

    /**
     * P1 — EL CAMBIO QUE SE LE DEVUELVE AL CLIENTE NO ES EL `changeCents` DEL SERVER.
     *
     * Son dos cosas distintas que se llamaban igual, y por eso el ticket de Testarudo
     * (10-sep-2026) imprimió «Recibido: $544.50» sobre una venta donde el cliente
     * entregó $550:
     *
     *  - Para el POS, cambio = **recibido − lo que se cobró** (lo que sale del cajón).
     *  - Para el server, `changeCents` = lo que sobró del importe ENVIADO sobre el
     *    saldo de la orden. Como el POS le manda exactamente el saldo, en un cobro
     *    normal SIEMPRE vale 0.
     *
     * Dejar ganar al del server borraba el cambio real de TODAS las ventas en efectivo
     * con productos (el camino de venta rápida nunca lo consultó, por eso ahí sí salía).
     */
    @Test
    fun `P1 el cambio real sobrevive aunque el server responda changeCents cero`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-cambio")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(
                paymentId = "payment-cambio",
                receiptAccessKey = null,
                recordedAmountCents = 54450,
                recordedTipCents = 0,
                // Lo que de verdad contesta el server en un cobro normal.
                authoritativeChangeCents = 0,
                remainingBalanceCents = 0,
                orderPaymentStatus = "PAID",
            ),
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-cambio",
                    type = CartItemType.ProductItem("prod-cambio"),
                    name = "Cuenta Testarudo",
                    unitPrice = 54450,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 55000)
        advanceUntilIdle()

        val success = viewModel.state.value as PaymentFlowState.Success
        assertEquals("el cajero devuelve 550.00 - 544.50", 550, success.changeAmount)
        assertEquals(54450, success.totalAmount)
    }

    /**
     * P1 — EL TICKET IMPRIME EL BILLETE REAL, NO UNA RESTA AL REVÉS.
     *
     * El recibo deducía el recibido como `total + cambio`. Con el cambio en 0 (defecto
     * de arriba) eso imprimía el total como si fuera el billete que entregó el cliente.
     * El dato verdadero ya lo tenía la app guardado desde que el cajero lo tecleó.
     *
     * Se fija además el invariante que hace que el ticket cuadre consigo mismo:
     * **Recibido − Cambio = TOTAL**.
     */
    @Test
    fun `P1 el ticket imprime el efectivo recibido y el cambio reales`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-ticket")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(
                paymentId = "payment-ticket",
                receiptAccessKey = null,
                recordedAmountCents = 54450,
                recordedTipCents = 0,
                authoritativeChangeCents = 0,
                remainingBalanceCents = 0,
                orderPaymentStatus = "PAID",
            ),
        )
        val printedReceipt = slot<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(printedReceipt)) } returns Unit

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-ticket",
                    type = CartItemType.ProductItem("prod-ticket"),
                    name = "Cuenta Testarudo",
                    unitPrice = 54450,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 55000)
        advanceUntilIdle()

        val recibo = printedReceipt.captured
        assertEquals("recibido = el billete que entregó el cliente", 55000, recibo.cashTendered)
        assertEquals(550, recibo.changeAmount)
        assertEquals(
            "el ticket tiene que cuadrar consigo mismo",
            recibo.total,
            recibo.cashTendered!! - recibo.changeAmount!!,
        )
    }

    // MARK: - hz:d97109a2:D2: el efectivo que termina una venta ya empezada

    /** «Saldo pendiente» de $80 que la CAJERA cobra en efectivo con $100; el SERVIDOR registra [registrado]. Devuelve el papel. */
    private suspend fun kotlinx.coroutines.test.TestScope.ticketDelResto(registrado: Int): ReceiptData {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "p2", receiptAccessKey = null, recordedAmountCents = registrado,
            recordedTipCents = 0, remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        val impresos = mutableListOf<ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impresos)) } returns Unit
        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 8000))), resumeOrderId = "o")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        return impresos.single()
    }

    @Test
    fun `D2 si otra caja abono mientras tanto y no hay relectura, el papel dice lo cobrado sin inventar un descuento`() = runTest {
        // Codex r5 #1: otra caja abonó $30; de los $80 sólo se cobraron $50. Antes: «Saldo pendiente $80 · Descuento −$30 · TOTAL $50».
        val recibo = ticketDelResto(registrado = 5000)
        assertNull("no hubo descuento", recibo.discountAmount)
        assertEquals(listOf(5000), recibo.items.map { it.totalPrice })
        assertEquals(5000, recibo.subtotal)
        assertEquals(5000, recibo.total)
        assertEquals("el cambio de verdad", 5000, recibo.changeAmount)
    }

    @Test
    fun `D2 el resto en efectivo imprime el ticket de toda la venta con la relectura lenta`() = runTest {
        // Codex r1 #7 a r4: el camino común (efectivo desde «Cobrar»), no sólo el saldo de tarjeta de regalo. D1: el abono con su nombre.
        val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true)
        coEvery { mesas.cuentaEnSegundoPlano(any(), "o") } coAnswers {
            kotlinx.coroutines.delay(3_000) // red lenta
            com.avoqado.pos.tables.data.OrderDetail("o", orderNumber = "ORD-7", paymentStatus = "PAID", esDeMesa = false, subtotal = 100.0, total = 100.0,
                preBillBalance = com.avoqado.pos.tables.data.PreBillBalance(10000, 10000, 0, 0),
                payments = listOf(
                    com.avoqado.pos.tables.data.OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "OTHER", tenderLabel = "Vales"),
                    com.avoqado.pos.tables.data.OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH")),
                items = listOf(com.avoqado.pos.tables.data.OrderDetailItem(id = "i1", productId = "c", productName = "Café", quantity = 1,
                    unitPrice = 100.0, total = 100.0)))
        }
        viewModel = nuevoViewModel(mesas = mesas)
        val recibo = ticketDelResto(registrado = 8000)
        assertEquals(listOf("Café"), recibo.items.map { it.name })
        assertEquals(listOf("Vales" to 2000, "Efectivo" to 8000), recibo.pagos?.map { it.etiqueta to it.montoCents })
        assertEquals(listOf(null, 10000), recibo.pagos?.map { it.recibidoCents })
        assertEquals(listOf(null, 2000), recibo.pagos?.map { it.cambioCents })
        assertEquals(10000, recibo.total)
    }

    @Test
    fun `D2 el resto completo en efectivo sale igual que siempre si no hay relectura`() = runTest {
        val recibo = ticketDelResto(registrado = 8000)
        assertNull(recibo.discountAmount)
        assertEquals(listOf("Saldo pendiente" to 8000), recibo.items.map { it.name to it.totalPrice })
        assertEquals(8000, recibo.total)
        assertEquals(2000, recibo.changeAmount)
    }

    // MARK: - A5 (pedidos en línea 1c): cobrar un pedido sin mesa

    /** El carrito que siembra la bandeja: un solo renglón de importe por el saldo del pedido (molde: `TableOrderScreen`). */
    private fun carritoDelPedidoWeb(cents: Int) = CartState(
        items = listOf(CartItem(id = "saldo-web", type = CartItemType.CustomAmount, name = "Pedido #W1", unitPrice = cents)),
        orderType = "PICKUP",
    )

    @Test fun `cached web balance cannot start a card charge`() = runTest {
        sesionDeMesa.start(mesaCobrando())
        viewModel.startPaymentFlow(carritoDelPedidoWeb(20000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA_SIN_SALDO_ACTUALIZADO, mesa = viewModel.mesaPorCobrar())
        advanceUntilIdle()
        val before = viewModel.state.value
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals(before, viewModel.state.value)
    }

    /**
     * R100: un cobro de la bandeja «Pedidos en línea» manda su saldo y si es folio en el contexto durable de la tarjeta. Con eso,
     * `TerminalPaymentService` deja la marca «aquí ya se cobró» en el MISMO commit en que su positivo sale de la lista (cubre la
     * respuesta directa, el desenlace tardío y la conciliación; lo prueban `FolioCobradoConTarjetaTest` y la escena de escritorio).
     */
    @Test
    fun `P1 a tray card charge carries its balance to the durable card context`() = runTest {
        val bandeja = slot<com.avoqado.pos.onlineorders.data.CobroDeLaBandeja>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), capture(bandeja))
        } returns TerminalPaymentResult.Success(paymentId = "pay-folio", requestId = "req-folio")
        coEvery { orderRepository.saldoDeLaOrden(any()) } returns OrderRepository.SaldoDeLaOrden(remainingCents = 0, paymentStatus = "PAID")

        viewModel.startPaymentFlow(carritoDelPedidoWeb(13400), resumeOrderId = "folio-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA,
            cobroDeLaBandeja = com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(13400, esFolio = true))
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals(com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(13400, esFolio = true), bandeja.captured)
        verify(exactly = 1) { terminalPaymentService.adoptarCobro("req-folio") } // hz:83064746:D5: sin copia guardada lo aplica y suelta (r5 #8)
    }

    /**
     * D14 (`hz:ce654971:D14`, 11-nov): antes un cobro con tarjeta que no salía de la bandeja no mandaba contexto y su positivo no dejaba
     * la marca «aquí ya se cobró». Ahora la tarjeta de una cuenta que YA EXISTÍA (no mesa) lleva el contexto «fuera de la bandeja» con lo
     * que esta pantalla creyó que faltaba; una venta nueva sigue sin contexto.
     */
    @Test
    fun `D14 a card charge outside the tray of an existing account sends the outside context, a new sale none`() = runTest {
        val contextos = mutableListOf<com.avoqado.pos.onlineorders.data.CobroDeLaBandeja?>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), captureNullable(contextos))
        } returns TerminalPaymentResult.Success(paymentId = "pay-web", requestId = "req-web")
        coEvery { orderRepository.saldoDeLaOrden(any()) } returns OrderRepository.SaldoDeLaOrden(remainingCents = 0, paymentStatus = "PAID")

        viewModel.startPaymentFlow(carritoDelPedidoWeb(13400), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals(listOf(com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(13400, esFolio = false, fueraDeLaBandeja = true)), contextos)
    }

    /**
     * hz:bdd815fd:D5 (19-nov): «Pedidos → Cobrar» de una cuenta abierta manda lo que faltaba según su pantalla
     * (`preBillBalance.remainingBalanceCents`). Si alguien abona en el panel antes de que el SERVIDOR acepte el envío, el SERVIDOR no
     * cobra (412). El dato se fija al abrir el cobro y el reintento del MISMO cobro lo conserva: releerlo dejaría pasar el abono.
     */
    @Test
    fun `P1 D5 Pedidos Cobrar manda lo que faltaba segun su pantalla y el reintento conserva el primero`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal offline")

        viewModel.startPaymentFlow(carritoDeSaldoPendiente(2500), resumeOrderId = "orden-abierta", saldoLeidoDeLaCuenta = 2500)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.retry()
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 2) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 2500, tipCents = any(), rating = any(), orderId = "orden-abierta",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = any(),
                expectedRemainingCents = 2500,
            )
        }
    }

    @Test
    fun `D5 una cuenta que ya existe sin lectura de su pantalla (partes 2 a N) NO manda lo que faltaba`() = runTest {
        // Las partes 2..N de una venta partida en tienda arman su saldo en el aparato: no es una lectura del SERVIDOR.
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal offline")

        viewModel.startPaymentFlow(carritoDeSaldoPendiente(2500), resumeOrderId = "orden-partida")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 2500, tipCents = any(), rating = any(), orderId = "orden-partida",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = any(),
                expectedRemainingCents = null,
            )
        }
    }

    @Test
    fun `D5 un cobro nuevo despues de uno de Pedidos ya no arrastra lo que faltaba de la cuenta anterior`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal offline")

        viewModel.startPaymentFlow(carritoDeSaldoPendiente(2500), resumeOrderId = "orden-abierta", saldoLeidoDeLaCuenta = 2500)
        viewModel.startPaymentFlow(carritoDeSaldoPendiente(4000), resumeOrderId = "orden-abierta")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 4000, tipCents = any(), rating = any(), orderId = "orden-abierta",
                processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = any(),
                expectedRemainingCents = null,
            )
        }
    }

    // MARK: - hz:1df30f99:D1 · una parte de la mesa manda lo que faltaba según la mesa

    private fun verificaParteDeLaMesa(veces: Int, importe: Int, faltaba: Int?) = coVerify(exactly = veces) {
        terminalPaymentService.sendPaymentToTerminal(
            terminalId = "t1", amountCents = importe, tipCents = any(), rating = any(), orderId = "orden-de-la-mesa",
            processedByStaffId = any(), customerId = any(), deLaBandeja = any(), expectedBalanceBeforeCents = null,
            expectedRemainingCents = faltaba,
        )
    }

    private fun TestScope.cobrarParteDeLaMesa(
        mesa: com.avoqado.pos.tables.data.TableSession.Active,
        respuesta: TerminalPaymentResult = TerminalPaymentResult.Error("Terminal offline"),
    ) {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns respuesta
        sesionDeMesa.start(mesa)
        viewModel.startPaymentFlow(carritoDeSaldoPendiente(mesa.totalCents), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
    }

    /**
     * Otra caja bajó la cuenta con «Partes iguales» abierto: sin lo que vio la pantalla, el SERVIDOR aceptaba la parte de antes y el
     * cliente pagaba de más. Va la cuenta ENTERA que vio la mesa, no la parte, y «Reintentar» manda la misma.
     */
    @Test
    fun `P1 D1 Partes iguales de una mesa manda la parte como importe y la cuenta entera como lo que faltaba`() = runTest {
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        cobrarParteDeLaMesa(mesaCobrando())
        verificaParteDeLaMesa(veces = 1, importe = 15000, faltaba = 30000)

        viewModel.retry()
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        verificaParteDeLaMesa(veces = 2, importe = 15000, faltaba = 30000)
    }

    @Test
    fun `P1 D1 Otro importe de una mesa tambien manda lo que faltaba`() = runTest {
        viewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 12000)
        cobrarParteDeLaMesa(mesaCobrando())
        verificaParteDeLaMesa(veces = 1, importe = 12000, faltaba = 30000)
    }

    private val cambioDeLaCuenta = "La cuenta M-1 cambió mientras se cobraba: ahora falta \$90.00. No se cobró la tarjeta."

    private fun assertSoloQuedaCancelar() {
        val error = viewModel.state.value as PaymentFlowState.Error
        assertEquals(cambioDeLaCuenta, error.message)
        assertTrue("ese importe ya no se vuelve a mandar", error.sinReintentar)
        viewModel.retry()
        assertEquals("«Reintentar» no hace nada", error, viewModel.state.value)
    }

    /** Si la cuenta volvía a subir, «Reintentar» cobraba la parte que ya se había rechazado. */
    @Test
    fun `D1 si la cuenta de la mesa cambio solo se puede cancelar`() = runTest {
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        cobrarParteDeLaMesa(mesaCobrando(), TerminalPaymentResult.Error(cambioDeLaCuenta, requestId = "req-412", noSeCreo = true, cuentaCambio = true))
        assertSoloQuedaCancelar()
    }

    /** La respuesta del rechazo se perdió y la consulta la trajo: antes volvía al selector de terminales sin decir nada. */
    @Test
    fun `D1 el aviso de que la cuenta cambio sale aunque se pierda la respuesta`() = runTest {
        coEvery { terminalPaymentService.resolveOutcome("req-1", any(), any()) } returns
            TerminalPaymentResult.Error(cambioDeLaCuenta, requestId = "req-1", cuentaCambio = true)
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        cobrarParteDeLaMesa(mesaCobrando(), TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1"))
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)

        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertSoloQuedaCancelar()
    }

    /** La consulta automática trae el [desenlace] y el toque en «Volver a consultar» llega después: la pantalla que ya se ve se queda. */
    private fun TestScope.toqueTardioEnVolverAConsultar(desenlace: TerminalPaymentResult) {
        coEvery { terminalPaymentService.resolveOutcome("req-1", any(), any()) } returns desenlace
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        cobrarParteDeLaMesa(mesaCobrando(), TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-1"))
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        val visto = viewModel.state.value
        assertTrue("montaje: $visto", visto is PaymentFlowState.Success || visto is PaymentFlowState.Error)

        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertEquals(visto, viewModel.state.value)
    }

    /** Volvía a «Seleccionar terminal» con el importe de la parte ya pagada: el cliente podía pagarla otra vez (Codex r3). */
    @Test
    fun `P1 D1 un toque tardio en Volver a consultar no quita el cobro aprobado`() = runTest {
        toqueTardioEnVolverAConsultar(TerminalPaymentResult.Success(paymentId = "pago-1", requestId = "req-1"))
    }

    @Test
    fun `D1 un toque tardio en Volver a consultar no quita el aviso de que la cuenta cambio`() = runTest {
        toqueTardioEnVolverAConsultar(TerminalPaymentResult.Error(cambioDeLaCuenta, requestId = "req-1", cuentaCambio = true))
    }

    private fun carritoDeSaldoPendiente(cents: Int) = CartState(
        items = listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = cents)),
    )

    private fun mesaCobrando() = com.avoqado.pos.tables.data.TableSession.Active(
        tableId = "mesa-5", tableNumber = "5", areaName = null, orderId = "orden-de-la-mesa", orderNumber = "M5",
        version = 1, totalCents = 30000, mode = com.avoqado.pos.tables.data.TableSession.Mode.PAYING,
    )

    private fun cobroRegistrado(amount: Int, tip: Int = 0, retenido: Int?) = Result.success(
        OrderRepository.CashPayResult(
            paymentId = "pay-web", receiptAccessKey = null, recordedAmountCents = amount, recordedTipCents = tip,
            // Lo que de verdad contesta el server: lo que sobró del importe ENVIADO, casi siempre 0 (incidente del 10-sep).
            authoritativeChangeCents = 0, remainingBalanceCents = 0, orderPaymentStatus = "PAID", cashRetainedCents = retenido,
        ),
    )

    /**
     * Contrato con Rappi 2b (21-oct): cambio = recibido − `cashRetainedCents` cuando la respuesta lo trae. Aquí el servidor
     * dice que se quedan $120 en el cajón (p. ej. un PAY_IN de $20 sobre un cobro de $100): con $150 el cambio es $30, no los
     * $50 de la fórmula de hoy (recibido − importe − propina).
     */
    @Test
    fun `change uses cashRetainedCents when present`() = runTest {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 12000)

        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.confirmCashPreset(tenderedCents = 15000)
        advanceUntilIdle()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals("recibido 150.00 − retenido 120.00", 3000, exito.changeAmount)
        // Rappi 2b (Codex plan r1 #3): un solo total para caja, pantalla y ticket: lo que se quedó en el cajón.
        assertEquals("el total es lo retenido: recibido − cambio", 12000, exito.totalAmount)
        assertEquals(15000 - exito.changeAmount, exito.totalAmount)
    }

    /** El ejemplo de S2: se deben $100 y el cliente da $150 ⇒ el servidor retiene $100 y el cambio es $50 (igual que hoy). */
    @Test
    fun `change uses cashRetainedCents on an overpayment`() = runTest {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 10000)

        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.confirmCashPreset(tenderedCents = 15000)
        advanceUntilIdle()

        assertEquals(5000, (viewModel.state.value as PaymentFlowState.Success).changeAmount)
    }

    /** Servidor viejo, sin `cashRetainedCents`: la fórmula de hoy (recibido − importe − propina), nunca `changeCents`. */
    // MARK: - Rappi 2b: pedido de plataforma en efectivo

    private fun cobroDeRappi() = Result.success(
        OrderRepository.CashPayResult(
            paymentId = "pay-rappi", receiptAccessKey = null, recordedAmountCents = 17500, recordedTipCents = 2000,
            authoritativeChangeCents = 0, remainingBalanceCents = 0, orderPaymentStatus = "PAID", cashRetainedCents = 20500,
        ),
    )

    @Test
    fun `P1 a Rappi cash order skips rating and tip even when both are on`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = true, showTipScreen = true)
        viewModel.startPaymentFlow(carritoDelPedidoWeb(20500), resumeOrderId = "rappi-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO)
        advanceUntilIdle()
        assertTrue(
            "la propina ya viene en el pedido: pedir otra sumaría una segunda",
            viewModel.state.value is PaymentFlowState.SelectingPaymentMethod,
        )
    }

    @Test
    fun `P1 a Rappi cash order of 205 paid with 500 keeps 205 in the drawer, screen and ticket`() = runTest {
        every { cashPaymentRepository.processCashPayment(20500, 50000) } returns CashPaymentResult.Success(changeCents = 29500)
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), capturaPrevia = any(), lineasDelTicket = any())
        } returns cobroDeRappi()
        viewModel.startPaymentFlow(carritoDelPedidoWeb(20500), resumeOrderId = "rappi-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO)
        viewModel.confirmCashPreset(tenderedCents = 50000)
        advanceUntilIdle()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals(29500, exito.changeAmount)
        assertEquals("venta 175 + propina 20 + Rappi 10", 20500, exito.totalAmount)
        // Con apartado puro, SalidaDelApartado anota los 20500 (RetenidoEnElApartadoDevelopTest); el VM no los duplica.
        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
        val llaveDelApartado = slot<String>()
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                orderRequest = match { it.total == 20500 && it.tip == 0 },
                staffId = any(), cashTenderedCents = 50000, changeCents = 29500, rating = any(),
                orderId = "rappi-1", orderExternalId = any(), customerId = any(), idempotencyKey = capture(llaveDelApartado),
                manualMethod = null, tenderType = null, amountCents = 20500, tipCents = 0, splitType = "FULLPAYMENT",
                venueId = "venue-1", capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(), lineasDelTicket = any(),
            )
        }
        assertTrue(llaveDelApartado.captured.isNotBlank())
        // Se manda el saldo como importe y SIN propina: el servidor reparte lo recibido. Y como efectivo YA recibido (captura
        // previa): si Rappi canceló con el cobro abierto, el SERVIDOR lo registra y avisa, nunca lo rechaza (Codex código r1 #2).
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("rappi-1", 20500, any(), 0, any(), llaveDelApartado.captured, capturedVenueId = any(), capturaPrevia = true, lineasDelTicket = any())
        }
    }

    @Test
    fun `P1 a Rappi cash order opened with the saved balance goes as a prior capture`() = runTest {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), capturaPrevia = any(), lineasDelTicket = any())
        } returns cobroDeRappi()
        viewModel.startPaymentFlow(carritoDelPedidoWeb(20500), resumeOrderId = "rappi-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO_SALDO_GUARDADO)
        viewModel.confirmCashPreset(tenderedCents = 20500)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("rappi-1", 20500, any(), 0, any(), any(), capturedVenueId = any(), capturaPrevia = true, lineasDelTicket = any())
        }
    }

    @Test
    fun `P1 a web order is never sent as a prior capture`() {
        assertFalse(com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA.esCapturaPrevia)
        assertFalse(com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA_SIN_SALDO_ACTUALIZADO.esCapturaPrevia)
        assertFalse(com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL.esCapturaPrevia)
    }

    @Test
    fun `P1 a Rappi cash order refuses card and other methods`() = runTest {
        viewModel.startPaymentFlow(carritoDelPedidoWeb(20500), resumeOrderId = "rappi-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO)
        advanceUntilIdle()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.confirmManualChoice(
            com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.entries.first()),
        )
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertFalse(com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO.permiteTarjeta)
    }

    @Test
    fun `change keeps today's formula without it`() = runTest {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 9000, tip = 500, retenido = null)

        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.confirmCashPreset(tenderedCents = 15000)
        advanceUntilIdle()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals("recibido 150.00 − (90.00 + 5.00)", 5500, exito.changeAmount)
        assertEquals(9500, exito.totalAmount)
    }

    /**
     * Review Focus 7 (Codex plan r1 #1): una mesa quedó en «cobrando» (se cerró la hoja de un split) y después se cobra un
     * pedido web desde la bandeja. El dinero va al pedido web, en efectivo y con tarjeta; la mesa no se toca.
     */
    @Test
    fun `a PAYING table session does not capture the web order charge`() = runTest {
        sesionDeMesa.start(mesaCobrando())
        val cobradas = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(cobradas), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 10000)

        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA, mesa = viewModel.mesaPorCobrar())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertEquals(listOf("web-1"), cobradas)
        assertEquals("la mesa sigue tal cual", mesaCobrando(), sesionDeMesa.current())
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }

        // Con la terminal: la orden que viaja es la del pedido web.
        val ordenALaTerminal = slot<String>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), capture(ordenALaTerminal), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA, mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("web-1", ordenALaTerminal.captured)
    }

    /**
     * Ruling 21 #1: el otro contexto global de venta, la sesión de VALES (`AreaTicketSession`), tampoco captura el cobro web.
     * El cajero escaneó vales a medias en «Cobrar» (la venta de vales ya tiene un abono), se fue a «Más → Pedidos en línea» y
     * cobró un pedido: antes el efectivo y la tarjeta liquidaban la orden de los vales, y al terminar se borraba su sesión.
     */
    @Test
    fun `a half-scanned vales session does not capture the web order charge`() = runTest {
        val vales = sesionDeVales("1.00", valeDeArea("a", "1.00"), valeDeArea("b", "2.00"))
        every { areaTicketRepository.session.current() } returns vales
        coEvery { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns vales
        coEvery { areaTicketRepository.refresh(any(), any()) } returns vales
        val cobradas = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(cobradas), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 10000)

        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertEquals("el dinero va al pedido web", listOf("web-1"), cobradas)
        assertTrue(viewModel.state.value is PaymentFlowState.Success)

        // Con la terminal, igual: la orden que viaja es la del pedido web.
        val ordenALaTerminal = slot<String>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), capture(ordenALaTerminal), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "web-1",
            origen = com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_EN_LINEA)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertEquals("web-1", ordenALaTerminal.captured)

        // Y cancelar ese cobro no cancela la venta de vales.
        viewModel.cancelarVenta()
        advanceUntilIdle()

        // La venta de vales sigue viva: ni se materializó, ni se terminó, ni se borró, ni se canceló.
        coVerify(exactly = 0) { areaTicketRepository.materialize(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { areaTicketRepository.refresh(any(), any()) }
        coVerify(exactly = 0) { areaTicketRepository.cancel(any()) }
        // La sesión se toma fuera del `verify`: dentro, MockK cuenta el `getSession()` de la cadena como llamada prohibida.
        val sesionDeVales = areaTicketRepository.session
        verify(exactly = 0) { sesionDeVales.clear() }
        verify(exactly = 0) { sesionDeVales.clearIf(any()) }
    }

    /** Sin origen (NORMAL) nada cambia: la mesa en PAYING sigue mandando, y el split de mostrador cobra su orden. */
    @Test
    fun `existing table and split flows unchanged with origen NORMAL`() = runTest {
        val cobradas = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(cobradas), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 10000)

        // Split de mostrador, sin mesa: la parte 2 cobra contra la orden de la parte 1.
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "orden-parte-1", mesa = viewModel.mesaPorCobrar())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        // Mesa en PAYING: como hoy, el cobro liquida la orden de la mesa.
        sesionDeMesa.start(mesaCobrando())
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), mesa = viewModel.mesaPorCobrar())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        // Y con una orden de mostrador a medias, también como hoy: la mesa en PAYING gana (origen NORMAL).
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "orden-parte-1", mesa = viewModel.mesaPorCobrar())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertEquals(listOf("orden-parte-1", "orden-de-la-mesa", "orden-de-la-mesa"), cobradas)
    }

    /**
     * 🔴 UNA VENTA EN CERO NO MUEVE EFECTIVO, ASÍ QUE NO ENTRA AL CAJÓN.
     *
     * Es la misma regla que el server ya aplica y documenta
     * (`shared/cashDrawerPosting.postCashSaleToDrawer`: *"Un cobro en $0 (cuenta
     * cortesiada al 100%) es una venta legítima que NO movió efectivo: un movimiento
     * de caja en cero sólo ensucia el listado del corte"*, y devuelve
     * `NOT_DRAWER_CASH`). Escribirla del lado del cliente creaba una fila que **ninguna
     * confirmación puede limpiar nunca**, porque el gemelo del server no va a existir.
     *
     * Y de paso cierra la asimetría del camino encolado del cobro rápido: ahí
     * `recordCashSale` vive FUERA del `if (cart != null)` que encola, así que sin
     * carrito la fila entraba al cajón sin nadie en la cola que la respaldara. Sin
     * carrito el total es forzosamente 0 —`currentBaseAmount()` se apoya en
     * `cartState`/`splitBaseAmountOverride`, y los dos nacen del carrito—, o sea que
     * con esta regla los dos guards coinciden POR CONSTRUCCIÓN y no por casualidad:
     * la única fila que el `if` dejaba pasar sin cola es exactamente la que ahora no se
     * escribe.
     */
    @Test
    fun `una venta en CERO no entra al arqueo de efectivo`() = runTest {
        every {
            tpvSettingsRepository.getCurrentSettings()
        } returns TpvSettings(showReviewScreen = false, showTipScreen = false)

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-1",
                    type = CartItemType.CustomAmount,
                    name = "Cortesía 100%",
                    unitPrice = 0,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart)
        viewModel.confirmCashPreset(tenderedCents = 0)
        advanceUntilIdle()

        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
    }

    @Test
    fun `el cliente elegido en el carrito nace con la orden`() = runTest {
        // 🔴 El cajero elegía "Juan Perez" en el encabezado del carrito, cobraba,
        // y la orden se creaba SIN customerId: venta anonima en el server (sin
        // historial, sin lealtad, sin a quien facturar) y la pantalla de recibo
        // le volvia a ofrecer "Agregar cliente". El ticket salia perfecto, asi
        // que nadie se enteraba.
        val customerIdSlot = slot<String>()
        coEvery {
            orderRepository.createOrder(any(), any(), capture(customerIdSlot), any(), any(), capturedVenueId = any())
        } returns Result.success(
            CreateOrderResponse(success = true, data = OrderData(id = "order-1")),
        )
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-product",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Hamburguesa de Pollo",
                    unitPrice = 11900,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart, customerId = "cus_juan_perez", customerName = "Juan Perez")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("cus_juan_perez", customerIdSlot.captured)
        // Y la pantalla de recibo lo muestra puesto, en vez de pedirlo otra vez.
        assertEquals("Juan Perez", viewModel.attachedCustomerName.value)
    }

    @Test
    fun `una venta nueva no arrastra al cliente de la anterior`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(
            CreateOrderResponse(success = true, data = OrderData(id = "order-1")),
        )

        val cart = CartState(
            items = listOf(
                CartItem(
                    id = "line-product",
                    type = CartItemType.ProductItem("prod-1"),
                    name = "Hamburguesa",
                    unitPrice = 11900,
                ),
            ),
        )

        viewModel.startPaymentFlow(cart, customerId = "cus_juan_perez", customerName = "Juan Perez")
        assertEquals("Juan Perez", viewModel.attachedCustomerName.value)

        // Siguiente cliente en la fila: la sesion arranca limpia. Cobrarle a uno
        // a nombre de otro es peor que no tener cliente.
        viewModel.startPaymentFlow(cart)
        assertNull(viewModel.attachedCustomerName.value)
    }
    // ══════════════════════════════════════════════════════════════════════════════════════
    // La declaración del cajero: «ya revisé la terminal: no se cobró» (etapa 2, 19-sep).
    //
    // 🔴 Es ONLINE-ONLY A PROPÓSITO, y ése es el corazón de estas pruebas. Una declaración
    // encolada y reproducida tarde caería sobre una venta que entretanto SÍ se cobró: el cajero
    // afirma lo que ve AHORA en la pantalla de la terminal, y esa afirmación caduca. Por eso sin
    // red no se guarda nada y se pide de nuevo.
    // ══════════════════════════════════════════════════════════════════════════════════════

    /** Deja al ViewModel exactamente en «Cobro sin confirmar», que es donde vive el botón. */
    private suspend fun TestScope.enCobroSinConfirmar(requestId: String = "req-1") {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", requestId)
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("montaje: debe quedar en Undetermined", viewModel.state.value is PaymentFlowState.Undetermined)
    }

    @Test
    fun `declarar no cobrado libera la venta y deja volver a cobrar`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1") } returns ResultadoDeDeclaracion.Liberada

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1") }
        // Ya no hay cobro sin confirmar: el cajero puede cobrar otra vez, que es todo el punto.
        assertTrue(
            "tras liberar se vuelve a elegir terminal, no se queda en la pantalla honesta",
            viewModel.state.value is PaymentFlowState.SelectingTerminal,
        )
    }

    @Test
    fun `sin conexion la declaracion NO se encola y se pide de nuevo`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1") } returns ResultadoDeDeclaracion.SinConexion

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        // 🔴 El cobro sin confirmar SIGUE ahí. Una declaración reproducida tarde podría caer sobre
        // una venta que entretanto sí se cobró: es online-only a propósito.
        val estado = viewModel.state.value
        assertTrue("el cobro sin confirmar NO se resuelve sin red", estado is PaymentFlowState.Undetermined)
        // C1 (spec §Sin red; fix round 2): la duda es de ESTA venta, así que el texto no invita a cobrarla en efectivo.
        assertEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, (estado as PaymentFlowState.Undetermined).message)
    }

    @Test
    fun `un rechazo por evidencia positiva NO libera y muestra el mensaje del SERVIDOR`() = runTest {
        enCobroSinConfirmar()
        val delServidor = "Este cobro sí tiene señales de haber pasado. No lo declares: consulta su resultado."
        coEvery { terminalPaymentService.declararNoCobrado("req-1") } returns
            ResultadoDeDeclaracion.Rechazada(mensaje = delServidor, code = "POSITIVE_EVIDENCE_EXISTS")

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("un rechazo conserva el pendiente", estado is PaymentFlowState.Undetermined)
        // 🔴 El texto lo escribe el SERVIDOR: cada código tiene el suyo y uno local mentiría.
        assertEquals(delServidor, (estado as PaymentFlowState.Undetermined).message)
    }

    @Test
    fun `sin llave del cobro NO se declara nada`() = runTest {
        // Nadie tiene un cobro sin confirmar: declarar aquí escribiría sobre una solicitud ajena.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        coVerify(exactly = 0) { terminalPaymentService.declararNoCobrado(any()) }
    }

    @Test
    fun `la declaracion no dispara ningun cobro`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1") } returns ResultadoDeDeclaracion.Liberada

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        // 🔴 La regla que gobierna TODA esta pantalla: declarar libera, nunca cobra.
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        }
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // C4 (22-oct, P4 y P5): el MESERO declara con el PIN de un gerente, y los textos honestos.
    //
    // Founder (21-oct): «no se cobró» lo declara el cajero con un toque; el mesero —sin `payments:reconcile-uncharged`— lo
    // hace con el PIN de un gerente. Quién puede lo decide el SERVIDOR: contesta 403 SUPERVISOR_AUTHORIZATION_REQUIRED y la
    // tablet abre el teclado; el PIN viaja en el cuerpo de la MISMA declaración (nunca por el coordinador del override).
    // ══════════════════════════════════════════════════════════════════════════════════════

    @Test
    fun `P1 terminal libre viaja del POST y de la revision manual a la duda`() = runTest {
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("montaje: venta en duda", viewModel.state.value is PaymentFlowState.Undetermined)
        assertTrue("POST propaga terminal libre", (viewModel.state.value as PaymentFlowState.Undetermined).terminalLibreVentaEnDuda)

        enCobroSinConfirmar()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertTrue("consulta propaga terminal libre", (viewModel.state.value as PaymentFlowState.Undetermined).terminalLibreVentaEnDuda)
        assertEquals("La terminal ya está libre · ¿se cobró esta venta?", CancelacionDeCobro.TERMINAL_LIBRE_VENTA_EN_DUDA)
        assertEquals("No se cobró → cobrar otra vez", CancelacionDeCobro.NO_SE_COBRO_COBRAR_OTRA_VEZ)
    }

    @Test
    fun `P1 automatica con señal valida solo actualiza presentacion y conserva rechazo`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } returns ResultadoDeDeclaracion.Rechazada("Revisa el cobro", code = "POSITIVE_EVIDENCE_EXISTS")
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        val antes = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("montaje: rechazo visible", antes.declaracionRechazada)
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("otro mensaje", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals(antes.copy(terminalLibreVentaEnDuda = true), viewModel.state.value)
    }

    @Test
    fun `las palabras de terminal libre hablan solo de esta venta`() {
        assertTrue(CancelacionDeCobro.hablaDeTerminalLibre(terminalLibre = true, fromPreviousSale = false))
        assertFalse("sobre el cobro de otra venta", CancelacionDeCobro.hablaDeTerminalLibre(terminalLibre = true, fromPreviousSale = true))
        assertFalse(CancelacionDeCobro.hablaDeTerminalLibre(terminalLibre = false, fromPreviousSale = false))
    }

    // F1 (QA en la N86, 3-nov): dos textos que la consulta automática ya desmintió no se quedan en pantalla.
    @Test
    fun `F1 se libera sola no sigue en pantalla cuando la terminal ya esta libre`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } returns
            ResultadoDeDeclaracion.Rechazada("Espera unos segundos", code = "EXECUTION_STILL_ACTIVE")
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        assertEquals(
            "montaje: el texto de que se libera sola",
            CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR,
            (viewModel.state.value as PaymentFlowState.Undetermined).message,
        )

        // Aún no se suelta: el texto sigue, es verdad.
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1")
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals(CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR, (viewModel.state.value as PaymentFlowState.Undetermined).message)

        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        val fin = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals("pendiente", fin.message)
        assertFalse("ya no es un rechazo vigente", fin.declaracionRechazada)
        assertTrue(fin.terminalLibreVentaEnDuda)
    }

    @Test
    fun `F1 sin conexion no sigue en pantalla cuando el servidor ya contesto`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } returns ResultadoDeDeclaracion.SinConexion
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        val sinRed = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals("montaje", CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, sinRed.message)

        // Sigue sin red: el texto sigue, es verdad.
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("sin red", "req-1", sinRed = true)
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals(sinRed, viewModel.state.value)

        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1")
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals("pendiente", (viewModel.state.value as PaymentFlowState.Undetermined).message)
    }

    @Test
    fun `P1 terminal libre usa la misma declaracion y pide PIN al mesero`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertTrue("montaje: duda de terminal libre", (viewModel.state.value as PaymentFlowState.Undetermined).terminalLibreVentaEnDuda)
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), null) } returns pideGerente
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), "1234") } returns ResultadoDeDeclaracion.Liberada
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        assertNotNull(viewModel.pidiendoPinDeGerente.value)
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).terminalLibreVentaEnDuda)
        val conPin = viewModel.state.value
        val teclado = viewModel.pidiendoPinDeGerente.value
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals("la automática no pisa la declaración", conPin, viewModel.state.value)
        assertEquals("el teclado sigue abierto", teclado, viewModel.pidiendoPinDeGerente.value)
        viewModel.enviarPinDeGerente("1234")
        advanceUntilIdle()
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1", any(), "1234") }
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
    }

    @Test
    fun `P1 señal vieja no promueve otra solicitud y sin respuesta no adivina libre`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns TerminalPaymentResult.Undetermined("sin red", "req-1", sinRed = true)
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertFalse((viewModel.state.value as PaymentFlowState.Undetermined).terminalLibreVentaEnDuda)
        val consulta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { consulta.await() }
        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        enCobroSinConfirmar("req-2")
        val nueva = viewModel.state.value
        consulta.complete(TerminalPaymentResult.Undetermined("vieja", "req-1", terminalLibreVentaEnDuda = true))
        advanceUntilIdle()
        assertEquals(nueva, viewModel.state.value)
    }

    private val pideGerente = ResultadoDeDeclaracion.Rechazada(
        mensaje = "Pide a un gerente que ingrese su PIN para confirmar que este cobro no pasó.",
        code = "SUPERVISOR_AUTHORIZATION_REQUIRED",
    )

    @Test
    fun `P1 SUPERVISOR_AUTHORIZATION_REQUIRED pide el PIN y con el PIN declara`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), null) } returns pideGerente
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), "1234") } returns ResultadoDeDeclaracion.Liberada

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        val peticion = viewModel.pidiendoPinDeGerente.value
        assertNotNull("el servidor pidió gerente: se abre el teclado", peticion)
        assertEquals(OrigenDeLaDeclaracion.COBRO_SIN_CONFIRMAR, peticion!!.origen)
        // Mientras llega el gerente la declaración sigue en vuelo: la pantalla no se mueve y no deja declarar otra vez.
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).checking)

        viewModel.enviarPinDeGerente("1234")
        advanceUntilIdle()

        assertNull("con el PIN aceptado el teclado se cierra", viewModel.pidiendoPinDeGerente.value)
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-1", any(), "1234") }
        coVerify(exactly = 2) { terminalPaymentService.declararNoCobrado(any(), any(), any()) }
        assertTrue(
            "liberada: se vuelve a elegir terminal, como con la declaración del cajero (fue ${viewModel.state.value})",
            viewModel.state.value is PaymentFlowState.SelectingTerminal,
        )
    }

    @Test
    fun `P1 un PIN que el servidor no acepta deja el teclado abierto y la pantalla quieta`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), null) } returns pideGerente
        // El servidor contesta el MISMO código a un PIN equivocado y al de alguien sin el permiso.
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), "0000") } returns pideGerente
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), "1111") } returns
            ResultadoDeDeclaracion.Rechazada(mensaje = "Demasiados intentos de autorización. Espera 15 minutos.", code = "RATE_LIMIT_EXCEEDED")
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        val peticion = viewModel.pidiendoPinDeGerente.value
        assertNotNull("montaje: el teclado está abierto", peticion)

        // «Ese código no autoriza «confirmar que un cobro no se realizó»» cubre los dos casos sin mentir; el tope tiene su texto.
        assertEquals(com.avoqado.pos.core.data.network.OverrideResult.Insufficient, viewModel.enviarPinDeGerente("0000"))
        assertEquals(com.avoqado.pos.core.data.network.OverrideResult.TooManyAttempts, viewModel.enviarPinDeGerente("1111"))
        advanceUntilIdle()

        assertEquals("el teclado sigue: el gerente puede volver a teclear", peticion, viewModel.pidiendoPinDeGerente.value)
        val estado = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("la declaración sigue esperando al gerente", estado.checking)
        assertFalse(estado.declaracionRechazada)
    }

    @Test
    fun `P1 cerrar el teclado sin PIN deja el cobro como estaba con el motivo del servidor`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), null) } returns pideGerente
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        val peticion = viewModel.pidiendoPinDeGerente.value
        assertNotNull("montaje: el teclado está abierto", peticion)

        viewModel.cerrarTecladoDelPin(peticion!!.id)
        advanceUntilIdle()

        assertNull(viewModel.pidiendoPinDeGerente.value)
        // Cerrar = cancelar: la declaración falla como fallaba antes de C4, con el motivo del SERVIDOR en ámbar, y los
        // botones vuelven a servir.
        val estado = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals(pideGerente.mensaje, estado.message)
        assertTrue(estado.declaracionRechazada)
        assertFalse(estado.checking)
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any(), any()) }

        viewModel.declararNoCobrado()
        advanceUntilIdle()
        coVerify(exactly = 2) { terminalPaymentService.declararNoCobrado("req-1", any(), null) }
        assertNotNull("y el servidor vuelve a pedir el PIN", viewModel.pidiendoPinDeGerente.value)
    }

    @Test
    fun `P1 sin red la declaracion con PIN no se reenvia y dice el texto de esta venta`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), null) } returns pideGerente
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), "1234") } returns ResultadoDeDeclaracion.SinConexion
        viewModel.declararNoCobrado()
        advanceUntilIdle()

        viewModel.enviarPinDeGerente("1234")
        advanceUntilIdle()

        // 🔴 Online-only A PROPÓSITO: el teclado se cierra y la pantalla lo dice. La duda es de ESTA venta, así que el texto
        // no invita a cobrarla en efectivo.
        assertNull(viewModel.pidiendoPinDeGerente.value)
        val estado = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, estado.message)
        assertFalse(estado.checking)
        // Nadie la reenvía después (el PIN no se queda en ningún lado).
        advanceTimeBy(10 * 60_000L)
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado(any(), any(), "1234") }
        coVerify(exactly = 2) { terminalPaymentService.declararNoCobrado(any(), any(), any()) }
    }

    @Test
    fun `D6 el rechazo generico tampoco se queda con la terminal ya libre`() = runTest {
        // 409 ATTEMPT_NOT_ELIGIBLE: el título ya decía «terminal libre» y el cuerpo seguía en «todavía no se puede declarar».
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), any()) } returns
            ResultadoDeDeclaracion.Rechazada(CancelacionDeCobro.DECLARACION_RECHAZO_GENERICO, code = "ATTEMPT_NOT_ELIGIBLE")
        viewModel.declararNoCobrado()
        advanceUntilIdle()
        assertEquals("montaje", CancelacionDeCobro.DECLARACION_RECHAZO_GENERICO, (viewModel.state.value as PaymentFlowState.Undetermined).message)

        // Sin terminal libre, el rechazo sigue: es de una persona que aún no lo lee.
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1")
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals(CancelacionDeCobro.DECLARACION_RECHAZO_GENERICO, (viewModel.state.value as PaymentFlowState.Undetermined).message)

        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("pendiente", "req-1", terminalLibreVentaEnDuda = true)
        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()
        assertEquals("pendiente", (viewModel.state.value as PaymentFlowState.Undetermined).message)
    }

    @Test
    fun `P1 EXECUTION_STILL_ACTIVE muestra el texto de que se libera sola`() = runTest {
        // P5: el texto del servidor («Espera unos segundos y vuelve a consultar») invitaba a insistir sobre algo que no cede en
        // segundos. La tablet dice lo que pasa y qué hacer si urge. Literal de la tabla de textos, igual en iOS.
        assertEquals(
            "La terminal reporta este cobro sin terminar. Se libera sola en unos minutos; si urge, llama a soporte de Avoqado.",
            CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR,
        )
        assertEquals("Pide a un gerente que ingrese su PIN", CancelacionDeCobro.PIN_DE_GERENTE_TITULO)
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any(), any()) } returns ResultadoDeDeclaracion.Rechazada(
            mensaje = "La terminal dice que este cobro sigue en curso. Espera unos segundos y vuelve a consultar.",
            code = "EXECUTION_STILL_ACTIVE",
        )

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        val estado = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals(CancelacionDeCobro.TERMINAL_REPORTA_SIN_TERMINAR, estado.message)
        assertTrue("en ámbar: se ve que el servidor contestó", estado.declaracionRechazada)
        assertFalse(estado.checking)
        assertNull("no es un asunto de PIN: no hay teclado", viewModel.pidiendoPinDeGerente.value)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // D2 (mesas40, 14-oct): «Cobro sin confirmar» se limpia SOLO. El servidor decide hasta ~30 s después del POST
    // incierto y Android no tiene socket; la pantalla vuelve a preguntar cada 5 s por el MISMO camino del botón
    // «Volver a consultar», en segundo plano: sin «Consultando…», sin aviso de permisos, y «no se sabe» no toca nada.
    // ══════════════════════════════════════════════════════════════════════════════════════

    @Test
    fun `D2 la consulta automatica aplica un cobro que el servidor ya confirmo, en segundo plano y sin segundo envio`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Success(paymentId = "pay-tarde", requestId = "req-1")

        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("se limpia sola: $estado", estado is PaymentFlowState.Success)
        assertEquals("pay-tarde", (estado as PaymentFlowState.Success).paymentId)
        coVerify(exactly = 1) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        // 🔴 En segundo plano: un 403 de esta consulta no puede abrir el aviso global de permisos.
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("req-1", enSegundoPlano = true) }
        coVerify(exactly = 0) { terminalPaymentService.resolveOutcome("req-1", enSegundoPlano = false) }
    }

    @Test
    fun `D2 si consta que no se cobro, la consulta automatica ofrece cobrar otra vez`() = runTest {
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.", requestId = "req-1")

        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        coVerify(exactly = 1) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D2 sigue sin saberse (403, sin red o 404 llegan asi) - la consulta automatica deja la pantalla identica`() = runTest {
        enCobroSinConfirmar()
        val antes = viewModel.state.value
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } returns
            TerminalPaymentResult.Undetermined("El cobro sigue activo. Confirma en la terminal.", "req-1")

        viewModel.recheckCardCharge(automatica = true)
        // Mientras pregunta, nada de «Consultando…»: el cajero no tocó nada.
        assertEquals(antes, viewModel.state.value)
        advanceUntilIdle()

        assertEquals("«no se sabe» no toca la pantalla: ni mensaje, ni estado", antes, viewModel.state.value)
    }

    @Test
    fun `D2 cobro anterior confirmado por la consulta automatica mientras se muestra otra venta - la nueva queda intacta`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("req-vieja", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("req-vieja", false) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-vieja")
        coEvery { terminalPaymentService.resolveOutcome("req-vieja", true) } returns
            TerminalPaymentResult.Success(paymentId = "pay-vieja", requestId = "req-vieja")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()
        assertTrue("montaje: revisando el cobro de otra venta", (viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)

        viewModel.recheckCardCharge(automatica = true)
        advanceUntilIdle()

        assertFalse("confirmar el cobro anterior NUNCA paga la venta actual", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `D2 boton y consulta automatica a la vez - una sola consulta y un solo efecto`() = runTest {
        enCobroSinConfirmar()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { respuesta.await() }

        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        assertFalse(
            "la automática no pinta «Consultando…»",
            (viewModel.state.value as PaymentFlowState.Undetermined).checking,
        )
        viewModel.recheckCardCharge() // el cajero toca «Volver a consultar» con la automática en vuelo
        runCurrent()
        respuesta.complete(TerminalPaymentResult.Success(paymentId = "pay-1", requestId = "req-1"))
        advanceUntilIdle()

        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("req-1", any()) }
        assertEquals("pay-1", (viewModel.state.value as PaymentFlowState.Success).paymentId)
    }

    /**
     * D2, relevo (15-oct): con WiFi malo la consulta automática dura hasta 35 s (3 GET de 10 s + pausas). Si el toque del
     * cajero en «Volver a consultar» no hacía nada mientras tanto, el botón parecía muerto (el mismo reclamo del founder del
     * 21-sep con la declaración). La consulta en vuelo pasa a ser SUYA: ve «Consultando…» y su desenlace, también «no se sabe».
     */
    @Test
    fun `D2 el cajero toca Volver a consultar con la automatica en vuelo - ve Consultando y su desenlace, sin otra consulta`() = runTest {
        enCobroSinConfirmar()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { respuesta.await() }

        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        viewModel.recheckCardCharge()
        runCurrent()
        assertTrue("el toque se ve: «Consultando…»", (viewModel.state.value as PaymentFlowState.Undetermined).checking)

        val sinRed = "Sin conexión: no se pudo consultar el cobro."
        respuesta.complete(TerminalPaymentResult.Undetermined(sinRed, "req-1"))
        advanceUntilIdle()

        val fin = viewModel.state.value as PaymentFlowState.Undetermined
        assertFalse(fin.checking)
        assertEquals("el cajero ve la respuesta a SU toque", sinRed, fin.message)
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("req-1", any()) }
    }

    /**
     * D2, ronda 2 de Codex (P2): la consulta vive en el VM y sobrevive a salir. Si la pantalla NUEVA hacía suya la espera de
     * la consulta vieja, su desenlace se descartaba por la generación y la pantalla se quedaba en «Consultando…» para siempre.
     */
    @Test
    fun `D2 salir y reabrir con la automatica en vuelo - el toque de la pantalla nueva recibe su desenlace`() = runTest {
        enCobroSinConfirmar()
        val respuesta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { respuesta.await() }

        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        viewModel.salirDejandoPendiente()
        // Reabre la misma cuenta: la lista durable todavía guarda el cobro de esta orden.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-1"
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertTrue("montaje: la pantalla nueva habla del cobro", viewModel.state.value is PaymentFlowState.Undetermined)

        viewModel.recheckCardCharge()
        runCurrent()
        val sinRed = "Sin conexión: no se pudo consultar el cobro."
        respuesta.complete(TerminalPaymentResult.Undetermined(sinRed, "req-1"))
        advanceUntilIdle()

        val fin = viewModel.state.value as PaymentFlowState.Undetermined
        assertFalse("no se queda en «Consultando…»", fin.checking)
        assertTrue("la pantalla nueva ve la respuesta a su toque: ${fin.message}", fin.message.endsWith(sinRed))
    }

    /**
     * D2, ronda 2: la declaración se resolvió (liberada) ANTES de que llegara la automática, y el cajero ya volvió a cobrar
     * (req-2, otra vez sin confirmar). El desenlace tardío de req-1 no gobierna la pantalla de req-2.
     */
    @Test
    fun `D2 declaracion liberada antes de la respuesta automatica - el desenlace viejo no pisa el cobro nuevo`() = runTest {
        enCobroSinConfirmar()
        val consulta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { consulta.await() }
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } returns ResultadoDeDeclaracion.Liberada

        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        viewModel.declararNoCobrado()
        runCurrent()
        assertTrue("montaje: liberada", viewModel.state.value is PaymentFlowState.SelectingTerminal)
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-2")
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        val delCobroNuevo = viewModel.state.value
        assertTrue("montaje: el cobro nuevo quedó sin confirmar", delCobroNuevo is PaymentFlowState.Undetermined)

        consulta.complete(TerminalPaymentResult.Success(paymentId = "pay-viejo", requestId = "req-1"))
        advanceUntilIdle()

        assertEquals("el desenlace de req-1 no gobierna la pantalla de req-2", delCobroNuevo, viewModel.state.value)
    }

    @Test
    fun `D2 declaracion manual en vuelo - la respuesta tardia de la consulta automatica no la pisa`() = runTest {
        enCobroSinConfirmar()
        val consulta = CompletableDeferred<TerminalPaymentResult>()
        val declaracion = CompletableDeferred<ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.resolveOutcome("req-1", any()) } coAnswers { consulta.await() }
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } coAnswers { declaracion.await() }

        viewModel.recheckCardCharge(automatica = true)
        runCurrent()
        viewModel.declararNoCobrado()
        runCurrent()
        consulta.complete(TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.", requestId = "req-1"))
        runCurrent()

        val enVuelo = viewModel.state.value
        assertTrue("la declaración sigue gobernando: $enVuelo", enVuelo is PaymentFlowState.Undetermined && enVuelo.checking)

        val delServidor = "Este cobro sí tiene señales de haber pasado. No lo declares: consulta su resultado."
        declaracion.complete(ResultadoDeDeclaracion.Rechazada(mensaje = delServidor, code = "POSITIVE_EVIDENCE_EXISTS"))
        advanceUntilIdle()
        val fin = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals(delServidor, fin.message)
        assertTrue(fin.declaracionRechazada)
    }

    @Test
    fun `D2 con la declaracion en vuelo la consulta automatica ni siquiera pregunta`() = runTest {
        enCobroSinConfirmar()
        var consultas = 0
        coEvery { terminalPaymentService.resolveOutcome(any(), any()) } coAnswers {
            consultas++
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-1")
        }
        coEvery { terminalPaymentService.declararNoCobrado("req-1", any()) } coAnswers { CompletableDeferred<ResultadoDeDeclaracion>().await() }

        viewModel.declararNoCobrado()
        runCurrent()
        viewModel.recheckCardCharge(automatica = true)
        runCurrent()

        assertEquals(0, consultas)
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).checking)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // Ronda de Codex sobre la etapa 2 (19-sep). El OBJETIVO de la declaración se congela desde
    // el contexto durable del COBRO PENDIENTE, no del carrito que el cajero tiene enfrente.
    //
    // 🔴 P1 de Codex: queda pendiente A por $100, se abre una venta B por $500, y el diálogo
    // afirmaba «el cobro de $500 no pasó» mientras la declaración iba sobre A. El cajero FIRMA
    // CON SU NOMBRE una afirmación sobre el importe equivocado.
    // ══════════════════════════════════════════════════════════════════════════════════════

    @Test
    fun `el objetivo declara el importe del COBRO PENDIENTE, no el de la venta nueva`() = runTest {
        // El pendiente A: $100.00 + $5.00 de propina. La venta nueva: $15.00. 🔴 Desde el 25-sep el pendiente de
        // otra venta ya no frena la tarjeta: el cajero lo abre con «Revisar» y declara desde ahí.
        val pendienteA = ContextoDeCobro(
            requestId = "req-viejo", venueId = "venue-del-cobro", terminalId = "t9",
            orderId = "orden-a", amountCents = 10_000, tipCents = 500,
        )
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendienteA)
        every { terminalPaymentService.contextoDe("req-viejo") } returns pendienteA
        coEvery { terminalPaymentService.resolveOutcome("req-viejo") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-viejo")
        stubOrderCreation()
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta(viewModel.avisoDeOtroCobro.value!!.requestId)
        advanceUntilIdle()

        val objetivo = viewModel.objetivoDeLaDeclaracion()
        assertEquals("req-viejo", objetivo?.requestId)
        assertEquals(10_500, objetivo?.montoCentavos)
        assertEquals("venue-del-cobro", objetivo?.venueId)
    }

    @Test
    fun `sin contexto del cobro el objetivo NO inventa un importe`() = runTest {
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-sin-contexto"
        every { terminalPaymentService.contextoDe("req-sin-contexto") } returns null
        stubOrderCreation()
        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()

        val objetivo = viewModel.objetivoDeLaDeclaracion()
        assertEquals("req-sin-contexto", objetivo?.requestId)
        // 🔴 `null`, NO el total del carrito: un importe inventado es peor que ninguno.
        assertNull(objetivo?.montoCentavos)
        assertNull(objetivo?.venueId)
    }

    @Test
    fun `la declaracion viaja al venue del COBRO, no al de la sesion`() = runTest {
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-viejo"
        every { terminalPaymentService.contextoDe("req-viejo") } returns ContextoDeCobro(
            requestId = "req-viejo", venueId = "venue-del-cobro", terminalId = "t9",
            orderId = null, amountCents = 10_000, tipCents = 500,
        )
        coEvery { terminalPaymentService.declararNoCobrado(any(), any()) } returns ResultadoDeDeclaracion.Liberada
        stubOrderCreation()
        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        // 🔴 Un usuario con acceso a dos sucursales que cambia de venue dejaría el pendiente
        // irrecuperable: el servidor rechaza liberar una fila ajena, y con razón.
        coVerify(exactly = 1) { terminalPaymentService.declararNoCobrado("req-viejo", "venue-del-cobro") }
    }

    @Test
    fun `una respuesta de declaracion NO pisa un flujo que ya se reinicio`() = runTest {
        // 🔴 P2 de Codex: declarar → rotar la pantalla antes de la respuesta → `startPaymentFlow`
        // limpia método y orden → llegaba el `Liberada` viejo y ponía SelectingTerminal sobre un
        // flujo que ya no tenía método: «Método de pago no seleccionado» al elegir terminal.
        enCobroSinConfirmar()
        val puerta = CompletableDeferred<ResultadoDeDeclaracion>()
        coEvery { terminalPaymentService.declararNoCobrado(any(), any()) } coAnswers { puerta.await() }

        viewModel.declararNoCobrado()
        runCurrent()
        // La rotación: el flujo arranca de nuevo y la generación avanza.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()
        val estadoTrasReiniciar = viewModel.state.value

        puerta.complete(ResultadoDeDeclaracion.Liberada)
        advanceUntilIdle()

        assertEquals(
            "la respuesta vieja no puede gobernar la pantalla nueva",
            estadoTrasReiniciar::class,
            viewModel.state.value::class,
        )
    }

    @Test
    fun `una sesion vencida NO se disfraza de falta de conexion`() = runTest {
        // 🔴 P1 de Codex: el transporte refrescaba el token y REENVIABA la declaración sola. Ahora
        // la sesión se renueva pero el POST no se repite: se le pide al cajero que confirme otra
        // vez. Decir «sin conexión» sería falso — la red funcionó.
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado(any(), any()) } returns ResultadoDeDeclaracion.SesionRenovada

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue(estado is PaymentFlowState.Undetermined)
        assertEquals(CancelacionDeCobro.DECLARACION_SESION_RENOVADA, (estado as PaymentFlowState.Undetermined).message)
        assertNotEquals(CancelacionDeCobro.SIN_CONEXION_REVISION_ESTA_VENTA, estado.message)
    }

    @Test
    fun `tras declarar, un desenlace indeterminado viejo NO vuelve a bloquear la siguiente venta`() = runTest {
        // 🔴 P2 de Codex: el POST original seguía vivo; el cajero declaraba, la llave se soltaba, y
        // llegaba aquel resultado diciendo UNKNOWN → re-armaba la llave → la venta siguiente volvía
        // a bloquearse por el cobro recién liberado. El cajero de vuelta al callejón sin salida.
        //
        // La regla vive en el SERVICIO (es quien posee la llave), así que se comprueba ahí: una vez
        // declarado, `armarLlave` no lo vuelve a poner.
        enCobroSinConfirmar()
        coEvery { terminalPaymentService.declararNoCobrado(any(), any()) } returns ResultadoDeDeclaracion.Liberada
        every { terminalPaymentService.yaDeclaradoSinCobro("req-1") } returns true

        viewModel.declararNoCobrado()
        advanceUntilIdle()

        // Lo declarado queda marcado: es lo que impide que una consulta anterior lo reponga.
        assertTrue(terminalPaymentService.yaDeclaradoSinCobro("req-1"))
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
    }

    // --- Un cobro pendiente NO puede dejar al negocio sin vender (founder, 21-sep) ---

    @Test
    fun `P1 con un cobro de tarjeta pendiente el EFECTIVO sigue disponible`() = runTest {
        // 🔴 MEDIDO EN LA D3: `startPaymentFlow` cortaba con `return` y se saltaba la pantalla de
        // métodos de pago, así que un cargo de tarjeta sin resolver dejaba al negocio sin poder
        // cobrar NI EN EFECTIVO. Un cargo de tarjeta no se duplica cobrando en efectivo: son
        // instrumentos distintos. Lo único que choca es mandar otra venta a la TERMINAL.
        // 25-sep: ni siquiera el pendiente de ESTA venta —el único que todavía frena la tarjeta— cierra la caja.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-viejo"

        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()

        assertFalse(
            "con un cobro de tarjeta pendiente, la caja NO se cierra (fue ${viewModel.state.value})",
            viewModel.state.value is PaymentFlowState.Undetermined,
        )

        // Y no basta con "no bloquea": el efectivo tiene que llegar a cobrar de verdad.
        viewModel.selectPaymentMethod(PaymentMethod.CASH)
        advanceUntilIdle()
        assertTrue(
            "el efectivo debe seguir cobrando (fue ${viewModel.state.value})",
            viewModel.state.value is PaymentFlowState.CollectingCashAmount,
        )
    }

    @Test
    fun `P1 resolver el pendiente a media venta desbloquea la TARJETA sin salir`() = runTest {
        // 🔴 MEDIDO EN LA D3 (21-sep): el cajero resolvía el cobro pendiente con «Volver a
        // consultar» —la llave quedaba libre de verdad, el servidor decía CANCELLED/ACCEPTED sin
        // Payment— y al elegir TARJETA volvía a bloquearse, porque el ViewModel guardaba una COPIA
        // de la llave al arrancar la venta. Sólo se destrababa saliendo y empezando otra: la guarda
        // sobrevivía a su propia causa.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-viejo"

        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()

        // Se resuelve el pendiente MIENTRAS la venta sigue abierta.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null

        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertFalse(
            "resuelto el pendiente, la TARJETA debe abrirse sin salir de la venta (fue $estado)",
            estado is PaymentFlowState.Undetermined,
        )
    }

    @Test
    fun `P1 pero mandar esa venta a la TERMINAL sigue bloqueado`() = runTest {
        // El control que protege el dinero: lo que sí puede duplicar un cargo es otro cargo.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "req-viejo"

        viewModel.startPaymentFlow(cardCart())
        advanceUntilIdle()
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("elegir TARJETA con un pendiente obliga a resolverlo (fue $estado)", estado is PaymentFlowState.Undetermined)
        // Controlador (26-sep): no lo mandó este flujo ⇒ se revisa; y se dice que es de ESTA venta, no de otra.
        assertTrue((estado as PaymentFlowState.Undetermined).fromPreviousSale)
        assertTrue(estado.message, estado.message.startsWith("Quedó un cobro sin confirmar de esta venta."))
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // Founder, 25-sep: sólo la MISMA venta espera. El cobro pendiente de OTRA venta no frena la
    // tarjeta: se avisa en la selección de terminal, y «Revisar» lleva a la pantalla de siempre.
    // ══════════════════════════════════════════════════════════════════════════════════════

    private fun pendiente(id: String, orden: String, haceMin: Long, centavos: Int? = 1500, cobrado: Boolean = false) = ContextoDeCobro(
        requestId = id, venueId = "v", terminalId = "t1", orderId = orden, amountCents = centavos, tipCents = 0,
        desdeMillis = System.currentTimeMillis() - haceMin * 60_000, cobrado = cobrado,
    )

    @Test fun `P1 un cobro pendiente de OTRA venta no frena la tarjeta de esta`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-viejo", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-viejo") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-viejo")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertTrue("la tarjeta de esta venta NO se frena: ${viewModel.state.value}",
            viewModel.state.value is PaymentFlowState.SelectingTerminal)
        val aviso = viewModel.avisoDeOtroCobro.value
        assertNotNull(aviso)
        assertTrue(aviso!!.texto.startsWith("Quedó un cobro de"))
        assertTrue(aviso.texto.contains("en otra venta"))
    }

    @Test fun `P1 un cobro pendiente de ESTA venta sigue esperando`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-de-esta"

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)
        // Controlador (26-sep): sigue esperando; como no lo mandó ESTE flujo, se revisa sin adoptarlo.
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue(espera.fromPreviousSale)
        assertTrue(espera.message, espera.message.startsWith("Quedó un cobro sin confirmar de esta venta."))
    }

    @Test fun `el cobro de otra venta que SI paso se avisa y no se pierde`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-cobrado", "orden-7", haceMin = 3))
        coEvery { terminalPaymentService.resolveOutcome("r-cobrado") } returns TerminalPaymentResult.Success(paymentId = "pay-7")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val aviso = viewModel.avisoDeOtroCobro.value!!
        assertTrue(aviso.yaCobrado)
        assertTrue(aviso.texto.contains("SÍ pasó"))
    }

    @Test fun `P2 el aviso de una duda de otra venta NO se calla a los 10 min`() = runTest {
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-viejo", "orden-7", haceMin = 11))
        coEvery { terminalPaymentService.resolveOutcome("r-viejo") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-viejo")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertEquals("una duda vieja sigue avisada (P3)", "r-viejo", viewModel.avisoDeOtroCobro.value?.requestId)
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
    }

    @Test
    fun `P1 el aviso de otra venta sale AL INSTANTE, antes de que la consulta conteste`() = runTest {
        // 🔴 Consultar puede tardar decenas de segundos (3 consultas con pausas por pendiente) y el aviso es la ÚNICA
        // protección contra volver a cobrar la duda de otra venta: si llega después de que el cajero toca la terminal,
        // no sirvió. Sale de la lista guardada, sin red; la consulta sólo lo afina.
        stubOrderCreation()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-viejo", "orden-7", haceMin = 2))
        val consulta = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("r-viejo") } coAnswers { consulta.await() }

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        // Ni una vuelta del planificador: el aviso ya está al regresar de elegir tarjeta.
        assertEquals("r-viejo", viewModel.avisoDeOtroCobro.value?.requestId)
        runCurrent()

        val provisional = viewModel.avisoDeOtroCobro.value
        assertNotNull("el aviso no puede esperar a la red", provisional)
        assertEquals("r-viejo", provisional!!.requestId)
        assertFalse(provisional.yaCobrado)
        assertEquals(
            "Quedó un cobro de \$15.00 sin confirmar hace 2 min en otra venta. Si es esta misma venta, no la cobres otra vez.",
            provisional.texto,
        )

        consulta.complete(TerminalPaymentResult.Success(paymentId = "pay-7"))
        advanceUntilIdle()

        // Al contestar, el definitivo manda: un cobro que SÍ pasó se dice.
        assertTrue(viewModel.avisoDeOtroCobro.value!!.yaCobrado)
    }

    @Test
    fun `P1 sin importe conocido el aviso nunca inventa cero pesos`() = runTest {
        // Un pendiente guardado antes del 25-sep (o con el contexto ilegible) no trae importe: decir «$0.00» sería
        // inventar un dato de dinero.
        stubOrderCreation()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns
            listOf(pendiente("r-sin-importe", "orden-7", haceMin = 2, centavos = null))
        coEvery { terminalPaymentService.resolveOutcome("r-sin-importe") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-sin-importe")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertEquals(
            "Quedó un cobro sin confirmar hace 2 min en otra venta. Si es esta misma venta, no la cobres otra vez.",
            viewModel.avisoDeOtroCobro.value?.texto,
        )
    }

    @Test
    fun `P1 Volver a consultar en la revision de otra venta pregunta por ESE cobro`() = runTest {
        // La revisión habla de un cobro que NO es el pendiente de esta venta: «Volver a consultar» tiene que seguir
        // preguntando por él, no por el de esta venta (que no hay) ni volver al inicio sin consultar nada.
        stubOrderCreation()
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-viejo", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-viejo") } returnsMany listOf(
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-viejo"), // revisión de fondo
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-viejo"), // «Revisar»
            TerminalPaymentResult.Success(paymentId = "pay-7"),                                     // «Volver a consultar»
        )

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.revisarCobroDeOtraVenta("r-viejo")
        advanceUntilIdle()
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        coVerify(exactly = 3) { terminalPaymentService.resolveOutcome("r-viejo") }
        assertFalse("el cobro de otra venta no paga ésta", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
    }

    @Test
    fun `P1 al resolver el pendiente de ESTA venta, la terminal se ofrece CON el aviso de las otras`() = runTest {
        // Toda entrada a la selección de terminal lleva el aviso: también la que llega tras resolver el cobro propio. El
        // propio es el que mandó ESTE flujo (controlador, 26-sep): uno encontrado en la lista se revisaría y cerraría el
        // flujo en vez de ofrecer la terminal.
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "r-de-esta")
        coEvery { terminalPaymentService.resolveOutcome("r-de-esta") } returns
            TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.")
        // El pendiente de la otra venta aparece DESPUÉS: el aviso final sólo puede salir de la revisión al volver a ofrecer.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returnsMany listOf(
            emptyList(),
            listOf(pendiente("r-otra", "orden-7", haceMin = 1)),
        )
        coEvery { terminalPaymentService.resolveOutcome("r-otra") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-otra")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Undetermined)
        assertNull("montaje: todavía sin aviso", viewModel.avisoDeOtroCobro.value)
        viewModel.recheckCardCharge() // consta que NO se cobró: ahora sí se ofrece cobrar
        advanceUntilIdle()

        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("r-de-esta") }
        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        assertEquals("r-otra", viewModel.avisoDeOtroCobro.value?.requestId)
    }

    // ══════════════════════════════════════════════════════════════════════════════════════
    // Controlador, 26-sep: el pendiente de ESTA orden se ADOPTA como este cobro sólo si su importe
    // registrado consta y es IGUAL al que se cobra ahora. Si no, la venta sigue esperando (misma
    // cerca), pero se abre como revisión: jamás se da por pagada con el cobro de otra parte.
    // ══════════════════════════════════════════════════════════════════════════════════════

    /** Una cuenta de un solo renglón por [centavos]. */
    private fun cuentaDe(centavos: Int) = CartState(
        items = listOf(CartItem(id = "cuenta", type = CartItemType.ProductItem("prod-1"), name = "Cuenta", unitPrice = centavos)),
    )

    @Test
    fun `P1 el pendiente de ESTA orden con el MISMO importe tampoco se adopta`() = runTest {
        // Misma orden, $15.00 = $15.00, pago completo: aun así no lo mandó ESTE flujo (controlador, 26-sep: los importes no
        // distinguen partes ni intentos). Se revisa; si pasó, se dice, y el servidor no deja cobrar dos veces una orden pagada.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-misma"
        every { terminalPaymentService.contextoDe("r-misma") } returns pendiente("r-misma", "order-1", haceMin = 3)
        coEvery { terminalPaymentService.resolveOutcome("r-misma") } returns TerminalPaymentResult.Success(paymentId = "pay-misma")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("espera, pero como REVISIÓN", espera.fromPreviousSale)
        assertEquals("Quedó un cobro sin confirmar de esta venta. ${CardChargeDecision.UNDETERMINED_MESSAGE}", espera.message)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse("un cobro que este flujo no mandó jamás da por pagada esta venta", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 la parte 2 de una cuenta dividida en mostrador no adopta el cobro de la parte 1`() = runTest {
        // Mostrador: la parte 2 llega como pago COMPLETO del saldo ($250) sobre la misma orden, y la parte 1 ($250) quedó
        // sin confirmar. Mismo importe y pago completo: la regla de importes lo habría adoptado. No lo mandó ESTE flujo.
        every { terminalPaymentService.pendienteDeLaVenta("orden-mostrador") } returns "r-parte-1"
        every { terminalPaymentService.contextoDe("r-parte-1") } returns
            pendiente("r-parte-1", "orden-mostrador", haceMin = 3, centavos = 25_000)
        coEvery { terminalPaymentService.resolveOutcome("r-parte-1") } returns TerminalPaymentResult.Success(paymentId = "pay-parte-1")

        viewModel.startPaymentFlow(cuentaDe(25_000), resumeOrderId = "orden-mostrador")
        assertEquals("montaje: la parte 2 se cobra como pago completo", "FULLPAYMENT", viewModel.splitType.value)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("la parte 2 espera a la 1, pero como REVISIÓN", espera.fromPreviousSale)
        assertEquals("Quedó un cobro sin confirmar de esta venta. ${CardChargeDecision.UNDETERMINED_MESSAGE}", espera.message)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse("la parte 2 no queda pagada con el cobro de la 1", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 el cobro que mando este flujo sigue siendo suyo al volver a elegir tarjeta`() = runTest {
        // Controlador (26-sep): sólo se adopta lo que ESTE flujo mandó. Su propio POST quedó sin confirmar; al volver a
        // elegir tarjeta la puerta encuentra ESE cobro: sigue siendo suyo (sin encabezado), como antes de este plan.
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-propio")
        every { terminalPaymentService.pendienteDeLaVenta("order-1") } returns "req-propio"
        coEvery { terminalPaymentService.resolveOutcome("req-propio") } returns
            TerminalPaymentResult.Success(paymentId = "pay-propio-gate", requestId = "req-propio")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertFalse("montaje: su propio cobro sin confirmar", (viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)

        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertFalse("es el cobro que mandó ESTE flujo: sigue siendo suyo", espera.fromPreviousSale)
        assertEquals(CardChargeDecision.UNDETERMINED_MESSAGE, espera.message)

        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertEquals("su propio cobro paga esta venta", "pay-propio-gate", (viewModel.state.value as PaymentFlowState.Success).paymentId)
        assertNull(viewModel.previousChargeResolved.value)
        coVerify(exactly = 1) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 el servicio frena el reenvio por el cobro de este flujo y sigue siendo suyo`() = runTest {
        // Su propio POST quedó sin confirmar; el cajero vuelve a mandar la MISMA venta y el servicio la frena (`inherited`)
        // por ESE cobro, sin tocar la red. Sigue siendo suyo: si pasó, esta venta queda pagada.
        stubOrderCreation()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            TerminalPaymentResult.Undetermined("No pudimos confirmar el cobro.", "req-propio"),
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "req-propio", inherited = true),
        )
        coEvery { terminalPaymentService.resolveOutcome("req-propio") } returns
            TerminalPaymentResult.Success(paymentId = "pay-propio-reenvio", requestId = "req-propio")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        viewModel.selectTerminalAndPay("t1") // la misma venta otra vez: el servicio la frena por su propio cobro
        advanceUntilIdle()

        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertFalse("el cobro que frena el reenvío es de ESTE flujo: sigue siendo suyo", espera.fromPreviousSale)
        assertEquals(CardChargeDecision.UNDETERMINED_MESSAGE, espera.message)
        viewModel.recheckCardCharge()
        advanceUntilIdle()
        assertEquals("pay-propio-reenvio", (viewModel.state.value as PaymentFlowState.Success).paymentId)
        assertNull(viewModel.previousChargeResolved.value)
    }

    @Test
    fun `P1 el pendiente de ESTA orden con OTRO importe no da por pagada esta parte`() = runTest {
        // Cuenta dividida de $500: la parte A ($300) quedó sin confirmar y ahora se cobra la B ($200) sobre la MISMA
        // orden. Espera igual (misma cerca), pero si A resulta cobrada, B NO queda pagada con ese cobro.
        viewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 20_000)
        every { terminalPaymentService.pendienteDeLaVenta("orden-dividida") } returns "r-parte-a"
        every { terminalPaymentService.contextoDe("r-parte-a") } returns
            pendiente("r-parte-a", "orden-dividida", haceMin = 3, centavos = 30_000)
        coEvery { terminalPaymentService.resolveOutcome("r-parte-a") } returns TerminalPaymentResult.Success(paymentId = "pay-parte-a")

        viewModel.startPaymentFlow(cuentaDe(50_000), resumeOrderId = "orden-dividida")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue("B espera a A (misma orden), pero como REVISIÓN", espera.fromPreviousSale)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse("jamás dar por pagada esta parte con el cobro de otra", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 el pendiente de ESTA orden sin importe conocido no se adopta`() = runTest {
        // Un contexto de antes del 25-sep, o ilegible: no consta cuánto cobró, así que no se puede afirmar que sea ESTE cobro.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-sin-importe"
        every { terminalPaymentService.contextoDe("r-sin-importe") } returns
            pendiente("r-sin-importe", "order-1", haceMin = 3, centavos = null)
        coEvery { terminalPaymentService.resolveOutcome("r-sin-importe") } returns TerminalPaymentResult.Success(paymentId = "pay-x")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
    }

    @Test
    fun `P1 un pendiente de ESTA orden con OTRO importe que frena el envio tampoco se adopta`() = runTest {
        // La orden nace al mandar, así que la puerta de la pantalla no ve el pendiente: lo frena el servicio
        // (`inherited`). Misma regla: con otro importe se revisa, no se adopta.
        stubOrderCreation()
        val realGuard = TerminalPaymentService(secureStorage, okhttp3.OkHttpClient())
        every { secureStorage.pendingCardChargesJson } returns PendientesDeTarjeta.agregar(
            null, "r-parte-a", "order-1", """{"requestId":"r-parte-a","orderId":"order-1","amountCents":30000,"tipCents":0}""",
        )
        every { terminalPaymentService.pendienteDeLaVenta(any()) } answers { realGuard.pendienteDeLaVenta(firstArg()) }
        every { terminalPaymentService.contextoDe(any()) } answers { realGuard.contextoDe(firstArg()) }
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } coAnswers {
            realGuard.sendPaymentToTerminal("t1", 1500, orderId = arg<String?>(4))
        }
        coEvery { terminalPaymentService.resolveOutcome("r-parte-a") } returns TerminalPaymentResult.Success(paymentId = "pay-parte-a")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue((viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
    }

    @Test
    fun `P1 Volver a consultar un pendiente de ESTA orden que la pantalla no fijo aplica la misma regla`() = runTest {
        // `recheckCardCharge` es público: un pendiente de esta orden que ninguna pantalla fijó (lo encontró la lista) no lo
        // mandó ESTE flujo, así que no se adopta — ni con el MISMO importe ($15.00 = $15.00), que la regla de importes adoptaba.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-parte-a"
        every { terminalPaymentService.contextoDe("r-parte-a") } returns
            pendiente("r-parte-a", "order-1", haceMin = 3, centavos = 1_500)
        coEvery { terminalPaymentService.resolveOutcome("r-parte-a") } returns TerminalPaymentResult.Success(paymentId = "pay-parte-a")

        viewModel.startPaymentFlow(cardCart())
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse(viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
    }

    // --- Ronda 2 (26-sep): una cuenta DIVIDIDA nunca adopta; el encabezado dice de quién es el cobro ---

    @Test
    fun `P1 en una cuenta dividida en partes IGUALES el pendiente de la otra parte no se adopta`() = runTest {
        // $500 en 2 partes iguales: la parte A ($250) quedó sin confirmar y la B ($250) elige tarjeta sobre la MISMA
        // orden. Mismo importe, otra persona: comparar importes no las distingue. Una cuenta dividida SIEMPRE revisa.
        viewModel.setSplitConfig(type = "EQUALPARTS", numberOfParts = 2)
        every { terminalPaymentService.pendienteDeLaVenta("orden-dividida") } returns "r-parte-a"
        every { terminalPaymentService.contextoDe("r-parte-a") } returns
            pendiente("r-parte-a", "orden-dividida", haceMin = 3, centavos = 25_000)
        coEvery { terminalPaymentService.resolveOutcome("r-parte-a") } returns TerminalPaymentResult.Success(paymentId = "pay-parte-a")

        viewModel.startPaymentFlow(cuentaDe(50_000), resumeOrderId = "orden-dividida")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertEquals("la parte B cobra \$250, igual que la A", 25_000, espera.totalAmount)
        assertTrue("B espera a A, pero como REVISIÓN aunque el importe sea igual", espera.fromPreviousSale)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        assertFalse("B no queda pagada sin pasar su tarjeta", viewModel.state.value is PaymentFlowState.Success)
        assertEquals("El cobro anterior sí se había realizado", viewModel.previousChargeResolved.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 el encabezado de un pendiente de ESTA venta no adoptado dice de esta venta, tambien tras consultar`() = runTest {
        // Es de esta orden (otra parte, o sin importe registrado): decir «de otra venta» sería falso.
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-sin-importe"
        every { terminalPaymentService.contextoDe("r-sin-importe") } returns
            pendiente("r-sin-importe", "order-1", haceMin = 3, centavos = null)
        coEvery { terminalPaymentService.resolveOutcome("r-sin-importe") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-sin-importe")
        val esperado = "Quedó un cobro sin confirmar de esta venta. ${CardChargeDecision.UNDETERMINED_MESSAGE}"

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals(esperado, (viewModel.state.value as PaymentFlowState.Undetermined).message)
        viewModel.recheckCardCharge()
        advanceUntilIdle()

        val tras = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue(tras.fromPreviousSale)
        assertEquals("la consulta conserva el encabezado, sin repetir la instrucción", esperado, tras.message)
    }

    // MARK: - hz:9934d7f6:D2: la terminal que vuelve se ve sola. Quién la corre (el aviso, sólo mientras se ve): TerminalQueVuelvePantallaTest.

    private val sinTerminales = TerminalListResult.Success(emptyList())
    private val unaTerminal = TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1")))
    private val eligiendoTerminal get() = viewModel.state.value as PaymentFlowState.SelectingTerminal

    @Test
    fun `D2 la terminal vuelve con las formas de pago a la vista, se ofrece sola y sin parpadear`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any(), any()) } returnsMany
            listOf(sinTerminales, sinTerminales, TerminalListResult.Error("se cortó"), unaTerminal)
        val vistas = mutableListOf<PaymentFlowViewModel.TerminalAvailability>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.terminalAvailability.collect { vistas += it } }
        viewModel.startPaymentFlow(cardCart())
        runCurrent()
        assertEquals("montaje: sin terminales", PaymentFlowViewModel.TerminalAvailability.NONE, viewModel.terminalAvailability.value)
        vistas.clear()

        val busqueda = backgroundScope.launch { viewModel.esperarQueVuelvaUnaTerminal() }
        advanceTimeBy(15_001)

        assertEquals(listOf(PaymentFlowViewModel.TerminalAvailability.AVAILABLE), vistas)
        assertEquals("t1", viewModel.onlineTerminals.value.single().terminalId)
        assertTrue("ya la encontró: deja de preguntar", busqueda.isCompleted)
        // La del arranque y las tres que siguen, todas de fondo: ninguna abre un aviso de permiso que nadie pidió.
        coVerify(exactly = 1) { terminalPaymentService.fetchOnlineTerminals(background = true, sinOpinar = false) }
        coVerify(exactly = 3) { terminalPaymentService.fetchOnlineTerminals(background = true, sinOpinar = true) }
    }

    @Test
    fun `D2 en «Seleccionar terminal» el aviso se quita solo cuando la terminal vuelve`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any(), any()) } returnsMany listOf(unaTerminal, sinTerminales, unaTerminal)
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertEquals("montaje: sin terminales", "No hay terminales conectadas", eligiendoTerminal.sinLista)

        backgroundScope.launch { viewModel.esperarQueVuelvaUnaTerminal() }
        advanceTimeBy(5_001)

        assertNull(eligiendoTerminal.sinLista)
        assertEquals("t1", viewModel.onlineTerminals.value.single().terminalId)
    }

    @Test
    fun `D2 a los 5 minutos de reloj deja de preguntar, aunque la red vaya lenta`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any(), any()) } coAnswers { delay(3_000); sinTerminales }
        viewModel.startPaymentFlow(cardCart())
        advanceTimeBy(3_001)
        val desde = testScheduler.currentTime

        viewModel.esperarQueVuelvaUnaTerminal()

        assertEquals(5 * 60_000L, testScheduler.currentTime - desde)
        assertEquals(PaymentFlowViewModel.TerminalAvailability.NONE, viewModel.terminalAvailability.value)
    }

    @Test
    fun `D2 el error que pidió ver la cajera con «Reintentar» no lo borra la búsqueda callada`() = runTest {
        var van = 0
        coEvery { terminalPaymentService.fetchOnlineTerminals(any(), any()) } coAnswers {
            when (++van) { 1 -> unaTerminal; 2 -> sinTerminales; 3 -> TerminalListResult.Error("Error al buscar terminales (429)"); else -> unaTerminal }
        }
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        viewModel.retry()
        runCurrent()
        assertEquals("montaje", "Error al buscar terminales (429)", eligiendoTerminal.sinLista)

        backgroundScope.launch { viewModel.esperarQueVuelvaUnaTerminal() }
        advanceTimeBy(5_001)

        assertEquals("Error al buscar terminales (429)", eligiendoTerminal.sinLista)
    }

    @Test
    fun `D2 una pregunta callada que contesta tarde no pisa a la de «Reintentar»`() = runTest {
        val tardia = CompletableDeferred<TerminalListResult>()
        var van = 0
        coEvery { terminalPaymentService.fetchOnlineTerminals(any(), any()) } coAnswers {
            when (++van) { 1 -> unaTerminal; 3 -> tardia.await(); else -> sinTerminales }
        }
        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        backgroundScope.launch { viewModel.esperarQueVuelvaUnaTerminal() }
        advanceTimeBy(5_001) // la callada sale y se queda esperando
        viewModel.retry()
        runCurrent()
        tardia.complete(unaTerminal)
        runCurrent()

        assertEquals("No hay terminales conectadas", eligiendoTerminal.sinLista)
    }

    @Test
    fun `P1 una revision vieja que contesta tarde no pisa el aviso de la nueva`() = runTest {
        // «No hay terminales» → «Reintentar» vuelve a revisar mientras la primera consulta sigue colgada. La vieja contesta
        // DESPUÉS: su «SÍ pasó» describe una lista que ya cambió y no puede tapar el aviso vigente.
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returnsMany listOf(
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1"))), // sonda al arrancar
            TerminalListResult.Success(emptyList()),                                                     // «No hay terminales»
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1"))), // «Reintentar»
        )
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returnsMany listOf(
            listOf(pendiente("r-uno", "orden-7", haceMin = 2)),
            listOf(pendiente("r-dos", "orden-8", haceMin = 1)),
        )
        val primera = CompletableDeferred<TerminalPaymentResult>()
        coEvery { terminalPaymentService.resolveOutcome("r-uno") } coAnswers { primera.await() }
        coEvery { terminalPaymentService.resolveOutcome("r-dos") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-dos")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        // Paridad con iOS (26-sep): sin terminales se dice DENTRO de la selección, con las líneas ámbar encima.
        assertEquals("montaje: sin terminales", "No hay terminales conectadas",
            (viewModel.state.value as? PaymentFlowState.SelectingTerminal)?.sinLista)
        viewModel.retry()
        runCurrent()
        assertEquals("r-dos", viewModel.avisoDeOtroCobro.value?.requestId)

        primera.complete(TerminalPaymentResult.Success(paymentId = "pay-uno"))
        advanceUntilIdle()

        val aviso = viewModel.avisoDeOtroCobro.value!!
        assertEquals("la revisión vieja no manda", "r-dos", aviso.requestId)
        assertFalse(aviso.yaCobrado)
    }

    @Test
    fun `P1 el pendiente de otra venta que CONSTA como no cobrado deja de avisarse`() = runTest {
        // El más nuevo consta como NO cobrado (Error): se calla, y el aviso pasa al siguiente que sigue en duda.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            pendiente("r-no-cobrado", "orden-8", haceMin = 1),
            pendiente("r-en-duda", "orden-7", haceMin = 2),
        )
        coEvery { terminalPaymentService.resolveOutcome("r-no-cobrado") } returns
            TerminalPaymentResult.Error("El cobro fue rechazado. No se cobró la tarjeta.")
        coEvery { terminalPaymentService.resolveOutcome("r-en-duda") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-en-duda")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertEquals("r-en-duda", viewModel.avisoDeOtroCobro.value?.requestId)
    }

    @Test
    fun `P1 un cobro SIN orden con un pendiente de otra venta sale y se avisa`() = runTest {
        // Cobro rápido (importe tecleado): no hay orden que cercar. Controlador: sólo aviso, sin espera extra.
        every { terminalPaymentService.pendientesDeOtrasVentas(null) } returns listOf(pendiente("r-viejo", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-viejo") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-viejo")
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "pay-rapido", requestId = "req-rapido")
        val importeSuelto = CartState(
            items = listOf(CartItem(id = "suelto", type = CartItemType.CustomAmount, name = "Importe", unitPrice = 1500)),
        )

        viewModel.startPaymentFlow(importeSuelto)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertTrue("sin orden no hay venta que esperar", viewModel.state.value is PaymentFlowState.SelectingTerminal)
        assertEquals("r-viejo", viewModel.avisoDeOtroCobro.value?.requestId)
        verify { terminalPaymentService.pendienteDeLaVenta(null) }

        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        coVerify(exactly = 1) {
            terminalPaymentService.sendPaymentToTerminal(
                terminalId = "t1", amountCents = 1500, tipCents = 0, rating = null, orderId = null, processedByStaffId = any(),
            )
        }
        assertEquals("pay-rapido", (viewModel.state.value as PaymentFlowState.Success).paymentId)
    }

    // --- Ronda 4 (26-sep, paridad con iOS): el «SÍ pasó» no se pierde; la propina pasa por la misma puerta ---

    @Test
    fun `P1 un SI paso que el cajero no ha cerrado no lo borra otra revision`() = runTest {
        // H2 (26-sep): la consulta que prueba el cobro ya NO suelta su entrada: la MARCA en disco. La revisión siguiente la
        // lee marcada, no la vuelve a consultar, y el «SÍ pasó» sigue. Sólo «Entendido» de ESE cobro la quita del disco.
        // (Con el disco REAL, venta nueva y reinicio: `AvisoDuraderoDeOtrasVentasTest`.)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returnsMany listOf(
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1"))), // sonda al arrancar
            TerminalListResult.Success(emptyList()),                                                     // «No hay terminales»
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1"))), // «Reintentar»
        )
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returnsMany listOf(
            listOf(pendiente("r-cobrado", "orden-7", haceMin = 2)),                 // al instante: todavía en duda
            listOf(pendiente("r-cobrado", "orden-7", haceMin = 2, cobrado = true)), // de ahí en adelante: la consulta lo marcó
        )
        coEvery { terminalPaymentService.resolveOutcome("r-cobrado") } returns TerminalPaymentResult.Success(paymentId = "pay-7")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        // Paridad con iOS (26-sep): sin terminales se dice DENTRO de la selección — la pantalla de error tapaba este aviso.
        assertEquals("montaje: sin terminales", "No hay terminales conectadas",
            (viewModel.state.value as? PaymentFlowState.SelectingTerminal)?.sinLista)
        assertTrue("montaje: la revisión probó el cobro", viewModel.avisoDeOtroCobro.value!!.yaCobrado)

        viewModel.retry() // vuelve a la selección de terminal: otra revisión
        assertEquals("al instante, desde el disco", "r-cobrado", viewModel.avisoDeOtroCobro.value?.requestId)
        advanceUntilIdle()

        val aviso = viewModel.avisoDeOtroCobro.value
        assertEquals("el «SÍ pasó» sigue en pantalla", "r-cobrado", aviso?.requestId)
        assertTrue(aviso!!.yaCobrado)
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("r-cobrado") } // lo probado no se vuelve a consultar

        viewModel.descartarAvisoDeOtroCobro("r-cobrado") // «Entendido»
        verify(exactly = 1) { terminalPaymentService.reconocerCobro("r-cobrado") }
    }

    // --- Lote final (26-sep): H7 el aviso vence con la pantalla abierta · M-5 título · B7b-5 sin red ---

    @Test
    fun `P1 una duda sin resolver sigue en el aviso pasados los 10 min y no se republica en bucle`() = runTest {
        // Reloj VIRTUAL: la pantalla se abre con una duda de 9 min 55 s y se queda abierta. Una duda NO se esconde por reloj:
        // sigue hasta que alguien la resuelva (un cobro de tarjeta sin resolver no puede desaparecer de la vista del cajero).
        val base = System.currentTimeMillis()
        viewModel.reloj = { base + testScheduler.currentTime }
        var lecturas = 0
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } answers {
            lecturas++
            listOf(ContextoDeCobro("r-casi", "v", "t1", "orden-7", 1500, 0, desdeMillis = base - (10 * 60_000L - 5_000)))
        }
        coEvery { terminalPaymentService.resolveOutcome("r-casi") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-casi")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertEquals("montaje: se avisa", "r-casi", viewModel.avisoDeOtroCobro.value?.requestId)

        advanceTimeBy(11 * 60_000L); runCurrent()
        assertEquals("a los 11 min la duda sigue", "r-casi", viewModel.avisoDeOtroCobro.value?.requestId)
        val lecturasA = lecturas
        advanceTimeBy(30 * 60_000L); runCurrent()
        assertEquals("sin cobros que vencen no hay temporizador: no se relee en bucle", lecturasA, lecturas)
        assertEquals("y la duda sigue ahí", "r-casi", viewModel.avisoDeOtroCobro.value?.requestId)

        assertTrue(viewModel.state.value is PaymentFlowState.SelectingTerminal)
        coVerify(exactly = 1) { terminalPaymentService.resolveOutcome("r-casi") } // el aviso no consulta la red
        verify(exactly = 0) { terminalPaymentService.reconocerCobro(any()) }        // ni borra nada del disco
        verify(exactly = 0) { terminalPaymentService.soltarLlaveSiEs(any()) }
    }

    @Test
    fun `H7 un SI paso vence a los 10 min como las dudas`() = runTest {
        // Founder, 26-sep: el «SÍ pasó» sigue la MISMA ventana que las dudas y nunca es pegajoso (reemplaza «hasta Entendido»).
        val base = System.currentTimeMillis()
        viewModel.reloj = { base + testScheduler.currentTime }
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            ContextoDeCobro("r-si", "v", "t1", "orden-7", 1500, 0, desdeMillis = base - (10 * 60_000L - 5_000), cobrado = true),
        )

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        runCurrent()
        assertTrue("montaje: se ve el «SÍ pasó»", viewModel.avisoDeOtroCobro.value!!.yaCobrado)

        advanceTimeBy(4_000); runCurrent()
        assertEquals("a los 9:59 sigue", "r-si", viewModel.avisoDeOtroCobro.value?.requestId)
        advanceTimeBy(2_000); runCurrent()
        assertNull("a los 10:01 se calla, con la pantalla abierta, sin tocar nada", viewModel.avisoDeOtroCobro.value)
        coVerify(exactly = 0) { terminalPaymentService.resolveOutcome(any()) } // lo probado no se vuelve a consultar
    }

    @Test
    fun `I-2 el SI paso no tapa la duda nueva - se ven las dos lineas`() = runTest {
        // Re-revisión (I-2): el «SÍ pasó» ocupaba la ÚNICA línea y tapaba la duda nueva de otra venta — la única protección
        // contra volver a cobrarla.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(
            pendiente("r-duda", "orden-9", haceMin = 1),
            pendiente("r-si", "orden-7", haceMin = 3, cobrado = true),
        )
        coEvery { terminalPaymentService.resolveOutcome("r-duda") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-duda")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertEquals("r-si", viewModel.avisoDeOtroCobro.value?.requestId)
        assertTrue(viewModel.avisoDeOtroCobro.value!!.yaCobrado)
        assertEquals("y debajo, la duda vigente más nueva", "r-duda", viewModel.segundoAviso.value?.requestId)
        assertFalse(viewModel.segundoAviso.value!!.yaCobrado)
    }

    @Test
    fun `N3 la revision no oculta un cobro que ya consta aunque su propia consulta diga que no`() = runTest {
        // Codex r2 (N3): la consulta de la revisión vio «no se cobró», pero mientras otro escritor probó que SÍ pasó. La
        // publicación filtraba por el negativo de su consulta y escondía una entrada ya confirmada. El positivo gana.
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returnsMany listOf(
            listOf(pendiente("r-a", "orden-7", haceMin = 2)),
            listOf(pendiente("r-a", "orden-7", haceMin = 2, cobrado = true)),
        )
        coEvery { terminalPaymentService.resolveOutcome("r-a") } returns
            TerminalPaymentResult.Error("No se confirmó el cobro en 30 s.")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        assertEquals("r-a", viewModel.avisoDeOtroCobro.value?.requestId)
        assertTrue(viewModel.avisoDeOtroCobro.value!!.yaCobrado)
    }

    @Test
    fun `M-5 el titulo dice anterior solo cuando el cobro es de OTRA venta`() = runTest {
        // «Cobro anterior sin confirmar» encima de «Quedó un cobro sin confirmar de esta venta.» se contradecía.
        stubOrderCreation()
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns "r-de-esta"
        coEvery { terminalPaymentService.resolveOutcome(any()) } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-de-esta")

        viewModel.startPaymentFlow(cardCart(), resumeOrderId = "order-1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertTrue("montaje: revisión de ESTA venta", (viewModel.state.value as PaymentFlowState.Undetermined).fromPreviousSale)
        assertFalse("de esta venta: «Cobro sin confirmar»", viewModel.revisaCobroDeOtraVenta())

        viewModel.startPaymentFlow(cardCart())
        every { terminalPaymentService.pendienteDeLaVenta(any()) } returns null
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.revisarCobroDeOtraVenta("r-otra")
        advanceUntilIdle()
        assertTrue("de otra venta: «Cobro anterior sin confirmar»", viewModel.revisaCobroDeOtraVenta())
    }

    /**
     * D37 (ensayo general F2, D3 12-nov): una mesa abierta con internet, el cobro abierto con internet, se corta y «Cobrar con
     * terminal» dice «Cobra en efectivo…». «Cancelar» (o Esc) cerraba TODO el cobro; al volver a «Pagar» sin internet la cuenta ya
     * no se podía leer al día y el efectivo se negaba. Ahora regresa a elegir método con el MISMO cobro, donde está el efectivo.
     */
    @Test
    fun `P1 sin red Cancelar en la lista de terminales regresa a elegir metodo con el mismo cobro`() = runTest {
        sesionDeMesa.start(mesaCobrando())
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Error("Error de conexión", sinRed = true)
        val cobradas = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(cobradas), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 30000, retenido = null)

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "mesa-5", type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 30000),
        )), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals(PaymentFlowViewModel.TARJETA_SIN_RED, (viewModel.state.value as PaymentFlowState.SelectingTerminal).sinLista)

        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertFalse("no sale del cobro", viewModel.debeSalir.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(30000), viewModel.state.value)
        // Y el efectivo de la pantalla sale a la cuenta de la mesa, como si nunca se hubiera tocado la terminal.
        viewModel.confirmCashPreset(tenderedCents = 30000)
        advanceUntilIdle()
        assertEquals(listOf("orden-de-la-mesa"), cobradas)
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    /** D37: con red, un error del SERVIDOR al traer la lista no promete efectivo: «Cancelar» sale del cobro como siempre. */
    @Test
    fun `D37 con un error del servidor en la lista Cancelar sigue saliendo del cobro`() = runTest {
        sesionDeMesa.start(mesaCobrando())
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Error("Error al buscar terminales (503)")

        viewModel.startPaymentFlow(CartState(items = listOf(
            CartItem(id = "mesa-5", type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 30000),
        )), mesa = viewModel.mesaPorCobrar())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        viewModel.cancelarVenta()
        advanceUntilIdle()

        assertTrue("regresa a la cuenta", viewModel.debeSalir.value)
    }

    @Test
    fun `B7b-5 sin red la seleccion de terminal dice que la tarjeta necesita internet y conserva el aviso`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Error("Error de conexión", sinRed = true)
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-otra", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-otra") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-otra")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("no es «Error en el pago»: $estado", estado is PaymentFlowState.SelectingTerminal)
        assertEquals("estado sin red", PaymentFlowViewModel.TARJETA_SIN_RED, (estado as PaymentFlowState.SelectingTerminal).sinLista)
        assertEquals("la línea ámbar de la otra venta sigue, desde el disco", "r-otra", viewModel.avisoDeOtroCobro.value?.requestId)
        assertEquals(
            "Sin conexión: el cobro con tarjeta necesita internet. Cobra en efectivo o espera a que vuelva la red.",
            PaymentFlowViewModel.TARJETA_SIN_RED,
        )

        // «Reintentar» con la red de vuelta: la lista.
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1")))
        viewModel.retry()
        advanceUntilIdle()

        val conRed = viewModel.state.value as PaymentFlowState.SelectingTerminal
        assertNull(conRed.sinLista)
        assertEquals(listOf("t1"), viewModel.onlineTerminals.value.map { it.terminalId })
    }

    @Test
    fun `N6 un error del SERVIDOR al traer las terminales no esconde el aviso de otras ventas`() = runTest {
        // Codex r2 (N6): el error del servidor cambiaba a la pantalla de error y escondía la línea ámbar. Se dice igual, en
        // lugar de la lista, con «Reintentar», y el aviso sigue arriba.
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Error("Error al buscar terminales (503)")
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-otra", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-otra") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-otra")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val estado = viewModel.state.value as PaymentFlowState.SelectingTerminal
        assertEquals("Error al buscar terminales (503)", estado.sinLista)
        assertEquals("la línea ámbar sigue a la vista", "r-otra", viewModel.avisoDeOtroCobro.value?.requestId)
    }

    @Test
    fun `P1 con propina el pendiente de ESTA venta tambien frena la tarjeta`() = runTest {
        // Con la pantalla de propina encendida (lo normal en el ICP) la tarjeta pasa por la MISMA puerta: se elige la
        // propina y después el método. Espera como revisión, con el total que incluye la propina.
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        every { terminalPaymentService.pendienteDeLaVenta("orden-propina") } returns "r-propina-esta"

        viewModel.startPaymentFlow(cuentaDe(5_000), resumeOrderId = "orden-propina")
        assertTrue("montaje: pide propina", viewModel.state.value is PaymentFlowState.CollectingTip)
        viewModel.submitTip(750)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()

        val espera = viewModel.state.value as PaymentFlowState.Undetermined
        assertTrue(espera.fromPreviousSale)
        assertTrue(espera.message, espera.message.startsWith("Quedó un cobro sin confirmar de esta venta."))
        assertEquals("el total incluye la propina", 5_750, espera.totalAmount)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 con propina el pendiente de otra venta no frena y se avisa`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        every { terminalPaymentService.pendientesDeOtrasVentas(any()) } returns listOf(pendiente("r-propina-otra", "orden-7", haceMin = 2))
        coEvery { terminalPaymentService.resolveOutcome("r-propina-otra") } returns
            TerminalPaymentResult.Undetermined(CardChargeDecision.UNDETERMINED_MESSAGE, "r-propina-otra")

        viewModel.startPaymentFlow(cardCart())
        assertTrue("montaje: pide propina", viewModel.state.value is PaymentFlowState.CollectingTip)
        viewModel.submitTip(750)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        assertEquals("el aviso sale al instante", "r-propina-otra", viewModel.avisoDeOtroCobro.value?.requestId)
        advanceUntilIdle()

        assertTrue("la otra venta no frena la tarjeta", viewModel.state.value is PaymentFlowState.SelectingTerminal)
        assertEquals("y el aviso sigue tras la revisión", "r-propina-otra", viewModel.avisoDeOtroCobro.value?.requestId)
    }

    @Test
    fun `los textos del aviso dicen la antiguedad como la TPV y nunca un importe inventado`() {
        val ahora = 1_000_000_000L
        assertEquals(
            "Quedó un cobro de \$15.00 sin confirmar hace unos segundos en otra venta. Si es esta misma venta, no la cobres otra vez.",
            PaymentFlowViewModel.textoCobroSinConfirmar(1500, ahora - 30_000, ahora),
        )
        assertTrue(PaymentFlowViewModel.textoCobroSinConfirmar(1500, ahora - 5 * 60_000, ahora).contains(" hace 5 min "))
        assertTrue(PaymentFlowViewModel.textoCobroSinConfirmar(1500, ahora - 125 * 60_000, ahora).contains(" hace 2 h "))
        // Un reloj que se movió hacia atrás nunca da una antigüedad negativa.
        assertTrue(PaymentFlowViewModel.textoCobroSinConfirmar(1500, ahora + 60_000, ahora).contains(" hace unos segundos "))
        // Sin importe ni antigüedad no se inventa ninguno de los dos.
        assertEquals(
            "Quedó un cobro sin confirmar en otra venta. Si es esta misma venta, no la cobres otra vez.",
            PaymentFlowViewModel.textoCobroSinConfirmar(null, null, ahora),
        )
        assertEquals(
            "El cobro de \$15.00 de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.",
            PaymentFlowViewModel.textoCobroQueSiPaso(1500),
        )
        assertEquals(
            "El cobro de otra venta SÍ pasó. Si es esta misma venta, no la cobres otra vez.",
            PaymentFlowViewModel.textoCobroQueSiPaso(null),
        )
        assertFalse(PaymentFlowViewModel.textoCobroQueSiPaso(0).contains("\$0.00"))
    }

    // MARK: - Etapa 3 del KDS (3.5), ronda 4 de la Task 6 (N-I1): sólo el toque EXPLÍCITO sobre la libreta la resuelve

    /** La comanda X de OTRA venta que no salió: en la libreta, con su papel de respaldo (Barra) y su fila por WiFi. */
    private val planBarraDeX = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_x"))))
    private val comandaX = EstadoDeComanda.NoSalio(
        estaciones = listOf("Barra"),
        causa = "La impresora no respondió.",
        orderNumber = "XXXX",
        trabajo = com.avoqado.pos.printing.data.TrabajoPendiente(
            planes = listOf(planBarraDeX),
            config = com.avoqado.pos.printing.routing.KitchenDeliveryPolicy.conRespaldo(configConBarraSoloPantalla, listOf("st_barra")),
            orderNumber = "XXXX", orderType = "En tienda", serverName = null, comboNames = emptyMap(),
            venueId = "venue-1", orderId = "order-x",
        ),
    )

    /**
     * 🔴 N-I1: el toast «Reintentando la comanda» de la venta S se cierra SOLO a los 2.6 s (no tiene botones). Si ese
     * cierre llegaba a «Ya la canté», soltaba la libreta Y cerraba las entregas de X — una comanda que NADIE resolvió:
     * con la impresora caída, X no quedaba en ningún lado. Un cierre que no es sobre la libreta sólo OCULTA.
     */
    @Test
    fun `P1 cerrar el aviso Reintentando de OTRA venta no suelta la libreta ni cierra las entregas de X`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        laImpresoraFallaSiempre()
        completarCobroEnEfectivo()
        assertTrue(viewModel.comandaInsistiendo.value is EstadoDeComanda.Insistiendo)
        assertEquals("el «Reintentando» tapó la que se está leyendo", comandaX, avisoEnPantalla())

        viewModel.ocultarInsistiendo()

        assertEquals("XXXX", storeDePendientes.pendiente.value?.orderNumber)
        coVerify(exactly = 0) { entregaPorWifi.quitarPapel(any(), any(), any()) }
    }

    /**
     * P1 D1 (Codex r1 #4): los cursos de mostrador salen uno tras otro con el MISMO folio. Si un curso no salió (está en la
     * libreta) y otro de la misma venta sí sale, ese `Salio` no prueba nada sobre el primero: antes `limpiar()` lo borraba
     * de la libreta y la cocina nunca recibía ese curso.
     */
    @Test
    fun `P1 D1 el Salio de un curso no borra de la libreta otro curso de la misma venta que no salio`() = runTest {
        val cursoQueNoSalio = comandaX.copy(
            orderNumber = "AAAA",
            trabajo = comandaX.trabajo!!.copy(orderNumber = "AAAA", orderId = "order-AAAA"),
        )
        assertTrue(storeDePendientes.guardar(cursoQueNoSalio))
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery { comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-AAAA")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-A", receiptAccessKey = null))

        viewModel.startPaymentFlow(cartConUnProducto())
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()

        assertEquals("el curso que no salió se borró de la libreta", listOf("AAAA"), storeDePendientes.pendientes.value.map { it.orderNumber })
    }

    /**
     * P1 D1 (Codex r5 #1): el botón «Ya la canté» tacha el aviso que la pantalla PINTÓ. Si otra comanda llegó a la
     * libreta entre que se pintó y el toque, antes se tachaba la nueva (sin haber salido) y la cantada seguía viva.
     */
    @Test
    fun `P1 D1 Ya la cante tacha el aviso que se pinto aunque haya llegado otra comanda`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        advanceUntilIdle()
        val pintado = avisoEnPantalla()
        assertEquals(comandaX, pintado)
        val otra = comandaX.copy(orderNumber = "YYYY", trabajo = comandaX.trabajo!!.copy(orderNumber = "YYYY", orderId = "order-y"))
        assertTrue(storeDePendientes.guardar(otra)) // llega justo antes del toque

        yaLaCante(pintado)

        assertEquals("se tachó la comanda que nadie cantó", listOf("YYYY"), storeDePendientes.pendientes.value.map { it.orderNumber })
    }

    /** Lo que pinta la pantalla del cobro (ver `PaymentFlowScreen`): la que no salió y la persona tiene enfrente, o el «Reintentando». */
    private fun avisoEnPantalla(): EstadoDeComanda? = with(viewModel.avisosDeComanda) {
        reloj = { horaDelToque }
        laQueSeVe(avisos.value)?.also(::seEnseno) ?: viewModel.comandaInsistiendo.value
    }
    private var horaDelToque = 10_000L

    /** «Ya la canté» sobre el aviso [pintado], cuando ya dio tiempo de leerlo (un doble toque no cuenta). */
    private fun yaLaCante(pintado: EstadoDeComanda? = avisoEnPantalla()) = cerrar(pintado) { viewModel.avisosDeComanda.yaLaCante(it) }
    private fun ocultarAviso(pintado: EstadoDeComanda? = avisoEnPantalla()) = cerrar(pintado) { viewModel.avisosDeComanda.ocultar(it) }
    private fun cerrar(pintado: EstadoDeComanda?, noSalio: (EstadoDeComanda.NoSalio) -> Unit) {
        horaDelToque += 1_000
        if (pintado is EstadoDeComanda.NoSalio) noSalio(pintado) else viewModel.ocultarInsistiendo()
    }

    private fun otraComanda(folio: String) =
        comandaX.copy(orderNumber = folio, trabajo = comandaX.trabajo!!.copy(orderNumber = folio, orderId = "order-$folio"))

    /**
     * hz:4268d38a:D2. La cajera lee la XXXX y va a cantarla; mientras, falla la YYYY. Si el aviso cambiaba solo a la nueva, al volver
     * tocaba «Ya la canté» sin releer y tachaba la que nadie cantó: cocina nunca la recibía.
     */
    @Test
    fun `P1 D2 una comanda que falla despues no le quita el lugar a la que se esta leyendo`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        advanceUntilIdle()
        assertEquals(comandaX, avisoEnPantalla())

        assertTrue(storeDePendientes.guardar(otraComanda("YYYY")))
        advanceUntilIdle()

        assertEquals("el aviso cambió solo a la nueva", comandaX, avisoEnPantalla())
        yaLaCante(avisoEnPantalla()) // toca sin releer
        advanceUntilIdle()
        assertEquals("se tachó la que nadie cantó", listOf("YYYY"), storeDePendientes.pendientes.value.map { it.orderNumber })
    }

    /** hz:4268d38a:D2. Lo mismo con un «No salió» que no se puede reimprimir (sin trabajo): espera su turno, y no se pierde. */
    @Test
    fun `P1 D2 un aviso sin trabajo de otra venta tampoco le quita el lugar a la que se esta leyendo`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        advanceUntilIdle()
        assertEquals(comandaX, avisoEnPantalla()) // la está leyendo
        val sinImpresora = EstadoDeComanda.NoSalio(estaciones = listOf("Postres"), causa = "sin impresora", orderNumber = "ZZZZ")

        viewModel.aplicarEstadoDeComanda(sinImpresora, "ZZZZ")
        advanceUntilIdle()

        assertEquals("el aviso cambió solo a la nueva", comandaX, avisoEnPantalla())
        yaLaCante(avisoEnPantalla())
        advanceUntilIdle()
        assertEquals("el único rastro de la ZZZZ se perdió", sinImpresora, avisoEnPantalla())
    }

    /** hz:4268d38a:D2. La que se lee por fin sale sola: la otra no hereda sus botones sin que la cajera se entere. */
    @Test
    fun `P1 D2 si la que se esta leyendo sale sola se avisa antes de ensenar la otra`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        assertTrue(storeDePendientes.guardar(otraComanda("YYYY")))
        advanceUntilIdle()
        assertEquals(comandaX, avisoEnPantalla())

        storeDePendientes.soltarSi(comandaX.trabajo!!)
        advanceUntilIdle()

        val avisos = viewModel.avisosDeComanda
        assertEquals(comandaX, avisos.laQueSeFue(avisos.avisos.value))
        avisos.verLaQueFalta()
        assertNull(avisos.laQueSeFue(avisos.avisos.value))
        assertEquals("YYYY", (avisoEnPantalla() as EstadoDeComanda.NoSalio).orderNumber)
    }

    /** hz:4268d38a:D2. Los que no se pueden reimprimir no se pisan entre sí, y empezar otra venta no los borra: son su único rastro. */
    @Test
    fun `P1 D2 dos avisos sin trabajo se ensenan los dos, uno por uno, aunque empiece otra venta`() = runTest {
        fun sinImpresora(folio: String) = EstadoDeComanda.NoSalio(listOf("Postres"), "sin impresora", folio)
        viewModel.aplicarEstadoDeComanda(sinImpresora("AAAA"), "AAAA")
        viewModel.aplicarEstadoDeComanda(sinImpresora("BBBB"), "BBBB")
        viewModel.aplicarEstadoDeComanda(sinImpresora("BBBB"), "BBBB") // el mismo otra vez: no hay dos que cantar
        viewModel.startPaymentFlow(cartConUnProducto())
        advanceUntilIdle()

        assertEquals(sinImpresora("AAAA"), avisoEnPantalla())
        yaLaCante()
        advanceUntilIdle()
        assertEquals(sinImpresora("BBBB"), avisoEnPantalla())
        ocultarAviso()
        advanceUntilIdle()
        assertNull(avisoEnPantalla())
    }

    /**
     * P2 D1 (Codex r6 #2): ocultar un curso no esconde el aviso de OTRO curso de la misma venta. Los cursos comparten folio;
     * antes se ocultaba por folio y, cuando el curso oculto salía, el otro seguía sin aviso aunque nadie lo ocultó.
     */
    @Test
    fun `P2 D1 ocultar un curso no esconde el aviso de otro curso del mismo folio`() = runTest {
        val cursoA = comandaX
        val cursoB = comandaX.copy(estaciones = listOf("Cocina"), trabajo = comandaX.trabajo!!.copy(orderType = "En tienda · Plato fuerte"))
        assertTrue(storeDePendientes.guardar(cursoA))
        assertTrue(storeDePendientes.guardar(cursoB))
        advanceUntilIdle()
        assertEquals(cursoA, avisoEnPantalla())

        ocultarAviso(avisoEnPantalla()) // el que se pintó
        advanceUntilIdle()
        assertEquals("el aviso del curso B se quedó escondido", cursoB, avisoEnPantalla())
        assertEquals("ocultar no resuelve nada", listOf(cursoA, cursoB), storeDePendientes.pendientes.value)
    }

    /** El cierre solo del toast (y Atrás / tocar fuera) va a `ocultarAvisoDeComanda`: la libreta y sus filas quedan. */
    @Test
    fun `P1 ocultar el aviso Reintentando no toca la libreta - su reloj y el del replay siguen`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        laImpresoraFallaSiempre()
        completarCobroEnEfectivo()

        viewModel.ocultarInsistiendo()

        assertEquals(comandaX, storeDePendientes.pendiente.value)
        coVerify(exactly = 0) { entregaPorWifi.quitarPapel(any(), any(), any()) }
    }

    /** «Ya la canté» sobre el aviso de OTRA venta (sin trabajo: estación sin impresora) tampoco resuelve la libreta. */
    @Test
    fun `P1 Ya la cante sobre el aviso de otra venta no resuelve la comanda de la libreta`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        every { printConfigRepository.getCurrentConfig() } returns cocinaActivaConfig
        coEvery { comandaPrinter.printComandas(any(), cocinaActivaConfig, any(), any(), any(), any(), any(), any(), any()) } returns ComandaPrinter.Result(
            attempted = 1, printed = 0, skippedNoPrinter = 1, lastError = null,
            skippedStations = listOf("Cocina"), failedPlans = emptyList(),
        )
        completarCobroEnEfectivo()
        advanceUntilIdle()
        assertEquals("la más vieja va primero", comandaX, avisoEnPantalla())
        val deOtraVenta = viewModel.avisosDeComanda.avisos.value.single { it.trabajo == null }

        yaLaCante(deOtraVenta)

        assertEquals(listOf(comandaX), storeDePendientes.pendientes.value)
        coVerify(exactly = 0) { entregaPorWifi.quitarPapel(any(), any(), any()) }
    }

    // ── La MISMA apertura del cobro no lo reinicia (D3, 29-sep) ─────────────────────────────
    //
    // Caso medido en la Sunmi D3: cobrar en efectivo, ir a otra pestaña y volver a Cobrar. La
    // pantalla del cobro se vuelve a componer, relanza su efecto y `startPaymentFlow` arrancaba
    // un cobro NUEVO con lo que hubiera en el carrito — ya vacío tras cobrar —: «¿Cómo fue tu
    // experiencia?» otra vez y, dos pasos después, un cobro de $0.00 con «Efectivo $0» activo.
    // Girar la tablet hacía lo mismo. La apertura (una por cada «Cobrar») dice si es el mismo
    // cobro; si lo es, se sigue donde iba.

    @Test
    fun `P1 volver al MISMO cobro ya pagado no lo reinicia con el carrito vacio`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-apertura")))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "payment-apertura", receiptAccessKey = null))
        viewModel.startPaymentFlow(cartConUnProducto(), apertura = "apertura-1")
        viewModel.confirmCashCustom(1000)
        advanceUntilIdle()
        val pagado = viewModel.state.value
        assertTrue("la venta quedó cobrada: $pagado", pagado is PaymentFlowState.Success)

        // Vuelve a la pestaña: la pantalla relanza su efecto con el carrito que haya (vacío).
        viewModel.startPaymentFlow(CartState(), apertura = "apertura-1")
        advanceUntilIdle()

        assertEquals("el recibo sigue ahí; no nace un cobro de $0", pagado, viewModel.state.value)
    }

    @Test
    fun `P1 volver al MISMO cobro a medias sigue donde iba`() = runTest {
        viewModel.startPaymentFlow(cartConUnProducto(), apertura = "apertura-1")
        advanceUntilIdle()
        val enCurso = viewModel.state.value
        // La pantalla pregunta esto antes de repartir y arrancar: sin ello, un cobro dividido
        // volvía al importe completo al regresar de otra pestaña.
        assertTrue(viewModel.esElCobroEnCurso("apertura-1"))
        assertFalse(viewModel.esElCobroEnCurso("apertura-2"))

        viewModel.startPaymentFlow(CartState(), apertura = "apertura-1")
        advanceUntilIdle()

        assertEquals(enCurso, viewModel.state.value)
    }

    @Test
    fun `un Cobrar NUEVO si arranca otro cobro`() = runTest {
        viewModel.startPaymentFlow(cartConUnProducto(), apertura = "apertura-1")
        advanceUntilIdle()
        val primero = viewModel.state.value

        viewModel.startPaymentFlow(CartState(), apertura = "apertura-2")
        advanceUntilIdle()

        assertTrue("otra apertura es otro cobro: $primero → ${viewModel.state.value}", primero != viewModel.state.value)
    }

    // ── Los ajustes de un cobro se copian al empezarlo (pantalla del cliente F2, Task 4.2) ──────
    //
    // Desde la 4.1b el poll refresca los ajustes en segundo plano (y también ON_RESUME y la reconexión). Si el cobro los
    // leyera vivos, un refresco a media venta cambiaría los pasos o los porcentajes de la propina
    // con el cliente ya frente a ellos. Se copian al arrancar el cobro; el refresco sólo cuenta para el SIGUIENTE.

    @Test
    fun `un refresco a media venta no cambia los porcentajes`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = true, showTipScreen = true, tipSuggestions = listOf(10))
        viewModel.startPaymentFlow(cartConUnProducto(), apertura = "apertura-1")

        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = true, showTipScreen = true, tipSuggestions = listOf(5))

        val tip = customerDisplay.content.value as CustomerContent.Tip
        assertEquals("el cliente ve los porcentajes con que empezó el cobro", listOf(10), tip.options.map { it.percent })
        assertEquals(tipCentsForPercent(viewModel.currentTipPercentageBaseCents(), 10), tip.options[0].tipCents)
        // La hoja del cajero (`PaymentFlowScreen`) lee `viewModel.settings.tipSuggestions`: la misma copia.
        assertEquals(listOf(10), viewModel.settings.tipSuggestions)
    }

    @Test
    fun `el siguiente cobro usa lo nuevo`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = true, showTipScreen = true, tipSuggestions = listOf(10))
        viewModel.startPaymentFlow(cartConUnProducto(), apertura = "apertura-1")
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = true, tipSuggestions = listOf(5))

        // Volver de otra pestaña (misma apertura) es el MISMO cobro: conserva su copia.
        viewModel.startPaymentFlow(CartState(), apertura = "apertura-1")
        assertTrue(viewModel.state.value is PaymentFlowState.CollectingTip)
        assertEquals(listOf(10), viewModel.settings.tipSuggestions)

        // Un «Cobrar» nuevo toma copia nueva.
        viewModel.startPaymentFlow(cartConOtroProducto(), apertura = "apertura-2")

        val estado = viewModel.state.value
        assertTrue("el cobro nuevo pide la propina, fue $estado", estado is PaymentFlowState.CollectingTip)
        val tip = customerDisplay.content.value as CustomerContent.Tip
        assertEquals(listOf(5), tip.options.map { it.percent })
        assertEquals(listOf(5), viewModel.settings.tipSuggestions)
    }

    // ── D2 (30-nov, D3): un «Cobrar» nuevo por el mismo importe vuelve a pintar la pantalla del cliente ──────
    //
    // La X del cobro (`alSalirSinCobrar`) no toca el estado del ViewModel, que sobrevive en la pestaña. El carrito repinta
    // «Tu compra» al cerrar el cobro. El siguiente «Cobrar» por el mismo importe escribía el MISMO estado, el StateFlow no
    // emitía y el espejo no volvía a poner las estrellas: la caja decía «El cliente está calificando» y el cliente veía
    // «Tu compra».

    /** La X tal como la hacen `salirSinCobrar` y `CheckoutScreen.onCancel`: se cierra sin cobrar, el carrito repinta y la pantalla se va. */
    private fun salirConLaX(cart: CartState) {
        viewModel.alSalirSinCobrar()
        customerDisplay.showCart(cart)
        viewModel.quitarBotonesDelCliente()
        viewModel.alDesaparecer()
    }

    /** «Cobrar»: la pantalla de cobro se monta y arranca (hz:7fab3d27:D1: pinta el cobro que está a la vista). */
    private fun cobrar(cart: CartState, apertura: String) {
        viewModel.alAparecer()
        viewModel.startPaymentFlow(cart, apertura = apertura)
    }

    @Test
    fun `D2 un Cobrar nuevo por el mismo importe vuelve a poner la propina en la pantalla del cliente`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        cobrar(cartConImporteTecleado(), "apertura-1")
        salirConLaX(cartConImporteTecleado())

        cobrar(cartConImporteTecleado(), "apertura-2")

        assertTrue(viewModel.state.value is PaymentFlowState.CollectingTip)
        val visto = customerDisplay.content.value
        assertTrue("la caja espera la propina del cliente: él ve las opciones, vio $visto", visto is CustomerContent.Tip)
    }

    // ── «Ofrecer recibo» sale de la copia del cobro (pantalla del cliente F2, Task 4.4) ──────

    /** Founder, 25-dic: las estrellas salen ya pagado, junto al «Gracias», y la caja ya no espera al cliente antes de cobrar. */
    @Test
    fun `con Pedir calificacion prendida se cobra directo y el gracias trae el ticket por calificar`() = runTest {
        val vistos = mutableListOf<CustomerContent>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { customerDisplay.content.collect { vistos += it } }
        coEvery { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = "ticket-1"))
        fun cobra(ajustes: TpvSettings, apertura: String, cart: CartState = cartConImporteTecleado()): CustomerContent.Done {
            every { tpvSettingsRepository.getCurrentSettings() } returns ajustes
            viewModel.startPaymentFlow(cart, apertura = apertura)
            assertTrue("nada antes de cobrar: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.SelectingPaymentMethod)
            viewModel.confirmCashCustom(2000)
            advanceUntilIdle()
            return vistos.filterIsInstance<CustomerContent.Done>().last()
        }
        assertEquals("ticket-1", cobra(TpvSettings(showReviewScreen = true, showTipScreen = false), "a-1").ticketPorCalificar)
        assertNull("apagada no pregunta", cobra(TpvSettings(showReviewScreen = false, showTipScreen = false), "a-2").ticketPorCalificar)
        // hz:736a17d8:D1: quien compra sólo un paquete de clases todavía no recibe nada.
        assertNull("sólo un paquete", cobra(TpvSettings(showReviewScreen = true, showTipScreen = false), "a-3", soloUnPaquete).ticketPorCalificar)
        val conAgua = soloUnPaquete.copy(items = soloUnPaquete.items + cartConImporteTecleado().items)
        assertEquals("ticket-1", cobra(TpvSettings(showReviewScreen = true, showTipScreen = false), "a-4", conAgua).ticketPorCalificar)
        // Entrega a domicilio: enfrente está el repartidor. Con puro «Otro importe» el SERVIDOR no se entera del tipo; lo dice la caja.
        assertNull("entrega", cobra(TpvSettings(showReviewScreen = true, showTipScreen = false), "a-5", cartConImporteTecleado().copy(orderType = "DELIVERY")).ticketPorCalificar)
    }

    private val soloUnPaquete = CartState(items = listOf(CartItem(type = CartItemType.CreditPack("pack-1"), name = "10 clases", unitPrice = 1000)))

    /** hz:736a17d8:D1: la caja que cobra dice si ella pregunta, para que la terminal no pregunte lo mismo. */
    @Test
    fun `la caja avisa a la terminal que ella se encarga de la calificacion solo cuando de verdad la va a preguntar`() = runTest {
        val avisos = mutableListOf<Boolean?>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { avisos += arg<Boolean?>(11); TerminalPaymentResult.Error("Terminal timeout") }
        fun manda(prendida: Boolean, elClienteToca: Boolean, cart: CartState = cartConImporteTecleado()): Boolean? {
            every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = prendida, showTipScreen = false)
            customerDisplay.setPresenting(elClienteToca); customerDisplay.setCustomerCaptureEnabled(elClienteToca); customerDisplay.setTouchCapable(elClienteToca)
            val antes = avisos.size
            viewModel.startPaymentFlow(cart, apertura = "a-$antes")
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            viewModel.selectTerminalAndPay("t1")
            advanceUntilIdle()
            assertEquals(antes + 1, avisos.size)
            return avisos.last()
        }
        assertEquals(true, manda(prendida = true, elClienteToca = true))
        assertNull("una sola pantalla: pregunta la terminal", manda(prendida = true, elClienteToca = false))
        assertNull("apagada en la caja: decide la terminal", manda(prendida = false, elClienteToca = true))
        assertEquals("sólo un paquete: nadie pregunta", true, manda(prendida = true, elClienteToca = false, cart = soloUnPaquete))
    }

    @Test
    fun `el gracias lleva offerReceipt de la copia del cobro`() = runTest {
        // El «Gracias» vuelve solo al reposo a los 30 s y `advanceUntilIdle` se los salta: se guarda lo que vio el cliente.
        val vistos = mutableListOf<CustomerContent>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            customerDisplay.content.collect { vistos += it }
        }
        fun ultimoGracias() = vistos.filterIsInstance<CustomerContent.Done>().last()

        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = false, showReceiptScreen = false)
        viewModel.startPaymentFlow(cartConImporteTecleado(), apertura = "apertura-1")

        // Llega el refresco a media venta: el negocio prende «Ofrecer recibo». Sólo cuenta para el SIGUIENTE cobro.
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = false, showReceiptScreen = true)
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertTrue("montaje: el cobro terminó", viewModel.state.value is PaymentFlowState.Success)
        assertFalse("el cliente no ve el envío: la copia del cobro lo traía apagado", ultimoGracias().offerReceipt)
        // La caja (`PaymentFlowScreen`) pasa `viewModel.settings.showReceiptScreen`: la misma copia.
        assertFalse(viewModel.settings.showReceiptScreen)

        // Un «Cobrar» nuevo toma lo nuevo.
        val antes = vistos.filterIsInstance<CustomerContent.Done>().size
        viewModel.startPaymentFlow(cartConImporteTecleado(), apertura = "apertura-2")
        viewModel.confirmCashCustom(2000)
        advanceUntilIdle()

        assertEquals("montaje: un gracias más", antes + 1, vistos.filterIsInstance<CustomerContent.Done>().size)
        assertTrue(ultimoGracias().offerReceipt)
        assertTrue(viewModel.settings.showReceiptScreen)
    }

    /** Y cuando el aviso tocado ES la libreta, «Ya la canté» la resuelve y cierra sus entregas (venue + orden + plan). */
    @Test
    fun `Ya la cante sobre el aviso de la libreta la resuelve y cierra sus entregas`() = runTest {
        assertTrue(storeDePendientes.guardar(comandaX))
        assertEquals(comandaX, avisoEnPantalla())

        yaLaCante()

        assertNull(storeDePendientes.pendiente.value)
        coVerify(timeout = 5_000, exactly = 1) { entregaPorWifi.quitarPapel("venue-1", "XXXX", listOf(planBarraDeX)) }
    }

    // MARK: - Testarudo, 15-oct: la sesión no se renovó por un parpadeo del internet

    @Test
    fun `P1 tarjeta - sesion sin renovar por red dice Sin conexion, no Token has expired`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.failure(com.avoqado.pos.core.data.network.SesionSinRenovar("red:UnknownHostException"))

        viewModel.startPaymentFlow(
            CartState(items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("prod-1"), name = "Americano", unitPrice = 5500))),
        )
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val estado = viewModel.state.value
        assertTrue("se esperaba Error, fue $estado", estado is PaymentFlowState.Error)
        estado as PaymentFlowState.Error
        assertEquals(PaymentFlowViewModel.TARJETA_SIN_RED, estado.message)
        assertEquals(PaymentErrorSource.NETWORK, estado.source)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
    }

    /** hz:afea9bc6:D9 (visto en la D3): la cajera leía el texto de la librería de red, en inglés y con la dirección del servidor. */
    @Test
    fun `P2 tarjeta - si la conexion se corta al crear la venta se dice en espanol y lo que dice el SERVIDOR no cambia`() = runTest {
        fun loQueLee(error: Throwable): String {
            coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) } returns Result.failure(error)
            viewModel.startPaymentFlow(
                CartState(items = listOf(CartItem(id = "l1", type = CartItemType.ProductItem("prod-1"), name = "Americano", unitPrice = 5500))),
            )
            viewModel.selectPaymentMethod(PaymentMethod.CARD)
            viewModel.selectTerminalAndPay("t1")
            advanceUntilIdle()
            return (viewModel.state.value as PaymentFlowState.Error).message
        }

        assertEquals(
            "Sin conexión. Revisa la red e inténtalo de nuevo.",
            loQueLee(java.io.IOException("unexpected end of stream on http://10.0.0.1:3000/...", java.io.EOFException())),
        )
        assertEquals("Ese producto ya no está a la venta.", loQueLee(OrderRepository.ServerException(400, "Ese producto ya no está a la venta.")))
    }

    // MARK: - Dividir por producto, fase 1 (27-oct): combo completo (D4), saldo real (D7), pantalla de la parte (D8)

    private fun pieza(id: String, precio: Int, combo: String? = null) = CartItem(
        id = id, type = CartItemType.ProductItem("prod-$id"), name = id, unitPrice = precio, promotionInstanceId = combo,
    )

    private fun saldoPendiente(cents: Int) = CartState(
        items = listOf(CartItem(id = "saldo", type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = cents)),
    )

    private fun elServidorDiceTrasElEfectivo(saldo: Int, estado: String) {
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(
            OrderRepository.CashPayResult(paymentId = "p-ef", receiptAccessKey = null, remainingBalanceCents = saldo, orderPaymentStatus = estado),
        )
    }

    @Test
    fun `D4 elegir una pieza de un combo paga el combo completo`() {
        val cart = CartState(items = listOf(pieza("hamburguesa", 9000, "combo-1"), pieza("papas", 3000, "combo-1"), pieza("refresco", 2000)))
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("hamburguesa"))
        viewModel.startPaymentFlow(cart)

        val completion = viewModel.buildCompletion()
        assertEquals(setOf("hamburguesa", "papas"), completion.paidItemIds)
        assertEquals(2000, completion.remainingBalanceCents)
        assertEquals(12000, viewModel.buildPaymentContext().totalCents)
    }

    @Test
    fun `D8 la pantalla de una parte por producto cuadra precio, descuento y total`() {
        val playera = pieza("playera", 10000).apply { itemDiscountType = "PERCENTAGE"; itemDiscountValue = 50.0 }
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("playera"))
        viewModel.startPaymentFlow(CartState(items = listOf(playera, pieza("pantalon", 10000))))

        val ctx = viewModel.buildPaymentContext()
        assertEquals(10000, ctx.subtotalCents)
        assertEquals(5000, ctx.discountCents)
        assertEquals(5000, ctx.totalCents)
    }

    @Test
    fun `D7 la ultima parte de una venta partida deja el saldo que el servidor dice que aun se debe`() = runTest {
        elServidorDiceTrasElEfectivo(saldo = 2000, estado = "PARTIAL")
        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.confirmCashCustom(9000)
        advanceUntilIdle()

        val completion = viewModel.consumeCompletion()!!
        assertEquals(2000, completion.remainingBalanceCents)
        assertEquals("orden-1", completion.orderId)
    }

    @Test
    fun `D7 un centavo que el servidor dice PARTIAL no se descarta`() = runTest {
        elServidorDiceTrasElEfectivo(saldo = 1, estado = "PARTIAL")
        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.confirmCashCustom(9000)
        advanceUntilIdle()

        assertEquals(1, viewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    @Test
    fun `D7 PAGADA cierra la venta aunque venga un residuo`() = runTest {
        elServidorDiceTrasElEfectivo(saldo = 1, estado = "PAID")
        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.confirmCashCustom(9000)
        advanceUntilIdle()

        assertEquals(0, viewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    @Test
    fun `D7 el pago completo de una venta NO partida sigue como hoy`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "orden-nueva")))
        elServidorDiceTrasElEfectivo(saldo = 2000, estado = "PARTIAL")
        viewModel.startPaymentFlow(CartState(items = listOf(pieza("cafe", 9000))))
        viewModel.confirmCashCustom(9000)
        advanceUntilIdle()

        assertEquals(0, viewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    @Test
    fun `D7 tras una parte con tarjeta el saldo se le pregunta al servidor antes del exito`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-t", requestId = "req-t")
        coEvery { orderRepository.saldoDeLaOrden("orden-1") } returns OrderRepository.SaldoDeLaOrden(remainingCents = 2000, paymentStatus = "PARTIAL")

        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals(2000, viewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    @Test
    fun `D7 si no se puede leer el saldo tras la tarjeta el exito lo dice y no repite el cargo`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-t", requestId = "req-t")
        coEvery { orderRepository.saldoDeLaOrden(any()) } returns null

        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals(AVISO_SALDO_SIN_CONFIRMAR, exito.avisoDeSaldo)
        // Límite declarado (promesa, «No entra»): sin la lectura, la venta queda como la cobró la tablet y el aviso manda a
        // revisarla en Ventas; el cargo de la tarjeta nunca se repite.
        val completion = viewModel.consumeCompletion()!!
        assertEquals("orden-1", completion.orderId)
        assertFalse(completion.saldoDelServidor)
        coVerify(exactly = 1) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D7 una consulta de saldo lenta no detiene el exito mas de 5 segundos`() = runTest {
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-t", requestId = "req-t")
        coEvery { orderRepository.saldoDeLaOrden(any()) } coAnswers {
            kotlinx.coroutines.delay(60_000)
            OrderRepository.SaldoDeLaOrden(remainingCents = 0, paymentStatus = "PAID")
        }

        viewModel.startPaymentFlow(saldoPendiente(9000), resumeOrderId = "orden-1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceTimeBy(5_001)
        runCurrent()

        val exito = viewModel.state.value as PaymentFlowState.Success
        assertEquals(AVISO_SALDO_SIN_CONFIRMAR, exito.avisoDeSaldo)
    }

    @Test
    fun `D7 una venta NO partida pagada con tarjeta no le pregunta el saldo a nadie`() = runTest {
        stubOrderCreation()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-t", requestId = "req-t")

        viewModel.startPaymentFlow(cardCart())
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        coVerify(exactly = 0) { orderRepository.saldoDeLaOrden(any()) }
    }

    // MARK: - D10 (27-oct, founder «A»): cada producto paga su parte del descuento de cuenta y del premio

    @Test
    fun `D10 cafe y pan de 100 con 10 por ciento de cuenta - el cafe paga 90 y queda 90`() {
        val cart = CartState(
            items = listOf(pieza("cafe", 10000), pieza("pan", 10000)),
            orderDiscount = com.avoqado.pos.pos.data.model.Discount(id = "d10", name = "Diez", value = 10.0, type = "PERCENTAGE"),
        )
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("cafe"))
        viewModel.startPaymentFlow(cart)

        assertEquals(9000, viewModel.buildPaymentContext().totalCents)
        val completion = viewModel.buildCompletion()
        assertEquals(setOf("cafe"), completion.paidItemIds)
        assertEquals(9000, completion.remainingBalanceCents)
    }

    @Test
    fun `D10 el producto gratis del premio no reparte su premio entre los demas`() {
        // Premio «producto gratis»: el SERVIDOR lo pone ENTERO en el artículo más caro (A). B paga lo suyo completo.
        val premio = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "p", etiqueta = "Gratis", tipo = "FREE_PRODUCT", valor = null)
        val cart = CartState(items = listOf(pieza("a", 10000), pieza("b", 4000)), pendingStampReward = premio)
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("b"))
        viewModel.startPaymentFlow(cart)

        assertEquals(4000, viewModel.buildPaymentContext().totalCents)
        assertEquals(setOf("a", "b"), viewModel.buildCompletion().paidItemIds)
    }

    @Test
    fun `D10 el producto gratis es el que mas regala sin pasarse de lo que cobra, como el servidor`() {
        // Codex D10 r1 #2: A $100 con $50 propios, B $80, C $30. El SERVIDOR regala B ($80: en A sólo cabrían $50).
        val premio = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "p", etiqueta = "Gratis", tipo = "FREE_PRODUCT", valor = null)
        val a = pieza("a", 10000).apply { itemDiscountType = "FIXED_AMOUNT"; itemDiscountValue = 50.0 }
        val cart = CartState(items = listOf(a, pieza("b", 8000), pieza("c", 3000)), pendingStampReward = premio)
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("c"))
        viewModel.startPaymentFlow(cart)

        assertEquals(8000, cart.stampRewardCents)
        assertEquals(3000, viewModel.buildPaymentContext().totalCents)
    }

    @Test
    fun `D10 una parte que dejaria un centavo cobra todo y se lleva todos los productos`() {
        val cart = CartState(
            items = listOf(pieza("a", 100), pieza("b", 100)),
            orderDiscount = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "Casi todo", value = 1.98, type = "FIXED_AMOUNT"),
        )
        viewModel.setSplitConfig(type = "BYPRODUCT", selectedItemIds = listOf("a"))
        viewModel.startPaymentFlow(cart)

        assertEquals(2, viewModel.buildPaymentContext().totalCents)
        assertEquals(setOf("a", "b"), viewModel.buildCompletion().paidItemIds)
        assertEquals(0, viewModel.buildCompletion().remainingBalanceCents)
    }

    // MARK: - D4 (28-oct): «Ver productos» de un pedido en línea enseña sus productos, no «Pedido #XXXX»

    @Test
    fun `D4 Ver productos de un pedido en linea lista sus productos y el cobro sigue siendo el saldo`() {
        val tacos = com.avoqado.pos.payment.data.model.PaymentItem(name = "Tacos de Pollo", quantity = 2, unitPrice = 3950, lineTotal = 7900)
        val cart = CartState(
            items = listOf(CartItem(id = "pedido-en-linea-o1", type = CartItemType.CustomAmount, name = "Pedido #WUFUR", unitPrice = 7900)),
            renglonesParaVer = listOf(tacos),
        )
        viewModel.startPaymentFlow(cart)

        val ctx = viewModel.buildPaymentContext()
        assertEquals(listOf(tacos), ctx.items)
        assertEquals("lo que se cobra no cambia", 7900, ctx.totalCents)
    }

    /** hz:2d85d6fc:D12: la cuenta de una cita se cobra con UN renglón por el saldo; su descuento sólo se enseña, no entra al dinero. */
    @Test
    fun `D12 cobrar una cuenta con descuento ensena el descuento y el cobro sigue siendo el saldo`() {
        fun servicio(nombre: String, centavos: Int) =
            com.avoqado.pos.payment.data.model.PaymentItem(name = nombre, quantity = 1, unitPrice = centavos, lineTotal = centavos)
        val cart = CartState(
            items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 114_000)),
            renglonesParaVer = listOf(servicio("Masaje", 80_000), servicio("Facial", 60_000)),
        )
        viewModel.startPaymentFlow(cart)

        val ctx = viewModel.buildPaymentContext()
        assertEquals(140_000, ctx.subtotalCents)
        assertEquals(26_000, ctx.discountCents)
        assertEquals("lo que se cobra no cambia", 114_000, ctx.totalCents)
        assertEquals(2, ctx.items.sumOf { it.quantity })
    }

    /** hz:2d85d6fc:D21: en Cobrar también: el paquete con su nombre, y lo pesado con sus kilos («1 x $420.00» no daba los $357.00). */
    @Test
    fun `D21 Ver productos de Cobrar dice el combo de cada pieza y los kilos`() {
        fun pieza(nombre: String, centavos: Int) = CartItem(type = CartItemType.ProductItem(nombre), name = nombre, unitPrice = centavos,
            promotionInstanceId = "i1", promotionName = "Paquete")
        viewModel.startPaymentFlow(CartState(items = listOf(pieza("Papas", 4_129), pieza("Hamburguesa", 11_871),
            CartItem(type = CartItemType.ProductItem("arrachera"), name = "Arrachera", unitPrice = 42_000, weightKg = 0.85))))

        val items = viewModel.buildPaymentContext().items
        assertEquals(listOf("Paquete", "Paquete", null), items.map { it.combo?.name })
        assertEquals("0.850 kg × $420.00/kg", items.last().weightSummary)
        assertEquals(35_700, items.last().lineTotal)
    }

    // MARK: - D12: el cobro de una cuenta abierta hecho con la copia (sólo efectivo, captura previa y caja desde el primer envío)

    private val desdeLaCopia = com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA

    private fun carritoDeLaCopia() = CartState(items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Saldo pendiente", unitPrice = 6000)))

    private fun cajaAbierta(id: String) = com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity(
        id = id, venueId = "venue-1", deviceName = null, openedByStaffId = "s", openedByName = "S", openedAt = 0, startingAmountCents = 0,
    )

    /** La caja abierta al confirmar es local y el servidor la conoce con otro id. */
    private fun conLaCajaDeLaCopia() {
        coEvery { cashDrawerRepository.getOpenSession() } returns cajaAbierta("caja-local")
        every { cashDrawerRepository.idDeCajaParaElServidor("caja-local", "venue-1") } returns "caja-servidor"
        every { cashDrawerRepository.cajaDelCobroParaElServidor("caja-local", "venue-1") } returns "caja-servidor"
        every { cashDrawerRepository.cajasQueEsperanSuApertura() } returns emptySet()
    }

    private fun alCobrarEnEfectivo(resultado: Result<OrderRepository.CashPayResult>) = coEvery {
        orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
            importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any())
    } returns resultado

    @Test
    fun `D12 desde la copia el efectivo va como captura previa con su caja y su saldo esperado`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                orderRequest = any(), staffId = any(), cashTenderedCents = 10000, changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = null, tenderType = null, amountCents = 6000,
                tipCents = 0, splitType = any(), venueId = "venue-1", capturadaEn = any(), cajaDelCobro = "caja-local", enLugarDe = any(),
                lineasDelTicket = any(), restanteEsperadoCents = 0,
            )
        }
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("o1", 6000, any(), 0, any(), any(), null, null, capturedVenueId = any(),
                capturaPrevia = true, lineasDelTicket = any(), cashDrawerSessionId = "caja-servidor")
        }
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
    }

    @Test
    fun `D12 sin red se encola con el mismo saldo esperado`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        // El MISMO saldo esperado en la reserva y en la cola: `PendingPaymentDao.insert` compara las dos capturas.
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = any(), tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                enLugarDe = any(), lineasDelTicket = any(), restanteEsperadoCents = 0,
            )
        }
        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = null, tenderType = null,
                amountCents = 6000, tipCents = 0, splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = "caja-local",
                lineasDelTicket = any(), restanteEsperadoCents = 0,
            )
        }
        assertTrue((viewModel.state.value as PaymentFlowState.Success).isQueued)
    }

    /**
     * D39 r10 (Codex r9 #1, límite «Sí, como Toast»): una cuenta en la que esta caja canjeó (o intentó canjear) puntos se cobra sólo con
     * conexión desde esta caja. El cobro abierto con red que pierde la red a media petición NO guarda el efectivo en el aparato: su
     * importe pudo ser el de antes del canje.
     */
    @Test
    fun `D39 r10 una cuenta con canje de esta caja no guarda el efectivo en el aparato si se cae la red`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", soloConConexion = true)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())
        }
        assertFalse("no dice «cobrado»", viewModel.state.value is PaymentFlowState.Success)
    }

    /**
     * D39 fase 1, aparato (D3, 26-nov): el SERVIDOR tardó 11 s, la app se rindió a los 10 y el pago SÍ había entrado. La pantalla decía
     * «No se pudo registrar el pago: timeout». Sin respuesta no se sabe: lo dice así, y «Reintentar» manda la misma llave.
     */
    @Test
    fun `D39 aparato - cuenta con canje sin respuesta del efectivo dice que no se sabe, no que no se registro`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.net.SocketTimeoutException("timeout")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", soloConConexion = true)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        val error = viewModel.state.value as PaymentFlowState.Error
        assertEquals(
            "No se sabe si el pago entró. Toca «Reintentar» con conexión: si ya había entrado, no se cobra otra vez.",
            error.message,
        )
    }

    // hz:77a30fe8:D8 (R2): ese efectivo no se guarda en el aparato; si la sesión se cierra con él en camino, se lo dice a la CAJERA.
    @Test
    fun `D8 cuenta con canje - si la sesion se cierra con el efectivo en camino el aviso pide revisarla`() = runTest {
        conLaCajaDeLaCopia()
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<OrderRepository.CashPayResult>>()
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any())
        } coAnswers { respuesta.await() }
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", soloConConexion = true)
        val alCerrarse = requireNotNull(com.avoqado.pos.payment.domain.PaymentOverlayState.avisoSiSeCierraLaSesion)
        assertEquals("pantalla quieta", null, alCerrarse())

        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertEquals("Estabas cobrando una cuenta: revisa si quedó pagada antes de volver a cobrarla.", alCerrarse())

        respuesta.complete(cobroRegistrado(amount = 6000, retenido = 6000))
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals("ya se cobró", null, alCerrarse())
    }

    @Test
    fun `D39 r10 sin canje la misma cuenta sí guarda el efectivo en el aparato (control)`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `D12 el primer envio que si llega con la cuenta crecida deja lo pendiente del servidor`() = runTest {
        // Tras confirmar, la caja abierta ya es otra: el envío conserva la que se leyó al confirmar.
        coEvery { cashDrawerRepository.getOpenSession() } returnsMany listOf(cajaAbierta("caja-local"), cajaAbierta("otra-caja"))
        every { cashDrawerRepository.idDeCajaParaElServidor("caja-local", "venue-1") } returns "caja-servidor"
        every { cashDrawerRepository.cajaDelCobroParaElServidor("caja-local", "venue-1") } returns "caja-servidor"
        every { cashDrawerRepository.idDeCajaParaElServidor("otra-caja", any()) } returns "otra-servidor"
        every { cashDrawerRepository.cajaDelCobroParaElServidor("otra-caja", any()) } returns "otra-servidor"
        every { cashDrawerRepository.cajasQueEsperanSuApertura() } returns emptySet()
        alCobrarEnEfectivo(
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-copia", receiptAccessKey = null, recordedAmountCents = 6000, recordedTipCents = 0,
                    authoritativeChangeCents = 0, remainingBalanceCents = 20000, orderPaymentStatus = "PARTIAL", cashRetainedCents = 6000,
                ),
            ),
        )
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        val cierre = requireNotNull(viewModel.consumeCompletion())
        assertEquals("otra caja la hizo crecer: lo pendiente lo dice el servidor", 20000, cierre.remainingBalanceCents)
        assertTrue(cierre.saldoDelServidor)
        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("o1", 6000, any(), 0, any(), any(), null, null, capturedVenueId = any(),
                capturaPrevia = true, lineasDelTicket = any(), cashDrawerSessionId = "caja-servidor")
        }
    }

    @Test
    fun `D12 si la revalidacion previa falla no se reserva ni se cobra`() = runTest {
        conLaCajaDeLaCopia()
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia,
            antesDeRecibirEfectivo = { "La está cobrando Ana" })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue("el flujo se cierra y la cuenta enseña su gris", viewModel.debeSalir.value)
        assertTrue("sale del flujo, no se queda «Procesando»", viewModel.state.value is PaymentFlowState.Loading)
    }

    /** Ronda 1 (Important 1): la revalidación que truena es un «no se cobra»: nada se aparta ni se manda y no hay error rojo. */
    private fun TestScope.revalidacionQueTruena(truena: suspend () -> String?) {
        conLaCajaDeLaCopia()
        var preguntas = 0
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia,
            antesDeRecibirEfectivo = { preguntas++; truena() })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue("sale del flujo sin error ni «Procesando»", viewModel.state.value is PaymentFlowState.Loading)
        assertTrue(viewModel.debeSalir.value)
        // Sin el candado de «procesando» puesto: otro toque vuelve a intentarlo (y vuelve a preguntar).
        viewModel.consumirSalida()
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertEquals(2, preguntas)
    }

    @Test
    fun `D12 si la revalidacion previa truena no se cobra y se sale sin error`() = runTest {
        revalidacionQueTruena { throw IllegalStateException("la red local no contestó") }
    }

    @Test
    fun `D12 si la revalidacion previa vence por tiempo no se cobra y se sale sin error`() = runTest {
        revalidacionQueTruena { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.awaitCancellation() } }
    }

    /** Ronda 1 (Minor 1a): la copia sólo cobra la cuenta que vio; sin su orden no se aparta ni se manda nada. */
    @Test
    fun `D12 desde la copia sin orden no se cobra`() = runTest {
        conLaCajaDeLaCopia()
        viewModel.startPaymentFlow(carritoDeLaCopia(), origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
        coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())
        }
        assertTrue(viewModel.debeSalir.value)
        assertTrue(viewModel.state.value is PaymentFlowState.Loading)
    }

    /** Ronda 1 (Minor 3a): con propina, lo esperado sigue en 0 y la propina viaja aparte del importe. */
    @Test
    fun `D12 desde la copia con propina el saldo esperado sigue en cero`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.submitTip(1000)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("o1", 6000, any(), 1000, any(), any(), null, null, capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = true, lineasDelTicket = any(), cashDrawerSessionId = "caja-servidor")
        }
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = 6000, tipCents = 1000, splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                enLugarDe = any(), lineasDelTicket = any(), restanteEsperadoCents = 0,
            )
        }
        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = 6000, tipCents = 1000, splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                lineasDelTicket = any(), restanteEsperadoCents = 0,
            )
        }
    }

    @Test
    fun `D12 ya reservado el dinero no se vuelve a revalidar`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        var preguntas = 0
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia,
            antesDeRecibirEfectivo = { preguntas++; if (preguntas == 1) null else "La está cobrando Ana" })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any())
        }
        assertEquals(1, preguntas)
        assertTrue((viewModel.state.value as PaymentFlowState.Success).isQueued)
    }

    /** El reintento de una venta con su efectivo ya apartado (un rechazo del servidor) no vuelve a preguntar: se cobra con lo apartado. */
    @Test
    fun `D12 un reintento con el efectivo ya apartado no vuelve a revalidar`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(OrderRepository.ServerException(422, "Algo no cuadró")))
        var preguntas = 0
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia,
            antesDeRecibirEfectivo = { preguntas++; if (preguntas == 1) null else "La está cobrando Ana" })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)

        viewModel.retry()
        advanceUntilIdle()

        assertEquals(1, preguntas)
        assertFalse(viewModel.debeSalir.value)
        coVerify(exactly = 2) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `D12 desde la copia no hay otra forma de pago`() = runTest {
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        advanceUntilIdle()
        val antes = viewModel.state.value

        viewModel.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        advanceUntilIdle()
        assertEquals("«Ya pagó de otra forma» no cobra", antes, viewModel.state.value)
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals("tarjeta no se ofrece", antes, viewModel.state.value)
        viewModel.retry()
        advanceUntilIdle()
        assertFalse("reintentar no abre la terminal", viewModel.state.value is PaymentFlowState.SelectingTerminal)

        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertFalse(com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA.permiteTarjeta)
        assertTrue(com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA.esPedidoEnLinea)
    }

    @Test
    fun `D12 desde la copia un tipo de pago del negocio no cobra`() = runTest {
        val uber = TenderTypeOption(
            id = "t-uber", revision = 1, name = "Uber Eats", isSystem = false,
            baseMethod = "OTHER", captureTip = false, posSection = "PRIMARY", displayOrder = 1,
        )
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        advanceUntilIdle()
        val antes = viewModel.state.value

        viewModel.confirmManualChoice(ManualPaymentChoice.Tender(uber))
        advanceUntilIdle()

        assertEquals(antes, viewModel.state.value)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `D12 desde la copia la terminal no recibe nada`() = runTest {
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        advanceUntilIdle()
        val antes = viewModel.state.value

        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(antes, viewModel.state.value)
        coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    /** vc-r7 #2 (founder, ronda 8: «A»): un cobro NORMAL tampoco es captura previa, pero ya manda su gaveta (la del toque). */
    @Test
    fun `un cobro NORMAL manda su gaveta en el primer envio sin ser captura previa`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            orderRepository.recordCashPayment("o1", 6000, any(), 0, any(), any(), null, null, capturedVenueId = any(),
                capturaPrevia = false, lineasDelTicket = any(), cashDrawerSessionId = "caja-servidor")
        }
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(
                orderRequest = any(), staffId = any(), cashTenderedCents = any(), changeCents = any(), rating = any(), orderId = "o1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = any(), tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                enLugarDe = any(), lineasDelTicket = any(), restanteEsperadoCents = null,
            )
        }
        verify(exactly = 1) { cashDrawerRepository.cajaDelCobroParaElServidor("caja-local", "venue-1") }
    }

    // MARK: - Final fix (F1, I-2): el cobro CON RED de este aparato pone al día la copia de «Pedidos»

    private fun cuentaGuardada(id: String) = com.avoqado.pos.orders.data.model.OrderSummary(id = id, esDeMesa = false,
        source = "AVOQADO_ANDROID", status = "PENDING", paymentStatus = "PENDING", createdAt = "2026-11-10T18:00:00Z",
        saldoPendienteCents = 6000, pagosCompletados = 0)

    private suspend fun guardadaEnLaCopia(id: String) =
        copiaDeCuentas.alLeer("venue-1", listOf(cuentaGuardada(id)), com.avoqado.pos.orders.data.Lectura.SUELTA)

    private suspend fun razonEnLaCopia(id: String) =
        copiaDeCuentas.cuenta("venue-1", id)?.cuenta?.let { com.avoqado.pos.orders.data.razonParaNoCobrar(it) }

    @Test
    fun `I-2 un cobro con tarjeta de una cuenta guardada la saca de la copia`() = runTest {
        guardadaEnLaCopia("o1")
        coEvery {
            // Merge #199 (D14): la tarjeta de una cuenta que continúa lleva su contexto fuera de la bandeja (8.º argumento).
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Success(paymentId = "pay-1", requestId = "req-1")
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertTrue("estado: ${viewModel.state.value}", viewModel.state.value is PaymentFlowState.Success)
        assertNull("sin red ya no se ofrece cobrarla otra vez en efectivo", copiaDeCuentas.cuenta("venue-1", "o1"))
    }

    @Test
    fun `I-2 un cobro con red que deja saldo marca el abono en la copia`() = runTest {
        guardadaEnLaCopia("o1")
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1", receiptAccessKey = null, recordedAmountCents = 4000, recordedTipCents = 0,
                    authoritativeChangeCents = 0, remainingBalanceCents = 2000, orderPaymentStatus = "PARTIAL", cashRetainedCents = 4000,
                ),
            ),
        )
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertEquals(com.avoqado.pos.orders.data.RazonSinRed.CON_ABONO, razonEnLaCopia("o1"))
    }

    @Test
    fun `I-2 un cobro en efectivo con red que la pago la saca de la copia`() = runTest {
        guardadaEnLaCopia("o1")
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        assertNull(copiaDeCuentas.cuenta("venue-1", "o1"))
    }

    @Test
    fun `I-2 un cobro encolado no toca la copia porque su marca local ya la deja en gris`() = runTest {
        guardadaEnLaCopia("o1")
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(java.io.IOException("sin red")))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertTrue((viewModel.state.value as PaymentFlowState.Success).isQueued)
        assertNotNull("sigue en la copia (gris por «sin sincronizar», no por la copia)", copiaDeCuentas.cuenta("venue-1", "o1"))
    }

    @Test
    fun `I-2 que sabe la copia de cada cobro`() {
        val c = PaymentCompletion(splitType = "FULLPAYMENT", remainingBalanceCents = 0, orderId = "o1")
        assertNull("encolado: lo dice su marca local", evidenciaDelCobro(c, encolado = true))
        assertNull("sin orden no hay cuenta", evidenciaDelCobro(c.copy(orderId = null), encolado = false))
        assertEquals(com.avoqado.pos.orders.data.EvidenciaDelDetalle.NoExiste, evidenciaDelCobro(c, encolado = false))
        assertEquals(com.avoqado.pos.orders.data.EvidenciaDelDetalle.Abono(2000, conSaldo = false),
            evidenciaDelCobro(c.copy(remainingBalanceCents = 2000, saldoDelServidor = true), encolado = false))
        assertEquals("sin el saldo del servidor no se inventa uno", com.avoqado.pos.orders.data.EvidenciaDelDetalle.Abono(null, conSaldo = true),
            evidenciaDelCobro(c.copy(remainingBalanceCents = 2000, conSaldo = true), encolado = false))
    }

    // MARK: - D12 · Opción D: la puerta única (la caja que abrió la cuenta da el permiso)

    private val pasaDeOtraCaja = com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa("i-1", esDueno = false, autorizadoEn = 0L)
    private fun noPasa(texto: String) = com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.NoPasa(texto)
    private fun laPuerta(vararg r: com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta) = coEvery {
        cuentasEntreCajas.puerta(any(), any(), any(), any(), any(), any(), any(), any())
    } returnsMany r.toList()

    private fun nadaSeReservaNiSeCobra() {
        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `D12 opción D - desde la copia la puerta que dice no, no reserva, le pasa el texto a la cuenta y cierra el flujo`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(noPasa("Se perdió el contacto con Caja 1"))
        var gris: String? = null
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia, alNoPasarLaPuerta = { gris = it })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        nadaSeReservaNiSeCobra()
        assertEquals("Se perdió el contacto con Caja 1", gris)
        assertTrue(viewModel.debeSalir.value)
        coVerify(exactly = 1) {
            cuentasEntreCajas.puerta("venue-1", "o1", any(), any(), enLinea = false, esTarjeta = false, esCuentaDePedidos = true, intentoPrevio = null)
        }
    }

    @Test
    fun `D12 opción D - en línea la puerta que dice no enseña su texto y no cobra`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(noPasa("Ana la está cobrando en Caja 2. Espera a que termine."))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        nadaSeReservaNiSeCobra()
        // I1: en línea, el «no» va con el texto neutro, nunca la pantalla roja de error.
        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        assertEquals("Ana la está cobrando en Caja 2. Espera a que termine.", viewModel.avisoDeLaPuerta.value)
        coVerify(exactly = 1) { cuentasEntreCajas.puerta("venue-1", "o1", any(), any(), enLinea = true, esTarjeta = false, any(), intentoPrevio = null) }
    }

    @Test
    fun `D12 opción D - pasa ANTES de reservar y al cobrar termina con dinero`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
        laPuerta(pasaDeOtraCaja)
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        io.mockk.coVerifyOrder {
            cuentasEntreCajas.puerta("venue-1", "o1", any(), any(), any(), any(), any(), any())
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        io.mockk.verify(exactly = 1) { cuentasEntreCajas.terminarEnFondo("venue-1", "o1", pasaDeOtraCaja, any(), cobrado = true, subida = true) }
    }

    @Test
    fun `D12 opción D - R1 con la autorización vencida vuelve a comprometer con el MISMO intento`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(pasaDeOtraCaja, noPasa("Se perdió el contacto con Caja 1"))
        every { cuentasEntreCajas.autorizacionVigente(any()) } returns false
        var gris: String? = null
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia, alNoPasarLaPuerta = { gris = it })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 1) { cuentasEntreCajas.puerta("venue-1", "o1", any(), any(), false, false, true, intentoPrevio = "i-1") }
        nadaSeReservaNiSeCobra()
        assertEquals("Se perdió el contacto con Caja 1", gris)
    }

    @Test
    fun `D12 opción D - salir sin cobrar termina el permiso sin dinero`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(pasaDeOtraCaja)
        coEvery {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())
        } throws IllegalStateException("disco lleno")
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        viewModel.alSalirDeLaPantalla()

        io.mockk.verify(exactly = 1) { cuentasEntreCajas.terminarEnFondo("venue-1", "o1", pasaDeOtraCaja, any(), cobrado = false, subida = false) }
    }

    @Test
    fun `D12 opción D - una venta nueva no pasa por la puerta`() = runTest {
        conLaCajaDeLaCopia()
        viewModel.startPaymentFlow(carritoDeLaCopia())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        coVerify(exactly = 0) { cuentasEntreCajas.puerta(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Acordado con «Arquitectura» (D5 de mesas sin red, su B0/B1): el efectivo de una MESA nunca pasa por la puerta de D. La mesa no
     * «continúa» una cuenta de Pedidos (continua=false aunque llegue con otra orden ligada), no le pregunta a ninguna caja y no revalida la
     * copia (la pantalla de la mesa no pasa `antesDeRecibirEfectivo`: `TableOrderScreen`). El cobro va a la orden de la mesa, como hoy.
     */
    @Test
    fun `D12 opción D - el efectivo de una mesa nunca pasa por la puerta de D`() = runTest {
        sesionDeMesa.start(mesaCobrando())
        val cobradas = mutableListOf<String>()
        coEvery {
            orderRepository.recordCashPayment(capture(cobradas), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns cobroRegistrado(amount = 10000, retenido = 10000)
        viewModel.startPaymentFlow(carritoDelPedidoWeb(10000), resumeOrderId = "orden-parte-1", mesa = viewModel.mesaPorCobrar())
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertEquals(listOf("orden-de-la-mesa"), cobradas)
        // La garantía de no revalidar la copia vive en la pantalla de la mesa, que nunca pasa `antesDeRecibirEfectivo`.
        coVerify(exactly = 0) { cuentasEntreCajas.puerta(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { cuentasEntreCajas.apartar(any(), any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { cuentasEntreCajas.autorizacionVigente(any()) }
        io.mockk.verify(exactly = 0) { cuentasEntreCajas.terminarEnFondo(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `D12 opción D - la tarjeta de una cuenta abierta pasa por la puerta y si dice no, no sale a la terminal`() = runTest {
        laPuerta(noPasa("Cobrada en Caja 1 · falta subirla"))
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.selectPaymentMethod(PaymentMethod.CARD)
        viewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        coVerify(exactly = 1) { cuentasEntreCajas.puerta("venue-1", "o1", any(), any(), enLinea = true, esTarjeta = true, any(), intentoPrevio = null) }
        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        assertEquals("Cobrada en Caja 1 · falta subirla", viewModel.avisoDeLaPuerta.value)
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    /** C1: la pantalla se fue en `Error` con el efectivo apartado: el permiso sigue (lo termina su desenlace, no el cambio de pestaña). */
    @Test
    fun `D12 opción D - C1 salir de la pantalla con el efectivo apartado no termina el permiso`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(OrderRepository.ServerException(422, "Algo no cuadró")))
        laPuerta(pasaDeOtraCaja)
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)

        viewModel.alSalirDeLaPantalla()

        io.mockk.verify(exactly = 0) { cuentasEntreCajas.terminarEnFondo(any(), any(), any(), any(), any(), any(), any()) }
    }

    // MARK: - D12 · arreglo final de D (Codex r3 #1 y #2, revisión final M-1)

    /**
     * Dos cajas de verdad (registro, disco y el cable JSON de `CuentasPorLaRed`; sin sockets): A abrió «o1» y da el permiso; B cobra en
     * este ViewModel. Las dos comparten el reloj monotónico [reloj] (avanzan juntas).
     */
    private inner class DosCajas {
        val reloj = longArrayOf(1_000L)
        private fun disco() = mutableMapOf<String, com.avoqado.pos.core.data.local.PayloadCache.Cached>().let { d ->
            mockk<com.avoqado.pos.core.data.local.PayloadCache> {
                coEvery { loadDurable(any(), any()) } answers { d["${firstArg<String>()}|${secondArg<String>()}"] }
                coEvery { saveDurable(any(), any(), any()) } answers {
                    d["${firstArg<String>()}|${secondArg<String>()}"] = com.avoqado.pos.core.data.local.PayloadCache.Cached(thirdArg(), 0)
                }
            }
        }
        private fun dueno(id: String, nombre: String, mias: Set<String>, cache: com.avoqado.pos.core.data.local.PayloadCache) =
            com.avoqado.pos.core.data.lan.DuenoDeCuentas(cache, mockk<com.avoqado.pos.orders.data.CuentasAbiertasAqui> {
                coEvery { todas(any()) } returns mias
            }, { _, _, _ -> false }, { _, _ -> false }, { null }, { id }, { nombre }).also {
                it.reloj = { com.avoqado.pos.core.data.lan.Instante("boot", reloj[0]) }
                it.io = kotlinx.coroutines.Dispatchers.Unconfined
            }
        val a = dueno("caja-a", "Caja 1", setOf("o1"), disco())
        private val cliente = mockk<com.avoqado.pos.core.data.lan.LeaseClient> {
            coEvery { preguntarCuenta(any(), any(), any(), any()) } coAnswers {
                com.avoqado.pos.core.data.lan.LeaseProtocol.decodeResponse(com.avoqado.pos.core.data.lan.CuentasPorLaRed.contestar(
                    com.avoqado.pos.core.data.lan.LeaseProtocol.encode(secondArg<com.avoqado.pos.core.data.lan.LeaseRequest>()), "venue-1", a))
            }
        }
        private val red = object : com.avoqado.pos.core.data.lan.LanDiscoveryPort {
            override val peers = kotlinx.coroutines.flow.MutableStateFlow(listOf(com.avoqado.pos.core.data.lan.LanPeer(
                "caja-a", "10.0.0.1", 9000, venueExplicito = true, participaEnD = true, nombreCaja = "Caja 1")))
            override fun conectarHub(respondTo: (String) -> com.avoqado.pos.core.data.lan.LeaseResponse) {}
            override fun desconectarHub() {}
        }
        private val discoB = disco()
        val b = com.avoqado.pos.core.data.lan.CuentasEntreCajas(red, dueno("caja-b", "Caja 2", emptySet(), discoB), discoB) { null }.also {
            it.client = cliente
            it.reloj = { reloj[0] }
            it.encender("venue-1")
        }
    }

    /** La red de las cajas corre en hilos de verdad: se espera (≤ 10 s) a que el cobro llegue a donde la prueba lo necesita. */
    private suspend fun kotlinx.coroutines.test.TestScope.hastaQue(cond: () -> Boolean) {
        val limite = System.currentTimeMillis() + 10_000
        while (!cond() && System.currentTimeMillis() < limite) {
            advanceUntilIdle()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.delay(10) }
        }
        advanceUntilIdle()
    }

    private fun nadaSeEncola() = coVerify(exactly = 0) {
        cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any())
    }

    /**
     * Codex r3 #1: «en línea» era el ORIGEN de la pantalla, no la red. B abre el cobro normal con internet; se va internet (el WiFi y la
     * caja A siguen); A la cobra y la sube; B confirma el efectivo. B pasaba la puerta como «en línea» (A concede una CERRADA ya subida
     * con el saldo vivo del SERVIDOR), el POST fallaba y su efectivo se encolaba: dos cobros. Ahora «en línea» es que el SERVIDOR conteste
     * en ese momento.
     */
    @Test
    fun `D12 Codex r3 1 - B abrió el cobro con internet, lo perdió y A ya la cobró - B no recibe efectivo ni lo encola`() = runTest {
        val cajas = DosCajas()
        try {
            viewModel = nuevoViewModel(cajas.b)
            guardadaEnLaCopia("o1")
            conLaCajaDeLaCopia()
            alCobrarEnEfectivo(Result.failure(java.io.IOException("sin internet"))) // si llegara al POST, caería a la cola
            cajas.b.servidorContesta = { true }
            viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1") // el cobro normal, con internet
            cajas.b.servidorContesta = { false } // se va internet; el WiFi y la caja A siguen (familia C: lo pregunta la puerta)
            assertEquals(com.avoqado.pos.core.data.lan.Respuesta.Concedida,
                cajas.a.comprometerPropio("venue-1", "o1", "llave-a", "Ana", enLinea = true))
            cajas.a.cerrarPropio("venue-1", "o1", "llave-a", "Ana", subida = true) // A la cobró y ya está en el SERVIDOR
            viewModel.confirmCashPreset(tenderedCents = 10000)
            hastaQue { viewModel.avisoDeLaPuerta.value != null || viewModel.state.value is PaymentFlowState.Success }

            nadaSeReservaNiSeCobra()
            nadaSeEncola()
            assertEquals("Cobrada en Caja 1", viewModel.avisoDeLaPuerta.value)
        } finally {
            cajas.b.apagar()
        }
    }

    /**
     * Codex r3 #2 (R1): la autorización se comprobaba en la puerta, ANTES de las esperas de disco de la reserva. A compromete para B; B se
     * detiene en el disco antes del INSERT; pasan 2 min; en A declaran (con razón) «No se cobró» y A la cobra; B se reanuda. Ahora la
     * vigencia se comprueba justo antes del INSERT: vencida, se vuelve a comprometer con el MISMO intento, que A ya canceló.
     */
    @Test
    fun `D12 Codex r3 2 - B detenido antes del INSERT, No se cobró y cobro en A - B no guarda con aquella autorización`() = runTest {
        val cajas = DosCajas()
        try {
            viewModel = nuevoViewModel(cajas.b)
            conLaCajaDeLaCopia()
            val disco = kotlinx.coroutines.CompletableDeferred<Unit>()
            var enLaReserva = false
            var insertado = false
            coEvery {
                cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                enLaReserva = true
                disco.await() // la lectura del disco tarda
                arg<(() -> Unit)?>(20)?.invoke() // lo que hace el repositorio justo antes del INSERT (`CobroEnVueloRepositoryTest`)
                insertado = true
            }
            var gris: String? = null
            viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia, alNoPasarLaPuerta = { gris = it })
            viewModel.confirmCashPreset(tenderedCents = 10000)
            hastaQue { enLaReserva }
            assertTrue(enLaReserva)

            cajas.reloj[0] += com.avoqado.pos.core.data.lan.RegistroDeCuentas.NO_CONFIRMO_MS
            assertTrue("en A, con razón: B no guardó nada", cajas.a.noSeCobro("venue-1", "o1", "Gerente"))
            assertEquals(com.avoqado.pos.core.data.lan.Respuesta.Concedida,
                cajas.a.comprometerPropio("venue-1", "o1", "llave-a", "Ana", enLinea = false))
            cajas.a.cerrarPropio("venue-1", "o1", "llave-a", "Ana", subida = false)
            disco.complete(Unit)
            hastaQue { gris != null || viewModel.state.value is PaymentFlowState.Success }

            assertFalse("B no guardó su efectivo con aquella autorización", insertado)
            coVerify(exactly = 0) {
                orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
            }
            nadaSeEncola()
            assertEquals(com.avoqado.pos.payment.domain.TextosDeCuentaSinRed.sePerdioElContacto("Caja 1"), gris)
        } finally {
            cajas.b.apagar()
        }
    }

    /** Codex r3 #2: si la primera autorización venció, la SEGUNDA respuesta también se comprueba; vencida otra vez, no se cobra. */
    @Test
    fun `D12 Codex r3 2 - la segunda autorización también vencida no se usa y se suelta sin dinero`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(pasaDeOtraCaja, pasaDeOtraCaja)
        every { cuentasEntreCajas.autorizacionVigente(any()) } returns false
        coEvery { cuentasEntreCajas.cajaQueLaAbrio(any(), any()) } returns "Caja 1"
        var gris: String? = null
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia, alNoPasarLaPuerta = { gris = it })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        nadaSeReservaNiSeCobra()
        assertEquals(com.avoqado.pos.payment.domain.TextosDeCuentaSinRed.sePerdioElContacto("Caja 1"), gris)
        io.mockk.verify(atLeast = 1) { cuentasEntreCajas.terminarEnFondo("venue-1", "o1", pasaDeOtraCaja, any(), cobrado = false, subida = false, any()) }
    }

    /**
     * C1 con el arreglo de Codex r3 #2: «Reintentar» con el efectivo de esta venta ya apartado (el dinero ya se recibió) no vuelve a comprobar
     * la autorización: si lo hiciera, una «No se cobró» posterior diría «no recibas el efectivo» sobre un billete que ya está en el cajón.
     */
    @Test
    fun `D12 Codex r3 2 - Reintentar con el efectivo ya apartado no vuelve a comprobar la autorización`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(Result.failure(OrderRepository.ServerException(422, "Algo no cuadró")))
        laPuerta(pasaDeOtraCaja)
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia)
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)
        every { cuentasEntreCajas.autorizacionVigente(any()) } returns false // ya pasaron los 20 s

        viewModel.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { cuentasEntreCajas.puerta(any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), antesDeGuardar = isNull())
        }
        coVerify(exactly = 2) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /** Revisión final M-1: un abono parcial de la dueña (aquí, con red y saldo que queda) cierra su permiso CON abono: no es «Cobrada». */
    @Test
    fun `D12 M-1 - un cobro que deja saldo termina el permiso con abono`() = runTest {
        conLaCajaDeLaCopia()
        laPuerta(com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Pasa("i-1", esDueno = true, autorizadoEn = null))
        alCobrarEnEfectivo(
            Result.success(
                OrderRepository.CashPayResult(
                    paymentId = "pay-1", receiptAccessKey = null, recordedAmountCents = 4000, recordedTipCents = 0,
                    authoritativeChangeCents = 0, remainingBalanceCents = 2000, orderPaymentStatus = "PARTIAL", cashRetainedCents = 4000,
                ),
            ),
        )
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertTrue(viewModel.state.value is PaymentFlowState.Success)
        io.mockk.verify(exactly = 1) { cuentasEntreCajas.terminarEnFondo("venue-1", "o1", any(), any(), cobrado = true, subida = true, conAbono = true) }
    }

    // MARK: - D12 · pasada por familia (Codex r4 y re-revisión del arreglo final)

    /**
     * Familia A · Menor 2 de la re-revisión: B tuvo un permiso (X) y su reserva falló («Reintentar»). Ahora la puerta de ESTE intento dice
     * `Libre` (con internet la dueña no contesta: regla 8). El permiso viejo se termina sin dinero y se limpia: su autorización vencida ya no
     * hace fallar el `Libre` con «Se perdió el contacto…».
     */
    @Test
    fun `D12 familia A - un Libre de este intento termina el permiso viejo y cobra`() = runTest {
        conLaCajaDeLaCopia()
        alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
        laPuerta(pasaDeOtraCaja, com.avoqado.pos.core.data.lan.CuentasEntreCajas.Puerta.Libre)
        var reservas = 0
        coEvery {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            reservas++
            arg<(() -> Unit)?>(20)?.invoke() // lo que corre la transacción del INSERT
            if (reservas == 1) throw IllegalStateException("disco lleno")
        }
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1")
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()
        assertTrue(viewModel.state.value is PaymentFlowState.Error)
        every { cuentasEntreCajas.autorizacionVigente(any()) } returns false // pasaron los 20 s del permiso viejo

        viewModel.retry()
        advanceUntilIdle()

        assertTrue("el Libre cobra", viewModel.state.value is PaymentFlowState.Success)
        assertNull(viewModel.avisoDeLaPuerta.value)
        io.mockk.verify(exactly = 1) { cuentasEntreCajas.terminarEnFondo("venue-1", "o1", pasaDeOtraCaja, any(), cobrado = false, subida = false, any()) }
    }

    /** Familia A · Menor 3: si al volver a comprometer la puerta TRUENA, la cajera ve el texto oficial, nunca la pantalla roja técnica. */
    @Test
    fun `D12 familia A - el re-comprometer que truena dice No se pudo guardar el cobro`() = runTest {
        conLaCajaDeLaCopia()
        coEvery {
            cuentasEntreCajas.puerta(any(), any(), any(), any(), any(), any(), any(), any())
        } returns pasaDeOtraCaja andThenThrows IllegalStateException("registro ilegible de venue-1: no se escribe encima")
        every { cuentasEntreCajas.autorizacionVigente(any()) } returnsMany listOf(true, true, false) // vence ya en la reserva
        coEvery { cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { arg<(() -> Unit)?>(20)?.invoke() }
        var gris: String? = null
        viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "o1", origen = desdeLaCopia, alNoPasarLaPuerta = { gris = it })
        viewModel.confirmCashPreset(tenderedCents = 10000)
        advanceUntilIdle()

        assertEquals(com.avoqado.pos.core.data.lan.CuentasEntreCajas.NO_SE_GUARDO, gris)
        assertFalse(viewModel.state.value is PaymentFlowState.Error)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Familia C (Codex r4 #2): la salud del SERVIDOR sólo se pregunta en una cuenta de Pedidos que continúa, y sólo cuando la respuesta
     * cambia algo. La bandeja de pedidos en línea (y Rappi 2b, que entra por ella con `resumeOrderId`) nunca la pregunta: cobra como hoy.
     */
    @Test
    fun `D12 familia C - el cobro de la bandeja nunca pregunta la salud del servidor`() = runTest {
        val cajas = DosCajas()
        try {
            var preguntas = 0
            cajas.b.servidorContesta = { preguntas++; true }
            viewModel = nuevoViewModel(cajas.b)
            alCobrarEnEfectivo(cobroRegistrado(amount = 6000, retenido = 6000))
            viewModel.startPaymentFlow(carritoDeLaCopia(), resumeOrderId = "web-1",
                cobroDeLaBandeja = com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(6000L, esFolio = true))
            viewModel.confirmCashPreset(tenderedCents = 10000)
            hastaQue { viewModel.state.value is PaymentFlowState.Success || viewModel.state.value is PaymentFlowState.Error }

            assertTrue(viewModel.state.value is PaymentFlowState.Success)
            assertEquals("nunca se le preguntó la salud al servidor", 0, preguntas)
        } finally {
            cajas.b.apagar()
        }
    }
}
