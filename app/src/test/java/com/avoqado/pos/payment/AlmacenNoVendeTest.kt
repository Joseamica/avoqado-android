package com.avoqado.pos.payment

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.LineaDePaquete
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.payment.data.*
import com.avoqado.pos.payment.data.model.*
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.tpvsettings.data.TpvSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:ddfcd1d0:D5 · CEDIS fase 0: en una sucursal que no vende, ningún camino del aparato que crea o cobra una venta guarda ni encola
 * nada. El dato viene de la sesión guardada ([SecureStorage.avisoSinVentasDe]), así que vale igual sin red. Además de las pestañas
 * Cobrar y Mesas (que enseñan el aviso en su lugar), se frena en los escritores que comparten: el arranque del cobro, la cola sin
 * red (abrir mesa, ronda, efectivo), «Pagar después» y la venta de paquetes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AlmacenNoVendeTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val aviso = "Esta sucursal es un almacén: aquí no se vende."
    private val almacenVenue = "c123456789012345678901234"

    // MARK: - El arranque del cobro (Cobrar, Mesas, «Pedidos → Cobrar», pedidos en línea, máquina de efectivo)

    private val order = mockk<OrderRepository>(relaxed = true)
    private val cash = mockk<CashPaymentRepository>(relaxed = true)
    private val terminal = mockk<TerminalPaymentService>(relaxed = true)
    private val store = ViewModelStore()

    /** [marca]: lo que la sesión guardada dice AHORA (la renovación puede guardarlo con la pantalla abierta). */
    private fun vm(avisoDeLaSucursal: String?, marca: (() -> String?)? = null): PaymentFlowViewModel {
        every { terminal.intentoEnVuelo() } returns null
        every { terminal.pendienteDeLaVenta(any()) } returns null
        every { terminal.pendientesDeOtrasVentas(any()) } returns emptyList()
        coEvery { terminal.fetchOnlineTerminals(any()) } returns TerminalListResult.Success(emptyList())
        val settings = mockk<TpvSettingsRepository>()
        every { settings.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        val area = mockk<AreaTicketRepository>(relaxed = true)
        every { area.session.current() } returns null
        val storage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns almacenVenue
            every { it.userId } returns "c223456789012345678901234"
            every { it.avisoSinVentas } answers { marca?.invoke() ?: avisoDeLaSucursal }
        }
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
            pendingGrantQueue = mockk(relaxed = true),
        ).also { store.put(java.util.UUID.randomUUID().toString(), it) }
    }

    @After fun limpiar() = store.clear()

    private val cart = CartState(items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Venta", unitPrice = 10000)))

    /** hz:0fa69c17:D1: con las ventas apagadas (no almacén) la guardia dice a quién pedirlo, sin «Reintentar» (fuente RECHAZADO). */
    @Test
    fun `D1 con las ventas apagadas la guardia local dice a quien pedirlo y no ofrece reintentar`() = runTest {
        val m = vm("Esta sucursal tiene las ventas apagadas: aquí no se vende.")

        m.startPaymentFlow(cart)
        runCurrent()

        assertEquals(
            PaymentFlowState.Error(com.avoqado.pos.core.data.network.ErrorNotifier.VENTAS_APAGADAS, PaymentErrorSource.RECHAZADO),
            m.state.value,
        )
    }

    @Test
    fun `P1 en el almacen el cobro no arranca, dice por que en gris y no busca terminales`() = runTest {
        val m = vm(aviso)

        m.startPaymentFlow(cart)
        runCurrent()

        assertEquals(PaymentFlowState.Error(aviso, PaymentErrorSource.RECHAZADO), m.state.value)
        coVerify(exactly = 0) { terminal.fetchOnlineTerminals(any()) }
    }

    @Test
    fun `una sucursal que vende arranca el cobro como siempre`() = runTest {
        val m = vm(null)

        m.startPaymentFlow(cart)
        runCurrent()

        assertFalse(m.state.value is PaymentFlowState.Error)
    }

    // MARK: - Codex r3 #1: la marca llega con «Cobrar» ya abierto (primera renovación con la red lenta)

    @Test
    fun `P1 la marca llega con Cobrar abierto y Efectivo, Tarjeta, la terminal o confirmar ya no cobran`() = runTest {
        val toques: List<Pair<String, (PaymentFlowViewModel) -> Unit>> = listOf(
            "efectivo" to { it.processCashPayment(10000) },
            "elegir efectivo" to { it.selectPaymentMethod(PaymentMethod.CASH) },
            "elegir tarjeta" to { it.selectPaymentMethod(PaymentMethod.CARD) },
            "terminal" to { it.selectTerminalAndPay("t1") },
            "confirmar" to { it.confirmPayment() },
        )
        for ((nombre, toque) in toques) {
            var marca: String? = null
            val m = vm(null) { marca }
            m.startPaymentFlow(cart)
            runCurrent()
            assertFalse(nombre, m.state.value is PaymentFlowState.Error)
            clearMocks(cash, terminal, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)

            marca = aviso
            toque(m)
            runCurrent()

            assertEquals(nombre, PaymentFlowState.Error(aviso, PaymentErrorSource.RECHAZADO), m.state.value)
            verify { cash wasNot Called }
            coVerify(exactly = 0) { terminal.fetchOnlineTerminals(any()) }
        }
    }

    @Test
    fun `P1 el aparato no guarda un cobro en efectivo nuevo en el almacen aunque la marca llegue tras el toque`() = runTest {
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>(relaxed = true)
        val storage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns almacenVenue
            every { it.avisoSinVentasDe(almacenVenue) } returns aviso
        }
        val repo = CashPaymentRepository(storage, dao)
        val pedido = CreateOrderRequest(items = emptyList(), subtotal = 10000, discount = 0, total = 10000, tip = 0, paymentMethod = "CASH")

        coEvery { dao.findForVenue(almacenVenue, "nueva") } returns null
        val e = runCatching { repo.reservarCobro(pedido, "s1", 10000, 0, null, idempotencyKey = "nueva") }.exceptionOrNull()
        assertEquals(aviso, e?.message)
        val e2 = runCatching { repo.queueCashPayment(pedido, "s1", 10000, 0, null, idempotencyKey = "nueva") }.exceptionOrNull()
        assertEquals(aviso, e2?.message)
        coVerify(exactly = 0) { dao.insertRawSqlQ16(any()) }
        coVerify(exactly = 0) { dao.insert(any(), any()) }
    }

    // MARK: - La cola sin red: abrir mesa, ronda y efectivo

    private val dao = mockk<SyncIntentDao>(relaxed = true)

    private fun cola(avisoDeLaSucursal: String?): SyncOutbox {
        val red = mockk<ConnectivityMonitor>()
        every { red.isConnected } returns MutableStateFlow(false)
        every { red.isServerReachable } returns MutableStateFlow(false)
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "d1"
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns almacenVenue
        every { storage.userId } returns "mesero-A"
        every { storage.avisoSinVentasDe(almacenVenue) } returns avisoDeLaSucursal
        return SyncOutbox(dao, mockk<ApiService>(relaxed = true), red, storage, mockk(relaxed = true), context, mockk(relaxed = true))
    }

    @Test
    fun `P1 sin red, abrir mesa, mandar ronda o cobrar en efectivo en el almacen no se encola`() = runTest {
        val q = cola(aviso)
        for (tipo in listOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)) {
            val error = runCatching { q.enqueue(almacenVenue, tipo, JsonObject(emptyMap())) }.exceptionOrNull()
            assertEquals("$tipo: el aviso", aviso, error?.message)
        }
        coVerify(exactly = 0) { dao.insertWithNextSeq(any()) }
    }

    @Test
    fun `lo que no es venta (liberar una mesa) se encola igual en el almacen`() = runTest {
        cola(aviso).enqueue(almacenVenue, "CLEAR_TABLE", JsonObject(emptyMap()))

        coVerify(exactly = 1) { dao.insertWithNextSeq(any()) }
    }

    // MARK: - «Pagar después» sin red

    @Test
    fun `P1 pagar despues no guarda la fila en el almacen`() = runTest {
        val disco = PrefsEnMemoria()
        val storage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns almacenVenue
            every { it.avisoSinVentasDe(almacenVenue) } returns aviso
        }
        val q = PayLaterQueue(disco.context, mockk(relaxed = true), storage, SavedCartsRepository(PrefsEnMemoria().context), mockk(relaxed = true), null)
            .apply { io = Dispatchers.Unconfined }

        val fila = PayLaterRow(
            id = "pay-later:1", venueId = almacenVenue, staffId = "s", customerId = "c", customerName = "Ana",
            totalEsperadoCents = 10000, cuerpo = "{}", carritoGuardadoId = null, creadaEn = 1L, estado = PayLaterRow.Estado.PENDIENTE,
        )

        assertFalse(q.guardar(fila))
        assertTrue(q.filas.value.isEmpty())
    }

    // MARK: - Paquetes: en el carrito y desde la ficha del cliente

    private fun paquetes(avisoDeLaSucursal: String?): PendingGrantQueue {
        val storage = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns almacenVenue
            every { it.avisoSinVentasDe(almacenVenue) } returns avisoDeLaSucursal
        }
        val articulos = mockk<com.avoqado.pos.articles.data.ArticlesRepository>(relaxed = true)
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        return PendingGrantQueue(PrefsEnMemoria().context, articulos, storage, mockk(relaxed = true), mockk(relaxed = true), red)
            .apply { io = Dispatchers.Unconfined }
    }

    @Test
    fun `P1 el almacen no arma la venta de un paquete en el carrito ni la guarda desde la ficha`() {
        val q = paquetes(aviso)

        assertFalse(q.armar("venta-1", listOf(LineaDePaquete("l1", "pack-1", "10 clases", 50000)), "cli-1", "Ana"))
        assertNull(q.guardarVentaDeFicha(CreditPack(id = "pack-1", name = "10 clases", price = 500.0), "cli-1", "Ana"))
        assertTrue(q.filas.value.isEmpty())
        assertEquals(aviso, q.avisoSinVentas)
    }

    @Test
    fun `en una sucursal que vende la ficha guarda la venta del paquete como siempre`() {
        val q = paquetes(null)

        assertTrue(q.guardarVentaDeFicha(CreditPack(id = "pack-1", name = "10 clases", price = 500.0), "cli-1", "Ana") != null)
        assertNull(q.avisoSinVentas)
    }
}
