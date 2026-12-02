package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.data.lan.DuenoDeCuentas
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.ListaDePedidos
import com.avoqado.pos.orders.presentation.OrdersViewModel
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * Relevo de sesión sin red (Codex código r4 #1). La copia sin red es de la sucursal y sólo trae pendientes, así que quien entra la
 * ve con las MISMAS reglas que sin relevo. Esta prueba fija el recorrido tal como lo hace develop (comprobado corriéndola contra
 * develop): la GERENTE deja «Completados» → la MESERA entra, abre «Todos» y toca «Completados» antes de la primera respuesta
 * (el gate la une a la de «Todos») → se cae internet.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersRelevoDeSesionSinRedTest {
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
    private val pendiente = cuenta("A1")
    private var retener = false
    private val retenida = CompletableDeferred<Unit>()
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers {
            if (retener) {
                retenida.await()
                Result.failure(UnknownHostException("sin red"))
            } else {
                Result.success(OrderPage(listOf(pendiente), total = 1, page = 1, pageCount = 1))
            }
        }
    }
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(red: ConnectivityMonitor? = null): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true), red).also { vms += it }
    }
    private suspend fun enLaCopia() = copia.cuentas("v1").map { it.cuenta.id }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private fun ids() = repository.orders.value.map { it.id }

    @Test fun `Todos y luego Completados antes de la primera respuesta - sin red no se pintan las guardadas`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null) // la gerente en «Todos»: A1 pendiente queda en la copia
        retener = true
        val gerente = vm()
        gerente.setStatusFilter("COMPLETED") // toca «Completados» y cierra «Pedidos» con la consulta en vuelo
        gerente.viewModelScope.cancel()

        entra()
        val mesera = vm()
        mesera.autoRefresh() // abre «Todos»
        mesera.setStatusFilter("COMPLETED") // y toca «Completados» antes de la primera respuesta

        repository.alPerderLaRed() // se cae internet
        runCurrent()
        val alCaer = ids()
        val pintadoAlCaer = mesera.lista.value
        retenida.complete(Unit) // la consulta de «Todos» falla sin red
        runCurrent()

        // El repositorio y la copia, como en develop; lo PINTADO bajo «Completados» no son las guardadas (D6).
        assertEquals("al caer la red: el repositorio enseña la copia, como en develop", listOf("A1"), alCaer)
        assertEquals("al fallar la consulta: igual", listOf("A1"), ids())
        val tapada = ListaDePedidos(emptyList(), TextosDeCuentaSinRed.BUSQUEDA_SIN_RED)
        assertEquals("al caer la red no se pintan", tapada, pintadoAlCaer)
        assertEquals("al fallar «Todos» tampoco", tapada, mesera.lista.value)
    }

    @Test fun `la pagina siguiente en vuelo durante el relevo retira la cuenta pagada y avisa el cierre`() = runTest {
        val pagina2 = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            val page = firstArg<Int>()
            when {
                gen != 1L -> Result.failure(Exception("Orders HTTP 500")) // la mesera: su lista no toca la copia
                page == 1 -> Result.success(OrderPage(listOf(cuenta("X")), total = 2, page = 1, pageCount = 2))
                else -> {
                    pagina2.await() // otra caja ya la liquidó: la segunda página la trae pagada
                    Result.success(OrderPage(listOf(cuenta("X", "COMPLETED", "PAID")), total = 2, page = 2, pageCount = 2))
                }
            }
        }
        val gerente = vm()
        gerente.autoRefresh()
        assertEquals(listOf("X"), enLaCopia())
        gerente.loadMore() // baja hasta el final: se pide la segunda página

        entra() // la mesera entra mientras viaja la respuesta
        pagina2.complete(Unit)
        runCurrent()

        assertEquals("la segunda página no se pinta para la mesera", emptyList<String>(), ids())
        assertEquals("la copia ya no ofrece X", emptyList<String>(), enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    // Dirección B (Codex código r7): el cambio de usuario no pide nada; la lista se pide al abrir «Pedidos».

    @Test fun `el PIN no pide la lista y el detalle tardio con Pagado retira la cuenta y avisa el cierre`() = runTest {
        var pedidasDeLista = 0
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } answers {
            pedidasDeLista++
            Result.success(OrderPage(listOf(cuenta("X")), total = 1, page = 1, pageCount = 1))
        }
        val gerente = vm()
        gerente.autoRefresh()
        assertEquals(listOf("X"), enLaCopia())
        val respuesta = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrderDetail("X") } coAnswers {
            respuesta.await() // el detalle que pidió la gerente tarda; otra caja ya la cobró
            OrderDetail("X", status = "COMPLETED", paymentStatus = "PAID")
        }
        gerente.selectOrder("X")
        val antes = pedidasDeLista

        entra() // la mesera entra por PIN con el detalle en vuelo
        runCurrent()
        assertEquals("el PIN no pide la lista", antes, pedidasDeLista)

        respuesta.complete(Unit)
        runCurrent()
        assertEquals("la copia ya no ofrece X", emptyList<String>(), enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    @Test fun `con el modelo del atajo vivo el PIN no pide nada y Completados se queda`() = runTest {
        var pedidas = 0
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } answers {
            pedidas++
            val completados = arg<String?>(3) == "COMPLETED"
            Result.success(OrderPage(listOf(if (completados) cuenta("C1", "COMPLETED", "PAID") else cuenta("A1")), total = 1, page = 1, pageCount = 1))
        }
        val pedidos = vm()
        pedidos.setStatusFilter("COMPLETED")
        runCurrent()
        assertEquals(listOf("C1"), ids())
        val atajo = vm()
        atajo.usarLibretaPropia() // «Usar puntos» encima de Cobrar
        val antes = pedidas

        entra()
        runCurrent()
        assertEquals("ningún modelo pide nada por el PIN", antes, pedidas)
        assertEquals("no salen pendientes de «Todos»", emptyList<String>(), ids())

        val nuevo = vm() // la mesera abre «Pedidos»: la navegación se rehizo, estrena modelo
        nuevo.setStatusFilter("COMPLETED")
        runCurrent()
        assertEquals(listOf("C1"), ids())
    }

    // Codex código r9 #2: el modelo anterior no reacciona al relevo; lo que ya iba a salir, sale como en develop.

    private var pedidasDeLista = 0
    private fun contarLista(filas: () -> List<OrderSummary> = { listOf(cuenta("X")) }) {
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } answers {
            pedidasDeLista++
            Result.success(OrderPage(filas(), total = 1, page = 1, pageCount = 1))
        }
    }

    @Test fun `un texto escrito menos de 400 ms antes del PIN sale como en develop`() = runTest {
        contarLista { emptyList() }
        val pedidos = vm()
        pedidos.updateSearch("mesa")
        advanceTimeBy(200); runCurrent()
        val antes = pedidasDeLista

        entra() // el modelo anterior no reacciona: su búsqueda pendiente sale (Codex código r9 #2)
        runCurrent()
        advanceTimeBy(1_000); runCurrent()

        assertEquals(antes + 1, pedidasDeLista)
    }

    // Codex código r10: la marca «la lista espera la red» sigue al resultado de red de la consulta, la pinte quien la pinte. Si se
    // queda encendida tras el PIN, «Usar puntos» pide una lista que en develop no sale, y esa lista le gana a un detalle en vuelo.

    private fun redArriba() = mockk<ConnectivityMonitor> {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }

    @Test fun `la lista anterior que contesta tras el PIN apaga la espera de red y Usar puntos no pide la lista`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null) // la gerente en «Todos»: A1 pendiente queda en la copia
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } returns Result.failure(UnknownHostException("sin red"))
        repository.loadOrders(page = 1, search = null, status = null) // se va la red: ve la copia
        assertEquals(true, repository.listaEsperaLaRed)
        var pedidas = 0
        val respuesta = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            pedidas++
            if (pedidas == 1) respuesta.await()
            Result.success(OrderPage(listOf(pendiente), total = 1, page = 1, pageCount = 1))
        }
        val recarga = launch { repository.loadOrders(page = 1, search = null, status = null) } // vuelve la red: se actualiza sola
        runCurrent()

        entra() // la cajera entra por PIN con esa respuesta en vuelo
        respuesta.complete(Unit)
        runCurrent()
        recarga.join()

        assertEquals("no se pinta para quien entró", emptyList<String>(), ids())
        assertEquals("el servidor ya contestó: nadie espera la red", false, repository.listaEsperaLaRed)

        val atajo = vm(redArriba()) // la cajera abre «Usar puntos» encima de Cobrar
        atajo.usarLibretaPropia()
        val observa = launch { atajo.copiaAlPerderLaRed() }
        runCurrent()
        assertEquals("«Usar puntos» no pide la lista de «Pedidos», como en develop", 1, pedidas)
        observa.cancel()
    }

    @Test fun `la lista anterior que falla sin red tras el PIN deja la espera de red como en develop`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null) // A1 en la copia; la lista está al día
        assertEquals(false, repository.listaEsperaLaRed)
        val respuesta = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            respuesta.await()
            Result.failure(UnknownHostException("sin red"))
        }
        val recarga = launch { repository.loadOrders(page = 1, search = null, status = null) }
        runCurrent()

        entra() // la cajera entra por PIN y después se cae la red
        respuesta.complete(Unit)
        runCurrent()
        recarga.join()

        assertEquals("no se pinta para quien entró", emptyList<String>(), ids())
        assertEquals("al volver la red se vuelve a pedir, como en develop", true, repository.listaEsperaLaRed)
    }
}
