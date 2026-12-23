package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.domain.KDSOrderBus
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.CashPaymentResult
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.domain.ModoDeRedondeo
import com.avoqado.pos.payment.domain.lineaDeVentaYRedondeo
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.RefrescoDelCatalogo
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.ReporteDeComandas
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * 🔴 DINERO — el éxito de un cobro en efectivo redondeado (Task 10, Codex r8 #5): `Success` lleva la venta, lo retenido y el redondeo por
 * separado; el cajero y el cliente ven «$40.00» con «Venta $39.92 · Redondeo +$0.08»; el recibo de «Imprimir» se arma con `r` ANTES de
 * publicar el éxito (con red y al encolar) y su TOTAL es la venta exacta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RedondeoDeEfectivoExitoYTicketTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val cashPaymentRepository = mockk<CashPaymentRepository>(relaxed = true)
    private val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    /** Se crea en `setup`, ya con el `Main` de prueba: al construirse toma el dispatcher principal. */
    private lateinit var pantallaDelCliente: CustomerDisplayState
    private val modo = MutableStateFlow<ModoDeRedondeo?>(ModoDeRedondeo.UP)
    private lateinit var vm: PaymentFlowViewModel

    /** Un importe tecleado (`/fast`): sin productos. */
    private fun tecleado(cents: Int) = CartState(items = listOf(CartItem(id = "importe", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = cents)))

    private fun fastResponde(r: Result<OrderRepository.CashPayResult>) {
        coEvery {
            orderRepository.recordFastCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), capturedVenueId = any(),
                cashRoundingCents = any(), cashRoundingMode = any())
        } returns r
    }

    private suspend fun impreso(): ReceiptData {
        val papel = slot<ReceiptData>()
        coEvery { printerService.manualPrintReceipt(capture(papel)) } returns PrinterService.PrintOutcome.Printed(1)
        vm.reprintReceipt()
        return papel.captured
    }

    @Test
    fun `teclado con red - el exito separa venta, retenido y redondeo y el recibo trae el redondeo`() = runTest {
        val vistos = mutableListOf<CustomerContent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pantallaDelCliente.content.collect { vistos += it } }
        fastResponde(Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null)))

        vm.startPaymentFlow(tecleado(3_992))
        vm.confirmCashCustom(5_000)
        advanceUntilIdle()

        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals("lo cobrado", 4_000, exito.totalAmount)
        assertEquals(4_000, exito.retainedCents)
        assertEquals("la venta exacta", 3_992, exito.saleCents)
        assertEquals(8, exito.roundingCents)
        assertEquals(1_000, exito.changeAmount)
        assertEquals("Venta \$39.92 · Redondeo +\$0.08", lineaDeVentaYRedondeo(exito.saleCents, exito.roundingCents))

        val gracias = vistos.filterIsInstance<CustomerContent.Done>().last()
        assertEquals("el cliente ve lo cobrado", 4_000, gracias.totalCents)
        assertEquals("Venta \$39.92 · Redondeo +\$0.08", gracias.lineaDeRedondeo)

        val papel = impreso()
        assertEquals("el TOTAL del papel es la venta exacta", 3_992, papel.total)
        assertEquals(8, papel.cashRoundingCents)
        assertNull("nunca un descuento", papel.discountAmount)
        assertEquals(5_000, papel.cashTendered)
        assertEquals(1_000, papel.changeAmount)
    }

    @Test
    fun `teclado sin red - se encola y el recibo guardado tambien trae el redondeo`() = runTest {
        fastResponde(Result.failure(IOException("sin red")))

        vm.startPaymentFlow(tecleado(3_992))
        vm.confirmCashCustom(5_000)
        advanceUntilIdle()

        val exito = vm.state.value as PaymentFlowState.Success
        assertTrue(exito.isQueued)
        assertEquals(4_000, exito.totalAmount)
        assertEquals(8, exito.roundingCents)
        val papel = impreso()
        assertEquals(3_992, papel.total)
        assertEquals(8, papel.cashRoundingCents)
        assertNull(papel.discountAmount)
    }

    @Test
    fun `hacia abajo el exito dice lo cobrado con el redondeo negativo`() = runTest {
        modo.value = ModoDeRedondeo.DOWN
        fastResponde(Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null)))

        vm.startPaymentFlow(tecleado(3_992))
        vm.confirmCashCustom(4_000)
        advanceUntilIdle()

        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals(3_950, exito.totalAmount)
        assertEquals(-42, exito.roundingCents)
        assertEquals(50, exito.changeAmount)
        assertEquals("Venta \$39.92 · Redondeo −\$0.42", lineaDeVentaYRedondeo(exito.saleCents, exito.roundingCents))
        val papel = impreso()
        assertEquals(3_992, papel.total)
        assertNull("el redondeo hacia abajo no es un descuento", papel.discountAmount)
    }

    @Test
    fun `sin modo el exito queda como hoy`() = runTest {
        modo.value = null
        fastResponde(Result.success(OrderRepository.CashPayResult(paymentId = "pago-1", receiptAccessKey = null)))

        vm.startPaymentFlow(tecleado(3_992))
        vm.confirmCashCustom(5_000)
        advanceUntilIdle()

        val exito = vm.state.value as PaymentFlowState.Success
        assertEquals(3_992, exito.totalAmount)
        assertEquals(0, exito.roundingCents)
        assertNull(lineaDeVentaYRedondeo(exito.saleCents, exito.roundingCents))
        assertEquals(0, impreso().cashRoundingCents)
    }

    @Test
    fun `la pantalla del cliente dibuja la linea gris sin redondeo no`() {
        assertEquals("Venta \$39.92 · Redondeo +\$0.08", CustomerContent.Done(totalCents = 4_000, receiptUrl = null, roundingCents = 8).lineaDeRedondeo)
        assertNull(CustomerContent.Done(totalCents = 3_992, receiptUrl = null).lineaDeRedondeo)
    }

    @Before
    fun setup() {
        pantallaDelCliente = CustomerDisplayState()
        every { tpvSettingsRepository.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        every { tpvSettingsRepository.cashRoundingMode } returns modo
        every { cashPaymentRepository.processCashPayment(any(), any()) } answers {
            val cambio = secondArg<Int>() - firstArg<Int>()
            if (cambio >= 0) CashPaymentResult.Success(changeCents = cambio) else CashPaymentResult.InsufficientFunds(shortfall = -cambio)
        }
        coEvery { cashPaymentRepository.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns "cola-1"
        every { secureStorage.venueName } returns "Un negocio"
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.venueId } returns "venue-1"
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
            customerDisplay = pantallaDelCliente,
            areaTicketRepository = areaTicketRepository,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            refrescoDelCatalogo = mockk<RefrescoDelCatalogo>(relaxed = true),
        )
    }
}
