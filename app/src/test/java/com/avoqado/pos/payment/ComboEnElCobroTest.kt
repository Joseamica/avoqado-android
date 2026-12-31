package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.loyalty.cotizado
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
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tarjeta de sellos fase 2 (hz:ca384958:D3): el cobro de una venta con premio COMBO. Un solo pago, la tarjeta que no se cobra deja la
 * venta con el premio para reintentar (B, como Square) y la salida al carrito «quitar salvo prueba».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComboEnElCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val base = CartItem(id = "l-base", type = CartItemType.ProductItem("p-base"), name = "Producto", unitPrice = 10000)
    private val gelYLimonada = PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "2026-12-01T10:00:00.000Z",
        partes = listOf(
            com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel"),
            com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada"),
        ),
    )
    /** Gel $80 + Limonada $35 + otro $100: el SERVIDOR cotizó $115 de premio y el carrito dice $100 (rumbo A). */
    private val cuentaDelCombo = listOf(
        base.copy(id = "l-gel", type = CartItemType.ProductItem("p-gel"), unitPrice = 8000),
        base.copy(id = "l-limonada", type = CartItemType.ProductItem("p-limonada"), unitPrice = 3500),
        base.copy(id = "l-pan", type = CartItemType.ProductItem("p-pan"), unitPrice = 10000),
    )
    private val carritoConCombo = CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada).cotizado(11500)
    private val premio30 = PremioPorAplicar(id = "rw2", etiqueta = "\$30 de premio", tipo = "FIXED_AMOUNT", valor = 30.0)
    private val carritoConPremioDeUnaParte = CartState(items = listOf(base), pendingStampReward = premio30)

    private fun alta(premio: StampRewardOnOrder?) =
        Result.success(CreateOrderResponse(success = true, data = OrderData(id = "order-1", total = 1.0, stampReward = premio)))

    private fun comboCanjeado(debe: Int = 9900, cobrable: Boolean? = null) =
        StampRewardOnOrder(applied = true, discountAmount = 115.0, combo = true, amountDueCents = debe, cobrable = cobrable)

    private fun creaLaVenta(premio: StampRewardOnOrder?) {
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } returns alta(premio)
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns alta(premio)
    }

    private fun cobrarConTarjeta(carrito: CartState) {
        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
    }

    // MARK: - B: la tarjeta que no se cobra

    @Test
    fun `combo y rechazo del banco - el Error de hoy con Reintentar, sin cancelar nada`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && estado.message == "Tarjeta rechazada" && !estado.soloVolverAlCarrito)
        io.mockk.verify(exactly = 0) { cancelacion.registrar(any()) }
    }

    @Test
    fun `Reintentar tras el rechazo cobra la MISMA venta con el amountDueCents del SERVIDOR`() = runTest {
        creaLaVenta(comboCanjeado(debe = 9900))
        val montos = mutableListOf<Int>()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), capture(montos), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.retry()
        advanceUntilIdle()
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        assertEquals("la terminal recibe lo que dice el SERVIDOR, no el estimado de \$100", listOf(9900, 9900), montos)
        io.mockk.coVerify(exactly = 1) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
    }

    @Test
    fun `combo RECHAZADO - se cobra el saldo del SERVIDOR sin el premio y Salir no quita el premio`() = runTest {
        creaLaVenta(StampRewardOnOrder(applied = false, reason = "Ya canjeado", amountDueCents = 21500))
        val monto = slot<Int>()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        assertEquals(21500, monto.captured)
        assertNotNull(paymentViewModel.avisoDelPremio.value)
        assertNull("el alta volvió sin canjearlo: es la prueba, el carrito lo conserva", paymentViewModel.tomarPremioTrasSalir())
    }

    @Test
    fun `la venta que la limpieza cancelo - Volver al carrito sin DELETE y sin el combo`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta ya no se puede cobrar", noSeCreo = true, cuentaNoCobrable = true, cuentaCancelada = true)

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertTrue(estado.soloVolverAlCarrito)
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CON_COMBO_CANCELADA_SOLA, estado.message)

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        io.mockk.verify(exactly = 0) { cancelacion.registrar(any()) }
        assertTrue(paymentViewModel.debeSalir.value)
        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_PREMIO_QUITADO, tras?.aviso)
        assertTrue(tras!!.quitar)
    }

    @Test
    fun `sin combo, la cuenta cancelada sigue con el texto y los botones de hoy`() = runTest {
        creaLaVenta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta ya no se puede cobrar", noSeCreo = true, cuentaNoCobrable = true, cuentaCancelada = true)

        cobrarConTarjeta(carritoConPremioDeUnaParte)
        advanceUntilIdle()

        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertFalse(estado.soloVolverAlCarrito)
        assertEquals("La cuenta ya no se puede cobrar", estado.message)
        assertNull("sin combo enviado, el carrito conserva el premio", paymentViewModel.tomarPremioTrasSalir())
    }

    @Test
    fun `cobrable false y la venta cancelada - no manda la tarjeta y enseña la venta cancelada sola`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(0, "PENDING", status = "CANCELLED")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertTrue(estado.soloVolverAlCarrito)
    }

    @Test
    fun `cobrable false sin pagar ni cancelar - La venta cambio mientras se cobraba con su Cancelar`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(10000, "PENDING", status = "PENDING")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CAMBIO_MIENTRAS_SE_COBRABA, estado.message)
        assertFalse(estado.soloVolverAlCarrito)
    }

    // MARK: - «quitar salvo prueba»

    @Test
    fun `alta con combo sin respuesta - QUITAR con su aviso`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns Result.failure(java.net.SocketTimeoutException("sin respuesta"))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals(carritoConCombo.identidadDeVenta, tras?.identidadDeVenta)
        assertEquals("rw1", tras?.premioId)
        assertTrue(tras!!.quitar)
        assertNull("se entrega una vez", paymentViewModel.tomarPremioTrasSalir())
    }

    /**
     * Codex r4 #1: la caja de la venta todavía espera su apertura en el SERVIDOR: el alta no sale del aparato (va como sin red). Nada se
     * mandó: «Cancelar» conserva el premio en el carrito (como uno de una parte) y la venta no queda «en duda» para el saldo de regalo.
     */
    @Test
    fun `Codex r4 1 - la caja espera su apertura - el alta nunca salio - conserva el premio y no queda en duda`() = runTest {
        coEvery { cashDrawerRepository.getOpenSession() } returns
            mockk<com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity>(relaxed = true) { every { id } returns "caja-local" }
        every { cashDrawerRepository.cajasQueEsperanSuApertura() } returns setOf("caja-local")
        val enDuda = mutableMapOf<String, String>()

        paymentViewModel.startPaymentFlow(
            carritoConCombo, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
        )
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        assertTrue("nada salió: la venta no queda en duda", enDuda.isEmpty())
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        assertNull("el alta nunca salió: el carrito conserva el premio", paymentViewModel.tomarPremioTrasSalir())
    }

    /** Codex r4 #1: los otros altos antes de la red (sin sesión, y `RendirseRapido`, que lanza antes de mandar): la misma regla. */
    @Test
    fun `Codex r4 1 - un alto antes de la red - conserva el premio y no queda en duda`() = runTest {
        for (alto in listOf(OrderRepository.AltaSinSalir("Not authenticated"), com.avoqado.pos.core.data.network.RendirseRapido.SinRespuestaReciente())) {
            coEvery {
                orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                    stampRewardVersion = any(), stampRewardCash = any())
            } returns Result.failure(alto)
            val enDuda = mutableMapOf<String, String>()
            paymentViewModel = crearViewModel()
            paymentViewModel.startPaymentFlow(
                carritoConCombo, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
            )
            paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
            paymentViewModel.selectTerminalAndPay("t1")
            advanceUntilIdle()

            assertTrue("$alto: ${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
            assertTrue("$alto: nada salió", enDuda.isEmpty())
            assertNull("$alto: el carrito conserva el premio", paymentViewModel.tomarPremioTrasSalir())
        }
    }

    private fun altaFalla(vararg errores: Throwable) = coEvery {
        orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
            stampRewardVersion = any(), stampRewardCash = any())
    } returnsMany errores.map { Result.failure<CreateOrderResponse>(it) }

    /** Codex r5 #1: el primer alta (tarjeta) salió y su respuesta se perdió; «Reintentar» → «Seleccionar terminal» sin red → «Cancelar». */
    private fun kotlinx.coroutines.test.TestScope.primerAltaSinRespuestaYVolverALosMetodos(carrito: CartState, enDuda: MutableMap<String, String>): String {
        paymentViewModel.startPaymentFlow(
            carrito, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
        )
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        val llave = enDuda.keys.single()
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns TerminalListResult.Error("sin red", sinRed = true)
        paymentViewModel.retry()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.SelectingTerminal)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.SelectingPaymentMethod)
        return llave
    }

    /**
     * Codex r5 #1: tras el primer alta sin respuesta, la cajera elige efectivo con la MISMA llave y el cajón que espera su apertura
     * detiene ese segundo intento en el aparato. Ese alto sólo prueba que el segundo no salió: la duda sigue y «Cancelar» quita el
     * premio, que puede seguir apartado en la primera venta.
     */
    @Test
    fun `Codex r5 1 - el primer alta salio sin respuesta y el efectivo se detiene en el cajon - la duda sigue y Cancelar quita el premio`() = runTest {
        altaFalla(java.net.SocketTimeoutException("sin respuesta"))
        coEvery { cashDrawerRepository.getOpenSession() } returns
            mockk<com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity>(relaxed = true) { every { id } returns "caja-local" }
        var cajonPendiente = false
        every { cashDrawerRepository.cajasQueEsperanSuApertura() } answers { if (cajonPendiente) setOf("caja-local") else emptySet() }
        val enDuda = mutableMapOf<String, String>()
        val llave = primerAltaSinRespuestaYVolverALosMetodos(carritoConCombo, enDuda)

        cajonPendiente = true
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 1) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        assertEquals("el primer alta pudo crear la venta: la duda sigue", carritoConCombo.identidadDeVenta, enDuda[llave])
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals("rw1", tras?.premioId)
        assertTrue("el premio puede seguir apartado en la primera venta: se quita", tras!!.quitar)
    }

    /**
     * Codex r5 #1, sin combo: el segundo intento (otra vez tarjeta, sin «Reintentar») lo detiene `RendirseRapido` antes de la red. La
     * duda de la llave sigue, así que el renglón de saldo de regalo sigue bloqueado y no puede crear y pagar OTRA orden.
     */
    @Test
    fun `Codex r5 1 - sin combo - el segundo intento se detiene antes de la red y la duda sigue para el saldo de regalo`() = runTest {
        altaFalla(java.net.SocketTimeoutException("sin respuesta"), com.avoqado.pos.core.data.network.RendirseRapido.SinRespuestaReciente())
        val sinPremio = CartState(items = listOf(base))
        val enDuda = mutableMapOf<String, String>()
        val llave = primerAltaSinRespuestaYVolverALosMetodos(sinPremio, enDuda)

        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val llaves = mutableListOf<String>()
        io.mockk.coVerify(exactly = 2) {
            orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
        assertEquals("los dos intentos llevan la misma llave", listOf(llave, llave), llaves)
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        assertEquals("el primer alta pudo crear la venta: la duda sigue", sinPremio.identidadDeVenta, enDuda[llave])
    }

    // MARK: - CPAD (hz:ca384958:D3): efectivo con combo, alta sin respuesta y la cajera se va

    /** El alta en efectivo con combo sale y su respuesta se pierde: queda el Error de hoy. Devuelve la llave del alta. */
    private fun kotlinx.coroutines.test.TestScope.efectivoConComboSinRespuesta(
        enDuda: MutableMap<String, String> = mutableMapOf(),
        cobrar: () -> Unit = { paymentViewModel.processCashPayment(10000) },
    ): String {
        altaFalla(java.net.SocketTimeoutException("sin respuesta"))
        paymentViewModel.startPaymentFlow(
            carritoConCombo, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
        )
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        cobrar()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        return enDuda.keys.single()
    }

    private fun intencionGuardada(): com.avoqado.pos.payment.data.IntencionDeCancelarCobro {
        val guardada = slot<com.avoqado.pos.payment.data.IntencionDeCancelarCobro>()
        io.mockk.verify(exactly = 1) { cancelacion.registrar(capture(guardada)) }
        return guardada.captured
    }

    private fun esLaDeLaLlave(intencion: com.avoqado.pos.payment.data.IntencionDeCancelarCobro, llave: String) {
        assertEquals("alta:$llave", intencion.id)
        assertEquals(llave, intencion.externalId)
        assertEquals(com.avoqado.pos.payment.data.FaseDeCancelacion.BUSCAR_POR_LLAVE, intencion.faseActual)
        assertTrue("la venta, si nació, la creó este cobro", intencion.borrarOrden)
        assertNull(intencion.requestId)
        assertNull(intencion.orderId)
        assertEquals("venue-1", intencion.venueId)
        io.mockk.verify(exactly = 1) { cancelacion.procesarAhora("alta:$llave") }
    }

    @Test
    fun `CPAD - efectivo con combo sin respuesta y Cancelar - se guarda la intencion por la llave del alta y el aviso no cambia`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val llave = efectivoConComboSinRespuesta()

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertTrue("$tras", tras!!.quitar)
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_PREMIO_QUITADO, tras.aviso)
    }

    @Test
    fun `CPAD - Ya pago de otra forma con combo sin respuesta - va por el mismo camino y se guarda igual`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val llave = efectivoConComboSinRespuesta {
            paymentViewModel.confirmManualChoice(
                com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER),
            )
        }

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
    }

    /** Con el efectivo en vuelo «Cancelar» no hace nada (cobro protegido); al perderse la respuesta, el «Cancelar» del error lo guarda. */
    @Test
    fun `CPAD - Cancelar mientras el alta viaja no sale, y el del error lo guarda`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enVuelo = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } coAnswers { enVuelo.await(); Result.failure(java.net.SocketTimeoutException("sin respuesta")) }
        val enDuda = mutableMapOf<String, String>()
        paymentViewModel.startPaymentFlow(
            carritoConCombo, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
        )
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()
        val llave = enDuda.keys.single()

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Processing)
        enVuelo.complete(Unit)
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        io.mockk.verify(exactly = 0) { cancelacion.registrar(any()) }

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
    }

    @Test
    fun `CPAD - la pantalla se destruye sin que la cajera decida - se guarda igual`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val llave = efectivoConComboSinRespuesta()

        PaymentFlowViewModel::class.java.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(paymentViewModel)

        esLaDeLaLlave(intencionGuardada(), llave)
    }

    @Test
    fun `CPAD - el disco no guarda la intencion - lo dice y no sale del cobro`() = runTest {
        every { cancelacion.registrar(any()) } returns false
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        assertEquals(com.avoqado.pos.payment.domain.CancelacionDeCobro.NO_SE_PUDO_GUARDAR, paymentViewModel.cancelFailure.value)
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        io.mockk.verify(exactly = 0) { cancelacion.procesarAhora(any()) }
        assertEquals("sin la intención en disco, la duda del carrito sigue", setOf(llave), enDuda.keys)
    }

    /**
     * Codex r6 §2: con la intención en disco, la llave vieja queda en manos del coordinador (la cierra, o cancela la venta que encuentre:
     * nació sin folio, sin pago y sin apartado, y no va a la cola). La marca de alta en duda del carrito se borra y «Tarjeta de regalo»
     * vuelve a ofrecerse en ese carrito; antes seguía en gris («Esta venta quedó guardada en el aparato sin conexión…»).
     */
    @Test
    fun `CPAD - con la intencion en disco se borra la marca de alta en duda del carrito`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)
        assertEquals(setOf(llave), enDuda.keys)

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals(emptySet<String>(), enDuda.keys)
    }

    /** Lo mismo si la pantalla se destruye sin que la cajera decida (el carrito sobrevive a la pantalla del cobro). */
    @Test
    fun `CPAD - al destruirse la pantalla tambien se borra la marca de alta en duda`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)

        PaymentFlowViewModel::class.java.getDeclaredMethod("onCleared").apply { isAccessible = true }.invoke(paymentViewModel)

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals(emptySet<String>(), enDuda.keys)
    }

    @Test
    fun `CPAD - lo que no se guarda - un no de la API y una venta sin combo`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        // Un «no» de NUESTRA API prueba que no nació.
        altaFalla(OrderRepository.ServerException(422, "Producto inactivo"))
        cobrarEnEfectivo(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        // Efectivo sin premio: va a la cola (el cobro ya ocurrió) y no hay premio que soltar.
        altaFalla(java.net.SocketTimeoutException("sin respuesta"))
        cobrarEnEfectivo(CartState(items = listOf(base)))
        advanceUntilIdle()
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        io.mockk.verify(exactly = 0) { cancelacion.registrar(match { it.id.startsWith("alta:") }) }
    }

    /**
     * Codex r6 #1: el primer alta en efectivo con combo salió y su respuesta se perdió. Al «Reintentar», un GERENTE ya dio de baja al
     * vendedor y el SERVIDOR rechaza ese segundo intento ANTES de tomar el candado de la llave. Ese «no» no dice nada del primero (pudo
     * crear la venta y apartar el premio): la duda sigue, la llave no se estrena y «Cancelar» le encarga a A16 preguntarle al SERVIDOR.
     */
    @Test
    fun `Codex r6 1 - Reintentar recibe un no previo al candado de la llave - la duda sigue y Cancelar guarda la intencion`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)
        altaFalla(
            OrderRepository.ServerException(400, "El vendedor ya no está activo"),
            OrderRepository.ServerException(400, "El vendedor ya no está activo"),
        )

        paymentViewModel.retry()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        assertEquals("el primer alta pudo crear la venta: la duda sigue", carritoConCombo.identidadDeVenta, enDuda[llave])
        paymentViewModel.retry()
        advanceUntilIdle()

        val llaves = mutableListOf<String>()
        io.mockk.coVerify(exactly = 3) {
            orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
        assertEquals("la llave en duda no se estrena: si la venta nació, el reintento la recupera", listOf(llave, llave, llave), llaves)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        esLaDeLaLlave(intencionGuardada(), llave)
        assertTrue("el premio puede seguir apartado en la primera venta: se quita", paymentViewModel.tomarPremioTrasSalir()!!.quitar)
    }

    /**
     * Codex r7 §2: tarjeta con combo, el alta salió y su respuesta se perdió. «Cancelar» hace lo mismo que en efectivo: le encarga la
     * llave al coordinador y borra la marca de alta en duda del carrito («Tarjeta de regalo» ya no queda en gris). Antes la tarjeta
     * esperaba a la limpieza del SERVIDOR (10 min) y la marca se quedaba.
     */
    @Test
    fun `Codex r7 2 - tarjeta con combo sin respuesta y Cancelar - guarda la intencion y borra la marca`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        altaFalla(java.net.SocketTimeoutException("sin respuesta"))
        paymentViewModel.startPaymentFlow(
            carritoConCombo, onCreacionIncierta = { venta, llave -> enDuda[llave] = venta }, onCreacionResuelta = { enDuda.remove(it) },
        )
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        val llave = enDuda.keys.single()

        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals(emptySet<String>(), enDuda.keys)
    }

    /**
     * Codex r7 §3: el primer alta salió sin respuesta y «Reintentar» recibe el 409 de precio. Ese «no» sale tras el candado pero no
     * cierra la llave: el primer intento, todavía en camino, podría crear la venta si el precio regresa. La duda sigue, el reintento
     * usa la MISMA llave y «Cancelar» se la encarga al coordinador.
     */
    @Test
    fun `Codex r7 3 - Reintentar recibe el 409 de precio - la duda sigue con la misma llave y Cancelar guarda la intencion`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)
        val precio = OrderRepository.ServerException(409, "El precio de algunos productos cambió.", codigo = "ORDER_PRICE_CHANGED")
        altaFalla(precio, precio)

        paymentViewModel.retry()
        advanceUntilIdle()
        assertEquals("el primer alta pudo crear la venta: la duda sigue", carritoConCombo.identidadDeVenta, enDuda[llave])
        paymentViewModel.retry()
        advanceUntilIdle()

        val llaves = mutableListOf<String>()
        io.mockk.coVerify(exactly = 3) {
            orderRepository.createOrder(any(), any(), any(), any(), capture(llaves), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        }
        assertEquals(listOf(llave, llave, llave), llaves)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        esLaDeLaLlave(intencionGuardada(), llave)
    }

    /**
     * Codex r7 §3: y el 409 del total (D7) cierra el cobro solo, sin «Cancelar»: esa salida también entrega la llave en duda, porque el
     * siguiente «Cobrar» estrena llave y nadie más preguntaría por ésta.
     */
    @Test
    fun `Codex r7 3 - el 409 del total cierra el cobro con la llave en duda - la salida guarda la intencion`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)
        altaFalla(OrderRepository.ServerException(
            409, "El total de la venta cambió.", codigo = "ORDER_TOTAL_CHANGED",
            totalCambiado = com.avoqado.pos.pos.data.model.TotalCambiado(
                premioAplicado = true, premioCents = null, motivoDelPremio = null, descuentos = emptyList(), cambiosDePrecio = emptyList(),
            ),
        ))

        paymentViewModel.retry()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals("con la intención en disco el carrito deja de marcar el alta en duda", emptySet<String>(), enDuda.keys)
    }

    /**
     * Codex r8 §4: «Faltó efectivo» revierte SU intento, pero no cierra la llave: el primer alta, todavía en camino, podría crear la
     * venta. La venta vuelve al carrito con su aviso y el premio, como siempre, y esa salida entrega la llave en duda.
     */
    @Test
    fun `Codex r8 4 - Reintentar recibe Falto efectivo con un alta anterior en camino - vuelve al carrito y la salida guarda la intencion`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = efectivoConComboSinRespuesta(enDuda)
        altaFalla(OrderRepository.ServerException(409, "Cash short", codigo = "STAMP_COMBO_CASH_SHORT"))

        paymentViewModel.retry()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals("con la intención en disco el carrito deja de marcar el alta en duda", emptySet<String>(), enDuda.keys)
        val tras = paymentViewModel.tomarPremioTrasSalir()
        // Codex r9 §2: ese envío anterior pudo quedarse con el premio: sale del carrito, como en toda alta en duda, y se escanea otra vez.
        assertEquals(com.avoqado.pos.pos.data.model.avisoDeRechazoConElAltaEnDuda("STAMP_COMBO_CASH_SHORT"), tras?.aviso)
        assertEquals("el premio sale del carrito mientras el coordinador cierra la llave", true, tras?.quitar)
    }

    /** Codex r9 §1: la intención va a la sucursal que mandó el alta, aunque al destruirse la pantalla la sesión ya sea de otra. */
    @Test
    fun `Codex r9 1 - la sesion cambia de sucursal antes de salir - la intencion lleva la sucursal del alta`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val llave = efectivoConComboSinRespuesta(mutableMapOf())
        every { secureStorage.venueId } returns "venue-2"

        paymentViewModel.alSalirSinCobrar()
        advanceUntilIdle()

        val intencion = intencionGuardada()
        esLaDeLaLlave(intencion, llave)
        assertEquals("venue-1", intencion.venueId)
    }

    /**
     * Codex r8 §3: tarjeta con combo, el alta sin respuesta, «Reintentar» → «Seleccionar terminal» sin red → «Cancelar» vuelve a las
     * formas de pago, y la CAJERA sale con la X. Esa salida también entrega la llave: «Tarjeta de regalo» no se queda en gris.
     */
    @Test
    fun `Codex r8 3 - la X con el alta en duda - guarda la intencion y borra la marca`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = primerAltaSinRespuestaYVolverALosMetodos(carritoConCombo, enDuda)

        paymentViewModel.alSalirSinCobrar()
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals(emptySet<String>(), enDuda.keys)
    }

    /** Codex r8 §3: y si lo que cierra ese cobro es otra venta que empieza, la llave del anterior se entrega antes de olvidarla. */
    @Test
    fun `Codex r8 3 - otra venta empieza con el alta anterior en duda - guarda la intencion de la anterior`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        val llave = primerAltaSinRespuestaYVolverALosMetodos(carritoConCombo, enDuda)

        paymentViewModel.startPaymentFlow(CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada, identidadDeVenta = "otra-venta").cotizado(11500))
        advanceUntilIdle()

        esLaDeLaLlave(intencionGuardada(), llave)
        assertEquals(emptySet<String>(), enDuda.keys)
    }

    /** Codex r6 #1, la contraria: un «no» que habla de la llave (`ORDER_KEY_RELEASED`, dentro de su candado) sí la asienta, como hoy. */
    @Test
    fun `Codex r6 1 - Reintentar recibe un no que habla de la llave - la asienta y Cancelar no guarda nada`() = runTest {
        every { cancelacion.registrar(any()) } returns true
        val enDuda = mutableMapOf<String, String>()
        efectivoConComboSinRespuesta(enDuda)
        altaFalla(OrderRepository.ServerException(409, "Esta venta ya regresó a «Carritos guardados»", codigo = "ORDER_KEY_RELEASED"))

        paymentViewModel.retry()
        advanceUntilIdle()
        assertEquals("el SERVIDOR probó que esa llave no tiene venta", emptySet<String>(), enDuda.keys)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        io.mockk.verify(exactly = 0) { cancelacion.registrar(match { it.id.startsWith("alta:") }) }
        assertNull("el premio no quedó en ninguna venta: el carrito lo conserva", paymentViewModel.tomarPremioTrasSalir())
    }

    @Test
    fun `Salir con ventaConCombo desde Cobro sin confirmar - sin el premio con su aviso`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("No se sabe", requestId = "req-1")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.salirDejandoPendiente()

        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_PREMIO_EN_LA_VENTA_SIN_CONFIRMAR, tras?.aviso)
        assertTrue(tras!!.quitar)
    }

    @Test
    fun `un premio de una parte rechazado sigue exactamente como hoy`() = runTest {
        creaLaVenta(StampRewardOnOrder(applied = true, discountAmount = 30.0))
        val monto = slot<Int>()
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), capture(monto), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConPremioDeUnaParte)
        advanceUntilIdle()

        assertEquals(7000, monto.captured)
        assertNull(paymentViewModel.tomarPremioTrasSalir())
    }

    // MARK: - Efectivo y un solo pago

    @Test
    fun `efectivo que no alcanza con un combo - vuelve al carrito con Falto efectivo y el premio`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns Result.failure(OrderRepository.ServerException(409, "Cash short", codigo = "STAMP_COMBO_CASH_SHORT"))

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
        advanceUntilIdle()

        assertTrue(paymentViewModel.debeSalir.value)
        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_FALTO_EFECTIVO_COMBO, tras?.aviso)
        assertFalse("el SERVIDOR no creó nada: el premio se queda", tras!!.quitar)
        io.mockk.coVerify(exactly = 0) {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        }
    }

    @Test
    fun `STAMP_COMBO_ONE_PAYMENT - enseña su texto y vuelve al carrito`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns Result.failure(OrderRepository.ServerException(409, "One payment", codigo = "STAMP_COMBO_ONE_PAYMENT"))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        assertTrue(paymentViewModel.debeSalir.value)
        assertEquals(com.avoqado.pos.pos.data.model.COMBO_UN_SOLO_PAGO, paymentViewModel.tomarPremioTrasSalir()?.aviso)
    }

    @Test
    fun `con un combo no se divide`() = runTest {
        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.setSplitType("CUSTOMAMOUNT")
        assertEquals("FULLPAYMENT", paymentViewModel.splitType.value)
        assertTrue(paymentViewModel.unSoloPagoPorCombo())
    }

    @Test
    fun `un splitConfig ya preparado se revisa al abrir el cobro con un combo`() = runTest {
        paymentViewModel.setSplitConfig("CUSTOMAMOUNT", customAmountCents = 5000)
        paymentViewModel.startPaymentFlow(carritoConCombo)
        assertEquals("FULLPAYMENT", paymentViewModel.splitType.value)
    }

    @Test
    fun `con un premio de una parte se divide como hoy`() = runTest {
        paymentViewModel.startPaymentFlow(carritoConPremioDeUnaParte)
        paymentViewModel.setSplitType("CUSTOMAMOUNT")
        assertEquals("CUSTOMAMOUNT", paymentViewModel.splitType.value)
        assertFalse(paymentViewModel.unSoloPagoPorCombo())
    }

    @Test
    fun `combo que deja la mercancia en cero cierra sin terminal`() = runTest {
        creaLaVenta(comboCanjeado(debe = 0))
        val cobrado = slot<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }
        assertEquals(0, cobrado.captured)
    }

    @Test
    fun `el cuerpo manda stampRewardSkipParts solo con importe y partes`() {
        fun cuerpo(descuento: Int?, partes: List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>?) = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = CreateOrderRequest(items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH"),
                staffId = "s1", stampRewardId = "rw1", stampRewardExpectedDiscount = descuento,
                stampRewardVersion = "v", stampRewardSkipParts = partes,
            ),
        ).jsonObject
        val sinLimonada = listOf(com.avoqado.pos.loyalty.data.ParteQueSeSalta(productId = "p-limonada"))
        val conEleccion = cuerpo(8000, sinLimonada)
        val salta = conEleccion["stampRewardSkipParts"]!!.toString()
        assertEquals("""[{"productId":"p-limonada"}]""", salta)
        assertFalse(cuerpo(null, sinLimonada).containsKey("stampRewardSkipParts"))
        assertFalse(cuerpo(8000, emptyList()).containsKey("stampRewardSkipParts"))
        assertFalse(cuerpo(8000, null).containsKey("stampRewardSkipParts"))
    }

    // MARK: - Fix round 1 (revisión de A2)

    private fun cobrarEnEfectivo(carrito: CartState) {
        paymentViewModel.startPaymentFlow(carrito)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(10000)
    }

    private fun sinTarjeta() =
        io.mockk.coVerify(exactly = 0) { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) }

    private fun sinEfectivo() = io.mockk.coVerify(exactly = 0) {
        orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
    }

    @Test
    fun `cobrable false sin pagar ni cancelar - Reintentar no manda la tarjeta`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(10000, "PENDING", status = "PENDING")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.retry()
        advanceUntilIdle()
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        sinTarjeta()
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CAMBIO_MIENTRAS_SE_COBRABA, estado.message)
        assertTrue("sólo «Cancelar»", estado.sinReintentar)
    }

    @Test
    fun `efectivo con cobrable false y la venta cancelada - no registra el efectivo y Volver al carrito`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(0, "PENDING", status = "CANCELLED")

        cobrarEnEfectivo(carritoConCombo)
        advanceUntilIdle()

        sinEfectivo()
        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && estado.soloVolverAlCarrito)
    }

    @Test
    fun `efectivo con cobrable false y la venta ya pagada - no registra el efectivo otra vez`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(0, "PAID", status = "COMPLETED")

        cobrarEnEfectivo(carritoConCombo)
        advanceUntilIdle()

        sinEfectivo()
        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && !estado.soloVolverAlCarrito)
    }

    @Test
    fun `cobrable false con applied false de una venta cancelada no es prueba - sale sin el premio`() = runTest {
        creaLaVenta(StampRewardOnOrder(applied = false, combo = true, cobrable = false, amountDueCents = null))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(0, "PENDING", status = "CANCELLED")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertTrue("$tras", tras?.quitar == true)
    }

    @Test
    fun `combo sin amountDueCents - no manda la tarjeta y Reintentar tampoco`() = runTest {
        creaLaVenta(StampRewardOnOrder(applied = true, discountAmount = 115.0, combo = true))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(10000, "PENDING", status = "PENDING")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.retry()
        advanceUntilIdle()
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        sinTarjeta()
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertEquals(com.avoqado.pos.pos.data.model.NO_SE_PUDO_LEER_LA_VENTA, estado.message)
        assertTrue(estado.sinReintentar)
    }

    @Test
    fun `cobrable false sin poder leer la venta - texto neutro y Reintentar la vuelve a leer`() = runTest {
        creaLaVenta(comboCanjeado(cobrable = false))
        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns null

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertEquals("no se sabe si cambió", com.avoqado.pos.pos.data.model.NO_SE_PUDO_LEER_LA_VENTA, estado.message)
        assertFalse("se puede volver a leer", estado.sinReintentar)

        coEvery { orderRepository.saldoDeLaOrden("order-1") } returns OrderRepository.SaldoDeLaOrden(0, "PENDING", status = "CANCELLED")
        paymentViewModel.retry()
        advanceUntilIdle()

        sinTarjeta()
        val releida = paymentViewModel.state.value
        assertTrue("$releida", releida is PaymentFlowState.Error && releida.soloVolverAlCarrito)
    }

    @Test
    fun `cobro aprobado con combo - la salida no quita nada`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "pay-1", requestId = "req-1")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Success)
        assertNull(paymentViewModel.tomarPremioTrasSalir())
    }

    @Test
    fun `combo en cero con propina por tarjeta - cierre en cero sin terminal y el aviso`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        creaLaVenta(comboCanjeado(debe = 0))
        val cobrado = slot<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(cobrado), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))

        paymentViewModel.startPaymentFlow(carritoConCombo)
        assertTrue("montaje: pide propina", paymentViewModel.state.value is PaymentFlowState.CollectingTip)
        paymentViewModel.submitTip(500)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        sinTarjeta()
        assertEquals(0, cobrado.captured)
        assertEquals(com.avoqado.pos.pos.data.model.CUENTA_EN_CERO_SIN_PROPINA_CON_TARJETA, paymentViewModel.avisoDelPremio.value)
    }

    @Test
    fun `Cancelar tras el rechazo con combo - sale sin el premio`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals("rw1", tras?.premioId)
        assertTrue(tras!!.quitar)
    }

    @Test
    fun `Revisar ese cobro resuelve el de OTRA venta con el combo ya creado - regresa a esta venta y al cancelarla sale sin el premio`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Terminal ocupada", bloqueador = com.avoqado.pos.payment.data.BloqueadorDeCobro("otro-cobro", "TERMINAL"))
        coEvery { terminalPaymentService.resolveOutcome("otro-cobro", any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "otro-cobro")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        assertEquals("otro-cobro", (paymentViewModel.state.value as PaymentFlowState.Error).revisarCobroId)
        paymentViewModel.revisarCobroQueOcupa()
        advanceUntilIdle()

        assertNull(paymentViewModel.previousChargeResolved.value) // D10: esta venta sigue aquí, con su premio puesto
        assertTrue(paymentViewModel.state.value is PaymentFlowState.SelectingTerminal)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        assertTrue(paymentViewModel.tomarPremioTrasSalir()?.quitar == true)
    }

    @Test
    fun `Revisar el cobro de otra venta sin alta en este flujo - el carrito conserva el premio`() = runTest {
        coEvery { terminalPaymentService.resolveOutcome("otro-cobro", any(), any()) } returns
            TerminalPaymentResult.Success(paymentId = "pay-otra", requestId = "otro-cobro")

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.revisarCobroDeOtraVenta("otro-cobro")
        advanceUntilIdle()

        assertNotNull(paymentViewModel.previousChargeResolved.value)
        assertNull(paymentViewModel.tomarPremioTrasSalir())
    }

    @Test
    fun `respuesta perdida y la consulta trae la venta cancelada - la venta cancelada sola`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Undetermined("No se sabe", requestId = "req-1")
        coEvery { terminalPaymentService.resolveOutcome("req-1", any(), any()) } returns
            TerminalPaymentResult.Error("La cuenta ya no se puede cobrar", requestId = "req-1", cuentaNoCobrable = true, cuentaCancelada = true)

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.recheckCardCharge()
        advanceUntilIdle()

        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && estado.soloVolverAlCarrito)
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CON_COMBO_CANCELADA_SOLA, (estado as PaymentFlowState.Error).message)
    }

    // MARK: - Codex r1 del código ANDROID

    @Test
    fun `Codex r1 2 - la llave ya era de la venta con combo que la limpieza cancelo - Volver al carrito sin el premio`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns Result.failure(OrderRepository.ServerException(409, OrderRepository.VENTA_CANCELADA_CON_ESTA_LLAVE))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        val estado = paymentViewModel.state.value
        assertTrue("$estado", estado is PaymentFlowState.Error && estado.soloVolverAlCarrito)
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CON_COMBO_CANCELADA_SOLA, (estado as PaymentFlowState.Error).message)
        paymentViewModel.volverAlCarritoSinCancelar()
        assertTrue(paymentViewModel.tomarPremioTrasSalir()!!.quitar)
    }

    @Test
    fun `Codex r1 5 - sin red al guardar un combo para tarjeta - el aviso del premio, no el de la tarjeta`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any())
        } returns Result.failure(java.net.UnknownHostException("sin red"))
        coEvery { orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any()) } returns
            Result.failure(java.net.UnknownHostException("sin red"))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED, (paymentViewModel.state.value as PaymentFlowState.Error).message)

        // Un premio de una parte, como hoy.
        paymentViewModel.tomarPremioTrasSalir()
        cobrarConTarjeta(carritoConPremioDeUnaParte)
        advanceUntilIdle()
        assertEquals(PaymentFlowViewModel.TARJETA_SIN_RED, (paymentViewModel.state.value as PaymentFlowState.Error).message)
    }

    @Test
    fun `Codex r1 6 - Cancelar sin confirmar con el combo en la venta - el aviso de la venta sin confirmar`() = runTest {
        creaLaVenta(comboCanjeado())
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada")
        every { cancelacion.registrar(any()) } returns true
        every { cancelacion.estado(any()) } returns
            kotlinx.coroutines.flow.flowOf(com.avoqado.pos.payment.data.EstadoDeCancelacion.NoSeCobroOrdenPendiente(sinRed = true))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()

        val tras = paymentViewModel.tomarPremioTrasSalir()
        assertEquals(com.avoqado.pos.pos.data.model.AVISO_PREMIO_EN_LA_VENTA_SIN_CONFIRMAR, tras?.aviso)
        assertTrue(tras!!.quitar)
    }

    // MARK: - Codex r2 del código ANDROID

    @Test
    fun `Codex r2 5 - sin red al cargar Seleccionar terminal con un combo - el aviso del premio y Cancelar vuelve a los metodos`() = runTest {
        coEvery { terminalPaymentService.fetchOnlineTerminals(any()) } returns
            com.avoqado.pos.payment.data.TerminalListResult.Error("sin red", sinRed = true)

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.payment.data.model.MENSAJE_PREMIO_SIN_RED,
            (paymentViewModel.state.value as PaymentFlowState.SelectingTerminal).sinLista)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.SelectingPaymentMethod)

        // Un premio de una parte, como hoy.
        paymentViewModel.tomarPremioTrasSalir()
        paymentViewModel.startPaymentFlow(carritoConPremioDeUnaParte)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        advanceUntilIdle()
        assertEquals(PaymentFlowViewModel.TARJETA_SIN_RED, (paymentViewModel.state.value as PaymentFlowState.SelectingTerminal).sinLista)
    }

    @Test
    fun `Codex r2 2 - combo en cero con propina por tarjeta - el ticket imprime lo registrado, sin propina`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        creaLaVenta(comboCanjeado(debe = 0))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.submitTip(500)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        val r = impreso.captured
        assertEquals(0, r.total)
        assertEquals("la propina no se registró", 0, r.tipAmount ?: 0)
        assertEquals(r.total, r.subtotal - (r.discountAmount ?: 0) + r.taxAmount + (r.tipAmount ?: 0))
    }

    /**
     * Codex r3 #1 (regresión de r2 #2): el SERVIDOR dijo que la mercancía quedó en $0; el registro de $0 falla (403) y la cajera toca
     * «Reintentar» y vuelve a elegir la terminal. Ningún camino manda dinero a la terminal por esta venta: sólo se vuelve a registrar $0.
     */
    @Test
    fun `Codex r3 1 - combo en cero - Reintentar tras fallar el registro de 0 nunca manda la propina a la terminal`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        creaLaVenta(comboCanjeado(debe = 0))
        val registrados = mutableListOf<Int>()
        coEvery {
            orderRepository.recordCashPayment(any(), capture(registrados), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returnsMany listOf(
            Result.failure(OrderRepository.ServerException(403, "Sin permiso")),
            Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null)),
        )
        val impreso = slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { printerService.autoPrintReceipt(capture(impreso)) } returns Unit

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.submitTip(500)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        paymentViewModel.retry()
        advanceUntilIdle()
        if (paymentViewModel.state.value is PaymentFlowState.SelectingTerminal) paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        sinTarjeta()
        assertEquals(listOf(0, 0), registrados)
        assertEquals(0, impreso.captured.total)
        assertEquals(0, impreso.captured.tipAmount ?: 0)
    }

    /**
     * Codex r4 (regresión): el cierre en $0 falla, la limpieza cancela la venta y la CAJERA toca «Reintentar»: el `/pay` contesta que la
     * cuenta está cancelada. La caja dice que la venta se canceló sola y deja sólo «Volver al carrito», como el reintento por la terminal.
     */
    @Test
    fun `Codex r4 - combo en cero - Reintentar sobre la venta que la limpieza cancelo enseña la venta cancelada sola`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        creaLaVenta(comboCanjeado(debe = 0))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returnsMany listOf(
            Result.failure(OrderRepository.ServerException(403, "Sin permiso")),
            Result.failure(OrderRepository.ServerException(400, "Esta cuenta está cancelada, abre una nueva.", codigo = "ORDER_CANCELLED_NO_NEW_CHARGE")),
        )

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.submitTip(500)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()
        assertTrue("${paymentViewModel.state.value}", paymentViewModel.state.value is PaymentFlowState.Error)
        paymentViewModel.retry()
        advanceUntilIdle()
        if (paymentViewModel.state.value is PaymentFlowState.SelectingTerminal) paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        sinTarjeta()
        val estado = paymentViewModel.state.value as PaymentFlowState.Error
        assertEquals(com.avoqado.pos.pos.data.model.VENTA_CON_COMBO_CANCELADA_SOLA, estado.message)
        assertTrue("sólo «Volver al carrito»", estado.soloVolverAlCarrito)
        paymentViewModel.cancelarVenta()
        advanceUntilIdle()
        io.mockk.verify(exactly = 0) { cancelacion.registrar(any()) }
        assertTrue(paymentViewModel.debeSalir.value)
    }

    /** Revisión de r3: la venta que sigue a un combo en $0 empieza con SU importe, no con el $0 de la anterior. */
    @Test
    fun `Codex r3 1b - la venta siguiente no hereda el cobro en 0 del combo`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        creaLaVenta(comboCanjeado(debe = 0))
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.submitTip(500)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CARD)
        paymentViewModel.selectTerminalAndPay("t1")
        advanceUntilIdle()

        paymentViewModel.startPaymentFlow(CartState(items = listOf(base)))
        assertEquals(PaymentFlowState.CollectingTip(amount = 10000), paymentViewModel.state.value)
    }

    // MARK: - Rumbo A (hz:ca384958:D3): el alta manda los números de la cotización y nunca sale sin ella

    private val sinLimonada = com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(
        rewardId = "rw1", aplica = false, motivo = "Le falta Limonada",
        faltantes = listOf(com.avoqado.pos.loyalty.data.FaltanteDelCombo(1, "Limonada", productId = "p-limonada")),
        usarSin = com.avoqado.pos.loyalty.data.UsarSinDelCombo(
            partes = listOf(com.avoqado.pos.loyalty.data.ParteQueSeSalta(productId = "p-limonada")),
            desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(18000, 0, 8000, 10000),
        ),
    )

    private fun capturaElAlta(esperado: MutableList<Int?>, partes: MutableList<List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>?>, debe: Int) = coEvery {
        orderRepository.createOrder(any(), any(), any(), any(), any(), any(), captureNullable(esperado), capturedVenueId = any(),
            permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = captureNullable(partes))
    } returns alta(comboCanjeado(debe = debe))

    @Test
    fun `P1 Rumbo A - el alta con tarjeta manda el premio de la cotizacion`() = runTest {
        val esperado = mutableListOf<Int?>()
        val partes = mutableListOf<List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>?>()
        capturaElAlta(esperado, partes, debe = 10000)
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        assertEquals(listOf<Int?>(11500), esperado)
        assertEquals(listOf<List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>?>(null), partes)
    }

    @Test
    fun `P1 Rumbo A - el alta en efectivo con Usar sin aceptado manda su premio y la parte que se salta`() = runTest {
        val esperado = mutableListOf<Int?>()
        val partes = mutableListOf<List<com.avoqado.pos.loyalty.data.ParteQueSeSalta>?>()
        capturaElAlta(esperado, partes, debe = 10000)
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        val carrito = CartState(items = cuentaDelCombo.filter { it.id != "l-limonada" }, pendingStampReward = gelYLimonada)
            .cotizado(0, sinLimonada, usarSin = true)
        assertEquals(10000, carrito.totalCents)

        cobrarEnEfectivo(carrito)
        advanceUntilIdle()

        assertEquals(listOf<Int?>(8000), esperado)
        assertEquals(listOf(listOf(com.avoqado.pos.loyalty.data.ParteQueSeSalta(productId = "p-limonada"))), partes)
    }

    @Test
    fun `P1 Rumbo A - una venta con combo sin cotizacion vigente no crea la venta y vuelve al carrito con Toca Cobrar otra vez`() = runTest {
        val sinCotizar = CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada)
        assertTrue(sinCotizar.comboSinCotizar)

        cobrarConTarjeta(sinCotizar)
        advanceUntilIdle()
        val conTarjeta = paymentViewModel.tomarPremioTrasSalir()
        paymentViewModel.startPaymentFlow(sinCotizar.copy(identidadDeVenta = "otra"))
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.processCashPayment(30000) // alcanza aun sin el premio: lo que frena es la cotización
        advanceUntilIdle()
        val conEfectivo = paymentViewModel.tomarPremioTrasSalir()

        io.mockk.coVerify(exactly = 0) {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), permisoDeGerente = any(),
                stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        }
        sinTarjeta()
        sinEfectivo()
        for (tras in listOf(conTarjeta, conEfectivo)) {
            assertEquals(com.avoqado.pos.loyalty.data.COMBO_TOCA_COBRAR_OTRA_VEZ, tras?.aviso)
            assertFalse("el premio se queda en el carrito", tras!!.quitar)
        }
        assertTrue(paymentViewModel.debeSalir.value)
    }

    /** Codex rumbo A r1 #1: con una promoción de otros productos, el alta del combo también manda el total que vio el cliente. */
    @Test
    fun `P1 Rumbo A - con una promocion en la venta el alta del combo manda el total de la cotizacion, con tarjeta y en efectivo`() = runTest {
        val pedidos = mutableListOf<CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returns alta(comboCanjeado(debe = 10000))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        val promocion = base.copy(id = "l-promo", type = CartItemType.ProductItem("p-cafe"), unitPrice = 5000,
            promotionInstanceId = "pi-1", promotionId = "promo-1", promotionGroupId = "g", promotionOptionId = "o")
        fun venta(id: String) = CartState(items = cuentaDelCombo + promocion, pendingStampReward = gelYLimonada, identidadDeVenta = id)
            .cotizado(11500, com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(26500, 0, 11500, 10000)))
        assertFalse(com.avoqado.pos.pos.data.model.renglonesCompletos(venta("a")))

        cobrarConTarjeta(venta("a"))
        advanceUntilIdle()
        cobrarEnEfectivo(venta("b"))
        advanceUntilIdle()

        assertEquals(listOf<Int?>(10000, 10000), pedidos.map { it.stampRewardExpectedTotal })
        assertEquals("sin los precios de extras: la cotización tampoco los mandó", listOf(false, false), pedidos.map { it.preciosDeExtras })
    }

    /** hz:afea9bc6:D4 (Codex r5 #3): la cotización del premio ya trae el paquete a su precio nuevo; el cambio no se suma dos veces. */
    @Test
    fun `P1 un paquete que cambio de precio con el premio ya cotizado no inventa un descuento`() = runTest {
        coEvery {
            orderRepository.createOrder(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returns Result.success(CreateOrderResponse(success = true, data = OrderData(
            id = "order-1", total = 120.0, stampReward = comboCanjeado(debe = 12000),
            promotions = listOf(com.avoqado.pos.payment.data.model.OrderPromotionData(id = "op-1", instanceId = "pi-1")),
            items = listOf(com.avoqado.pos.payment.data.model.CreatedOrderItemData(orderPromotionId = "op-1", total = 70.0)),
        )))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")
        val paquete = base.copy(id = "l-promo", type = CartItemType.ProductItem("p-cafe"), unitPrice = 5000,
            promotionInstanceId = "pi-1", promotionId = "promo-1", promotionGroupId = "g", promotionOptionId = "o")
        // El paquete se vio a $50 y el SERVIDOR lo cotizó a $70: 215 + 70 = 285 − 115 de premio − 50 de cupón = 120.
        cobrarConTarjeta(CartState(items = cuentaDelCombo + paquete, pendingStampReward = gelYLimonada, identidadDeVenta = "a")
            .cotizado(11500, com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(28500, 5000, 11500, 12000))))
        advanceUntilIdle()

        val desglose = paymentViewModel.buildPaymentContext()
        assertEquals(Triple(28500, 16500, 12000), Triple(desglose.subtotalCents, desglose.discountCents, desglose.totalCents))
    }

    /**
     * Codex rumbo A r2 #1: con el combo cotizado se garantiza el TOTAL, no cada renglón. Si el alta manda lo que vio cada renglón, un
     * extra con su precio viejo (que sin los precios de extras el SERVIDOR no reconoce) lo rechaza por renglón con el total igual, y cada
     * «Cobrar» repite el mismo 409. Sin combo, el premio de una parte sigue mandando cada renglón (D7, como hoy).
     */
    @Test
    fun `P1 Rumbo A r2 1 - el alta del combo cotizado manda el total y no lo que vio cada renglon, sin combo si`() = runTest {
        val pedidos = mutableListOf<CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returns alta(comboCanjeado(debe = 10000))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")
        val conCatalogo = cuentaDelCombo.map { it.copy(catalogAt = "2026-12-01T10:00:00.000Z") }
        val promocion = base.copy(id = "l-promo", type = CartItemType.ProductItem("p-cafe"), unitPrice = 5000,
            promotionInstanceId = "pi-1", promotionId = "promo-1", promotionGroupId = "g", promotionOptionId = "o")
        val combo = CartState(items = conCatalogo + promocion, pendingStampReward = gelYLimonada, identidadDeVenta = "a")
            .cotizado(11500, com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(26500, 0, 11500, 15000)))
        val deUnaParte = CartState(items = listOf(base.copy(catalogAt = "2026-12-01T10:00:00.000Z")), pendingStampReward = premio30, identidadDeVenta = "b")
        assertTrue(deUnaParte.premioAplica && deUnaParte.stampRewardCents > 0)

        cobrarConTarjeta(combo)
        advanceUntilIdle()
        cobrarConTarjeta(deUnaParte)
        advanceUntilIdle()

        assertEquals(listOf<Int?>(15000, 7000), pedidos.map { it.stampRewardExpectedTotal })
        assertEquals("el combo: ningún renglón lleva lo que vio", listOf<Int?>(), pedidos[0].items.mapNotNull { it.lineaQueVioElCliente })
        assertEquals("sin combo: cada renglón, como hoy", listOf<Int?>(10000), pedidos[1].items.mapNotNull { it.lineaQueVioElCliente })
    }

    /** Codex rumbo A r2 #7: el resumen del cobro pinta el subtotal y los descuentos del SERVIDOR, sin un «Descuento» por resta. */
    @Test
    fun `P2 Rumbo A r2 7 - el resumen del cobro con combo pinta el subtotal y los descuentos de la cotizacion`() {
        // El SERVIDOR valoró una pieza $10 más barata que la caja: subtotal $205, sin otros descuentos, premio $115, total $90.
        val carrito = CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada).cotizado(11500,
            com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(20500, 0, 11500, 9000)))
        paymentViewModel.startPaymentFlow(carrito)

        val resumen = paymentViewModel.buildPaymentContext()
        assertEquals(20500, resumen.subtotalCents)
        assertEquals("sólo el premio", 11500, resumen.discountCents)
        assertEquals(9000, resumen.totalCents)
    }

    /** Dirección B (15-dic, Codex r4): con un combo el total que vio la clienta viaja SIEMPRE, también por fuera de la caja; sin combo, no. */
    @Test
    fun `P1 Direccion B - Ya pago de otra forma con combo manda el total, como efectivo y terminal, y sin combo no`() = runTest {
        val pedidos = mutableListOf<CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returns alta(comboCanjeado(debe = 10000))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        fun venta(id: String) = CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada, identidadDeVenta = id)
            .cotizado(11500, com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(21500, 0, 11500, 10000)))
        fun yaPago(carrito: CartState) {
            paymentViewModel.startPaymentFlow(carrito)
            paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
            paymentViewModel.confirmManualChoice(
                com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER),
            )
        }

        yaPago(venta("a"))
        advanceUntilIdle()
        cobrarEnEfectivo(venta("b"))
        advanceUntilIdle()
        cobrarConTarjeta(venta("c"))
        advanceUntilIdle()
        yaPago(CartState(items = cuentaDelCombo, identidadDeVenta = "d"))
        advanceUntilIdle()

        assertEquals(listOf<Int?>(10000, 10000, 10000, null), pedidos.map { it.stampRewardExpectedTotal })
    }

    private fun yaPagoDeOtraForma(carrito: CartState? = null) {
        if (carrito != null) {
            paymentViewModel.startPaymentFlow(carrito)
            paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        }
        paymentViewModel.confirmManualChoice(
            com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER),
        )
    }

    private val queso = com.avoqado.pos.pos.data.model.SelectedModifier("g", "Extras", "m-queso", "Queso", 1500)
    /** La cuenta del combo con la hora del catálogo en cada renglón y un extra de $15 en el pan (subtotal $230). */
    private val conCatalogo = cuentaDelCombo.map {
        it.copy(catalogAt = "2026-12-01T10:00:00.000Z", selectedModifiers = if (it.id == "l-pan") listOf(queso) else emptyList())
    }
    private fun comboCotizado(items: List<CartItem>, id: String) =
        CartState(items = items, pendingStampReward = gelYLimonada, identidadDeVenta = id).cotizado(11500,
            com.avoqado.pos.loyalty.data.RespuestaDeCotizacion(rewardId = "rw1", aplica = true,
                desglose = com.avoqado.pos.loyalty.data.DesgloseDelCombo(23000, 0, 11500, 11500)))
    private fun extrasDe(cuerpo: String) = (Json.parseToJsonElement(cuerpo).jsonObject.getValue("items") as kotlinx.serialization.json.JsonArray)
        .mapNotNull { it.jsonObject["displayedModifierPrices"]?.toString() }
    private fun extrasDelAlta(pedido: CreateOrderRequest) =
        extrasDe(OrderRepository.buildCreateOrderPayload(pedido, staffId = "s", stampRewardId = "rw1", preciosDeExtras = pedido.preciosDeExtras))

    /** Las tres formas de cobrar una venta; devuelve lo que mandó cada alta, en orden. La bandera de D7 apagada (app recién abierta). */
    private fun kotlinx.coroutines.test.TestScope.altasSinLaBandera(cobros: List<() -> Unit>): List<CreateOrderRequest> {
        val pedidos = mutableListOf<CreateOrderRequest>()
        coEvery {
            orderRepository.createOrder(capture(pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returns alta(comboCanjeado(debe = 11500))
        coEvery { terminalPaymentService.sendPaymentToTerminal(any(), any(), any(), any(), any(), any()) } returns TerminalPaymentResult.Error("Tarjeta rechazada")
        coEvery {
            orderRepository.recordCashPayment(any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(), lineasDelTicket = any())
        } returns Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null))
        cobros.forEach { it(); advanceUntilIdle() }
        return pedidos
    }

    /**
     * Dirección A (A2, Codex rumbo A r2 #3) y A4: con el combo cotizado los precios vistos de los extras viajan SIN esperar a la bandera
     * de D7 (el SERVIDOR que cotiza ya los lee): la cotización, y el alta por fuera, en efectivo y con terminal, con el mismo cuerpo que la
     * cotización, y los tres con el total de D7 (dirección B).
     */
    @Test
    fun `P1 A4 - con el combo cotizado los extras viajan sin la bandera - cotizacion, por fuera, efectivo y terminal`() = runTest {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        val pedidos = altasSinLaBandera(listOf(
            { yaPagoDeOtraForma(comboCotizado(conCatalogo, "a")) },
            { cobrarEnEfectivo(comboCotizado(conCatalogo, "b")) },
            { cobrarConTarjeta(comboCotizado(conCatalogo, "c")) },
        ))

        val deLaCotizacion = extrasDe(com.avoqado.pos.loyalty.data.cuerpoDeLaCotizacion(comboCotizado(conCatalogo, "a"), "s", null))
        assertEquals("la cotización los manda sin la bandera", listOf("""{"m-queso":1500}"""), deLaCotizacion)
        assertEquals(3, pedidos.size)
        assertEquals("por fuera, efectivo y terminal", listOf(true, true, true), pedidos.map { it.preciosDeExtras })
        pedidos.forEach { assertEquals("el alta manda lo mismo que la cotización", deLaCotizacion, extrasDelAlta(it)) }
        assertEquals("el total de D7, también por fuera", listOf<Int?>(11500, 11500, 11500), pedidos.map { it.stampRewardExpectedTotal })
        assertFalse("la bandera no se toca", com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor)
    }

    /**
     * A4, lo que no cambia: sin la bandera, un premio de UNA parte no manda los extras (ni en la caja con su total, ni por fuera), y con
     * renglones incompletos (sin la hora del catálogo) nadie los manda, tampoco el combo ni su cotización.
     */
    @Test
    fun `P1 A4 - sin la bandera, el premio de una parte y los renglones incompletos no mandan los extras`() = runTest {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = false
        val deUnaParte = { id: String -> CartState(items = listOf(conCatalogo.last()), pendingStampReward = premio30, identidadDeVenta = id) }
        val incompleta = conCatalogo.map { if (it.id == "l-gel") it.copy(catalogAt = null) else it }
        val pedidos = altasSinLaBandera(listOf(
            { cobrarEnEfectivo(deUnaParte("a")) },
            { yaPagoDeOtraForma(deUnaParte("b")) },
            { cobrarEnEfectivo(comboCotizado(incompleta, "c")) },
            { yaPagoDeOtraForma(comboCotizado(incompleta, "d")) },
        ))

        assertEquals(4, pedidos.size)
        assertNotNull("la parte en la caja sí lleva su total: sólo la bandera la frena", pedidos[0].stampRewardExpectedTotal)
        assertEquals(listOf(false, false, false, false), pedidos.map { it.preciosDeExtras })
        pedidos.forEach { assertEquals(emptyList<String>(), extrasDelAlta(it)) }
        assertEquals("renglones incompletos: la cotización tampoco", emptyList<String>(),
            extrasDe(com.avoqado.pos.loyalty.data.cuerpoDeLaCotizacion(comboCotizado(incompleta, "c"), "s", null)))
    }

    /** Las altas, los `/pay` (orden, importe y llave) y lo que se apartó en disco, en el orden en que pasaron. */
    private class PagosPorFuera {
        val pedidos = mutableListOf<CreateOrderRequest>()
        val ordenes = mutableListOf<String>()
        val importes = mutableListOf<Int>()
        val llaves = mutableListOf<String>()
        val pasos = mutableListOf<String>()
    }

    private fun pagosPorFuera(
        altas: List<Result<CreateOrderResponse>> = listOf(alta(comboCanjeado(debe = 10000))),
        pay: (suspend () -> Result<OrderRepository.CashPayResult>)? = null,
    ): PagosPorFuera {
        val a = PagosPorFuera()
        coEvery {
            orderRepository.createOrder(capture(a.pedidos), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                permisoDeGerente = any(), stampRewardVersion = any(), stampRewardCash = any(), stampRewardSkipParts = any())
        } returnsMany altas
        coEvery {
            cashPaymentRepository.reservarCobro(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                amountCents = any(), tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(), cajaDelCobro = any(),
                cajaDelAparato = any(), lineasDelTicket = any(), enLugarDe = any(), restanteEsperadoCents = any(), antesDeGuardar = any(),
                seDaPorCobradaAlAbandonar = any(), cashRoundingCents = any(), cashRoundingMode = any(), cambioEnsenadoCents = any())
        } answers {
            a.pasos += "aparta ${arg<String?>(5)} ${arg<Int>(11)} ${arg<String>(8)}"
        }
        coEvery {
            orderRepository.recordCashPayment(capture(a.ordenes), capture(a.importes), any(), any(), any(), capture(a.llaves), any(),
                capturedVenueId = any(), lineasDelTicket = any())
        } coAnswers {
            a.pasos += "paga ${a.ordenes.last()} ${a.importes.last()} ${a.llaves.last()}"
            pay?.invoke() ?: Result.success(OrderRepository.CashPayResult(paymentId = "pay-1", receiptAccessKey = null,
                remainingBalanceCents = 0, orderPaymentStatus = "PAID"))
        }
        return a
    }

    private fun otroTotal(cambios: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList()) =
        Result.failure<CreateOrderResponse>(OrderRepository.ServerException(
            409, "El total de la venta cambió. Revisa el total antes de cobrar.", codigo = "ORDER_TOTAL_CHANGED",
            totalCambiado = com.avoqado.pos.pos.data.model.TotalCambiado(
                premioAplicado = true, premioCents = 9500, motivoDelPremio = null, descuentos = emptyList(), cambiosDePrecio = cambios,
            ),
        ))

    /**
     * 🔴 DINERO. Dirección B (hz:ca384958:D3, 15-dic, Codex r4 #1 a #4 y #6): «Ya pagó de otra forma» con un combo y el SERVIDOR calcula
     * otro total. Como en efectivo: no nace ninguna venta, no se aparta ni se registra dinero, el premio no se gasta y la cajera regresa
     * al carrito sabiendo que ese pago NO quedó registrado. El siguiente «Cobrar» registra el total nuevo, una sola vez.
     */
    @Test
    fun `P1 Direccion B - por fuera con combo y el SERVIDOR dice otro total - nada nace ni se registra y vuelve al carrito`() = runTest {
        val a = pagosPorFuera(altas = listOf(otroTotal(), alta(comboCanjeado(debe = 12000))))

        yaPagoDeOtraForma(carritoConCombo)
        advanceUntilIdle()

        assertEquals("la clienta vio \$100 y eso viajó", listOf<Int?>(10000), a.pedidos.map { it.stampRewardExpectedTotal })
        assertTrue("ni apartado ni /pay: ${a.pasos}", a.pasos.isEmpty())
        assertTrue("el cobro se cierra solo", paymentViewModel.debeSalir.value)
        val corregido = paymentViewModel.tomarTotalCambiado()
        assertEquals(carritoConCombo.identidadDeVenta, corregido?.identidadDeVenta)
        assertEquals("el aviso dirá que ESE pago (\$100, lo que vio la clienta) no se registró", 10000, corregido?.pagadoPorFueraCents)
        assertNull("el SERVIDOR no creó nada: el premio se queda en el carrito", paymentViewModel.tomarPremioTrasSalir())

        // La cajera toca «Cobrar» otra vez: el carrito ya cotizó el total nuevo ($120) y se registra una sola vez, completo.
        val nuevo = CartState(items = cuentaDelCombo, pendingStampReward = gelYLimonada, identidadDeVenta = carritoConCombo.identidadDeVenta)
            .cotizado(9500)
        assertEquals(12000, nuevo.totalCents)
        yaPagoDeOtraForma(nuevo)
        advanceUntilIdle()

        assertEquals(listOf<Int?>(10000, 12000), a.pedidos.map { it.stampRewardExpectedTotal })
        assertEquals("un solo cobro, por el total nuevo", listOf("order-1" to 12000), a.ordenes.zip(a.importes))
        assertEquals("sin saldo pendiente", 0, paymentViewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    /** Codex r6 #1: la hoja dijo «Se registra $110.00» (con $10 de propina) y eso transfirió la clienta: es lo que cita el aviso. */
    @Test
    fun `P1 Direccion B - por fuera con propina el aviso lleva lo que pago la clienta con todo y propina`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        val a = pagosPorFuera(altas = listOf(otroTotal()))

        paymentViewModel.startPaymentFlow(carritoConCombo)
        assertTrue("montaje: pide propina", paymentViewModel.state.value is PaymentFlowState.CollectingTip)
        paymentViewModel.submitTip(1000)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        yaPagoDeOtraForma()
        advanceUntilIdle()

        assertEquals("el total de D7 sigue sin propina", listOf<Int?>(10000), a.pedidos.map { it.stampRewardExpectedTotal })
        val corregido = requireNotNull(paymentViewModel.tomarTotalCambiado())
        assertEquals(11000 to 1000, corregido.pagadoPorFueraCents to corregido.propinaPorFueraCents)
    }

    /** hz:a029cb6b:D27 (Codex r3 #2): el vale que entra al cajón también lo entregó ya el cliente; el aviso lo dice, sin la propina que no lleva. */
    @Test
    fun `P1 Direccion B - un vale que entra al cajon tambien avisa que ese pago no se registro`() = runTest {
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = true)
        paymentViewModel = crearViewModel()
        val a = pagosPorFuera(altas = listOf(otroTotal()))
        val vale = com.avoqado.pos.payment.domain.TenderTypeOption("vale", 1, "Vale", false, "OTHER", false, "MORE", 0, opensCashDrawer = true)

        paymentViewModel.startPaymentFlow(carritoConCombo)
        paymentViewModel.submitTip(1000)
        paymentViewModel.selectPaymentMethod(PaymentMethod.CASH)
        paymentViewModel.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender(vale, sinPropina = true))
        advanceUntilIdle()

        assertTrue("ni apartado ni /pay: ${a.pasos}", a.pasos.isEmpty())
        val corregido = requireNotNull(paymentViewModel.tomarTotalCambiado())
        assertEquals(10000 to 0, corregido.pagadoPorFueraCents to corregido.propinaPorFueraCents)
    }

    /** Dirección B: el 409 de PRECIO por fuera con combo también cierra el cobro y va al carrito, que cotiza otra vez (como en efectivo). */
    @Test
    fun `P1 Direccion B - por fuera con combo y el 409 de precio - la correccion va al carrito`() = runTest {
        val a = pagosPorFuera(altas = listOf(Result.failure(OrderRepository.ServerException(
            409, "El precio de algunos productos cambió.", codigo = "ORDER_PRICE_CHANGED",
            cambiosDePrecio = listOf(com.avoqado.pos.pos.data.model.CambioDePrecio(
                externalId = "l-gel", productId = "p-gel", productName = "Gel", displayedUnitPriceCents = 8000, unitPriceCents = 7000)),
        ))))

        yaPagoDeOtraForma(carritoConCombo)
        advanceUntilIdle()

        assertTrue(a.pasos.isEmpty())
        val corregido = paymentViewModel.tomarTotalCambiado()
        assertEquals(7000, corregido?.total?.cambiosDePrecio?.single()?.unitPriceCents)
        assertEquals(10000, corregido?.pagadoPorFueraCents)
    }

    /** En la caja (efectivo y terminal) la corrección no habla de un pago hecho por fuera: no lo hubo. */
    @Test
    fun `Direccion B - en efectivo el 409 del total no dice que hubo un pago por fuera`() = runTest {
        pagosPorFuera(altas = listOf(otroTotal()))

        cobrarEnEfectivo(carritoConCombo)
        advanceUntilIdle()

        val corregido = requireNotNull(paymentViewModel.tomarTotalCambiado())
        assertNull(corregido.pagadoPorFueraCents)
    }

    /** Lo normal: el total coincide. El cobro se aparta en disco ANTES del `/pay`, con su folio, su importe y su llave. */
    @Test
    fun `P1 Direccion B - por fuera con combo y el mismo total - aparta en disco antes de registrar y cierra la venta`() = runTest {
        val a = pagosPorFuera()

        yaPagoDeOtraForma(carritoConCombo)
        advanceUntilIdle()

        val llave = a.llaves.single()
        assertEquals(listOf("aparta order-1 10000 $llave", "paga order-1 10000 $llave"), a.pasos)
        assertNull(paymentViewModel.avisoDelPremio.value?.takeIf { "Faltan" in it })
        assertEquals(0, paymentViewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    /** Un segundo toque con el `/pay` en vuelo no registra otra vez; sin respuesta, va a la cola con la MISMA llave. */
    @Test
    fun `P1 Direccion B - por fuera con combo - doble toque y respuesta perdida no registran dos veces`() = runTest {
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<OrderRepository.CashPayResult>>()
        val a = pagosPorFuera(pay = { respuesta.await() })
        val llavesEnCola = mutableListOf<String?>()
        val importesEnCola = mutableListOf<Int>()
        coEvery {
            cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), orderId = "order-1", orderExternalId = any(),
                customerId = any(), idempotencyKey = captureNullable(llavesEnCola), manualMethod = any(), tenderType = any(),
                amountCents = capture(importesEnCola), tipCents = any(), splitType = any(), venueId = any(), capturadaEn = any(),
                cajaDelCobro = any(), cajaDelAparato = any(), lineasDelTicket = any(), restanteEsperadoCents = any(),
                cashRoundingCents = any(), cashRoundingMode = any())
        } returns "cola-1"

        yaPagoDeOtraForma(carritoConCombo)
        advanceUntilIdle()
        yaPagoDeOtraForma() // la cajera vuelve a tocar con el /pay en vuelo
        advanceUntilIdle()
        respuesta.complete(Result.failure(java.net.SocketTimeoutException("sin respuesta")))
        advanceUntilIdle()

        assertEquals("una sola venta", 1, a.pedidos.size)
        assertEquals("un solo /pay", listOf(10000), a.importes)
        assertEquals("la cola guarda el cobro con la MISMA llave", a.llaves, llavesEnCola)
        assertEquals(listOf(10000), importesEnCola)
        assertEquals("sin saldo pendiente", 0, paymentViewModel.consumeCompletion()!!.remainingBalanceCents)
    }

    @Test
    fun `Rumbo A - el 409 de precio con combo cierra el cobro y la correccion va al carrito, que cotiza otra vez`() = runTest {
        altaFalla(OrderRepository.ServerException(409, "El precio de algunos productos cambió.", codigo = "ORDER_PRICE_CHANGED",
            cambiosDePrecio = listOf(com.avoqado.pos.pos.data.model.CambioDePrecio(
                externalId = "l-gel", productId = "p-gel", productName = "Gel", displayedUnitPriceCents = 8000, unitPriceCents = 9000))))

        cobrarConTarjeta(carritoConCombo)
        advanceUntilIdle()

        sinTarjeta()
        // D7, como hoy: la corrección espera al carrito, y al recibirla el carrito vence la cotización (`cerrarCobro`).
        assertEquals(9000, paymentViewModel.tomarTotalCambiado()?.total?.cambiosDePrecio?.single()?.unitPriceCents)
        assertNull(paymentViewModel.tomarPremioTrasSalir())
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
    private val cancelacion = mockk<com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator>(relaxed = true)

    private lateinit var paymentViewModel: PaymentFlowViewModel
    private val banderaAntes = com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor

    /** A4: las pruebas que apagan la bandera de D7 la regresan como estaba. */
    @After
    fun restaurarLaBandera() {
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor = banderaAntes
    }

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
        coEvery { cashDrawerRepository.addCashSale(any(), any(), any(), any(), any(), llaveDelCobro = any()) } returns null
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
            cancelacionDeCobro = cancelacion,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            connectivityMonitor = conectividad,
        )

}
