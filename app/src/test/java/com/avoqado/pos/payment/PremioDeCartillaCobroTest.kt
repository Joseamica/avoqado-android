package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.loyalty.cotizado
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
import com.avoqado.pos.payment.data.TerminalListResult
import com.avoqado.pos.payment.data.TerminalPaymentResult
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.StampRewardOnOrder
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO — el premio de la cartilla se COBRA descontado.
 *
 * Defecto encontrado el 2026-09-27: la caja mandaba `stampRewardId`, el servidor quemaba el
 * premio y bajaba la cuenta, pero la caja cobraba el precio de lista (sólo adoptaba el total
 * del servidor en ventas con promoción). Con tarjeta el cliente pagaba de más; en efectivo el
 * premio ni siquiera viajaba.
 *
 * Estándar de Square y Toast: el premio es un descuento en la cuenta ANTES de elegir cómo se
 * paga, el servidor calcula cuánto vale y se cobra el total que ya lo trae. Aquí: el carrito
 * resta un ESTIMADO con la regla del servidor, y al crear la venta manda lo que el servidor
 * CONFIRMA (`stampReward.discountAmount`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PremioDeCartillaCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val cafe = CartItem(
        id = "l-cafe",
        type = CartItemType.ProductItem("p-cafe"),
        name = "Café de especialidad",
        unitPrice = 10000,
    )

    private val premio30 = PremioPorAplicar(id = "rw1", etiqueta = "\$30 de premio", tipo = "FIXED_AMOUNT", valor = 30.0)

    /** $100 de café con el premio de $30 aplicado: el carrito dice $70. */
    private val carritoConPremio = CartState(items = listOf(cafe), pendingStampReward = premio30)

    private fun respuesta(premio: StampRewardOnOrder?) = Result.success(
        // El total del servidor NO se usa para esto (tras el canje hoy pierde la propina y el
        // descuento de cuenta — arreglo pendiente en el servidor). Por eso va un número absurdo:
        // si alguien vuelve a leerlo aquí, estas pruebas lo cachan.
        CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 1.0, stampReward = premio)),
    )

    // MARK: - El caso que originó esto

    @Test
    fun `una venta con premio aplicado cobra el total con el premio descontado`() = runTest {
        val premioEnviado = slot<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0, rewardLabel = "\$30 de premio"))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("el premio viaja en la creación", "rw1", premioEnviado.captured)
        assertEquals("se cobra \$100 − \$30 que confirmó el servidor", 7000, monto.captured)
    }

    @Test
    fun `P1 en efectivo el premio SI viaja y se cobra descontado`() = runTest {
        // Antes, el camino de efectivo creaba la orden SIN el premio: se perdía en silencio.
        every { cashPaymentRepository.processCashPayment(7000, 10000) } returns CashPaymentResult.Success(changeCents = 3000)
        val premioEnviado = slot<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        val cobrado = slot<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()

        assertEquals("rw1", premioEnviado.captured)
        assertEquals(7000, cobrado.captured)
        val exito = paymentViewModel.state.value as PaymentFlowState.Success
        assertEquals("con \$100 en la mano, el cambio es de \$30", 3000, exito.changeAmount)
    }

    @Test
    fun `P1 si el servidor confirma otro monto, manda el servidor`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 25.0))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("el estimado era \$30; el servidor aplicó \$25", 7500, monto.captured)
    }

    @Test
    fun `P1 si el servidor NO aplico el premio se cobra completo y la caja lo dice`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = false, reason = "Este premio ya fue canjeado."))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("el premio no se quemó: se cobra el precio completo", 10000, monto.captured)
        val aviso = paymentViewModel.avisoDelPremio.value
        assertNotNull("nunca en silencio", aviso)
        assertTrue(aviso!!.contains("Este premio ya fue canjeado."))
    }

    @Test
    fun `P1 en efectivo, si el premio no se aplico y el dinero no alcanza, NO se registra y se pide el total real`() = runTest {
        // El cliente dio $70 contra el total con premio, pero el premio se rechazó (hallazgo P1 de
        // Codex, 27-sep): registrar $70 dejaba la cuenta debiendo $30 y la caja la daba por
        // liquidada. Ahora no se registra nada: se vuelve a elegir cómo paga, con el total real.
        every { cashPaymentRepository.processCashPayment(7000, 7000) } returns CashPaymentResult.Success(changeCents = 0)
        every { cashPaymentRepository.processCashPayment(10000, 10000) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = false, reason = "Este premio ya venció."))
        val cobrado = mutableListOf<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        assertTrue("no se registra un cobro corto", cobrado.isEmpty())
        val estado = paymentViewModel.state.value
        assertTrue("se vuelve a elegir cómo paga: $estado", estado is PaymentFlowState.SelectingPaymentMethod)
        assertEquals(10000, (estado as PaymentFlowState.SelectingPaymentMethod).amount)
        val aviso = paymentViewModel.avisoDelPremio.value!!
        assertTrue(aviso, aviso.contains("Este premio ya venció."))
        assertTrue(aviso, aviso.contains("\$100.00"))

        // El cajero cobra el total real: se registra contra la MISMA orden, sin crear otra.
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()
        assertEquals(listOf(10000), cobrado)
        io.mockk.coVerify(exactly = 1) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) }
    }

    @Test
    fun `P1 si el premio fue rechazado y el pago se encola, la cola guarda lo que de verdad se cobro`() = runTest {
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = false, reason = "Este premio ya fue canjeado."))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.failure(java.net.UnknownHostException())
        val encolado = slot<CreateOrderRequest>()
        val capturado = slot<Int>()
        coEvery {
            cashPaymentRepository.queueCashPayment(
                capture(encolado), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), capture(capturado), any(), any(), venueId = any(), lineasDelTicket = any(),
            )
        } returns "queued-1"

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()

        assertEquals("el pago encolado vale lo cobrado ($100), no el estimado del carrito ($70)", 10000, capturado.captured)
        assertEquals("el pedido conserva su estimado original", 7000, encolado.captured.total)
    }

    @Test
    fun `P1 en pago dividido con premio rechazado el resto se mide contra el precio completo`() = runTest {
        every { cashPaymentRepository.processCashPayment(5000, 5000) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = false, reason = "Este premio ya fue canjeado."))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(5000)
        advanceUntilIdle()

        val completion = paymentViewModel.consumeCompletion()!!
        assertEquals("$100 − $50 cobrados = $50, no los $20 del estimado", 5000, completion.remainingBalanceCents)
    }

    @Test
    fun `P1 un premio que deja la cuenta en cero cierra la venta sin mandar $0 a la terminal`() = runTest {
        val premioTotal = PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 100.0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 100.0))
        val cobrado = slot<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(CartState(items = listOf(cafe), pendingStampReward = premioTotal))
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        assertEquals("la cuenta en $0 se cierra con un registro de $0", 0, cobrado.captured)
        assertTrue(paymentViewModel.state.value is PaymentFlowState.Success)
    }

    @Test
    fun `P1 el ticket IMPRESO cuadra - el premio sale como descuento`() = runTest {
        every { cashPaymentRepository.processCashPayment(7000, 7000) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(impreso)) } returns mockk(relaxed = true)

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()
        paymentViewModel.reprintReceipt()
        advanceUntilIdle()

        assertEquals(10000, impreso.captured.subtotal)
        assertEquals(3000, impreso.captured.discountAmount)
        assertEquals(7000, impreso.captured.total)
    }

    /**
     * D9 (hz:ca384958, SAMSUNG 3-dic): «Reintentar» tras una venta con premio sin respuesta. El reintento avisa que la persona pide
     * intentar de verdad ANTES de volver a crear la venta (si no, `RendirseRapido` la saca al instante con el recuerdo de la falla) y
     * viaja con la MISMA llave: si la primera sí llegó al SERVIDOR, éste devuelve la misma orden y no se cobra dos veces.
     */
    @Test
    fun `P1 D9 Reintentar pide un intento de verdad y manda la misma llave`() = runTest {
        val conectividad = mockk<com.avoqado.pos.core.util.ConnectivityMonitor>(relaxed = true)
        every { conectividad.isConnected } returns kotlinx.coroutines.flow.MutableStateFlow(true)
        every { conectividad.isServerReachable } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        every { conectividad.sinRespuesta } returns kotlinx.coroutines.flow.MutableStateFlow(false)
        paymentViewModel = crearViewModel(conectividad)
        val llaves = mutableListOf<String>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any())
        } returnsMany listOf(
            Result.failure(java.net.SocketTimeoutException("sin respuesta")),
            respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0)),
        )

        every { cashPaymentRepository.processCashPayment(7000, 10000) } returns CashPaymentResult.Success(changeCents = 3000)
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()
        val primero = paymentViewModel.state.value
        assertTrue("$primero", primero is PaymentFlowState.Error && primero.message.contains("necesita internet"))

        paymentViewModel.retry()
        advanceUntilIdle()

        io.mockk.coVerifyOrder {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
            conectividad.pedirReintento(llaves[0])
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        }
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Success)
        assertEquals(2, llaves.size)
        assertEquals("el reintento usa la llave del primer intento", llaves[0], llaves[1])
        io.mockk.coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `P1 sin red, una venta con premio NO se encola ni se registra - el premio necesita internet`() = runTest {
        // Regla offline §5 (y Square): el canje de lealtad es online a propósito. Encolar el premio
        // abría huecos de dinero al reconectar (hallazgos de Codex, rondas 1 y 2). Sin red se dice y
        // el cajero reintenta o quita el premio.
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.failure(java.net.UnknownHostException())

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
        io.mockk.coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error)
        assertTrue((estado as PaymentFlowState.Error).message.contains("necesita internet"))
    }

    @Test
    fun `en pago dividido la parte que eligio el cajero no se toca`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("el resto lo dice el saldo del servidor", 5000, monto.captured)
    }

    @Test
    fun `P1 el ticket cuadra - el premio sale como descuento con el monto que confirmo el servidor`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 25.0))
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConPremio)
        // Antes de crear la venta, el ticket usa el estimado del carrito.
        paymentViewModel.buildPaymentContext().let {
            assertEquals(3000, it.discountCents)
            assertEquals(it.subtotalCents - it.discountCents, it.totalCents)
        }
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        // Ya creada: manda lo que el servidor confirmó ($25), y subtotal − descuento = total.
        val ticket = paymentViewModel.buildPaymentContext()
        assertEquals(2500, ticket.discountCents)
        assertEquals(7500, ticket.totalCents)
        assertEquals(ticket.subtotalCents - ticket.discountCents, ticket.totalCents)
        assertFalse("el premio ya tiene su descuento (hz:afea9bc6:D4)", ticket.items.any { it.name == "Cambio de precio" })
    }

    @Test
    fun `sin premio, la venta se cobra exactamente como antes`() = runTest {
        val premioEnviado = slot<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 1.0)))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(CartState(items = listOf(cafe)))
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertNull(premioEnviado.captured)
        assertEquals(10000, monto.captured)
        assertNull(paymentViewModel.avisoDelPremio.value)
    }

    // MARK: - El contrato con el servidor

    @Test
    fun `P1 con premio el pedido declara que la caja lo descuenta`() {
        val conPremio = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1",
                stampRewardId = "rw1",
                stampRewardExpectedDiscount = 3000,
            ),
        ).jsonObject
        val sinPremio = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1",
            ),
        ).jsonObject

        // Sin `stampRewardAware` el servidor ignora el premio: es el candado para las cajas viejas.
        assertEquals("rw1", conPremio["stampRewardId"]!!.jsonPrimitive.content)
        assertTrue(conPremio["stampRewardAware"]!!.jsonPrimitive.boolean)
        assertEquals(3000, conPremio["stampRewardExpectedDiscount"]!!.jsonPrimitive.content.toInt())
        assertFalse(sinPremio.containsKey("stampRewardExpectedDiscount"))
        assertFalse(sinPremio.containsKey("stampRewardId"))
        assertFalse("sin premio el cuerpo queda como siempre", sinPremio.containsKey("stampRewardAware"))
    }

    @Test
    fun `el resultado del premio se lee de la respuesta real del servidor`() {
        val json = """{"id":"order-1","orderNumber":"ORD-1","total":75,
            "stampReward":{"applied":true,"discountAmount":30,"rewardLabel":"${'$'}30 de premio"}}"""
        val orden = Json { ignoreUnknownKeys = true }.decodeFromString(OrderData.serializer(), json)

        assertEquals(true, orden.stampReward?.applied)
        assertEquals(3000, orden.stampReward?.discountCents)
    }

    // MARK: - Tarjeta de sellos fase 1 (hz:ca384958:D2): la caja estima con la PARTE del premio

    private val parteCafe = com.avoqado.pos.loyalty.data.ParteDelPremio(tipo = "PRODUCTO", productId = "p-cafe", nombre = "Café")
    private fun premioDeCafe(parte: com.avoqado.pos.loyalty.data.ParteDelPremio = parteCafe) =
        PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FREE_PRODUCT", valor = null, partes = listOf(parte))

    @Test
    fun `la venta manda stampRewardPartsAware`() {
        val conPremio = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1",
                stampRewardId = "rw1",
                stampRewardExpectedDiscount = 4500,
            ),
        ).jsonObject
        val sinPremio = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1",
            ),
        ).jsonObject

        // Con la marca el SERVIDOR calcula el premio con su parte y exige lo que esta caja descontó.
        assertTrue(conPremio["stampRewardAware"]!!.jsonPrimitive.boolean)
        assertTrue(conPremio["stampRewardPartsAware"]!!.jsonPrimitive.boolean)
        assertEquals(4500, conPremio["stampRewardExpectedDiscount"]!!.jsonPrimitive.content.toInt())
        assertFalse("sin premio el cuerpo queda como siempre", sinPremio.containsKey("stampRewardPartsAware"))
    }

    // MARK: - Fase 2 (hz:ca384958:D3): la caja declara el combo

    @Test
    fun `el cuerpo manda stampRewardComboAware con el premio y stampRewardVersion solo si viene`() {
        fun cuerpo(version: String?, efectivo: com.avoqado.pos.payment.data.EfectivoDelCombo? = null) = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1",
                stampRewardId = "rw1",
                stampRewardExpectedDiscount = 11500,
                stampRewardVersion = version,
                stampRewardCash = efectivo,
            ),
        ).jsonObject
        val combo = cuerpo("2026-12-01T10:00:00.000Z", com.avoqado.pos.payment.data.EfectivoDelCombo(10000, 500, "NEAREST"))
        assertTrue(combo["stampRewardComboAware"]!!.jsonPrimitive.boolean)
        assertTrue(combo["stampRewardPartsAware"]!!.jsonPrimitive.boolean)
        assertEquals("2026-12-01T10:00:00.000Z", combo["stampRewardVersion"]!!.jsonPrimitive.content)
        val efectivo = combo["stampRewardCash"]!!.jsonObject
        assertEquals(10000, efectivo["receivedCents"]!!.jsonPrimitive.content.toInt())
        assertEquals(500, efectivo["tipCents"]!!.jsonPrimitive.content.toInt())
        assertEquals("NEAREST", efectivo["roundingMode"]!!.jsonPrimitive.content)

        val unaParte = cuerpo(null)
        assertTrue("la marca va con cualquier premio", unaParte["stampRewardComboAware"]!!.jsonPrimitive.boolean)
        assertFalse("sin combo no hay versión: el canje de una parte sigue su contrato", unaParte.containsKey("stampRewardVersion"))
        assertFalse(unaParte.containsKey("stampRewardCash"))
        val sinPremio = Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(
            request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"), staffId = "s1",
            stampRewardVersion = "v", stampRewardCash = com.avoqado.pos.payment.data.EfectivoDelCombo(1, 0, "OFF"),
        )).jsonObject
        assertFalse("sin premio el cuerpo queda como siempre", sinPremio.containsKey("stampRewardComboAware"))
        assertFalse(sinPremio.containsKey("stampRewardVersion"))
        assertFalse(sinPremio.containsKey("stampRewardCash"))
    }

    private val gelYLimonada = PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "2026-12-01T10:00:00.000Z",
        partes = listOf(
            com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel"),
            com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada"),
        ),
    )
    private val cuentaDelCombo = listOf(
        cafe.copy(id = "l-gel", type = CartItemType.ProductItem("p-gel"), unitPrice = 8000),
        cafe.copy(id = "l-limonada", type = CartItemType.ProductItem("p-limonada"), unitPrice = 3500),
        cafe.copy(id = "l-pan", type = CartItemType.ProductItem("p-pan"), unitPrice = 10000),
    )

    @Test
    fun `la venta con tarjeta manda stampRewardVersion del combo`() = runTest {
        val versiones = mutableListOf<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = captureNullable(versiones), stampRewardCash = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 115.0))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada).cotizado(11500))
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(listOf<String?>("2026-12-01T10:00:00.000Z"), versiones)
    }

    @Test
    fun `una venta con la pieza del premio manda el premio y se cobra sin la pieza`() = runTest {
        val carrito = CartState(items = listOf(cafe.copy(unitPrice = 4500), cafe.copy(id = "l-pan", type = CartItemType.ProductItem("p-pan"), unitPrice = 16500)),
            pendingStampReward = premioDeCafe())
        val premioEnviado = slot<String?>()
        val esperado = slot<Int?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), captureNullable(esperado), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 45.0))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("rw1", premioEnviado.captured)
        assertEquals("la caja declara lo que descontó: el café, no lo más caro", 4500, esperado.captured)
        assertEquals(16500, monto.captured)
    }

    @Test
    fun `si falta la pieza el premio no viaja y la venta se cobra completa`() = runTest {
        val carrito = CartState(items = listOf(cafe.copy(id = "l-pan", type = CartItemType.ProductItem("p-pan"), unitPrice = 16500)),
            pendingStampReward = premioDeCafe())
        val premioEnviado = slot<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 165.0)))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertNull("el servidor rechazaría un premio sin su pieza: no se manda", premioEnviado.captured)
        assertEquals(16500, monto.captured)
        val aviso = paymentViewModel.avisoDelPremio.value
        assertNotNull("nunca en silencio", aviso)
        assertTrue(aviso!!, aviso.contains("Agrega Café para usar el premio"))
    }

    @Test
    fun `con la foto omitida no declara faltante - manda el premio y deja que el servidor decida`() = runTest {
        val sinFoto = com.avoqado.pos.loyalty.data.ParteDelPremio(tipo = "CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = null)
        val carrito = CartState(items = listOf(cafe.copy(categoryId = "c-panes")), pendingStampReward = premioDeCafe(sinFoto))
        val premioEnviado = slot<String?>()
        val esperado = slot<Int?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), captureNullable(esperado), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 100.0))
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("rw1", premioEnviado.captured)
        assertNull("sin estimado no se declara un monto", esperado.captured)
    }

    @Test
    fun `en efectivo, si el servidor confirma menos, vuelve a pedir la diferencia`() = runTest {
        // Regresión: el premio se aplicó por $25 y no por los $30 de la pantalla; el efectivo recibido ($70) ya no alcanza.
        every { cashPaymentRepository.processCashPayment(7000, 7000) } returns CashPaymentResult.Success(changeCents = 0)
        every { cashPaymentRepository.processCashPayment(7500, 7500) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 25.0))
        val cobrado = mutableListOf<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        assertTrue("no se registra un cobro corto", cobrado.isEmpty())
        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.SelectingPaymentMethod)
        assertEquals(7500, (estado as PaymentFlowState.SelectingPaymentMethod).amount)
        assertEquals("El premio se aplicó por \$25.00. El total es \$75.00: faltan \$5.00.", paymentViewModel.avisoDelPremio.value)
    }

    @Test
    fun `si el servidor recalcula otro monto no aplica el premio y la caja dice cuanto descuenta ahora - tarjeta`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(
            StampRewardOnOrder(
                applied = false, code = "STAMP_REWARD_AMOUNT_CHANGED", discount = 25.0,
                reason = "El premio ahora descuenta \$25.00: revisa el cobro",
            ),
        )
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("la venta se creó sin el premio: se cobra el total que dice el servidor", 10000, monto.captured)
        assertEquals(
            "El premio ahora descuenta \$25.00. No se aplicó a esta venta. Se cobra el precio completo.",
            paymentViewModel.avisoDelPremio.value,
        )
    }

    @Test
    fun `si el servidor recalcula otro monto en efectivo vuelve a pedir el total real y dice cuanto descuenta ahora`() = runTest {
        every { cashPaymentRepository.processCashPayment(7000, 7000) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = false, code = "STAMP_REWARD_AMOUNT_CHANGED", discount = 25.0, reason = "revisa el cobro"))
        val cobrado = mutableListOf<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConPremio)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        assertTrue("no se registra un cobro corto", cobrado.isEmpty())
        assertEquals(10000, ((paymentViewModel.state.value) as PaymentFlowState.SelectingPaymentMethod).amount)
        assertEquals(
            "El premio ahora descuenta \$25.00. No se aplicó a esta venta. El total es \$100.00: faltan \$30.00.",
            paymentViewModel.avisoDelPremio.value,
        )
    }

    @Test
    fun `la respuesta de la venta trae el codigo y el monto nuevo del premio`() {
        val json = """{"id":"order-1","total":100,
            "stampReward":{"applied":false,"reason":"El premio ahora descuenta ${'$'}25.00: revisa el cobro",
            "code":"STAMP_REWARD_AMOUNT_CHANGED","discount":25}}"""
        val orden = Json { ignoreUnknownKeys = true }.decodeFromString(OrderData.serializer(), json)

        assertEquals("STAMP_REWARD_AMOUNT_CHANGED", orden.stampReward?.code)
        assertEquals(25.0, orden.stampReward?.discount!!, 0.0)
        assertEquals("un premio no aplicado no descuenta nada", 0, orden.stampReward?.discountCents)
    }

    // MARK: - Ronda 1 (hz:ca384958:D2) · C2: un premio que se quedó en el carrito sin viajar no se salta el total del SERVIDOR

    private val parteDePan = com.avoqado.pos.loyalty.data.ParteDelPremio(tipo = "PRODUCTO", productId = "p-pan", nombre = "Pan")

    /** $100 de café, un cupón que la caja estima en $10 y un premio de pan al que le falta su pieza (no viaja). */
    private fun carritoConCuponYPremioSinPieza() = CartState(
        items = listOf(cafe), orderDiscount = cuponDiez, pendingStampReward = premioDeCafe(parteDePan),
    )

    @Test
    fun `C2 un premio que no viajo no se salta el total que confirma el servidor`() = runTest {
        val carrito = carritoConCuponYPremioSinPieza()
        assertEquals("el premio sin pieza no resta nada: la caja estima \$90", 9000, carrito.totalCents)
        val premioEnviado = slot<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), captureNullable(premioEnviado), any(), capturedVenueId = any())
        } returns ordenConTotal(80.0)
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertNull("el premio no viaja", premioEnviado.captured)
        assertEquals("el cupón ahora descuenta \$20: se cobra lo que confirma el SERVIDOR", 8000, monto.captured)
        assertTrue("el aviso del premio va por separado", paymentViewModel.avisoDelPremio.value!!.contains("Agrega Pan para usar el premio"))
    }

    @Test
    fun `C2 en pago dividido el primer abono no pasa del saldo que confirma el servidor`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns ordenConTotal(40.0)
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(carritoConCuponYPremioSinPieza())
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("la venta entera sólo vale \$40: el abono de \$50 no se manda", 4000, monto.captured)
    }

    // MARK: - Ronda 2 (hz:ca384958:D2)

    /**
     * Ronda 3, E1 (cambia la prueba de D1, que fijaba 7000): con un premio «por confirmar» la cuenta local vale $105 porque no resta el premio;
     * la CAJERA elige abonar $70 y el SERVIDOR confirma el premio de $45, así que la venta ya vale $60. El primer abono nunca pasa de la
     * venta entera calculada con el premio CONFIRMADO (cobrar de menos una parte es aceptable —el resto sale del saldo del SERVIDOR—,
     * cobrar de más con tarjeta no).
     */
    private fun carritoConPremioPorConfirmar(): CartState {
        val sinFoto = com.avoqado.pos.loyalty.data.ParteDelPremio(tipo = "CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = null)
        return CartState(
            items = listOf(
                cafe.copy(unitPrice = 4500, categoryId = "c-cafes"),
                cafe.copy(id = "l-pan", type = CartItemType.ProductItem("p-pan"), unitPrice = 6000, categoryId = "c-panes"),
            ),
            pendingStampReward = premioDeCafe(sinFoto),
        )
    }

    @Test
    fun `E1 en pago dividido con premio por confirmar el abono a la terminal no pasa de la venta con el premio confirmado`() = runTest {
        val carrito = carritoConPremioPorConfirmar()
        assertEquals("«Se calcula al cobrar»", 0, carrito.stampRewardCents)
        assertEquals("la cuenta local no resta el premio", 10500, carrito.totalCents)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 45.0))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 7000)
        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("\$105 − \$45 confirmados = \$60: la tarjeta no paga \$10 de más", 6000, monto.captured)
    }

    @Test
    fun `E1 en pago dividido con premio por confirmar el efectivo registrado no pasa de la venta con el premio confirmado`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 45.0))
        val cobrado = slot<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 7000)
        paymentViewModel.startPaymentFlow(carritoConPremioPorConfirmar())
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        assertEquals("se registran los \$60 que vale la venta, no los \$70 tecleados", 6000, cobrado.captured)
    }

    @Test
    fun `E1 en pago dividido con premio por confirmar el efectivo que se encola sin red tampoco pasa de la venta con el premio confirmado`() = runTest {
        // La orden SÍ se creó (el SERVIDOR confirmó el premio) y el primer /pay no llega: el efectivo se encola con el importe topado.
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 45.0))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.failure(java.net.UnknownHostException())
        val encolado = slot<Int>()
        coEvery {
            cashPaymentRepository.queueCashPayment(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), capture(encolado), any(), any(), venueId = any(), lineasDelTicket = any(),
            )
        } returns "queued-1"

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 7000)
        paymentViewModel.startPaymentFlow(carritoConPremioPorConfirmar())
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(7000)
        advanceUntilIdle()

        assertEquals("la cola guarda lo que vale la venta con el premio confirmado", 6000, encolado.captured)
    }

    @Test
    fun `E1 regresion - con el premio confirmado igual al estimado un abono menor que la venta no se toca`() = runTest {
        // Café de $90 con un premio de $30 (estimado = confirmado): la venta vale $60 y la CAJERA abona $50.
        val carrito = CartState(items = listOf(cafe.copy(unitPrice = 9000)), pendingStampReward = premio30)
        assertEquals(6000, carrito.totalCents)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns respuesta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("el abono de \$50 cabe en la venta de \$60: sale tal cual", 5000, monto.captured)
    }

    @Test
    fun `D6 un premio que no viajo deja lo confirmado en cero para que el abono por producto lo descarte`() = runTest {
        every { cashPaymentRepository.processCashPayment(5000, 5000) } returns CashPaymentResult.Success(changeCents = 0)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 100.0)))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.setSplitConfig(type = "CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(CartState(items = listOf(cafe), pendingStampReward = premioDeCafe(parteDePan)))
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(5000)
        advanceUntilIdle()

        val completion = paymentViewModel.consumeCompletion()!!
        assertEquals("0 = «no se aplicó»: el carrito suelta el premio pendiente en vez de re-estimarlo", 0, completion.premioConfirmadoCents)
    }

    // MARK: - Andamiaje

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

    private lateinit var paymentViewModel: PaymentFlowViewModel

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns
            TpvSettings(showReviewScreen = false, showTipScreen = false)
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            TerminalListResult.Success(
                listOf(OnlineTerminal(terminalId = "t1", name = "Terminal 1", isOnline = true, hasSocket = true)),
            )
        every { cashPaymentRepository.processCashPayment(any(), any()) } returns
            CashPaymentResult.Success(changeCents = 0)
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) } returns null
        coEvery { kdsRepository.createOrder(any(), any(), any(), any()) } returns Result.success(Unit)
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { areaTicketRepository.session.current() } returns null
        coEvery { printConfigRepository.refresh(any()) } returns Unit
        every { printConfigRepository.getCurrentConfig() } returns PrintConfig()
        coEvery { comandaPrinter.printComandas(any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 0, lastError = null)

        paymentViewModel = crearViewModel()
    }

    private fun crearViewModel(conectividad: com.avoqado.pos.core.util.ConnectivityMonitor? = null) =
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
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = ComandaDispatcher(
                printConfigRepository,
                ReintentoDeComanda(comandaPrinter, reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                printerService,
            ).enElHiloDeLaPrueba(),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            connectivityMonitor = conectividad,
        )

    // MARK: - D5 (5-nov): el cupón cobra lo que dice el SERVIDOR y, como el premio, sin red no se encola

    private val cuponDiez = com.avoqado.pos.pos.data.model.Discount(
        id = "coupon_c",
        name = "Diez (DESC10)",
        value = 10.0,
        couponCode = "DESC10",
    )
    private val carritoConCupon = CartState(items = listOf(cafe), orderDiscount = cuponDiez)

    private fun ordenConTotal(total: Double) = Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = total)))

    @Test
    fun `P1 el cupon viaja al crear la venta y se cobra el total del servidor`() = runTest {
        val pedido = slot<com.avoqado.pos.payment.data.model.CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(pedido), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns ordenConTotal(90.0)
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConCupon)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("DESC10", pedido.captured.couponCode)
        assertEquals(1000, pedido.captured.discount)
        assertEquals(9000, monto.captured)
    }

    @Test
    fun `P1 si el cupon cambio de valor se cobra lo que calculo el servidor, no el estimado del carrito`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns ordenConTotal(80.0)
        val monto = slot<Int>()
        coEvery {
            terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any())
        } returns TerminalPaymentResult.Error("Terminal timeout")

        paymentViewModel.startPaymentFlow(carritoConCupon)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals(8000, monto.captured)
    }

    @Test
    fun `P1 sin red, una venta con cupon NO se encola ni se registra`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.failure(java.net.UnknownHostException())

        paymentViewModel.startPaymentFlow(carritoConCupon)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(9000)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
        io.mockk.coVerify(exactly = 0) {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), venueId = any(), lineasDelTicket = any())
        }
        io.mockk.coVerify(exactly = 0) { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any(), roundingCents = any(), cajaDelCobro = any()) }
        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error)
        assertEquals(com.avoqado.pos.payment.data.model.MENSAJE_CUPON_SIN_RED, (estado as PaymentFlowState.Error).message)
    }

    @Test
    fun `P1 sin respuesta del servidor con tarjeta, el mensaje es el del cupon`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns Result.failure(java.net.SocketTimeoutException())

        paymentViewModel.startPaymentFlow(carritoConCupon)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error)
        assertTrue((estado as PaymentFlowState.Error).message.startsWith("Sin conexión"))
    }

    @Test
    fun `P1 con efectivo y un cupon que cambio de valor no se registra un cobro corto`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any())
        } returns ordenConTotal(95.0)

        paymentViewModel.startPaymentFlow(carritoConCupon)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(9000)
        advanceUntilIdle()

        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.SelectingPaymentMethod)
        assertEquals(9500, (estado as PaymentFlowState.SelectingPaymentMethod).amount)
        assertTrue(paymentViewModel.avisoDelPremio.value!!.contains("cupón"))
    }
}
