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
import com.avoqado.pos.orders.data.Lectura
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.horaDeLaCopia
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.ListaDePedidos
import com.avoqado.pos.orders.presentation.OPEN_ORDERS_STATUS_FILTER
import com.avoqado.pos.orders.presentation.OrdersViewModel
import com.avoqado.pos.orders.presentation.listaQueSePinta
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * D6 (hz:e255fb63:D6): en «Pedidos», sin red, las cuentas guardadas sólo se pintan en «Todos» o «Abiertas» sin texto en la búsqueda.
 * Con otro filtro o con texto elegidos, desde el toque se pinta la lista vacía con «para buscar o filtrar necesitas internet», aunque
 * la consulta de antes siga en vuelo, se haya unido a otra o la compuerta se la salte. Sólo cambia lo que se PINTA: lo que se pide, el
 * repositorio y la copia sin red quedan como en develop. Modelo, repositorio, copia y compuerta reales.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersFiltroSinRedTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    /** (entró, soltar): detiene la SIGUIENTE lectura del disco de la copia. */
    @Volatile private var retenerLectura: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } coAnswers {
            retenerLectura?.let { (entro, soltar) -> retenerLectura = null; entro.complete(Unit); soltar.await() }
            disco["${firstArg<String>()}|${secondArg<String>()}"]
        }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val dueno = mockk<DuenoDeCuentas>(relaxed = true)
    private val copia = CopiaDeCuentas(cache, null, javax.inject.Provider { dueno })
        .also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }

    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
    }

    private fun cuenta(id: String, status: String = "PENDING", pago: String = "PENDING") = Json { ignoreUnknownKeys = true }
        .decodeFromString<OrderSummary>(
            """{"id":"$id","status":"$status","paymentStatus":"$pago","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
                """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
        )
    private fun pagina(vararg c: OrderSummary, page: Int = 1, pageCount: Int = 1) =
        Result.success(OrderPage(c.toList(), total = c.size, page = page, pageCount = pageCount))
    private val sinRed: Result<OrderPage> get() = Result.failure(UnknownHostException("sin red"))

    /** Lo que contesta el servidor a cada consulta (página, búsqueda, filtro). Por default, nadie contesta. */
    private var contesta: suspend (page: Int, search: String?, status: String?) -> Result<OrderPage> = { _, _, _ -> sinRed }
    private var repository = repositorio()
    private fun repositorio() = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers {
            // «Cargar más» pide de corrido hasta la página N (hz:e255fb63:D12): se arma con lo que ya se veía y lo que contesta la N.
            val hasta = if (firstArg<Int>() == 1) secondArg<Int>() / 20 else firstArg()
            contesta(hasta, thirdArg(), arg(3)).map {
                if (hasta == 1) it else it.copy(orders = (r.orders.value + it.orders).distinctBy { o -> o.id }, total = maxOf(it.total, it.pageCount * 20))
            }
        }
    }

    private val conectado = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    /** El reloj de la compuerta: avanzarlo deja pasar la consulta que la espera tras un fallo se saltaría. */
    private var reloj: Duration = Duration.ZERO
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { reloj })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true), red).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private suspend fun conPendienteEnLaCopia() = copia.alLeer("v1", listOf(cuenta("A1")), Lectura.LISTA_COMPLETA)
    private suspend fun enLaCopia() = copia.cuentas("v1").map { it.cuenta.id }
    private fun OrdersViewModel.pintadas() = lista.value.filas.map { it.id }
    private val tapada = ListaDePedidos(emptyList(), TextosDeCuentaSinRed.BUSQUEDA_SIN_RED)

    // a
    @Test fun `Todos en vuelo, toca Completados y la consulta falla sin red - no se pintan las guardadas`() = runTest {
        conPendienteEnLaCopia()
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, status -> if (status == null) todos.await() else sinRed }
        val pedidos = vm()
        pedidos.autoRefresh() // «Todos» en vuelo
        pedidos.setStatusFilter("COMPLETED") // espera a la de «Todos» y luego pide la suya (hz:6745134d:D3)

        todos.complete(sinRed)
        runCurrent()

        assertEquals(tapada, pedidos.lista.value)
        assertEquals("la copia, igual", listOf("A1"), enLaCopia())
        pedidos.setStatusFilter(null)
        runCurrent()
        assertEquals("de regreso a «Todos», las guardadas", listOf("A1"), pedidos.pintadas())
    }

    // b
    @Test fun `guardadas a la vista sin red - Completados con la consulta saltada no las pinta y Todos las vuelve a pintar`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.autoRefresh() // falla sin red: se ven las guardadas
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())
        val avisoDeLasGuardadas = repository.avisoDeLaLista.value
        assertNotNull(avisoDeLasGuardadas)

        pedidos.setStatusFilter("COMPLETED") // la compuerta está en su espera tras el fallo: no sale
        runCurrent()
        assertEquals(tapada, pedidos.lista.value)

        pedidos.setStatusFilter(null) // de regreso a «Todos»
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())
        assertEquals("con su aviso «copia de las HH:mm»", avisoDeLasGuardadas, pedidos.lista.value.aviso)
        assertEquals(TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone)), avisoDeLasGuardadas)
    }

    // c
    @Test fun `escribe en la busqueda y la red cae antes de los 400 ms - no se pintan las guardadas`() = runTest {
        conPendienteEnLaCopia()
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, search, status -> if (search == null && status == null) todos.await() else sinRed }
        val pedidos = vm()
        pedidos.autoRefresh()
        pedidos.updateSearch("mesa 4")

        todos.complete(sinRed) // antes de los 400 ms
        runCurrent()

        assertEquals(tapada, pedidos.lista.value)
    }

    // d
    @Test fun `sin red Completados, Todos que lee el disco y Completados otra vez - no se pintan`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.setStatusFilter("COMPLETED") // sin red: su aviso, sin filas
        runCurrent()
        assertEquals(tapada, pedidos.lista.value)

        reloj += 5.minutes // pasa la espera tras el fallo: «Todos» sí sale y falla
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        pedidos.setStatusFilter(null)
        runCurrent()
        assertEquals("empezó a leer el disco", true, entro.isCompleted)
        pedidos.setStatusFilter("COMPLETED") // otra vez, antes de que termine la lectura
        soltar.complete(Unit)
        runCurrent()

        assertEquals(tapada, pedidos.lista.value)
    }

    // f
    @Test fun `Abiertas sin red - las guardadas si se pintan`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        runCurrent()

        assertEquals(listOf("A1"), pedidos.pintadas())
        assertEquals(repository.avisoDeLaLista.value, pedidos.lista.value.aviso)
    }

    // g
    @Test fun `con red, Todos en camino y toca Completados - al final se ve lo de Completados`() = runTest {
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, status -> if (status == null) todos.await() else pagina(cuenta("C1", "COMPLETED", "PAID")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        pedidos.setStatusFilter("COMPLETED")

        todos.complete(pagina(cuenta("A1")))
        runCurrent()

        assertEquals(ListaDePedidos(repository.orders.value, repository.avisoDeLaLista.value), pedidos.lista.value)
        assertEquals(listOf("C1"), pedidos.pintadas())
    }

    // h
    @Test fun `como estaba de una busqueda tras fallar su Cargar mas - no se tapa`() = runTest {
        contesta = { page, search, _ ->
            if (search != null && page == 1) pagina(cuenta("S1"), pageCount = 2) else if (search != null) sinRed else pagina()
        }
        val pedidos = vm()
        pedidos.updateSearch("mesa")
        advanceTimeBy(401); runCurrent()
        assertEquals(listOf("S1"), pedidos.pintadas())

        pedidos.loadMore() // falla sin red: se queda «como estaba»
        runCurrent()

        assertEquals(listOf("S1"), pedidos.pintadas())
        assertNotNull(pedidos.lista.value.aviso)
        assertEquals(repository.avisoDeLaLista.value, pedidos.lista.value.aviso)
    }

    // i
    @Test fun `el modelo del atajo creado con la primera consulta en vuelo no deja Pedidos cargando`() = runTest {
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, _ -> todos.await() }
        val pedidos = vm()
        pedidos.autoRefresh()
        val atajo = vm()
        atajo.usarLibretaPropia() // «Usar puntos» encima de Cobrar

        todos.complete(pagina(cuenta("A1")))
        runCurrent()

        assertEquals(listOf("A1"), pedidos.pintadas())
        assertFalse(pedidos.isLoading.value)
    }

    // j
    @Test fun `Todos contesta 500 con Completados elegido y sin filas - No se pudieron cargar y sin circulo`() = runTest {
        val todos = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, status -> if (status == null) todos.await() else Result.failure(Exception("Orders HTTP 500")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        pedidos.setStatusFilter("COMPLETED")

        todos.complete(Result.failure(Exception("Orders HTTP 500")))
        runCurrent()

        assertEquals(ListaDePedidos(emptyList(), TextosDeCuentaSinRed.NO_SE_CARGARON), pedidos.lista.value)
        assertFalse(pedidos.isLoading.value)
    }

    // k
    @Test fun `cambiar de filtro con Cargar mas en vuelo - la segunda pagina retira la cuenta pagada y avisa el cierre`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("X"), pageCount = 2) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        assertEquals(listOf("X"), enLaCopia())

        val primera = CompletableDeferred<Result<OrderPage>>()
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, status ->
            // La consulta de «Cancelados» sí sale (hz:6745134d:D3) y, como el servidor, no trae a X, que está cobrada.
            if (status == "CANCELLED") pagina(cuenta("C1", "CANCELLED")) else if (page == 1) primera.await() else segunda.await()
        }
        pedidos.manualRefresh() // «Todos» se actualiza…
        pedidos.loadMore() // …y se pide la segunda página
        pedidos.setStatusFilter("CANCELLED") // toca otro filtro con las dos en vuelo

        segunda.complete(pagina(cuenta("X", "COMPLETED", "PAID"), page = 2, pageCount = 2)) // otra caja ya la liquidó
        primera.complete(pagina(cuenta("X"), pageCount = 2))
        runCurrent()

        assertFalse("la copia ya no ofrece X", "X" in enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    // hz:6745134d:D3 (Codex r1 #1): también con la primera página ya quieta; antes el cambio de filtro cortaba la segunda y X seguía abierta.
    @Test fun `cambiar de filtro con solo Cargar mas en vuelo - retira la cuenta pagada y no detiene el Cargar mas nuevo`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("X"), pageCount = 2) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val vieja = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, status ->
            if (status == null) vieja.await() else pagina(cuenta("C$page", "CANCELLED"), page = page, pageCount = 2)
        }
        pedidos.loadMore()
        runCurrent()
        pedidos.setStatusFilter("CANCELLED")
        runCurrent()
        pedidos.loadMore() // la vieja sigue en camino: ésta es de «Cancelados» y sí sale
        runCurrent()
        assertEquals(listOf("C1", "C2"), pedidos.pintadas())

        vieja.complete(pagina(cuenta("X", "COMPLETED", "PAID"), page = 2, pageCount = 2))
        runCurrent()

        assertEquals("la vieja no se pinta", listOf("C1", "C2"), pedidos.pintadas())
        assertFalse("la copia ya no ofrece X", "X" in enLaCopia())
        assertFalse(pedidos.isLoadingMore.value)
    }

    // hz:6745134d:D3 (Codex r3) y hz:e255fb63:D7: el último renglón pide más con otro filtro elegido cuya primera página no ha llegado.
    @Test fun `Cargar mas no le pega a la lista paginas de otro filtro`() = runTest {
        contesta = { page, _, _ -> pagina(cuenta("A$page"), page = page, pageCount = 3) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val completados = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, status ->
            if (status == "COMPLETED" && page == 1) completados.await() else pagina(cuenta("C$page", "COMPLETED", "PAID"), page = page, pageCount = 3)
        }
        pedidos.setStatusFilter("COMPLETED")
        pedidos.loadMore()
        runCurrent()
        assertEquals("todavía no llega la primera de «Completados»", emptyList<String>(), pedidos.pintadas())

        completados.complete(Result.failure(Exception("Orders HTTP 503")))
        runCurrent()
        pedidos.loadMore()
        runCurrent()
        assertEquals("falló: lo dice, sin mezclar", noSeCargaron, pedidos.lista.value)

        contesta = { page, _, _ -> pagina(cuenta("C$page", "COMPLETED", "PAID"), page = page, pageCount = 3) }
        pedidos.manualRefresh()
        runCurrent()
        pedidos.loadMore()
        runCurrent()
        assertEquals("con la suya a la vista, sí", listOf("C1", "C2"), pedidos.pintadas())
    }

    // hz:6745134d:D3 (Codex r4): a la lista sólo se le pega la página que sigue de lo que se ve, también si cambió mientras llegaba.
    @Test fun `Cargar mas que llega cuando ya se ve otra lista no se le pega`() = runTest {
        val busqueda = CompletableDeferred<Result<OrderPage>>()
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, search, _ ->
            if (search != null) busqueda.await() else if (page == 2) segunda.await() else pagina(cuenta("T1"), pageCount = 3)
        }
        repository.loadOrders(1, null, null)
        val buscar = launch { repository.loadOrders(1, "B", null) }
        runCurrent()
        val mas = launch { repository.loadOrders(2, null, null, append = true) } // borró el texto y bajó con «Todos» todavía a la vista
        runCurrent()
        busqueda.complete(pagina(cuenta("B1"), pageCount = 3))
        runCurrent()
        segunda.complete(pagina(cuenta("T2"), page = 2, pageCount = 3))
        listOf(buscar, mas).joinAll()
        assertEquals(listOf("B1"), repository.orders.value.map { it.id })
        assertFalse(repository.isLoadingMore.value)
    }

    @Test fun `la misma pagina pedida dos veces se pega una sola vez`() = runTest {
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, _ -> if (page == 2) segunda.await() else pagina(cuenta("T1"), pageCount = 3) }
        repository.loadOrders(1, null, null)
        val dos = List(2) { launch { repository.loadOrders(2, null, null, append = true) } }
        runCurrent()
        segunda.complete(pagina(cuenta("T2"), page = 2, pageCount = 3))
        dos.joinAll()
        assertEquals(listOf("T1", "T2"), repository.orders.value.map { it.id })
    }

    // Visto en la SAMSUNG (16-dic): otra caja vende entre la página 1 y la 2, el servidor repite la última cuenta y la app se cerraba
    // («Key … was already used»).
    @Test fun `una venta nueva entre dos paginas no repite una cuenta en la lista`() = runTest {
        contesta = { page, _, _ ->
            if (page == 1) pagina(cuenta("A"), cuenta("B"), pageCount = 2) else pagina(cuenta("B"), cuenta("C"), page = 2, pageCount = 2)
        }
        repository.loadOrders(1, null, null)
        repository.loadOrders(2, null, null, append = true)
        assertEquals(listOf("A", "B", "C"), repository.orders.value.map { it.id })
    }

    @Test fun `la misma pagina pedida dos veces - el fallo tardio de una no toca la lista`() = runTest {
        val respuestas = List(2) { CompletableDeferred<Result<OrderPage>>() }
        var pedidas = 0
        contesta = { page, _, _ -> if (page == 2) respuestas[pedidas++].await() else pagina(cuenta("T1"), pageCount = 3) }
        repository.loadOrders(1, null, null)
        val dos = List(2) { launch { repository.loadOrders(2, null, null, append = true) } }
        runCurrent()
        respuestas[0].complete(pagina(cuenta("T2"), page = 2, pageCount = 3))
        runCurrent()
        respuestas[1].complete(sinRed)
        dos.joinAll()
        assertEquals(listOf("T1", "T2"), repository.orders.value.map { it.id })
        assertTrue("todavía hay más", repository.hasMore.value)
        assertEquals(null, repository.avisoDeLaLista.value)
    }

    // Codex, ronda de dirección: borra un número con la búsqueda en camino y lo repone antes de los 400 ms.
    @Test fun `la busqueda que se repone enseguida se vuelve a pedir`() = runTest {
        val primera = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, search, _ -> if (search == "123") primera.await() else pagina(cuenta("R$search")) }
        val pedidos = vm()
        pedidos.updateSearch("123")
        advanceTimeBy(401); runCurrent()
        pedidos.setStatusFilter(null) // vuelve a tocar «Todos» con ella en camino
        pedidos.updateSearch("12")
        primera.complete(pagina(cuenta("R123")))
        runCurrent()
        assertEquals(listOf("R12"), pedidos.pintadas())
        pedidos.updateSearch("123")
        advanceTimeBy(401); runCurrent()
        assertEquals(listOf("R123"), pedidos.pintadas())
    }

    // hz:e255fb63:D12: las páginas van por posición; si otra caja cobra una de arriba, la 21 se iba a la página ya leída y no salía nunca.
    private var abiertas = (41 downTo 1).map { cuenta("A$it") }
    private fun elServidorPaginaPorPosicion() = coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
        val page = firstArg<Int>(); val n = secondArg<Int>()
        Result.success(OrderPage(abiertas.drop((page - 1) * n).take(n), abiertas.size, page, (abiertas.size + n - 1) / n))
    }

    @Test fun `si entran muchas cuentas nuevas mientras se baja, se ven y se puede seguir bajando`() = runTest {
        elServidorPaginaPorPosicion()
        var hora = 1L
        copia.ahora = { ++hora }
        repository.loadOrders(1, null, OPEN_ORDERS_STATUS_FILTER)
        val leida = repository.lecturaDelServidorEn.value
        abiertas = (61 downTo 42).map { cuenta("A$it") } + abiertas // justo una página: el último renglón sigue siendo el mismo
        repository.loadOrders(2, null, OPEN_ORDERS_STATUS_FILTER, append = true)
        assertTrue("con esto la pantalla vuelve a pedir más", repository.lecturaDelServidorEn.value != leida)
        assertEquals(abiertas.take(40).map { it.id }, repository.orders.value.map { it.id })
        repository.loadOrders(3, null, OPEN_ORDERS_STATUS_FILTER, append = true)
        repository.loadOrders(4, null, OPEN_ORDERS_STATUS_FILTER, append = true)
        assertEquals(abiertas.map { it.id }, repository.orders.value.map { it.id })
        assertFalse(repository.hasMore.value)
    }

    @Test fun `si otra caja cobra mientras se baja, no se salta ninguna cuenta`() = runTest {
        elServidorPaginaPorPosicion()
        repository.loadOrders(1, null, OPEN_ORDERS_STATUS_FILTER)
        // Otra caja cobró una de arriba y se reabrió una vieja: el total queda igual.
        abiertas = abiertas.filterNot { it.id == "A38" } + cuenta("VIEJA")
        repository.loadOrders(2, null, OPEN_ORDERS_STATUS_FILTER, append = true)
        repository.loadOrders(3, null, OPEN_ORDERS_STATUS_FILTER, append = true)
        assertEquals(abiertas.map { it.id }, repository.orders.value.map { it.id })
        assertFalse(repository.hasMore.value)
    }

    @Test fun `si el servidor falla al cargar mas, se dice y se puede reintentar`() = runTest {
        contesta = { page, _, _ -> if (page == 2) Result.failure(Exception("Orders HTTP 500")) else pagina(cuenta("T1"), pageCount = 2) }
        repository.loadOrders(1, null, null)
        repository.loadOrders(2, null, null, append = true)
        assertEquals(listOf("T1"), repository.orders.value.map { it.id })
        assertTrue(repository.falloAlCargarMas.value)

        contesta = { page, _, _ -> pagina(cuenta("T$page"), page = page, pageCount = 2) }
        repository.loadOrders(2, null, null, append = true)
        assertEquals(listOf("T1", "T2"), repository.orders.value.map { it.id })
        assertFalse(repository.falloAlCargarMas.value)
    }

    // Visto en la SAMSUNG con el servidor colgado: «Completados» y luego «Abiertas» tardaba dos esperas en enseñar las guardadas.
    @Test fun `servidor colgado - al agotarse el filtro anterior se ensenan ya las guardadas del elegido`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("X")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val completados = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, status -> if (status == "COMPLETED") completados.await() else CompletableDeferred<Result<OrderPage>>().await() }
        pedidos.setStatusFilter("COMPLETED")
        runCurrent()
        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        completados.complete(sinRed)
        runCurrent()
        assertEquals(listOf("X"), pedidos.pintadas())
    }

    @Test fun `un espacio al final de la busqueda no detiene Cargar mas`() = runTest {
        contesta = { page, _, _ -> pagina(cuenta("B$page"), page = page, pageCount = 3) }
        repository.loadOrders(1, "ORD", null)
        contesta = { _, _, _ -> Result.failure(Exception("Orders HTTP 503")) }
        repository.loadOrders(1, "ORD ", null)
        contesta = { page, _, _ -> pagina(cuenta("B$page"), page = page, pageCount = 3) }
        repository.loadOrders(2, "ORD ", null, append = true)
        assertEquals(listOf("B1", "B2"), repository.orders.value.map { it.id })
    }

    // hz:6745134d:D3 (Codex r2 #1): la página vieja falló sin red y leía el disco cuando la cajera tocó otro filtro.
    @Test fun `la pagina vieja que termina de leer el disco no cambia lo del filtro nuevo`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("A1"), pageCount = 2) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        contesta = { _, _, status -> if (status == null) sinRed else Result.failure(Exception("Orders HTTP 503")) }
        retenerLectura = entro to soltar
        pedidos.loadMore() // falla sin red y se pone a leer la copia
        runCurrent()
        assertEquals("empezó a leer el disco", true, entro.isCompleted)
        pedidos.setStatusFilter("COMPLETED") // contesta 503 antes de que termine la lectura
        runCurrent()
        val antes = pedidos.lista.value
        soltar.complete(Unit)
        runCurrent()

        assertEquals("con red, nunca «Sin conexión…» por culpa de la vieja", antes, pedidos.lista.value)
        assertEquals(noSeCargaron, pedidos.lista.value)
    }

    private val noSeCargaron = ListaDePedidos(emptyList(), TextosDeCuentaSinRed.NO_SE_CARGARON)

    // Square (visto 16-dic) y Ventas: al elegir otro filtro no se quedan las filas del anterior; sale el indicador.
    @Test fun `al elegir otro filtro no se ven las del anterior mientras llega ni si ya venia otra en camino`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("PAGADA")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val todos = CompletableDeferred<Result<OrderPage>>()
        val abiertas = CompletableDeferred<Result<OrderPage>>()
        contesta = { _, _, status -> if (status == null) todos.await() else abiertas.await() }
        pedidos.manualRefresh() // «Todos» en camino
        runCurrent()
        assertEquals("recargar lo mismo no quita nada", listOf("PAGADA"), pedidos.pintadas())

        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        runCurrent()
        assertEquals(emptyList<String>(), pedidos.pintadas())
        assertTrue(pedidos.isLoading.value)

        todos.complete(pagina(cuenta("PAGADA"))) // llega la de antes
        runCurrent()
        assertEquals(emptyList<String>(), pedidos.pintadas())
        assertTrue(pedidos.isLoading.value)

        abiertas.complete(pagina(cuenta("ABIERTA")))
        runCurrent()
        assertEquals(listOf("ABIERTA"), pedidos.pintadas())
        assertFalse(pedidos.isLoading.value)
    }

    @Test fun `si el filtro elegido falla en el servidor lo dice, sin las del anterior ni el indicador para siempre`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("PAGADA")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        contesta = { _, _, _ -> Result.failure(Exception("Orders HTTP 500")) }
        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        runCurrent()
        assertEquals(noSeCargaron, pedidos.lista.value)
        assertFalse(pedidos.isLoading.value)
    }

    @Test fun `si la compuerta se salta la consulta tras un fallo, no se queda el indicador`() = runTest {
        contesta = { _, _, _ -> pagina(cuenta("PAGADA")) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        contesta = { _, _, _ -> Result.failure(Exception("Orders HTTP 500")) }
        pedidos.manualRefresh() // falla: se queda lo que se veía y la compuerta espera
        runCurrent()
        assertEquals(listOf("PAGADA"), pedidos.pintadas())
        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        runCurrent()
        assertEquals(noSeCargaron, pedidos.lista.value)
        assertFalse(pedidos.isLoading.value)
    }

    // Codex código r8 #2: una segunda página que ya viajaba no se pega a las guardadas.
    private suspend fun kotlinx.coroutines.test.TestScope.segundaPaginaTrasLaCaida(pagina2: OrderPage, inicial: List<OrderSummary>): OrdersViewModel {
        contesta = { _, _, _ -> Result.success(OrderPage(inicial, total = inicial.size + 1, page = 1, pageCount = 2)) }
        val pedidos = vm()
        pedidos.autoRefresh() // «Todos» con más páginas
        runCurrent()
        val primera = CompletableDeferred<Result<OrderPage>>()
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, _ -> if (page == 1) primera.await() else segunda.await() }
        pedidos.manualRefresh() // se actualiza «Todos»…
        pedidos.loadMore() // …y ya viaja la segunda página
        pedidos.setStatusFilter("COMPLETED")
        primera.complete(sinRed) // la actualización falla sin red: la lista pasa a las guardadas
        runCurrent()
        assertEquals(tapada, pedidos.lista.value)
        segunda.complete(Result.success(pagina2)) // llega bien la segunda página
        runCurrent()
        return pedidos
    }

    @Test fun `la segunda pagina que llega tras la caida no se pega a las guardadas`() = runTest {
        // La fila de la página es de una cuenta ya cobrada: no entra a la copia, así que si se viera, sería porque se pegó.
        val pedidos = segundaPaginaTrasLaCaida(
            OrderPage(listOf(cuenta("P2", "COMPLETED", "PAID")), total = 2, page = 2, pageCount = 2),
            inicial = listOf(cuenta("A1")),
        )
        assertEquals("bajo «Completados» sigue el aviso", tapada, pedidos.lista.value)

        pedidos.setStatusFilter(null) // de regreso a «Todos» (la consulta se salta en su espera tras el fallo)
        runCurrent()
        assertEquals("las guardadas, sin filas de la página", listOf("A1"), pedidos.pintadas())
        assertEquals(TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone)), pedidos.lista.value.aviso)
    }

    // D9: lo que trae la página tardía queda guardado, y volver a «Todos» lee lo guardado.
    @Test fun `una pagina tardia con una cuenta pendiente queda guardada y al volver a Todos se ve`() = runTest {
        val pedidos = segundaPaginaTrasLaCaida(
            OrderPage(listOf(cuenta("P2")), total = 2, page = 2, pageCount = 2),
            inicial = listOf(cuenta("A1")),
        )
        assertEquals("bajo «Completados» sigue el aviso", tapada, pedidos.lista.value)

        pedidos.setStatusFilter(null)
        runCurrent()
        assertEquals(listOf("A1", "P2"), pedidos.pintadas().sorted())
        assertEquals(TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone)), pedidos.lista.value.aviso)
    }

    @Test fun `la segunda pagina tardia si retira de la copia la cuenta pagada`() = runTest {
        segundaPaginaTrasLaCaida(
            OrderPage(listOf(cuenta("X", "COMPLETED", "PAID")), total = 2, page = 2, pageCount = 2), // otra caja ya la liquidó
            inicial = listOf(cuenta("A1"), cuenta("X")),
        )
        assertFalse("la copia ya no ofrece X", "X" in enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    // Codex (pedidos D6/D9/D7) #2: la página tardía trae una cuenta pendiente nueva y la cajera sigue en «Todos»: se ve.
    @Test fun `en Todos la pagina tardia con una cuenta pendiente nueva se ve junto a las guardadas`() = runTest {
        contesta = { _, _, _ -> Result.success(OrderPage(listOf(cuenta("A1")), total = 2, page = 1, pageCount = 2)) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        val primera = CompletableDeferred<Result<OrderPage>>()
        val segunda = CompletableDeferred<Result<OrderPage>>()
        contesta = { page, _, _ -> if (page == 1) primera.await() else segunda.await() }
        pedidos.manualRefresh() // desliza para actualizar «Todos»…
        pedidos.loadMore() // …y llega al final: sale la página 2
        primera.complete(sinRed) // la recarga falla: «como estaba», las guardadas
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())

        segunda.complete(Result.success(OrderPage(listOf(cuenta("P2")), total = 2, page = 2, pageCount = 2)))
        runCurrent()

        assertEquals(listOf("A1", "P2"), pedidos.pintadas().sorted())
        assertEquals(TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone)), pedidos.lista.value.aviso)
        assertEquals(false, pedidos.isLoadingMore.value)
    }

    // Codex código r8 #4: la regla sólo aplica SIN RED; un 500 enseña lo de develop.
    @Test fun `vuelve la red y el servidor contesta 500 bajo Completados - nunca las guardadas de otro filtro`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        backgroundScope.launch { pedidos.copiaAlPerderLaRed() }
        runCurrent()
        pedidos.autoRefresh() // sin red: las guardadas en «Todos»
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())
        pedidos.setStatusFilter("COMPLETED") // la consulta se salta en su espera
        runCurrent()
        assertEquals(tapada, pedidos.lista.value)

        conectado.value = false
        runCurrent()
        contesta = { _, _, _ -> Result.failure(Exception("Orders HTTP 500")) }
        conectado.value = true // vuelve la red: se vuelve a pedir y el servidor contesta mal
        runCurrent()

        assertEquals(noSeCargaron, pedidos.lista.value)
        assertFalse(pedidos.isLoading.value)
    }

    // hz:6745134d:D3 (Codex r6 #1 y r7): el servidor falla con un filtro, se toca otro en la espera, se va la red y vuelve. Todas las
    // combinaciones: sin red, «Todos» y «Abiertas» son las guardadas y lo demás se tapa; al volver se pide solo lo último elegido.
    @Test fun `tras un fallo del servidor y con cualquier filtro, irse la red y volver enseña lo elegido`() = runTest {
        conPendienteEnLaCopia()
        val filtros = listOf(null, OPEN_ORDERS_STATUS_FILTER, "COMPLETED", "CANCELLED")
        for (alEmpezarSinRed in listOf(false, true)) for (falla in filtros) for (luego in filtros) {
            val caso = "empieza sin red=$alEmpezarSinRed · falla=$falla · luego=$luego"
            repository = repositorio()
            conectado.value = !alEmpezarSinRed
            contesta = { _, _, _ -> if (alEmpezarSinRed) sinRed else pagina(cuenta("S1")) }
            val pedidos = vm()
            val mirando = backgroundScope.launch { pedidos.copiaAlPerderLaRed() }
            pedidos.autoRefresh()
            runCurrent()
            contesta = { _, _, _ -> Result.failure(Exception("Orders HTTP 500")) }
            pedidos.setStatusFilter(falla)
            conectado.value = true
            runCurrent()
            pedidos.manualRefresh()
            runCurrent()
            pedidos.setStatusFilter(luego) // la compuerta, en su espera, puede saltársela
            runCurrent()
            assertFalse("$caso: el indicador no se queda", pedidos.isLoading.value)

            val copiadas = enLaCopia()
            assertTrue(caso, copiadas.isNotEmpty())
            contesta = { _, _, _ -> sinRed }
            conectado.value = false
            runCurrent()
            val guardadas = luego == null || luego == OPEN_ORDERS_STATUS_FILTER
            assertEquals("$caso: sin red", if (guardadas) copiadas else emptyList<String>(), pedidos.pintadas())
            if (!guardadas) assertEquals("$caso: sin red", tapada, pedidos.lista.value)

            contesta = { _, _, _ -> pagina(cuenta("NUEVA")) }
            conectado.value = true
            runCurrent()
            assertEquals("$caso: al volver", listOf("NUEVA"), pedidos.pintadas())
            assertEquals("$caso: al volver", null, pedidos.lista.value.aviso)
            mirando.cancel()
        }
    }

    // hz:6745134d:D3 (Codex r8): se borra el texto tras un 500 y la red se va antes de los 400 ms de la búsqueda.
    @Test fun `borrar la búsqueda justo antes de irse la red enseña las guardadas`() = runTest {
        conPendienteEnLaCopia()
        contesta = { _, search, _ -> if (search == null) pagina(cuenta("A1")) else Result.failure(Exception("Orders HTTP 500")) }
        val pedidos = vm()
        backgroundScope.launch { pedidos.copiaAlPerderLaRed() }
        pedidos.autoRefresh()
        runCurrent()
        pedidos.updateSearch("folio")
        advanceTimeBy(500)
        runCurrent()
        assertEquals(noSeCargaron, pedidos.lista.value)

        contesta = { _, _, _ -> sinRed }
        pedidos.updateSearch("")
        conectado.value = false
        runCurrent()
        advanceTimeBy(500) // la búsqueda vacía sale y la compuerta, en su espera tras el 500, se la salta
        runCurrent()

        assertEquals(listOf("A1"), pedidos.pintadas())
    }

    // l
    @Test fun `la regla de lo que se pinta`() {
        val filas = listOf(cuenta("A1"))
        val aviso = "Sin conexión · como estaba"
        fun pinta(copiaVistaA: Long?, lectura: Long?, texto: String, filtro: String?, sinRed: Boolean = true) =
            listaQueSePinta(filas, aviso, copiaVistaA, lectura, sinRed, texto, filtro)
        val tal = ListaDePedidos(filas, aviso)
        // Guardadas a la vista (copia sin lectura del servidor) y sin red:
        assertEquals("Todos", tal, pinta(1L, null, "", null))
        assertEquals("Abiertas", tal, pinta(1L, null, "", OPEN_ORDERS_STATUS_FILTER))
        assertEquals("texto en blanco no es búsqueda", tal, pinta(1L, null, "   ", null))
        assertEquals("otro filtro", tapada, pinta(1L, null, "", "COMPLETED"))
        assertEquals("búsqueda", tapada, pinta(1L, null, "mesa", null))
        assertEquals("búsqueda en Abiertas", tapada, pinta(1L, null, "mesa", OPEN_ORDERS_STATUS_FILTER))
        // Filas del servidor («como estaba» o al día): nunca se tapan.
        assertEquals("como estaba de una búsqueda", tal, pinta(1L, 2L, "mesa", "COMPLETED"))
        assertEquals("al día", tal, pinta(null, 2L, "mesa", "COMPLETED"))
        assertEquals("sin nada", tal, pinta(null, null, "mesa", "COMPLETED"))
        // El servidor contestó mal (500) con las guardadas a la vista: no es «sin red», se pinta lo de develop (r8 #4).
        assertEquals("500 con otro filtro", tal, pinta(1L, null, "", "COMPLETED", sinRed = false))
        assertEquals("500 con búsqueda", tal, pinta(1L, null, "mesa", null, sinRed = false))
    }
}
