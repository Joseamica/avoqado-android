package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.Lectura
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.OrdersViewModel
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * D6: en «Más › Pedidos» alguien está en «Todos» y toca «Completados» (o busca) antes de que conteste «Todos». La consulta nueva
 * es lo que se ve desde ese toque: la respuesta o el fallo de «Todos» ya no se pinta, una caída de red decide con el filtro
 * nuevo (sin pendientes de la copia bajo «Completados») y la consulta nueva sale aunque el gate la haya unido a la anterior.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersFiltroEnVueloTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val copia = CopiaDeCuentas(cache).also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacionDeSesion } returns MutableStateFlow(0L)
    }

    private fun cuenta(id: String, status: String = "PENDING", pago: String = "PENDING") = Json { ignoreUnknownKeys = true }
        .decodeFromString<OrderSummary>(
            """{"id":"$id","status":"$status","paymentStatus":"$pago","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
                """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
        )
    private fun pagina(vararg c: OrderSummary) = Result.success(OrderPage(c.toList(), total = c.size, page = 1, pageCount = 1))

    /** «Todos» se queda en vuelo hasta [soltarTodos]; lo demás contesta [otra]. */
    private val soltarTodos = CompletableDeferred<Result<OrderPage>>()
    private var otra: (search: String?, status: String?) -> Result<OrderPage> = { _, _ -> Result.failure(UnknownHostException("sin red")) }
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers {
            val search = thirdArg<String?>()
            val status = arg<String?>(3)
            if (search.isNullOrBlank() && status == null) soltarTodos.await() else otra(search, status)
        }
    }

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

    private fun ids() = repository.orders.value.map { it.id }

    /** La copia ya guarda una cuenta pendiente de la sucursal (de una lectura anterior). */
    private suspend fun conPendienteEnLaCopia() = copia.alLeer("v1", listOf(cuenta("A1")), Lectura.LISTA_COMPLETA)

    @Test fun `Todos en vuelo, toca Completados y cae la red - sin pendientes y con el aviso de filtro`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        backgroundScope.launch { pedidos.copiaAlPerderLaRed() }
        pedidos.autoRefresh() // «Todos» en vuelo
        pedidos.setStatusFilter("COMPLETED")

        conectado.value = false // se cae la red
        runCurrent()
        assertEquals(emptyList<String>(), ids())
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, repository.avisoDeLaLista.value)

        soltarTodos.complete(Result.failure(UnknownHostException("sin red"))) // falla «Todos»
        runCurrent()
        assertEquals("el fallo de «Todos» no pinta la copia bajo «Completados»", emptyList<String>(), ids())
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, repository.avisoDeLaLista.value)
    }

    @Test fun `Todos en vuelo, escribe una busqueda y cae la red - sin pendientes y con el aviso de filtro`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        backgroundScope.launch { pedidos.copiaAlPerderLaRed() }
        pedidos.autoRefresh()
        pedidos.updateSearch("mesa 4")
        advanceTimeBy(401); runCurrent()

        conectado.value = false
        runCurrent()
        assertEquals(emptyList<String>(), ids())
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, repository.avisoDeLaLista.value)

        soltarTodos.complete(Result.failure(UnknownHostException("sin red")))
        runCurrent()
        assertEquals(emptyList<String>(), ids())
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, repository.avisoDeLaLista.value)
    }

    @Test fun `Todos en vuelo, toca Completados con red - sale Completados y se pinta su respuesta`() = runTest {
        otra = { _, status -> if (status == "COMPLETED") pagina(cuenta("C1", "COMPLETED", "PAID")) else pagina() }
        val pedidos = vm()
        pedidos.autoRefresh()
        pedidos.setStatusFilter("COMPLETED")

        soltarTodos.complete(pagina(cuenta("A1"))) // termina «Todos»
        runCurrent()

        assertEquals("se pinta «Completados», no «Todos»", listOf("C1"), ids())
    }

    @Test fun `sin red, de Completados a Todos vuelve la copia`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.setStatusFilter("COMPLETED") // sin red: su aviso, sin filas
        runCurrent()
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, repository.avisoDeLaLista.value)
        assertEquals(emptyList<String>(), ids())

        pedidos.setStatusFilter(null) // vuelve a «Todos»
        runCurrent()

        assertEquals("vuelve la copia de la sucursal", listOf("A1"), ids())
    }
}
