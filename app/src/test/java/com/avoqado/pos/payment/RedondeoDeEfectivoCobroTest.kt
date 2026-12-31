package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.loyalty.cotizado
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.CreateOrderResponse
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.ModoDeRedondeo
import com.avoqado.pos.payment.domain.OrigenDelCobro
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.RefrescoDelCatalogo
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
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
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * 🔴 DINERO — redondeo de efectivo en el cobro del POS (Task 9). La venta queda exacta; el VM decide UNA vez por intento si el efectivo
 * liquida la cuenta y cuánto es `r`, lo guarda en la fila ANTES de la red y lo manda en `/pay`, `/fast` y la cola. Si el SERVIDOR corrige
 * el precio al crear la orden, importe, ajuste y cambio salen de `decidirTrasCorreccion` (decisión «B» del founder).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RedondeoDeEfectivoCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val modo = MutableStateFlow<ModoDeRedondeo?>(null)
    private lateinit var vm: PaymentFlowViewModel

    private fun linea(precio: Int, id: String = "e1") =
        CartItem(id = id, type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = precio, catalogAt = "2026-11-27T15:00:00.000Z")
    private fun carrito(precio: Int) = CartState(items = listOf(linea(precio)))

    /** Lo que el VM mandó a `/pay`: importe, ajuste y modo, por intento. */
    private val importes = mutableListOf<Int>()
    private val ajustes = mutableListOf<Int>()
    private val modos = mutableListOf<String?>()

    private fun creada(totalPesos: Double, vararg cambios: CambioDePrecio) {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = totalPesos, priceChanges = cambios.toList())))
    }

    private fun pagoResponde(r: Result<OrderRepository.CashPayResult>) {
        coEvery {
            orderRepository.recordCashPayment(
                any(), capture(importes), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = capture(ajustes), cashRoundingMode = captureNullable(modos),
            )
        } returns r
    }

    private fun cobrar(cart: CartState, recibido: Int, origen: OrigenDelCobro = OrigenDelCobro.NORMAL, resume: String? = null) {
        vm.startPaymentFlow(cart, resumeOrderId = resume, origen = origen)
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(recibido)
    }

    // MARK: - Lo que enseña la pantalla (lo decide el VM)

    @Test
    fun `hacia arriba la fila Efectivo pide 40 con su linea gris y la venta sigue en 39_92`() = runTest {
        modo.value = ModoDeRedondeo.UP
        vm.startPaymentFlow(carrito(3992))
        assertEquals(4000 to 8, vm.efectivoACobrar(3992))
        assertEquals("Redondeo +\$0.08 · hacia arriba", vm.lineaDeRedondeo(3992))
        assertEquals("la venta (el total grande) no cambia", 3992, vm.buildPaymentContext().totalCents)
    }

    @Test
    fun `un servidor viejo sin el ajuste no redondea`() = runTest {
        vm.startPaymentFlow(carrito(3992))
        assertEquals(3992 to 0, vm.efectivoACobrar(3992))
        assertNull(vm.lineaDeRedondeo(3992))
    }

    @Test
    fun `el modo se congela al abrir el cobro`() = runTest {
        modo.value = ModoDeRedondeo.UP
        vm.startPaymentFlow(carrito(3992))
        modo.value = ModoDeRedondeo.OFF
        assertEquals(4000 to 8, vm.efectivoACobrar(3992))
    }

    @Test
    fun `quedan 2 centavos hacia abajo y se cobran exactos`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        vm.startPaymentFlow(carrito(2))
        assertEquals(2 to 0, vm.efectivoACobrar(2))
    }

    @Test
    fun `mismo importe - como primer abono va exacto y como lo que queda se redondea`() = runTest {
        modo.value = ModoDeRedondeo.UP
        // Primer abono de $50.26 de una cuenta de $100.56: no liquida.
        vm.setSplitConfig("CUSTOMAMOUNT", customAmountCents = 5026)
        vm.startPaymentFlow(carrito(10056))
        assertEquals(5026 to 0, vm.efectivoACobrar(5026))
        // $50.26 es lo que queda tras una tarjeta de $50.30: liquida.
        vm.setSplitConfig("CUSTOMAMOUNT", customAmountCents = 5026)
        vm.startPaymentFlow(carrito(5026), resumeOrderId = "order-1")
        assertEquals(5050 to 24, vm.efectivoACobrar(5026))
    }

    @Test
    fun `un pedido de plataforma por cobrar nunca redondea`() = runTest {
        modo.value = ModoDeRedondeo.UP
        vm.startPaymentFlow(carrito(3992), resumeOrderId = "order-1", origen = OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO)
        assertEquals(3992 to 0, vm.efectivoACobrar(3992))
    }

    // MARK: - El cobro

    @Test
    fun `el cobro que liquida guarda r y el modo en la fila ANTES de mandar el pay`() = runTest {
        modo.value = ModoDeRedondeo.UP
        creada(39.92)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 4000)))

        cobrar(carrito(3992), recibido = 5000)
        advanceUntilIdle()

        coVerifyOrder {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), amountCents = 3992,
                tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(),
                lineasDelTicket = any(), restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
                cashRoundingCents = 8, cashRoundingMode = "UP")
            orderRepository.recordCashPayment(any(), 3992, any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = 8, cashRoundingMode = "UP")
        }
        assertEquals("el cambio sale de lo que entró al cajón", 1000, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    /** Fase 2 (hz:ca384958:D3, r12 #1): con un combo en efectivo, el SERVIDOR mide si alcanza con el MODO del intento, aunque r sea 0. */
    @Test
    fun `combo en efectivo con al mas cercano y ajuste 0 ($100_00) - stampRewardCash lleva roundingMode NEAREST, no null ni OFF`() = runTest {
        modo.value = ModoDeRedondeo.NEAREST
        val combo = com.avoqado.pos.loyalty.data.PremioPorAplicar(
            id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "2026-12-01T10:00:00.000Z",
            partes = listOf(
                com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel"),
                com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada"),
            ),
        )
        val cart = CartState(
            items = listOf(
                linea(8000, "l-gel").copy(type = CartItemType.ProductItem("p-gel")),
                linea(3500, "l-limonada").copy(type = CartItemType.ProductItem("p-limonada")),
                linea(10000, "l-pan").copy(type = CartItemType.ProductItem("p-pan")),
            ),
            pendingStampReward = combo,
        ).cotizado(11500)
        assertEquals("el combo deja la venta en \$100.00", 10000, cart.totalCents)
        val efectivo = mutableListOf<com.avoqado.pos.payment.data.EfectivoDelCombo?>()
        val versiones = mutableListOf<String?>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = captureNullable(versiones), stampRewardCash = captureNullable(efectivo))
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 100.0,
            stampReward = com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = true, discountAmount = 115.0))))
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))

        cobrar(cart, recibido = 10000)
        advanceUntilIdle()

        assertEquals(listOf<String?>("2026-12-01T10:00:00.000Z"), versiones)
        assertEquals(listOf<com.avoqado.pos.payment.data.EfectivoDelCombo?>(com.avoqado.pos.payment.data.EfectivoDelCombo(10000, 0, "NEAREST")), efectivo)
    }

    @Test
    fun `un abono que no liquida va con r 0 aunque haya modo`() = runTest {
        modo.value = ModoDeRedondeo.UP
        creada(100.56)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, remainingBalanceCents = 5030, orderPaymentStatus = "PARTIAL")))
        vm.setSplitConfig("CUSTOMAMOUNT", customAmountCents = 5026)

        cobrar(carrito(10056), recibido = 5026)
        advanceUntilIdle()

        assertEquals(listOf(5026), importes)
        assertEquals(listOf(0), ajustes)
        assertEquals(listOf<String?>(null), modos)
    }

    @Test
    fun `sin red el cobro se encola con su ajuste y el modo de la fila`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(39.92)
        pagoResponde(Result.failure(IOException("sin red")))

        cobrar(carrito(3992), recibido = 4000)
        advanceUntilIdle()

        coVerify {
            cashPaymentRepository.queueCashPayment(any(), any(), cashTenderedCents = 4000, changeCents = 50, rating = any(), orderId = "order-1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = 3992, tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                lineasDelTicket = any(), restanteEsperadoCents = any(), cashRoundingCents = -42, cashRoundingMode = "DOWN")
        }
    }

    @Test
    fun `lo recibido que no alcanza lo redondeado no se cobra`() = runTest {
        modo.value = ModoDeRedondeo.UP
        cobrar(carrito(3992), recibido = 3992)
        advanceUntilIdle()
        coVerify(exactly = 0) { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any()) }
    }

    // MARK: - El SERVIDOR corrige el precio al crear la orden (decisión «B»)

    private fun cambio(de: Int, a: Int) = CambioDePrecio("e1", "p1", "Café", "2026-11-27T15:00:00.000Z", de, a)

    @Test
    fun `mismo escalon hacia abajo - billete de 50 y respuesta perdida - el cambio es 10_50 en todos lados`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(39.82, cambio(3992, 3982))
        pagoResponde(Result.failure(IOException("respuesta perdida")))

        cobrar(carrito(3992), recibido = 5000)
        advanceUntilIdle()

        coVerify {
            cashPaymentRepository.actualizarApartado(any(), any(), 3982, "order-1", any(), cashRoundingCents = -32, cashRoundingMode = "DOWN",
                changeCents = null)
            cashPaymentRepository.queueCashPayment(any(), any(), cashTenderedCents = 5000, changeCents = 1050, rating = any(), orderId = "order-1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(),
                amountCents = 3982, tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                lineasDelTicket = any(), restanteEsperadoCents = any(), cashRoundingCents = -32, cashRoundingMode = "DOWN")
        }
        assertEquals(1050, (vm.state.value as PaymentFlowState.Success).changeAmount)
        assertFalse("mismo escalón: la cajera no devuelve nada más", vm.avisoDePrecio.value.orEmpty().contains("Devuelve"))
    }

    @Test
    fun `precio bajado con 39_50 recibidos - alcanza redondeado y no vuelve a pedir el pago`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(39.82, cambio(3992, 3982))
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 3950)))

        cobrar(carrito(3992), recibido = 3950)
        advanceUntilIdle()

        assertEquals(listOf(3982), importes)
        assertEquals(listOf(-32), ajustes)
        assertTrue(vm.state.value is PaymentFlowState.Success)
    }

    @Test
    fun `cambia el escalon y alcanza - se cobra exacto y el aviso dice que dio de mas`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(40.01, cambio(3999, 4001))
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 4001)))

        cobrar(carrito(3999), recibido = 5000)
        advanceUntilIdle()

        assertEquals(listOf(4001), importes)
        assertEquals(listOf(0), ajustes)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("El cambio correcto es \$9.99: diste \$0.51 de más."))
    }

    // MARK: - Cupón

    private val cupon = Discount(id = "coupon_c", name = "Cinco (DESC5)", value = 5.0, type = "FIXED", couponCode = "DESC5")

    @Test
    fun `cupon confirmado sin cambios con 39_50 recibidos hacia abajo no vuelve al selector`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(39.92)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 3950)))

        cobrar(CartState(items = listOf(linea(4492)), orderDiscount = cupon), recibido = 3950)
        advanceUntilIdle()

        assertEquals(listOf(3992), importes)
        assertEquals(listOf(-42), ajustes)
        assertNull(vm.avisoDelPremio.value)
    }

    @Test
    fun `el cupon de una orden nueva escribe su fila antes del pay con importe, ajuste y cambio`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        creada(39.92)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 3950)))

        cobrar(CartState(items = listOf(linea(4492)), orderDiscount = cupon), recibido = 5000)
        advanceUntilIdle()

        coVerifyOrder {
            cashPaymentRepository.reservarCobro(any(), any(), cashTenderedCents = 5000, changeCents = 1050, rating = any(), orderId = "order-1",
                orderExternalId = any(), customerId = any(), idempotencyKey = any(), manualMethod = any(), tenderType = any(), amountCents = 3992,
                tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(),
                lineasDelTicket = any(), restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
                cashRoundingCents = -42, cashRoundingMode = "DOWN")
            orderRepository.recordCashPayment(any(), 3992, any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = -42, cashRoundingMode = "DOWN")
        }
    }

    @Test
    fun `cupon que subio y no alcanza ni redondeado vuelve al selector y dice lo que pedira el siguiente intento`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        // Vio $39.99 (efectivo $39.50) y entregó $39.50; el SERVIDOR dice $40.01 (redondeado $40.00): faltan $0.50.
        creada(40.01)
        cobrar(CartState(items = listOf(linea(4499)), orderDiscount = cupon), recibido = 3950)
        advanceUntilIdle()

        assertTrue(vm.state.value is PaymentFlowState.SelectingPaymentMethod)
        assertEquals("El cupón cambió de valor. El total es \$40.00: faltan \$0.50.", vm.avisoDelPremio.value)
        coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
                cashRoundingCents = any(), cashRoundingMode = any())
        }
    }

    @Test
    fun `cupon que cambia el escalon sin priceChanges avisa que dio de mas y guarda el cambio ensenado en la captura`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        // Codex POS r1 #3: vio $39.99 (cambio enseñado $10.50 de $50); el SERVIDOR dice $40.01 por el cupón, SIN `priceChanges`.
        creada(40.01)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 4001)))

        cobrar(CartState(items = listOf(linea(4499)), orderDiscount = cupon), recibido = 5000)
        advanceUntilIdle()

        assertEquals(listOf(4001), importes)
        assertTrue(vm.avisoDePrecio.value.orEmpty(), vm.avisoDePrecio.value.orEmpty().contains("El cambio correcto es \$9.99: diste \$0.51 de más."))
        // La primera captura guarda el cambio ENSEÑADO ($10.50) y la fila el definitivo ($9.99): al reabrir, el aviso sale en Inicio.
        // Codex POS r2 #1: la referencia del pedido es la MISMA con que nació la orden en línea (la llave), no `offline-order:<llave>`.
        val externa = slot<String>()
        val llave = slot<String>()
        coVerify {
            cashPaymentRepository.reservarCobro(any(), any(), cashTenderedCents = 5000, changeCents = 999, rating = any(), orderId = "order-1",
                orderExternalId = capture(externa), customerId = any(), idempotencyKey = capture(llave), manualMethod = any(), tenderType = any(), amountCents = 4001,
                tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(), enLugarDe = any(),
                lineasDelTicket = any(), restanteEsperadoCents = any(), antesDeGuardar = any(), seDaPorCobradaAlAbandonar = any(),
                cashRoundingCents = 0, cashRoundingMode = null, cambioEnsenadoCents = 1050)
        }
        assertEquals(llave.captured, externa.captured)
    }

    // MARK: - hz:afea9bc6:D8 · el combo que el SERVIDOR ya no respetó

    /** «2x1» de $100 como lo deja «Agregar» en el carrito. */
    private val combo = CartItem(
        id = "c1", type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 10000,
        promotionInstanceId = "i1", promotionId = "2x1", promotionGroupId = "g1", promotionOptionId = "o1",
    )
    private fun nadaRegistrado() = coVerify(exactly = 0) {
        orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
            importeAceptadoCents = any(), capturaPrevia = any(), lineasDelTicket = any(), cashDrawerSessionId = any(),
            cashRoundingCents = any(), cashRoundingMode = any())
    }

    @Test
    fun `P1 el combo termino y el efectivo exacto no alcanza - no se registra un cobro corto y se dice cuanto falta`() = runTest {
        creada(120.0)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 12000)))
        cobrar(CartState(items = listOf(combo)), recibido = 10000)
        advanceUntilIdle()

        assertEquals(12000, (vm.state.value as PaymentFlowState.SelectingPaymentMethod).amount)
        assertEquals("Un precio de la cuenta cambió. El total es \$120.00: faltan \$20.00.", vm.avisoDePrecio.value)
        nadaRegistrado()
        assertTrue("salir de aquí cancela la venta que ya nació (D5)", vm.ventaCreadaSinCobrar())

        // El siguiente intento cobra ESA venta completa, sin crear otra.
        vm.selectPaymentMethod(PaymentMethod.CASH)
        vm.processCashPayment(12000)
        advanceUntilIdle()
        assertEquals(listOf(12000), importes)
        assertTrue(vm.state.value is PaymentFlowState.Success)
        coVerify(exactly = 1) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
        }
    }

    @Test
    fun `el combo termino y el efectivo si alcanza - se cobra completo con el cambio correcto, sin pasos de mas`() = runTest {
        creada(120.0)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 12000)))
        cobrar(CartState(items = listOf(combo)), recibido = 20000)
        advanceUntilIdle()

        assertEquals(listOf(12000), importes)
        assertEquals(8000, (vm.state.value as PaymentFlowState.Success).changeAmount)
    }

    @Test
    fun `un centavo de redondeo del combo no detiene el cobro`() = runTest {
        creada(100.01)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null, cashRetainedCents = 10000)))
        cobrar(CartState(items = listOf(combo)), recibido = 10000)
        advanceUntilIdle()

        assertEquals(listOf(10000), importes)
    }

    /** Codex r1 #3: el cupón vale lo mismo; lo que subió es el combo. Antes se detenía y los $90 que ya entraron se quedaban sin registrar. */
    @Test
    fun `P1 el combo termino, hay un cupon y ya pago por fuera - se registra lo que entro y se dice cuanto falta`() = runTest {
        creada(110.0)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        val cupon = Discount(id = "coupon_c", name = "Diez", type = "FIXED", value = 10.0, couponCode = "DIEZ")
        vm.startPaymentFlow(CartState(items = listOf(combo), orderDiscount = cupon))
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(9000), importes)
        assertEquals(
            "Un precio de la cuenta cambió. El total es \$110.00 y el cliente ya pagó \$90.00: faltan \$20.00.",
            vm.avisoDePrecio.value,
        )
    }

    @Test
    fun `P1 el combo termino y ya pago por fuera - se registra lo que entro y se dice cuanto falta`() = runTest {
        creada(120.0)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        vm.startPaymentFlow(CartState(items = listOf(combo)))
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(10000), importes)
        assertEquals(
            "Un precio de la cuenta cambió. El total es \$120.00 y el cliente ya pagó \$100.00: faltan \$20.00.",
            vm.avisoDePrecio.value,
        )
    }

    /** Codex r2 #6: tres panes de $40 en un combo de $100 que ahora valen $30 cada uno. Los $100 ya entraron: se registran todos. */
    @Test
    fun `P1 la cuenta bajo y ya pago por fuera - se registra todo lo que entro y se dice cuanto es de mas`() = runTest {
        creada(90.0)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        vm.startPaymentFlow(CartState(items = listOf(combo)))
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(10000), importes)
        assertEquals(
            "Un precio de la cuenta cambió. El total es \$90.00 y el cliente ya pagó \$100.00: son \$10.00 de más.",
            vm.avisoDePrecio.value,
        )
    }

    @Test
    fun `P1 la cuenta subio un centavo, hay un cupon y ya pago por fuera - se registra lo que entro`() = runTest {
        creada(90.01)
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        val cupon = Discount(id = "coupon_c", name = "Diez", type = "FIXED", value = 10.0, couponCode = "DIEZ")
        vm.startPaymentFlow(CartState(items = listOf(combo), orderDiscount = cupon))
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(9000), importes)
    }

    // MARK: - Codex r2 #5: con un premio de sellos de una parte, la subida del combo también cuenta

    private val conPremio = CartState(
        items = listOf(combo),
        pendingStampReward = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "rw1", etiqueta = "Diez", tipo = "FIXED_AMOUNT", valor = 10.0),
    )

    /** El SERVIDOR ya no respetó el combo ($120) y sí el premio de $10. */
    private fun creadaConPremioYComboA120() = coEvery {
        orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any())
    } returns Result.success(
        CreateOrderResponse(
            success = true,
            data = OrderData(
                id = "order-1", total = 110.0,
                items = listOf(com.avoqado.pos.payment.data.model.CreatedOrderItemData(orderPromotionId = "op1", total = 120.0)),
                promotions = listOf(com.avoqado.pos.payment.data.model.OrderPromotionData(id = "op1", instanceId = "i1")),
                stampReward = com.avoqado.pos.payment.data.model.StampRewardOnOrder(applied = true, discountAmount = 10.0),
            ),
        ),
    )

    @Test
    fun `P1 el combo termino y hay un premio - el efectivo exacto no alcanza y no se registra un cobro corto`() = runTest {
        creadaConPremioYComboA120()
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        assertEquals(9000, conPremio.totalCents)
        cobrar(conPremio, recibido = 9000)
        advanceUntilIdle()

        nadaRegistrado()
        assertEquals(PaymentFlowState.SelectingPaymentMethod(11000), vm.state.value)
        assertEquals("El premio se aplicó por \$10.00. El total es \$110.00: faltan \$20.00.", vm.avisoDelPremio.value)
    }

    @Test
    fun `P1 el combo termino, hay un premio y ya pago por fuera - se registra lo que entro y se dice cuanto falta`() = runTest {
        creadaConPremioYComboA120()
        pagoResponde(Result.success(OrderRepository.CashPayResult("pay-1", null)))
        vm.startPaymentFlow(conPremio)
        vm.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
        advanceUntilIdle()

        assertEquals(listOf(9000), importes)
        assertEquals(
            "Un precio de la cuenta cambió. El total es \$110.00 y el cliente ya pagó \$90.00: faltan \$20.00.",
            vm.avisoDePrecio.value,
        )
    }

    @Before
    fun setup() {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { tpvSettingsRepository.cashRoundingMode } returns modo
        every { cashPaymentRepository.processCashPayment(any(), any()) } answers {
            val cambio = secondArg<Int>() - firstArg<Int>()
            if (cambio >= 0) CashPaymentResult.Success(changeCents = cambio) else CashPaymentResult.InsufficientFunds(shortfall = -cambio)
        }
        coEvery { cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns "cola-1"
        every { secureStorage.venueName } returns "Avoqado Test"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { areaTicketRepository.session.current() } returns null
        vm = PaymentFlowViewModel(
            orderRepository = orderRepository,
            cashPaymentRepository = cashPaymentRepository,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = mockk<TerminalPaymentService>(relaxed = true),
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = mockk<PaymentSyncService>(relaxed = true),
            cashDrawerRepository = mockk<CashDrawerRepository>(relaxed = true),
            kdsRepository = mockk<KDSRepository>(relaxed = true),
            kdsOrderBus = mockk<KDSOrderBus>(relaxed = true),
            printerService = printerService,
            secureStorage = secureStorage,
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            comandaDispatcher = ComandaDispatcher(
                mockk<PrintConfigRepository>(relaxed = true),
                ReintentoDeComanda(mockk<ComandaPrinter>(relaxed = true), reporteDeComandas = mockk<ReporteDeComandas>(relaxed = true)),
                printerService,
            ).enElHiloDeLaPrueba(),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            refrescoDelCatalogo = mockk<RefrescoDelCatalogo>(relaxed = true),
        )
    }
}
