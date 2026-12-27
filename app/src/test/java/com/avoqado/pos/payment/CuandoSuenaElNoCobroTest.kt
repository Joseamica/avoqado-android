package com.avoqado.pos.payment

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.IntentoDeCobro
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.payment.data.*
import com.avoqado.pos.payment.data.model.*
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.ManualPaymentMethod
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.payment.presentation.claveDelTonoDelCobro
import com.avoqado.pos.payment.presentation.suenaElNoCobro
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Ajustes › Sonidos (bloque Rápido, dirección A del founder, 13-dic): el tono es ESPEJO de la pantalla roja de la terminal. La regla
 * no decide qué es un rechazo; lo decidió quien eligió la fuente del error. El arnés es el de `PaquetesEnElCobroTest`. Que
 * suene al APARECER (y no al girar) lo prueba `TonoDeNoCobroTest` de WINDOWS.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CuandoSuenaElNoCobroTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val cash = mockk<CashPaymentRepository>(relaxed = true)
    private val order = mockk<OrderRepository>(relaxed = true)
    private val terminal = mockk<TerminalPaymentService>(relaxed = true)
    private val cola = mockk<PendingGrantQueue>(relaxed = true)
    private val almacen = ViewModelStore()
    private val cart = CartState(
        items = listOf(CartItem(type = CartItemType.CreditPack("pack-1"), name = "10 clases", unitPrice = 50000)),
    )

    private fun vm(): PaymentFlowViewModel {
        every { terminal.intentoEnVuelo() } returns null
        every { terminal.pendienteDeLaVenta(any()) } returns null
        every { terminal.pendientesDeOtrasVentas(any()) } returns emptyList()
        coEvery { terminal.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
        val settings = mockk<TpvSettingsRepository>()
        every { settings.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        val area = mockk<AreaTicketRepository>(relaxed = true)
        every { area.session.current() } returns null
        val storage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns "c123456789012345678901234"
            every { it.userId } returns "c223456789012345678901234"
        }
        every { cash.processCashPayment(any(), any()) } returns CashPaymentResult.Success(changeCents = 0)
        every { cola.anotarIntento(any(), any(), any()) } returns true
        return PaymentFlowViewModel(
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            syncOutbox = mockk(relaxed = true),
            orderRepository = order,
            cashPaymentRepository = cash,
            tenderTypeRepository = mockk(relaxed = true),
            terminalPaymentService = terminal,
            tpvSettingsRepository = settings,
            paymentSyncService = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true),
            kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            secureStorage = storage,
            comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = ComandasPendientesStore(AlmacenEnMemoria()),
            replayDeComandas = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = area,
            cancelacionDeCobro = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(),
            pendingGrantQueue = cola,
        ).also { almacen.put(java.util.UUID.randomUUID().toString(), it) }
    }

    @After fun limpiar() = almacen.clear()

    // MARK: - La regla

    @Test fun `el error rojo de la terminal suena`() =
        assertTrue(suenaElNoCobro(PaymentFlowState.Error("Tarjeta rechazada", PaymentErrorSource.TERMINAL)))

    @Test fun `lo gris no suena - no se cobro, cancelado, rechazado por el servidor, lo autoriza un gerente`() {
        listOf(
            PaymentErrorSource.NO_SE_COBRO, PaymentErrorSource.CANCELADO, PaymentErrorSource.RECHAZADO,
            PaymentErrorSource.PIDE_PIN, PaymentErrorSource.SOLO_GERENTE,
        ).forEach { assertFalse(it.name, suenaElNoCobro(PaymentFlowState.Error("x", it))) }
    }

    @Test fun `sin red, el servidor u otro estado no suenan`() {
        assertFalse(suenaElNoCobro(PaymentFlowState.Error("x", PaymentErrorSource.NETWORK)))
        assertFalse(suenaElNoCobro(PaymentFlowState.Error("x", PaymentErrorSource.SERVER)))
        assertFalse(suenaElNoCobro(PaymentFlowState.Loading))
    }

    @Test fun `el rechazo mixto que regresa a elegir metodo no pinta el error y no suena`() =
        assertFalse(suenaElNoCobro(PaymentFlowState.Error("x", PaymentErrorSource.TERMINAL, volverAMetodosMixtos = true)))

    @Test fun `el rechazo del ultimo pago de una mesa suena con su motivo`() {
        assertEquals("Fondos insuficientes",
            claveDelTonoDelCobro(PaymentFlowState.SelectingPaymentMethod(10000, rechazoDefinitivoUltimoPago = "Fondos insuficientes")))
        assertEquals(null, claveDelTonoDelCobro(PaymentFlowState.SelectingPaymentMethod(10000)))
    }

    @Test fun `el cambio cancelado suena solo si la tarjeta de la diferencia no se cobro`() {
        val cancelado = com.avoqado.pos.transactions.presentation.exchange.ExchangeSendPhase.CANCELLED
        val textos = com.avoqado.pos.transactions.presentation.exchange.TextosCambio
        fun clave(texto: String) = com.avoqado.pos.transactions.presentation.exchange.claveDelTonoDelCambio(
            com.avoqado.pos.transactions.presentation.exchange.ExchangeSendState(cancelado, texto))
        assertEquals(textos.NO_COBRADO_CANCELADO, clave(textos.NO_COBRADO_CANCELADO))
        assertEquals(null, clave(textos.CANCELADO))
    }

    // MARK: - En el cobro

    @Test
    fun `P1 la terminal rechaza - la pantalla queda roja y suena`() = runTest {
        val m = vm()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), posHandlesReview = any()) } returns
            TerminalPaymentResult.Error("Tarjeta rechazada", requestId = "req-1")
        m.startPaymentFlow(cart)
        m.selectPaymentMethod(PaymentMethod.CARD)

        m.selectTerminalAndPay("terminal")
        runCurrent()

        assertEquals(PaymentErrorSource.TERMINAL, (m.state.value as PaymentFlowState.Error).source)
        assertEquals("Tarjeta rechazada", claveDelTonoDelCobro(m.state.value))
    }

    @Test
    fun `P1 no se cobro y nadie rechazo - la pantalla queda gris y no suena`() = runTest {
        val m = vm()
        coEvery { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any(), posHandlesReview = any()) } returns
            TerminalPaymentResult.Error("No se confirmó el cobro", requestId = "req-1", sinCobroNiRechazo = true)
        m.startPaymentFlow(cart)
        m.selectPaymentMethod(PaymentMethod.CARD)

        m.selectTerminalAndPay("terminal")
        runCurrent()

        assertEquals(PaymentErrorSource.NO_SE_COBRO, (m.state.value as PaymentFlowState.Error).source)
        assertEquals(null, claveDelTonoDelCobro(m.state.value))
    }
}
