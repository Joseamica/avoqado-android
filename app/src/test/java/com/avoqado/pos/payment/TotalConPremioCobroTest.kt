package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OnlineTerminal
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TenderTypeRepository
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.StampRewardOnOrder
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.DescuentoVigente
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.TotalCambiado
import com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * 🔴 DINERO — D7 (hz:ca384958:D7) v27, «1 · candado». La venta de mostrador con premio manda en cada «Cobrar» el total que vio el
 * cliente; si el SERVIDOR no lo puede registrar, no crea nada y contesta 409 `ORDER_TOTAL_CHANGED`. El cobro se CIERRA (sin terminal,
 * sin efectivo) y le entrega la corrección al CARRITO una sola vez. Ningún toque tardío vuelve a crear, cobrar ni registrar.
 *
 * Venta base: café $45 + pan $60 con «Pan del día» −$10 y un premio fijo de $45 ⇒ «Cobrar $50».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TotalConPremioCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val cat = "2026-12-06T10:00:00.000Z"
    private val cafe = CartItem(id = "l-cafe", type = CartItemType.ProductItem("p-cafe"), name = "Café", unitPrice = 4500, catalogAt = cat)
    private val pan = CartItem(
        id = "l-pan", type = CartItemType.ProductItem("p-pan"), name = "Pan", unitPrice = 6000, catalogAt = cat,
        itemDiscountId = "d-pan", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 10.0, itemDiscountName = "Pan del día",
    )
    private val premio = PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 45.0)

    /** $105 − $10 − $45 = $50. */
    private val base = CartState(items = listOf(cafe, pan), pendingStampReward = premio)

    /** El SERVIDOR: el «Pan del día» ya es de $20 ⇒ $40. */
    private val panDelDia20 = TotalCambiado(
        premioAplicado = true, premioCents = 4500, motivoDelPremio = null,
        descuentos = listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 20.0, null)), cambiosDePrecio = emptyList(),
    )

    /** `Result` es una clase inline y no puede ir en un `vararg`: se envuelve. */
    private class Respuesta<T>(val r: Result<T>)

    /** El 201. El SERVIDOR de D7 registra el total que vio el cliente ($50 en la venta base) y lo dice (`totalRevisado`); uno anterior, no. */
    private fun creada(
        premio: StampRewardOnOrder? = StampRewardOnOrder(applied = true, discountAmount = 45.0, totalRevisado = true),
        cambios: List<CambioDePrecio> = emptyList(),
        total: Double = 50.0,
    ) = Respuesta(Result.success(
        CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = total, stampReward = premio, priceChanges = cambios)),
    ))

    private fun totalCambiado409(t: TotalCambiado = panDelDia20) = Respuesta(Result.failure<CreateOrderResponse>(
        OrderRepository.ServerException(409, "El total de la venta cambió. Revisa el total antes de cobrar.", totalCambiado = t),
    ))

    private fun sinRed() = Respuesta(Result.failure<CreateOrderResponse>(IOException("sin red")))

    private val pedidos = mutableListOf<CreateOrderRequest>()
    private val llaves = mutableListOf<String>()

    private fun cuandoSeCreaLaOrden(vararg respuestas: Respuesta<CreateOrderResponse>) {
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        } returnsMany respuestas.map { it.r }
    }

    /** La creación se detiene hasta abrir [puerta]: así se toca algo mientras viaja. */
    private fun cuandoSeCreaLaOrdenTrasLaPuerta(puerta: CompletableDeferred<Unit>, respuesta: Respuesta<CreateOrderResponse>) {
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        } coAnswers { puerta.await(); respuesta.r }
    }

    private fun montoEnLaTerminal(): MutableList<Int> {
        val montos = mutableListOf<Int>()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), capture(montos), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Terminal timeout")
        return montos
    }

    private fun cobradoEnEfectivo(): MutableList<Int> {
        val cobrados = mutableListOf<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrados), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        return cobrados
    }

    private fun tarjeta() {
        vm.selectPaymentMethod(PaymentMethod.CARD)
        vm.selectTerminalAndPay("t1")
    }

    private fun ningunEfectivo() {
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), importeAceptadoCents = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
        coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any()) }
    }

    // MARK: - A-T0.2 · lo que viaja

    @Test
    fun `A-T0_2 tarjeta - la venta con premio manda el total que vio el cliente y los extras`() = runTest {
        cuandoSeCreaLaOrden(creada())
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertEquals(5000, pedidos.single().stampRewardExpectedTotal)
        assertTrue(pedidos.single().preciosDeExtras)
    }

    @Test
    fun `A-T0_2 v35 - «Ya pagó de otra forma» sale como en develop - ni el total ni los extras (el dinero ya entró)`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        advanceUntilIdle()

        assertNull(pedidos.single().stampRewardExpectedTotal)
        assertFalse(pedidos.single().preciosDeExtras)
    }

    @Test
    fun `A-T0_2b v32 (r33 #2) - sin haber visto que el SERVIDOR revisa, el total viaja y los extras no; el 201 con totalRevisado lo enseña`() = runTest {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        cuandoSeCreaLaOrden(creada())
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertEquals(5000, pedidos.single().stampRewardExpectedTotal)
        assertFalse(pedidos.single().preciosDeExtras)
        assertTrue(com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor)
    }

    @Test
    fun `A-T0_2c v32 (r33 #2) - un SERVIDOR anterior (sin totalRevisado) nunca enseña a mandar los extras`() = runTest {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = true, discountAmount = 45.0)))
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertFalse(pedidos.single().preciosDeExtras)
        assertFalse(com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor)
    }

    @Test
    fun `A-T0_2d v32 (r33 #2) - el 409 de total también enseña que el SERVIDOR revisa`() = runTest {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        cuandoSeCreaLaOrden(totalCambiado409())

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertFalse(pedidos.single().preciosDeExtras)
        assertTrue(com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor)
    }

    @Test
    fun `A-T0_2f v33 (r34 #3) - un 201 sin la marca a una venta que mandó su total apaga el precio de los extras`() = runTest {
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = true, discountAmount = 45.0)))
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertTrue("este pedido aún los llevaba", pedidos.single().preciosDeExtras)
        assertFalse(com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor)
    }

    @Test
    fun `A-T0_2 r14 #1 - «Transferencia», el 409 de precio la regresa a elegir y cambia a tarjeta - la tarjeta manda el total y los extras`() = runTest {
        val panSubio = CambioDePrecio(externalId = "l-pan", productId = "p-pan", catalogAt = cat, displayedUnitPriceCents = 6000, unitPriceCents = 7000)
        cuandoSeCreaLaOrden(
            Respuesta(Result.failure(OrderRepository.ServerException(409, "El precio cambió.", cambiosDePrecio = listOf(panSubio)))),
            creada(),
        )
        cobradoEnEfectivo()
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        advanceUntilIdle()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        tarjeta()
        advanceUntilIdle()

        assertEquals(2, pedidos.size)
        assertNull("la transferencia no manda el total", pedidos[0].stampRewardExpectedTotal)
        assertFalse("ni los extras, como develop", pedidos[0].preciosDeExtras)
        assertTrue("la tarjeta se cobra en la caja", pedidos[1].preciosDeExtras)
        assertEquals("café $45 + pan $70 − $10 − premio $45", 6000, pedidos[1].stampRewardExpectedTotal)
        assertNull("r15 #1: el comprobante de la tarjeta ya no dice «Transferencia»", vm.manualMethodLabel)
    }

    @Test
    fun `A-T0_2 v35 un tipo del catálogo que no abre el cajón tampoco manda el total ni los extras`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        vm.confirmManualChoice(ManualPaymentChoice.Tender(uberEats))
        advanceUntilIdle()

        assertNull(pedidos.single().stampRewardExpectedTotal)
        assertFalse(pedidos.single().preciosDeExtras)
    }

    // MARK: - A-T0.3/4 · el 409 cierra el cobro y entrega la corrección

    @Test
    fun `A-T0_3 tarjeta 409 - nada a la terminal, sale del cobro y la corrección se entrega una sola vez`() = runTest {
        cuandoSeCreaLaOrden(totalCambiado409())
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertTrue("la PAX no se mueve", montos.isEmpty())
        assertTrue("sale al carrito", vm.debeSalir.value)
        assertEquals(TotalCambiadoDelCobro(base.identidadDeVenta, panDelDia20), vm.tomarTotalCambiado())
        assertNull("una sola vez", vm.tomarTotalCambiado())
    }

    @Test
    fun `A-T0_4 efectivo 409 - ni apartado ni registro, sale del cobro con la misma corrección`() = runTest {
        cuandoSeCreaLaOrden(totalCambiado409())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(5000)
        advanceUntilIdle()

        ningunEfectivo()
        assertTrue(vm.debeSalir.value)
        assertEquals(TotalCambiadoDelCobro(base.identidadDeVenta, panDelDia20), vm.tomarTotalCambiado())
    }

    // MARK: - A-T0.5 · respuesta perdida y luego el 409

    @Test
    fun `A-T0_5 tarjeta - sin respuesta, «Reintentar» con la misma llave y el mismo total, y el 409 cierra`() = runTest {
        cuandoSeCreaLaOrden(sinRed(), totalCambiado409())
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.Error)

        vm.retry()
        advanceUntilIdle()
        if (vm.state.value is PaymentFlowState.SelectingTerminal) {
            vm.selectTerminalAndPay("t1")
            advanceUntilIdle()
        }

        assertEquals(2, pedidos.size)
        assertEquals("la misma llave", llaves[0], llaves[1])
        assertEquals(listOf(5000, 5000), pedidos.map { it.stampRewardExpectedTotal })
        assertTrue(montos.isEmpty())
        assertTrue(vm.debeSalir.value)
        assertNotNull(vm.tomarTotalCambiado())
    }

    @Test
    fun `A-T0_5 efectivo - sin respuesta, «Reintentar» con la misma llave y el mismo total, y el 409 cierra`() = runTest {
        cuandoSeCreaLaOrden(sinRed(), totalCambiado409())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(5000)
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED, (vm.state.value as PaymentFlowState.Error).message)

        vm.retry()
        advanceUntilIdle()

        assertEquals(2, pedidos.size)
        assertEquals(llaves[0], llaves[1])
        assertEquals(listOf(5000, 5000), pedidos.map { it.stampRewardExpectedTotal })
        ningunEfectivo()
        assertTrue(vm.debeSalir.value)
        assertNotNull(vm.tomarTotalCambiado())
    }

    // MARK: - A-T0.6/7 · otra venta y el 409 de precio antes

    @Test
    fun `A-T0_6 el 409 llega con otra venta en pantalla - ni corrección ni salida`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        cuandoSeCreaLaOrdenTrasLaPuerta(puerta, totalCambiado409())
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        vm.startPaymentFlow(CartState(items = listOf(cafe)))
        puerta.complete(Unit)
        advanceUntilIdle()

        assertNull(vm.tomarTotalCambiado())
        assertFalse(vm.debeSalir.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(4500), vm.state.value)
    }

    @Test
    fun `A-T0_7 un 409 de precio y luego el de total - la corrección trae los dos`() = runTest {
        val panA70 = CambioDePrecio(externalId = "l-pan", productId = "p-pan", productName = "Pan", catalogAt = cat, displayedUnitPriceCents = 6000, unitPriceCents = 7000)
        cuandoSeCreaLaOrden(
            Respuesta(Result.failure(OrderRepository.ServerException(409, "Cambió el precio", cambiosDePrecio = listOf(panA70)))),
            totalCambiado409(),
        )
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        tarjeta()
        advanceUntilIdle()

        val correccion = requireNotNull(vm.tomarTotalCambiado())
        assertEquals(listOf(7000), correccion.total.cambiosDePrecio.map { it.unitPriceCents })
        assertEquals(panDelDia20.descuentos, correccion.total.descuentos)
    }

    // MARK: - A-T0.11/12/14/15 · toques y desenlaces tardíos

    @Test
    fun `A-T0_11 tras el 409 ningún toque tardío elige, crea, cobra ni registra`() = runTest {
        cuandoSeCreaLaOrden(totalCambiado409(), creada())
        val montos = montoEnLaTerminal()
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()
        val estado = vm.state.value

        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.selectTerminalAndPay("t1")
        vm.confirmPayment()
        vm.retry()
        vm.confirmCashPreset(5000)
        vm.confirmCashCustom(5000)
        vm.processCashPayment(5000)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        vm.cobrarConMaquina()
        advanceUntilIdle()

        assertEquals("ningún pedido nuevo", 1, pedidos.size)
        assertTrue(montos.isEmpty())
        ningunEfectivo()
        assertEquals(estado, vm.state.value)
    }

    @Test
    fun `A-T0_12 «Cancelar» mientras se crea y luego el 409 - sale, entrega la corrección y resuelve la creación`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        cuandoSeCreaLaOrdenTrasLaPuerta(puerta, totalCambiado409())
        val montos = montoEnLaTerminal()
        val resueltas = mutableListOf<String>()

        vm.startPaymentFlow(base, onCreacionResuelta = { resueltas += it })
        tarjeta()
        advanceUntilIdle()
        vm.cancel()
        puerta.complete(Unit)
        advanceUntilIdle()

        assertTrue(montos.isEmpty())
        assertTrue(vm.debeSalir.value)
        assertNotNull(vm.tomarTotalCambiado())
        assertEquals(listOf(llaves.single()), resueltas)
    }

    @Test
    fun `A-T0_14 «Salir y dejar pendiente», luego el 409 - el cobro siguiente arranca sin corrección`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        cuandoSeCreaLaOrdenTrasLaPuerta(puerta, totalCambiado409())
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()
        vm.salirDejandoPendiente()
        assertNull("al salir no había nada que entregar", vm.tomarTotalCambiado())
        puerta.complete(Unit)
        advanceUntilIdle()

        vm.startPaymentFlow(base)
        assertNull(vm.tomarTotalCambiado())
    }

    @Test
    fun `A-T0_15 «Consultar saldo» con el alta en vuelo - la marca de creación incierta se borra con la función de esa alta`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        cuandoSeCreaLaOrdenTrasLaPuerta(puerta, totalCambiado409())
        montoEnLaTerminal()
        val resueltas = mutableListOf<String>()

        vm.startPaymentFlow(base, onCreacionResuelta = { resueltas += it })
        tarjeta()
        advanceUntilIdle()
        vm.cancel()
        vm.salirDejandoPendiente()
        vm.startPaymentFlow(base) // «Consultar saldo»: la función vacía
        puerta.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(llaves.single()), resueltas)
    }

    // MARK: - A-T0.9/10/13/17/19 · los 201

    @Test
    fun `A-T0_9 201 con el total revisado - se cobra el total que vio el cliente aunque anuncie un extra y otro premio`() = runTest {
        val cafeConShot = cafe.copy(selectedModifiers = listOf(SelectedModifier("g1", "Extra", "m-shot", "Shot", 1000)))
        val extraBajo = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", catalogAt = cat, displayedUnitPriceCents = 1000, unitPriceCents = 50, modifierId = "m-shot")
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = true, discountAmount = 40.0, totalRevisado = true), cambios = listOf(extraBajo), total = 60.0))
        val montos = montoEnLaTerminal()

        // r32 #3: el shot que anuncia el 201 SÍ está en la venta: café $45 + shot $10 + pan $60 − $10 − premio $45.
        vm.startPaymentFlow(CartState(items = listOf(cafeConShot, pan), pendingStampReward = premio))
        tarjeta()
        advanceUntilIdle()

        assertEquals(listOf(6000), montos)
        assertNull(vm.avisoDePrecio.value)
    }

    @Test
    fun `A-T0_10 201 sin el campo (venta sin premio) con un precio cambiado - corrige como hoy`() = runTest {
        val cafeA40 = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", catalogAt = cat, displayedUnitPriceCents = 4500, unitPriceCents = 4000)
        cuandoSeCreaLaOrden(creada(premio = null, cambios = listOf(cafeA40)))
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(CartState(items = listOf(cafe)))
        tarjeta()
        advanceUntilIdle()

        assertNull(pedidos.single().stampRewardExpectedTotal)
        assertEquals(listOf(4000), montos)
    }

    @Test
    fun `A-T0_9b r29 #1 - SERVIDOR anterior - registra otro total con un precio que bajó - la terminal cobra lo corregido, como hoy`() = runTest {
        val panA50 = CambioDePrecio(externalId = "l-pan", productId = "p-pan", catalogAt = cat, displayedUnitPriceCents = 6000, unitPriceCents = 5000)
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = true, discountAmount = 45.0), cambios = listOf(panA50), total = 40.0))
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertEquals(5000, pedidos.single().stampRewardExpectedTotal)
        assertEquals("café $45 + pan $50 − $10 − premio $45, no los $50 del carrito", listOf(4000), montos)
    }

    @Test
    fun `A-T0_9c r29 #1 - SERVIDOR anterior - el premio no se aplicó (total $95) - la terminal cobra $95, como hoy`() = runTest {
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = false, reason = "El premio venció."), total = 95.0))
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertEquals(listOf(9500), montos)
    }

    @Test
    fun `A-T0_9d r30 #2 - SERVIDOR anterior cuyo total coincide al centavo (con la propina, en la caja real) - sin «totalRevisado» sale como hoy`() = runTest {
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = false, reason = "El premio venció."), total = 50.0))
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        tarjeta()
        advanceUntilIdle()

        assertEquals("no los $50 del carrito: el premio no se aplicó", listOf(9500), montos)
    }

    @Test
    fun `A-T0_9e r31 #1 y #2 - sin «totalRevisado» la baja de un extra no se toma sola (como develop) - la terminal cobra lo de la caja`() = runTest {
        val mielA50 = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", catalogAt = cat, displayedUnitPriceCents = 100, unitPriceCents = 50, modifierId = "m-miel")
        cuandoSeCreaLaOrden(creada(premio = StampRewardOnOrder(applied = true, discountAmount = 45.0), cambios = listOf(mielA50), total = 51.0))
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base.copy(items = listOf(cafe.copy(selectedModifiers = listOf(miel)), pan)))
        tarjeta()
        advanceUntilIdle()

        assertEquals("café $45 + miel $1 + pan $60 − $10 − premio $45", listOf(5100), montos)
    }

    @Test
    fun `A-T0_31 r29 #3 - tras el 409, el segundo «Cobrar» del carrito corregido manda su total y sus extras, y cobra eso`() = runTest {
        cuandoSeCreaLaOrden(totalCambiado409(), creada(total = 41.0))
        val montos = montoEnLaTerminal()
        val conMiel = base.copy(items = listOf(cafe.copy(selectedModifiers = listOf(miel)), pan))

        vm.startPaymentFlow(conMiel)
        tarjeta()
        advanceUntilIdle()
        val correccion = requireNotNull(vm.tomarTotalCambiado())

        // El CARRITO toma la corrección del propio 409 (el «Pan del día» de $20) como en `aplicarTotalCambiado` y enseña $41.
        val corregida = conMiel.copy(items = com.avoqado.pos.pos.data.model.conDescuentosVigentes(conMiel.items, correccion.total.descuentos).first)
        vm.startPaymentFlow(corregida)
        tarjeta()
        advanceUntilIdle()

        assertEquals("café $45 + miel $1 + pan $60 − $20 − premio $45", listOf<Int?>(5100, 4100), pedidos.map { it.stampRewardExpectedTotal })
        assertTrue("el precio de la miel viaja otra vez", pedidos[1].preciosDeExtras)
        assertEquals(listOf(4100), montos)
    }

    @Test
    fun `A-T0_13 efectivo «Recibido $100» con el total revisado - registra $50 y $50 de cambio aunque el 201 anuncie un extra`() = runTest {
        val extraBajo = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", catalogAt = cat, displayedUnitPriceCents = 1000, unitPriceCents = 50, modifierId = "m-shot")
        cuandoSeCreaLaOrden(creada(cambios = listOf(extraBajo)))
        val cobrados = cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(10_000)
        advanceUntilIdle()

        assertEquals(5000, pedidos.single().stampRewardExpectedTotal)
        assertEquals(listOf(5000), cobrados)
    }

    @Test
    fun `A-T0_13b r15 #2 - con el extra EN el carrito, el 201 que lo anuncia no cambia apartado, pay ni cambio`() = runTest {
        val cafeConShot = cafe.copy(selectedModifiers = listOf(SelectedModifier("g1", "Extra", "m-shot", "Shot", 1000)))
        val extraBajo = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", catalogAt = cat, displayedUnitPriceCents = 1000, unitPriceCents = 500, modifierId = "m-shot")
        cuandoSeCreaLaOrden(creada(cambios = listOf(extraBajo), total = 60.0))
        val cobrados = cobradoEnEfectivo()
        val apartados = mutableListOf<Int>()
        val cambios = mutableListOf<Int?>()
        coEvery {
            cashPaymentRepository.reservarCobro(any(), any(), any(), captureNullable(cambios), any(), any(), any(), any(), any(), any(), any(),
                capture(apartados), any(), any(), venueId = any(), lineasDelTicket = any())
        } returns Unit

        // café $45 + shot $10 + pan $60 − $10 − premio $45 = $60, y el SERVIDOR lo validó: el shot ya no se resta otra vez.
        vm.startPaymentFlow(CartState(items = listOf(cafeConShot, pan), pendingStampReward = premio))
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(10_000)
        advanceUntilIdle()

        assertEquals(6000, pedidos.single().stampRewardExpectedTotal)
        assertEquals("apartado", listOf(6000), apartados)
        assertEquals("cambio de $100", listOf<Int?>(4000), cambios)
        assertEquals("/pay", listOf(6000), cobrados)
    }

    @Test
    fun `A-T0_20 r13 #2 y r14 #2 - las consultas de terminales del cobro anterior llegan tarde y no vacían ni tapan la lista del nuevo`() = runTest {
        val viejas = CompletableDeferred<Unit>()
        val pax = TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)))
        var consultas = 0
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } coAnswers {
            when (++consultas) {
                1 -> { viejas.await(); TerminalListResult.Success(emptyList()) } // la sonda del primer arranque
                2 -> { viejas.await(); TerminalListResult.Error("Error de conexión") } // la del primer selector
                else -> pax
            }
        }

        vm.startPaymentFlow(base)
        vm.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        vm.startPaymentFlow(base) // el cobro de nuevo, tras la corrección
        vm.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertTrue("las dos del cobro nuevo ya contestaron", consultas >= 4)
        viejas.complete(Unit)
        advanceUntilIdle()

        assertNull((vm.state.value as PaymentFlowState.SelectingTerminal).sinLista)
        assertEquals(listOf("t1"), vm.onlineTerminals.value.map { it.terminalId })
        assertEquals(PaymentFlowViewModel.TerminalAvailability.AVAILABLE, vm.terminalAvailability.value)
    }

    // MARK: - v16-v19 · una sola salida al carrito (founder, 7-dic)

    private val panA70 = CambioDePrecio(externalId = "l-pan", productId = "p-pan", productName = "Pan", catalogAt = cat, displayedUnitPriceCents = 6000, unitPriceCents = 7000)
    private val combo = CartItem(
        id = "l-combo", type = CartItemType.ProductItem("p-combo"), name = "Combo", unitPrice = 3000, catalogAt = cat,
        promotionInstanceId = "pi-1", promotionId = "promo-1", promotionGroupId = "g-1", promotionOptionId = "o-1",
    )
    private val miel = SelectedModifier(groupId = "g-extras", groupName = "Extras", modifierId = "m-miel", modifierName = "Miel", priceInCents = 100)
    private val conPromocion = base.copy(items = listOf(cafe.copy(selectedModifiers = listOf(miel)), pan, combo))

    private fun precio409(cambios: List<CambioDePrecio>) =
        Respuesta(Result.failure<CreateOrderResponse>(OrderRepository.ServerException(409, "El precio cambió.", cambiosDePrecio = cambios)))

    @Test
    fun `A-T0_21 r17 #3 - venta con premio y promoción (sin el total) - el 409 de precio cierra el cobro con tarjeta y en efectivo`() = runTest {
        for (efectivo in listOf(false, true)) {
            setup()
            pedidos.clear()
            cuandoSeCreaLaOrden(precio409(listOf(panA70)))
            val montos = montoEnLaTerminal()
            cobradoEnEfectivo()

            vm.startPaymentFlow(conPromocion)
            if (efectivo) { vm.selectPaymentMethod(PaymentMethod.CASH); vm.processCashPayment(20_000) } else tarjeta()
            advanceUntilIdle()

            assertNull("no viaja el total", pedidos.single().stampRewardExpectedTotal)
            assertTrue("nada a la PAX", montos.isEmpty())
            ningunEfectivo()
            assertTrue("sale al carrito", vm.debeSalir.value)
            val correccion = requireNotNull(vm.tomarTotalCambiado()).total
            assertEquals(listOf(panA70), correccion.cambiosDePrecio)
        }
    }

    @Test
    fun `A-T0_21b r18 #2 - con «Ya pagó de otra forma» el 409 de precio se queda en el cobro, como hoy`() = runTest {
        cuandoSeCreaLaOrden(precio409(listOf(panA70)))
        cobradoEnEfectivo()

        vm.startPaymentFlow(conPromocion)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        advanceUntilIdle()

        assertFalse(vm.debeSalir.value)
        assertNull(vm.tomarTotalCambiado())
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    @Test
    fun `A-T0_21c r22 #2 - el 409 de precio de la venta con promoción corrige sólo precios, como hoy`() = runTest {
        for (venta in listOf(conPromocion)) {
            setup()
            cuandoSeCreaLaOrden(precio409(listOf(panA70)))
            montoEnLaTerminal()

            vm.startPaymentFlow(venta)
            tarjeta()
            advanceUntilIdle()

            val correccion = requireNotNull(vm.tomarTotalCambiado()).total
            assertEquals(listOf(panA70), correccion.cambiosDePrecio)
            assertEquals("sin descuentos: el carrito no toma media información", emptyList<DescuentoVigente>(), correccion.descuentos)
        }
    }

    @Test
    fun `A-T0_21 sin premio el 409 de precio sigue como hoy, dentro del cobro`() = runTest {
        cuandoSeCreaLaOrden(precio409(listOf(panA70)))
        montoEnLaTerminal()

        vm.startPaymentFlow(conPromocion.copy(pendingStampReward = null))
        tarjeta()
        advanceUntilIdle()

        assertFalse(vm.debeSalir.value)
        assertNull(vm.tomarTotalCambiado())
    }

    @Test
    fun `A-T1c v27 - el precio de los extras viaja con el total - con promoción no, con la venta completa sí (tras un 409: A-T0_31)`() = runTest {
        cuandoSeCreaLaOrden(creada(), creada())
        montoEnLaTerminal()
        val conMiel = base.copy(items = listOf(cafe.copy(selectedModifiers = listOf(miel)), pan))

        for (venta in listOf(conPromocion, conMiel)) {
            setup()
            vm.startPaymentFlow(venta)
            tarjeta()
            advanceUntilIdle()
        }

        assertFalse("con promoción: como hoy", pedidos[0].preciosDeExtras)
        assertNull(pedidos[0].stampRewardExpectedTotal)
        assertTrue("completa: viajan el total y los extras (B13)", pedidos[1].preciosDeExtras)
        assertNotNull(pedidos[1].stampRewardExpectedTotal)
    }

    @Test
    fun `A-T0_7 v18 - «Transferencia» recibe el 409 de precio y se queda; la tarjeta recibe el de total; la corrección trae los dos`() = runTest {
        cuandoSeCreaLaOrden(precio409(listOf(panA70)), totalCambiado409())
        cobradoEnEfectivo()
        montoEnLaTerminal()

        vm.startPaymentFlow(base)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.entries.first()))
        advanceUntilIdle()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        tarjeta()
        advanceUntilIdle()

        val correccion = requireNotNull(vm.tomarTotalCambiado())
        assertEquals(listOf(7000), correccion.total.cambiosDePrecio.map { it.unitPriceCents })
        assertEquals(panDelDia20.descuentos, correccion.total.descuentos)
    }

    /** La lectura local de la caja abierta se queda esperando hasta abrir la puerta. */
    private fun cajaQueEspera(): CompletableDeferred<Unit> {
        val puerta = CompletableDeferred<Unit>()
        coEvery { cashDrawerRepository.getOpenSession() } coAnswers { puerta.await(); null }
        return puerta
    }

    @Test
    fun `A-T0_22c r19 #3 - la pantalla se va mientras la tarjeta lee la caja - ni venta ni terminal; al girar, sigue`() = runTest {
        for (gira in listOf(false, true)) {
            setup()
            pedidos.clear()
            cuandoSeCreaLaOrden(creada())
            val montos = montoEnLaTerminal()
            val caja = cajaQueEspera()

            vm.startPaymentFlow(base)
            tarjeta()
            runCurrent()
            vm.alSalirDeLaPantalla(gira = gira)
            caja.complete(Unit)
            advanceUntilIdle()

            if (gira) assertEquals("al girar sigue", 1, pedidos.size)
            else { assertTrue("ni venta", pedidos.isEmpty()); assertTrue("ni terminal", montos.isEmpty()) }
        }
    }

    @Test
    fun `A-T0_22d r20 #3 - «Cancelar» con la lectura de la caja detenida y otra venta abierta - la lectura vieja no toca el cobro nuevo`() = runTest {
        cuandoSeCreaLaOrden(creada())
        montoEnLaTerminal()
        val caja = cajaQueEspera()

        vm.startPaymentFlow(base)
        tarjeta()
        runCurrent()
        vm.cancel()
        vm.startPaymentFlow(CartState(items = listOf(cafe)))
        caja.complete(Unit)
        advanceUntilIdle()

        assertTrue("nada se crea", pedidos.isEmpty())
        assertFalse(vm.debeSalir.value)
        assertEquals(PaymentFlowState.SelectingPaymentMethod(4500), vm.state.value)
    }

    @Test
    fun `A-T0_22e r20 #2 - el efectivo con premio y la pantalla se va durante su lectura de la caja - ni venta ni efectivo`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()
        val caja = cajaQueEspera()

        vm.startPaymentFlow(base)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(5000)
        runCurrent()
        vm.alSalirDeLaPantalla()
        caja.complete(Unit)
        advanceUntilIdle()

        assertTrue("ni venta", pedidos.isEmpty())
        ningunEfectivo()
    }

    @Test
    fun `A-T0_22f r22 #1 - la transferencia tampoco se registra si la pantalla se va antes de llegar al SERVIDOR; la venta queda sin pagar`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()
        val caja = cajaQueEspera()

        vm.startPaymentFlow(base)
        vm.confirmManualChoice(ManualPaymentChoice.Fixed(ManualPaymentMethod.TRANSFER))
        runCurrent()
        vm.alSalirDeLaPantalla()
        caja.complete(Unit)
        advanceUntilIdle()

        assertTrue("regla del 7-dic: salir anula todo lo que no llegó al SERVIDOR", pedidos.isEmpty())
        ningunEfectivo()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    /** Un borrado que el disco no dejó escribir en una venta anterior: se reintenta antes del cobro (sin «Cancelar»). */
    private fun borradoPendiente(): CompletableDeferred<Unit> {
        @Suppress("UNCHECKED_CAST")
        val pendientes = PaymentFlowViewModel::class.java.getDeclaredField("porDescartar").apply { isAccessible = true }.get(vm) as MutableSet<String>
        pendientes += "llave-vieja"
        val puerta = CompletableDeferred<Unit>()
        coEvery { cashPaymentRepository.descartarReservaRechazada("llave-vieja") } coAnswers { puerta.await() }
        return puerta
    }

    @Test
    fun `A-T0_25 - el efectivo con premio espera el borrado pendiente y luego sí cobra (la continuación no se anula sola)`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        val borrado = borradoPendiente()
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(5000)
        runCurrent()
        borrado.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, pedidos.size)
    }

    @Test
    fun `A-T0_25b - lo mismo y la pantalla se va durante el borrado - ni venta ni efectivo, y vuelve a «Elige cómo cobrar»`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()

        vm.startPaymentFlow(base)
        val borrado = borradoPendiente()
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(5000)
        runCurrent()
        vm.alSalirDeLaPantalla()
        borrado.complete(Unit)
        advanceUntilIdle()

        assertTrue(pedidos.isEmpty())
        ningunEfectivo()
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    @Test
    fun `A-T0_28 (A-T5_14b) r18 #1 - con la promoción, el segundo «Cobrar» tras corregir el precio cobra lo del carrito, como hoy`() = runTest {
        cuandoSeCreaLaOrden(creada())
        val montos = montoEnLaTerminal()
        val corregida = conPromocion.copy(items = listOf(cafe.copy(selectedModifiers = listOf(miel)), pan.copy(unitPrice = 7000), combo))

        vm.startPaymentFlow(corregida)
        tarjeta()
        advanceUntilIdle()

        assertNull(pedidos.single().stampRewardExpectedTotal)
        assertFalse(pedidos.single().preciosDeExtras)
        assertEquals("café $46 + pan $70 − $10 + combo $30 − premio $45", listOf(9100), montos)
    }

    @Test
    fun `A-T0_29 r22 #4 - un segundo toque del mismo efectivo mientras el primero lee la caja no anula al primero`() = runTest {
        cuandoSeCreaLaOrden(creada())
        cobradoEnEfectivo()
        val caja = cajaQueEspera()

        vm.startPaymentFlow(base)
        vm.confirmCashPreset(5000)
        runCurrent()
        vm.confirmCashPreset(5000)
        caja.complete(Unit)
        advanceUntilIdle()

        assertEquals("se cobra una vez", 1, pedidos.size)
    }

    @Test
    fun `A-T0_30 r22 #5 - la tarjeta que espera un borrado local no sale si la pantalla se va`() = runTest {
        cuandoSeCreaLaOrden(creada())
        val montos = montoEnLaTerminal()

        vm.startPaymentFlow(base)
        val borrado = borradoPendiente()
        tarjeta()
        runCurrent()
        vm.alSalirDeLaPantalla()
        borrado.complete(Unit)
        advanceUntilIdle()

        assertTrue("ni venta", pedidos.isEmpty())
        assertTrue("ni terminal", montos.isEmpty())
        assertTrue("${vm.state.value}", vm.state.value is PaymentFlowState.SelectingPaymentMethod)
    }

    // Aquí no hay `createComposeRule`: el cableado de la pantalla se revisa en la fuente, como en AvisoQuitarValeTest.
    @Test
    fun `A-T0_26 r19 #2 - abrir «Ya pagó de otra forma» o «Personalizado» anula los toques pendientes; girar no es salir`() {
        val seleccion = java.io.File("src/main/java/com/avoqado/pos/payment/presentation/PaymentMethodSelectionScreen.kt").readLines()
        val aperturas = seleccion.withIndex().filter { (_, l) -> l.trim() == "showManualMethodSheet = true" || l.trim() == "showCustomCashSheet = true" }
        assertEquals("las cinco aperturas de hoja", 5, aperturas.size)
        aperturas.forEach { (i, l) -> assertEquals("antes de «${l.trim()}» (línea ${i + 1})", "onHojaAbierta()", seleccion[i - 1].trim()) }
        val flujo = java.io.File("src/main/java/com/avoqado/pos/payment/presentation/PaymentFlowScreen.kt").readText()
        assertEquals(2, Regex("onHojaAbierta = viewModel::toqueDeLaCajera").findAll(flujo).count())
        assertTrue(flujo.contains("viewModel.alSalirDeLaPantalla(gira = actividad?.isChangingConfigurations == true)"))
    }

    // MARK: - Andamiaje

    private val uberEats = TenderTypeOption("tender-uber", 1, "Uber Eats", false, "OTHER", false, "PRIMARY", 1, opensCashDrawer = false)

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true)
    private val kdsRepository = mockk<KDSRepository>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val tenderTypeRepository = mockk<TenderTypeRepository>(relaxed = true)

    private lateinit var vm: PaymentFlowViewModel

    @Before
    fun setup() {
        // v32: casi todas estas pruebas hablan con un SERVIDOR que ya mostró que revisa el total; las de A-T0_2b/2c lo apagan.
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = true
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)))
        every { cashPaymentRepository.processCashPayment(any(), any()) } answers {
            val cambio = secondArg<Int>() - firstArg<Int>()
            if (cambio >= 0) CashPaymentResult.Success(changeCents = cambio) else CashPaymentResult.InsufficientFunds(shortfall = -cambio)
        }
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any()) } returns null
        coEvery { kdsRepository.createOrder(any(), any(), any(), any()) } returns Result.success(Unit)
        every { tenderTypeRepository.tenderTypes } returns MutableStateFlow(listOf(uberEats))
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        every { areaTicketRepository.session.current() } returns null
        vm = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = tenderTypeRepository,
            terminalPaymentService = terminalPaymentService,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk<PaymentSyncService>(relaxed = true),
            cashDrawerRepository = cashDrawerRepository,
            kdsRepository = kdsRepository,
            kdsOrderBus = mockk<KDSOrderBus>(relaxed = true),
            printerService = printerService,
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = ComandaDispatcher(
                mockk<PrintConfigRepository>(relaxed = true),
                ReintentoDeComanda(mockk<ComandaPrinter>(relaxed = true), reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                printerService,
            ),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
        )
    }
}
