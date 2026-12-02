package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.DuenoDeCuentas
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.Lectura
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException
import kotlin.time.Duration

/**
 * D7 (hz:e255fb63:D7): en «Pedidos», «Cargar más» sólo sigue la búsqueda y el filtro de la página 1 que se ve. Si lo que se ve es de
 * otra elección (la nueva aún no llega, falló o se la saltó la compuerta) o es la copia sin red, no se pide su página 2 ni se pega una
 * que llegue tarde. Modelo, repositorio, copia y compuerta reales; sólo el servidor es de mentira.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersCargarMasOtroFiltroTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } coAnswers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val copia = CopiaDeCuentas(cache, null, javax.inject.Provider { mockk<DuenoDeCuentas>(relaxed = true) })
        .also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v1" }

    private fun cuenta(id: String) = Json { ignoreUnknownKeys = true }.decodeFromString<OrderSummary>(
        """{"id":"$id","status":"PENDING","paymentStatus":"PENDING","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
            """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
    )
    private fun pagina(id: String, page: Int = 1, pageCount: Int = 2) =
        Result.success(OrderPage(listOf(cuenta(id)), total = pageCount, page = page, pageCount = pageCount))
    private val sinRed: Result<OrderPage> get() = Result.failure(UnknownHostException("sin red"))

    /** Lo que contesta el servidor a cada consulta; cuenta las páginas 2 que se piden. */
    private var contesta: suspend (page: Int, search: String?, status: String?) -> Result<OrderPage> = { _, _, _ -> sinRed }
    private var paginas2 = 0
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers {
            if (firstArg<Int>() > 1) paginas2++
            contesta(firstArg(), thirdArg(), arg(3))
        }
    }

    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true), red).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private fun OrdersViewModel.ids() = orders.value.map { it.id }

    /** «Todos» a la vista con su página 1 (T1) y más páginas. */
    private fun kotlinx.coroutines.test.TestScope.todosConMasPaginas(): OrdersViewModel {
        contesta = { _, _, status -> if (status == null) pagina("T1") else CompletableDeferred<Result<OrderPage>>().await() }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        assertEquals(listOf("T1"), pedidos.ids())
        assertEquals(true, pedidos.hasMore.value)
        return pedidos
    }

    // a
    @Test fun `Completados en vuelo - Cargar mas no pide su pagina 2 ni la pega sobre Todos`() = runTest {
        val pedidos = todosConMasPaginas()
        pedidos.setStatusFilter("COMPLETED") // su página 1 sigue en vuelo
        runCurrent()

        pedidos.loadMore()
        runCurrent()

        assertEquals("no se pide nada", 0, paginas2)
        assertEquals(listOf("T1"), pedidos.ids())
        assertEquals(false, pedidos.isLoadingMore.value)
    }

    // b
    @Test fun `Completados contesta 500 y se queda Todos a la vista - Cargar mas no pega la pagina 2 de Completados`() = runTest {
        val pedidos = todosConMasPaginas()
        contesta = { _, _, status ->
            if (status == null) pagina("T1") else Result.failure(LecturaFallida(FalloDeLectura.SERVIDOR))
        }
        pedidos.setStatusFilter("COMPLETED")
        runCurrent()
        assertEquals("como en develop, lo de antes a la vista", listOf("T1"), pedidos.ids())

        pedidos.loadMore()
        runCurrent()

        assertEquals(0, paginas2)
        assertEquals(listOf("T1"), pedidos.ids())
    }

    // c
    @Test fun `texto escrito antes de los 400 ms - Cargar mas no pide la pagina 2 de la busqueda`() = runTest {
        val pedidos = todosConMasPaginas()
        pedidos.updateSearch("ab") // la búsqueda aún no sale

        pedidos.loadMore()
        runCurrent()

        assertEquals(0, paginas2)
        assertEquals(listOf("T1"), pedidos.ids())
    }

    // d
    @Test fun `la red se va con la pagina 2 en vuelo - no se pega a las guardadas y si queda guardada`() = runTest {
        val pedidos = todosConMasPaginas()
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, _ -> if (page == 2) segunda.await() else sinRed }
        pedidos.loadMore() // de «Todos»: sí sale
        runCurrent()
        assertEquals(1, paginas2)
        repository.alPerderLaRed() // la lista pasa a las guardadas (T1)
        runCurrent()
        assertEquals(listOf("T1"), pedidos.ids())
        val aviso = pedidos.avisoDeLaLista.value
        assertNotNull(aviso)

        segunda.complete(pagina("P2", page = 2))
        runCurrent()

        assertEquals("no se pega", listOf("T1"), pedidos.ids())
        assertEquals("ni borra el aviso", aviso, pedidos.avisoDeLaLista.value)
        assertEquals(false, pedidos.isLoadingMore.value)
        assertTrue("la copia sí se puso al día", "P2" in copia.cuentas("v1").map { it.cuenta.id })
    }

    // e
    @Test fun `misma eleccion - Cargar mas pide y pega la pagina 2`() = runTest {
        val pedidos = todosConMasPaginas()
        contesta = { page, _, _ -> if (page == 2) pagina("T2", page = 2) else pagina("T1") }

        pedidos.loadMore()
        runCurrent()

        assertEquals(1, paginas2)
        assertEquals(listOf("T1", "T2"), pedidos.ids())
        assertEquals("texto en blanco = sin búsqueda", true, repository.loPintadoContesta("  ", null))
    }

    // f
    @Test fun `de regreso a Todos con su consulta en vuelo - Cargar mas espera a que llegue y luego sigue Todos`() = runTest {
        contesta = { _, _, _ -> pagina("C1") }
        val pedidos = vm()
        pedidos.setStatusFilter("COMPLETED")
        runCurrent()
        assertEquals(listOf("C1"), pedidos.ids())
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, status -> if (page == 1 && status == null) todos.await() else pagina("X", page = page) }
        pedidos.setStatusFilter(null)
        runCurrent()

        pedidos.loadMore()
        runCurrent()
        assertEquals("mientras «Todos» no llega, nada", 0, paginas2)

        todos.complete(pagina("T1"))
        runCurrent()
        pedidos.loadMore()
        runCurrent()
        assertEquals(1, paginas2)
        assertEquals(listOf("T1", "X"), pedidos.ids())
    }
}
