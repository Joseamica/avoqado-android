package com.avoqado.pos.orders

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.data.lan.DuenoDeCuentas
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.horaDeLaCopia
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.avoqado.pos.payment.domain.TextosDeCuentaSinRed
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Relevo de sesión (`orders:read-all`): en una PC compartida la GERENTE abre «Pedidos» (ve el historial de todo el equipo) y luego
 * la MESERA entra con su PIN y abre «Pedidos» (sólo debe ver lo suyo). Nada de la sesión anterior se queda a la VISTA y una
 * respuesta que salió con la sesión anterior no se pinta. Pero lo que el servidor dice de cada cuenta (pagada, cerrada, su saldo) es
 * de la sucursal e igual para todos: la copia sin red y el registro de cierres se ponen al día siempre, como sin relevo.
 */
class OrdersRelevoDeSesionTest {
    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    /** (entró, soltar): detiene la SIGUIENTE lectura del disco de la copia, para que algo pase mientras tanto. */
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

    /** La generación de sesión: sube cada vez que entra o sale alguien (también si vuelve la misma persona). */
    private var gen = 1L
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
    }
    private fun entra() { gen++ }

    private var lista: (Interceptor.Chain) -> Response = { http(it, 200, pagina(fila("A1"))) }
    private var detalle: (Interceptor.Chain) -> Response = { http(it, 200, """{"order":{"id":"A1"}}""") }
    private fun repo() = OrdersRepository(storage, OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        if (chain.request().url.encodedPath.endsWith("/orders")) lista(chain) else detalle(chain)
    }).build(), copia)

    private fun fila(id: String, status: String = "PENDING", pago: String = "PENDING") =
        """{"id":"$id","status":"$status","paymentStatus":"$pago","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
            """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}"""
    private fun pagina(vararg filas: String) =
        """{"data":[${filas.joinToString(",")}],"meta":{"total":${filas.size},"page":1,"pageCount":1}}"""
    private fun http(chain: Interceptor.Chain, codigo: Int, cuerpo: String) = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(codigo).message("x")
        .body(cuerpo.toResponseBody()).build()
    private fun ids(r: OrdersRepository) = r.orders.value.map { it.id }
    private suspend fun enLaCopia() = copia.cuentas("v1").map { it.cuenta.id }

    @Test fun `A, B y otra vez A - lo que salio con otra generacion no se pinta`() = runTest {
        val entroLista = CompletableDeferred<Unit>()
        val entroDetalle = CompletableDeferred<Unit>()
        val soltar = CountDownLatch(1)
        lista = { entroLista.complete(Unit); soltar.await(5, TimeUnit.SECONDS); http(it, 200, pagina(fila("A1"))) }
        detalle = { entroDetalle.complete(Unit); soltar.await(5, TimeUnit.SECONDS); http(it, 200, """{"order":{"id":"A1"}}""") }
        val r = repo()

        val pagina = launch { r.loadOrders(page = 1, search = null, status = null) }
        val abierto = launch { r.loadOrderDetail("A1") }
        entroLista.await(); entroDetalle.await()
        entra() // la mesera
        entra() // y vuelve la gerente: es otra sesión, aunque sea la misma persona
        soltar.countDown()
        pagina.join(); abierto.join()

        assertEquals("la página que salió con la sesión anterior no se pinta", emptyList<String>(), ids(r))
        assertNull("el detalle que salió con la sesión anterior no se pinta", r.selectedOrder.value)

        // Con la sesión de ahora, la misma respuesta sí se pinta y se guarda: la prueba no pasa en vacío.
        r.loadOrders(page = 1, search = null, status = null)
        r.loadOrderDetail("A1")
        assertEquals(listOf("A1"), ids(r))
        assertEquals("A1", r.selectedOrder.value?.id)
        assertEquals(listOf("A1"), enLaCopia())
    }

    @Test fun `dinero - la cuenta que se pago en otra caja sale de la copia aunque la respuesta llegue tras el relevo`() = runTest {
        lista = { http(it, 200, pagina(fila("X"))) }
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null) // X pendiente: la copia la ofrece sin red
        assertEquals(listOf("X"), enLaCopia())
        val entro = CompletableDeferred<Unit>()
        val soltar = CountDownLatch(1)
        // Otra caja la liquidó en línea: la consulta de la gerente ya la trae pagada.
        lista = { entro.complete(Unit); soltar.await(5, TimeUnit.SECONDS); http(it, 200, pagina(fila("X", "COMPLETED", "PAID"))) }
        val consulta = launch { r.loadOrders(page = 1, search = null, status = null) }
        entro.await()
        entra() // la mesera entra justo antes de que se procese «Pagado»
        soltar.countDown()
        consulta.join()

        assertEquals("la pantalla de la mesera no pinta las filas de la gerente", emptyList<String>(), ids(r))
        assertEquals("la copia ya no ofrece X: no se cobra dos veces", emptyList<String>(), enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    @Test fun `el detalle de la sesion anterior no se pinta pero pone la copia al dia`() = runTest {
        lista = { http(it, 200, pagina(fila("X"))) }
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null)
        val entro = CompletableDeferred<Unit>()
        val soltar = CountDownLatch(1)
        detalle = {
            entro.complete(Unit); soltar.await(5, TimeUnit.SECONDS)
            http(it, 200, """{"order":{"id":"X","status":"COMPLETED","paymentStatus":"PAID"}}""")
        }
        val abierto = launch { r.loadOrderDetail("X") }
        entro.await()
        entra()
        soltar.countDown()
        abierto.join()

        assertNull("el detalle de la gerente no se pinta para la mesera", r.selectedOrder.value)
        assertEquals("la copia sabe que X ya no está abierta", emptyList<String>(), enLaCopia())
    }

    private suspend fun kotlinx.coroutines.test.TestScope.falloConElDiscoRetenido(relevos: Int) {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null) // la gerente en «Todos»: A1 en la copia
        lista = { throw UnknownHostException("sin red") }
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        val vieja = launch { r.loadOrders(page = 1, search = null, status = null) } // falla sin red y espera el disco
        entro.await()
        repeat(relevos) { entra() }
        r.alCambiarLaSesion(gen)
        r.loadOrders(page = 1, search = null, status = "COMPLETED") // quien entró filtra sin red
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, r.avisoDeLaLista.value)

        soltar.complete(Unit)
        vieja.join()

        assertEquals("la copia de la consulta vieja no se pinta encima", emptyList<String>(), ids(r))
        assertEquals("el aviso de quien entró se queda", TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, r.avisoDeLaLista.value)
    }

    @Test fun `el fallo de la sesion anterior que espera el disco no pinta sobre quien entro`() = runTest { falloConElDiscoRetenido(1) }

    @Test fun `el fallo que espera el disco tampoco pinta con A, B y otra vez A`() = runTest { falloConElDiscoRetenido(2) }

    @Test fun `la caida que espera el disco no pinta la copia sobre quien entro`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null)
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        val caida = launch { r.alPerderLaRed() }
        entro.await()
        entra() // la mesera entra mientras se lee el disco
        soltar.complete(Unit)
        caida.join()

        assertEquals(emptyList<String>(), ids(r))
        assertNull(r.avisoDeLaLista.value)
    }

    @Test fun `el respaldo del detalle que espera el disco no se pinta tras el relevo`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null)
        val propio = r.lectorPropio() // la cuenta del atajo encima de Cobrar
        propio.loadOrderDetail("A1")
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        val caida = launch { propio.alPerderLaRed("v1") }
        entro.await()
        entra()
        soltar.complete(Unit)
        caida.join()

        assertNull("el respaldo de la copia no se pinta para quien entró", propio.detalleDeLaCopia.value)
        assertNull(propio.errorMessage.value)
    }

    @Test fun `sin PIN, la lectura del disco que termina tras otro filtro deja el repositorio como en develop`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null) // A1 en la copia
        lista = { throw UnknownHostException("sin red") }
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        val todos = launch { r.loadOrders(page = 1, search = null, status = null) } // falla sin red y queda leyendo el disco
        entro.await()
        r.loadOrders(page = 1, search = null, status = "COMPLETED") // otro modelo toca «Completados» sin red
        assertEquals(TextosDeCuentaSinRed.BUSQUEDA_SIN_RED, r.avisoDeLaLista.value)

        soltar.complete(Unit)
        todos.join()

        // develop: al terminar la lectura el repositorio enseña la copia de la sucursal con su hora (la pantalla aplica su regla aparte).
        assertEquals(listOf("A1"), ids(r))
        assertEquals(TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone)), r.avisoDeLaLista.value)
    }

    @Test fun `al cambiar la generacion la lista y el detalle de la sesion anterior se vacian`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null)
        r.loadOrderDetail("A1")
        assertEquals(listOf("A1"), ids(r))
        assertEquals("A1", r.selectedOrder.value?.id)

        entra()
        r.alCambiarLaSesion(gen)

        assertEquals(emptyList<String>(), ids(r))
        assertNull(r.selectedOrder.value)
        assertNull(r.errorMessage.value)
        assertEquals(1, r.currentPage.value)
        assertFalse(r.hasMore.value)
        assertNull(r.lecturaDelServidorEn.value)
        assertNull(r.avisoDeLaLista.value)
    }

    @Test fun `la primera lectura de la sesion nueva no deja a la vista la lista de la anterior aunque falle`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null)
        assertEquals(listOf("A1"), ids(r))

        entra()
        lista = { http(it, 500, "{}") } // antes, un 5xx conservaba las filas de la gerente para la mesera
        r.loadOrders(page = 1, search = null, status = null)

        assertEquals(emptyList<String>(), ids(r))
    }

    @Test fun `sin red justo despues del relevo la copia de la sucursal se ve sin esperar otra lectura`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null) // la gerente: A1 pendiente queda en la copia de la sucursal
        entra()
        r.alCambiarLaSesion(gen) // entra la mesera
        assertEquals(emptyList<String>(), ids(r))

        r.alPerderLaRed() // se cae internet antes de que «Pedidos» vuelva a leer

        assertEquals("la copia (sólo pendientes) se ve de inmediato", listOf("A1"), ids(r))
        assertTrue(r.listaEsperaLaRed)
    }

    @Test fun `el filtro de quien salio no retrasa la copia de quien entra`() = runTest {
        val r = repo()
        r.loadOrders(page = 1, search = null, status = null) // la gerente en «Todos»: A1 pendiente queda en la copia
        val soltar = CountDownLatch(1)
        lista = { soltar.await(5, TimeUnit.SECONDS); http(it, 200, pagina(fila("A1"))) }
        val completados = launch { r.loadOrders(page = 1, search = null, status = "COMPLETED") } // toca «Completados» y cierra
        runCurrent()
        entra()
        r.alCambiarLaSesion(gen) // la mesera abre «Pedidos»
        val todos = launch { r.loadOrders(page = 1, search = null, status = null) } // en «Todos», sin respuesta todavía
        runCurrent()

        r.alPerderLaRed() // se cae internet

        assertEquals("la copia se ve sin esperar a que falle su consulta", listOf("A1"), ids(r))
        soltar.countDown()
        completados.join(); todos.join()
    }
}

/** El ViewModel de «Pedidos» ante el relevo: búsqueda, página y selección vacías; también si se abre uno nuevo después. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersViewModelRelevoDeSesionTest {
    @get:Rule val main = MainDispatcherRule()

    private var gen = 1L
    private val flujo = MutableStateFlow(gen)
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
        every { it.generacionDeSesion } returns flujo
    }
    private fun entra() { gen++; flujo.value = gen }

    /** La gerente ve A1 y A2 (dos páginas); la mesera, sólo B1. */
    private val repository = spyk(OrdersRepository(storage, OkHttpClient())).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } answers {
            val page = firstArg<Int>()
            Result.success(
                if (gen == 1L) OrderPage(listOf(OrderSummary("A$page")), total = 2, page = page, pageCount = 2)
                else OrderPage(listOf(OrderSummary("B1")), total = 1, page = 1, pageCount = 1),
            )
        }
        coEvery { r.fetchOrderDetail(any()) } answers { OrderDetail(firstArg()) }
    }
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true)).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private fun ids() = repository.orders.value.map { it.id }

    @Test fun `con Pedidos abierto al entrar otra persona se vacian busqueda, pagina y seleccion`() = runTest {
        val vm = vm()
        vm.autoRefresh()
        vm.loadMore()
        assertEquals(listOf("A1", "A2"), ids())
        assertEquals(2, repository.currentPage.value)
        vm.updateSearch("mesa 4")
        vm.selectOrder("A1")
        assertEquals("A1", vm.selectedOrder.value?.id)

        entra()

        assertEquals("", vm.searchText.value)
        assertNull(vm.selectedOrderId.value)
        assertNull(vm.selectedOrder.value)
        assertEquals("la lista queda vacía: el PIN no pide nada", emptyList<String>(), ids())
        assertEquals(1, repository.currentPage.value)

        vm.autoRefresh() // lo que hace la pantalla al abrir «Pedidos»
        assertEquals("al abrir se pide con la sesión nueva", listOf("B1"), ids())
    }

    @Test fun `la respuesta retenida de la sesion anterior no se pinta y al abrir se pide con la nueva`() = runTest {
        val retenida = CompletableDeferred<Unit>()
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } coAnswers {
            if (gen == 1L) {
                retenida.await() // la respuesta de la gerente tarda
                Result.success(OrderPage(listOf(OrderSummary("A1")), total = 1, page = 1, pageCount = 1))
            } else {
                Result.success(OrderPage(listOf(OrderSummary("B1")), total = 1, page = 1, pageCount = 1))
            }
        }
        val vm = vm()
        vm.autoRefresh() // en vuelo con la sesión de la gerente

        entra() // la mesera
        retenida.complete(Unit)
        runCurrent()
        assertEquals("la respuesta de la gerente no se pinta", emptyList<String>(), ids())

        vm.autoRefresh() // la mesera abre «Pedidos»
        runCurrent()
        assertEquals("la lista es la que se pidió con la sesión de la mesera", listOf("B1"), ids())
    }

    @Test fun `tras el PIN la lista queda vacia y al abrir se pide aunque el reloj estuviera fresco`() = runTest {
        var pedidas = 0
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } answers {
            pedidas++
            Result.success(OrderPage(listOf(OrderSummary(if (gen == 1L) "A1" else "B1")), total = 1, page = 1, pageCount = 1))
        }
        val vm = vm()
        vm.autoRefresh() // el reloj de la compuerta queda fresco
        assertEquals(listOf("A1"), ids())
        val antes = pedidas

        entra()
        runCurrent()
        assertEquals("el PIN no pide nada", antes, pedidas)
        assertEquals(emptyList<String>(), ids())
        assertNull(repository.avisoDeLaLista.value)

        vm.autoRefresh()
        runCurrent()
        assertEquals("al abrir sí sale, con la sesión nueva", antes + 1, pedidas)
        assertEquals(listOf("B1"), ids())
    }

    @Test fun `tras el PIN al abrir se pide aunque la compuerta estuviera en espera tras un fallo`() = runTest {
        var pedidas = 0
        coEvery { repository.fetchOrders(any(), any(), any(), any()) } answers {
            pedidas++
            if (gen == 1L) Result.failure(Exception("Orders HTTP 500"))
            else Result.success(OrderPage(listOf(OrderSummary("B1")), total = 1, page = 1, pageCount = 1))
        }
        val vm = vm()
        vm.autoRefresh() // falla: la compuerta entra en su espera
        val antes = pedidas

        entra()
        runCurrent()
        assertEquals("el PIN no pide nada", antes, pedidas)
        assertEquals(emptyList<String>(), ids())
        assertNull(repository.avisoDeLaLista.value)

        vm.autoRefresh()
        runCurrent()
        assertEquals("al abrir sí sale", antes + 1, pedidas)
        assertEquals(listOf("B1"), ids())
    }

    @Test fun `Pedidos abierto con un ViewModel nuevo despues del cambio no ensena lo de la sesion anterior`() = runTest {
        repository.loadOrders(page = 1, search = null, status = null)
        repository.loadOrderDetail("A1")
        assertEquals(listOf("A1"), ids())

        entra() // nadie tenía «Pedidos» abierto

        val vm = vm()
        assertEquals(emptyList<String>(), ids())
        assertNull(vm.selectedOrder.value)
        assertEquals(1, repository.currentPage.value)
        assertEquals("", vm.searchText.value)
        assertNull(vm.selectedOrderId.value)
    }
}
