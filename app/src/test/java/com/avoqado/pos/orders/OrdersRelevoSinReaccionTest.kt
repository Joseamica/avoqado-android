package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.DuenoDeCuentas
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.ListaDePedidos
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * Relevo de sesión sin reacciones del ViewModel (Codex código r9). Quien entra por PIN estrena «Pedidos» (la navegación se rehace
 * con `contentKey`); el modelo anterior queda vivo sin pantalla y sólo le avisa al repositorio. Frente a develop no cambia cuándo
 * sale, se une, se salta o se corta ninguna petición; lo que ya viajaba pone la copia al día y no se pinta.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersRelevoSinReaccionTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val dueno = mockk<DuenoDeCuentas>(relaxed = true)
    private val copia = CopiaDeCuentas(cache, null, javax.inject.Provider { dueno })
        .also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }

    private var gen = 1L
    private val flujo = MutableStateFlow(gen)
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
        every { it.generacionDeSesion } returns flujo
    }
    private fun entra() { gen++; flujo.value = gen }

    private fun cuenta(id: String, status: String = "PENDING", pago: String = "PENDING") = Json { ignoreUnknownKeys = true }
        .decodeFromString<OrderSummary>(
            """{"id":"$id","status":"$status","paymentStatus":"$pago","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
                """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
        )
    private var pedidas = 0
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia))

    private val conectado = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true), red).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private suspend fun enLaCopia() = copia.cuentas("v1").map { it.cuenta.id }.sorted()

    @Test fun `el modelo de la sesion anterior que queda vivo no pide nada y lo que viajaba pone la copia al dia`() = runTest {
        val pagina2 = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            pedidas++
            if (firstArg<Int>() == 1) {
                Result.success(OrderPage(listOf(cuenta("X"), cuenta("Z")), total = 3, page = 1, pageCount = 2))
            } else {
                pagina2.await() // otra caja ya liquidó X
                Result.success(OrderPage(listOf(cuenta("X", "COMPLETED", "PAID")), total = 3, page = 2, pageCount = 2))
            }
        }
        val detalle = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrderDetail("Z") } coAnswers {
            detalle.await() // y Z también
            OrderDetail("Z", status = "COMPLETED", paymentStatus = "PAID")
        }
        val gerente = vm()
        gerente.autoRefresh()
        assertEquals(listOf("X", "Z"), enLaCopia())
        gerente.updateSearch("mesa")
        advanceTimeBy(401); runCurrent() // con texto en la búsqueda
        gerente.loadMore() // segunda página en vuelo
        gerente.selectOrder("Z") // cuenta seleccionada, detalle en vuelo
        runCurrent()
        val antes = pedidas

        entra() // la mesera entra por PIN; el modelo de la gerente queda vivo sin pantalla
        runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("ninguna petición nueva por el relevo", antes, pedidas)

        pagina2.complete(Unit)
        detalle.complete(Unit)
        runCurrent()
        assertEquals("lo que viajaba retiró las cuentas pagadas de la copia", emptyList<String>(), enLaCopia())
        coVerify { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
        coVerify { dueno.alSaberCerradas("v1", match { "Z" in it }, any(), any(), any()) }
        assertEquals("y no se pintó", emptyList<String>(), repository.orders.value.map { it.id })
        assertNull(repository.selectedOrder.value)
        assertEquals(antes, pedidas)
    }

    @Test fun `sin cambio de usuario, cerrar Pedidos corta el reintento del detalle como en develop`() = runTest {
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } returns
            Result.success(OrderPage(listOf(cuenta("X")), total = 1, page = 1, pageCount = 1))
        val pedidos = vm()
        pedidos.autoRefresh()
        assertEquals(listOf("X"), enLaCopia())
        conectado.value = false
        val pantalla = backgroundScope.launch { pedidos.reabrirAlVolverLaRed() }
        coEvery { repository.fetchOrderDetail("X") } throws UnknownHostException("sin red")
        pedidos.selectOrder("X") // sin red: se abre con la copia y queda por reabrir
        runCurrent()

        val lista = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            lista.await() // la actualización de la lista sale primero; otra caja ya la cobró
            Result.success(OrderPage(listOf(cuenta("X", "COMPLETED", "PAID")), total = 1, page = 1, pageCount = 1))
        }
        pedidos.manualRefresh()
        val reintento = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrderDetail("X") } coAnswers {
            reintento.await()
            OrderDetail("X", status = "PENDING", paymentStatus = "PENDING")
        }
        conectado.value = true // vuelve la red: el reintento del detalle sale después de la lista
        runCurrent()

        reintento.complete(Unit) // su «Pendiente» ya está en cola…
        pantalla.cancel() // …y la cajera sale de «Pedidos»
        runCurrent()
        lista.complete(Unit) // la lista trae «Pagado»
        runCurrent()

        assertFalse("la copia ya no ofrece X", "X" in enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }
}

/** Un modelo NUEVO tras el relevo no arranca ni un instante con lo de la persona anterior (con el despachador que no corre solo). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersModeloNuevoTrasElRelevoTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())

    private var gen = 1L
    private val flujo = MutableStateFlow(gen)
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
        every { it.generacionDeSesion } returns flujo
    }
    private val repository = spyk(OrdersRepository(storage, OkHttpClient())).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } returns
            Result.success(OrderPage(listOf(OrderSummary("A1")), total = 1, page = 1, pageCount = 1))
        coEvery { r.fetchOrderDetail(any()) } answers { OrderDetail(firstArg()) }
    }
    private val vms = mutableListOf<OrdersViewModel>()
    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    @Test fun `desde su primer valor no hay filas, aviso ni detalle de la sesion anterior`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null)
        repository.loadOrderDetail("A1")
        assertEquals(listOf("A1"), repository.orders.value.map { it.id })

        gen++; flujo.value = gen // entra otra persona; nadie tenía «Pedidos» abierto
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        val nuevo = OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true)).also { vms += it }

        // Sin correr el despachador: lo que el modelo enseña al nacer. `lista` calcula su valor inicial al construirse (D6).
        assertEquals(ListaDePedidos(emptyList(), null), nuevo.lista.value)
        assertNull(nuevo.selectedOrder.value)
    }
}
