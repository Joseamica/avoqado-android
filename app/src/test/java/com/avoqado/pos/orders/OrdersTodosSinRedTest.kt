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
import com.avoqado.pos.orders.data.esCobrableSinRed
import com.avoqado.pos.orders.data.horaDeLaCopia
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.ListaDePedidos
import com.avoqado.pos.orders.presentation.OPEN_ORDERS_STATUS_FILTER
import com.avoqado.pos.orders.presentation.OrdersViewModel
import com.avoqado.pos.orders.presentation.copiaParaCobrar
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * D9 (hz:e255fb63:D9): en «Pedidos», sin red, al volver a «Todos» o «Abiertas», o al borrar el texto, se ven las cuentas guardadas al
 * instante, también si antes la consulta de otro filtro o de una búsqueda salió y falló (la compuerta está en su espera y no pide nada).
 * Lo dispara sólo un toque de la persona; no se le pide nada al servidor. Modelo, repositorio, copia y compuerta reales.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OrdersTodosSinRedTest {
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

    private var gen = 1L
    private val flujo = MutableStateFlow(gen)
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
        every { it.generacionDeSesion } returns flujo
    }
    private fun entra() { gen++; flujo.value = gen }

    private fun cuenta(id: String) = Json { ignoreUnknownKeys = true }.decodeFromString<OrderSummary>(
        """{"id":"$id","status":"PENDING","paymentStatus":"PENDING","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
            """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}""",
    )
    private val sinRed: Result<OrderPage> get() = Result.failure(UnknownHostException("sin red"))

    /** Lo que contesta el servidor; por default nadie contesta. Cuenta las peticiones de lista. */
    private var pedidas = 0
    private var contesta: suspend (page: Int, search: String?, status: String?) -> Result<OrderPage> = { _, _, _ -> sinRed }
    private val repository = spyk(OrdersRepository(storage, OkHttpClient(), copia)).also { r ->
        coEvery { r.fetchOrders(any(), any(), any(), any()) } coAnswers { pedidas++; contesta(firstArg(), thirdArg(), arg(3)) }
        coEvery { r.fetchOrderDetail(any()) } throws UnknownHostException("sin red")
    }

    private val conectado = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    private var reloj: Duration = Duration.ZERO
    private val vms = mutableListOf<OrdersViewModel>()
    private fun vm(): OrdersViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { reloj })
        return OrdersViewModel(repository, factory, mockk(relaxed = true), storage, mockk(relaxed = true), red).also { vms += it }
    }

    @After fun cerrar() { vms.forEach { it.viewModelScope.cancel() } }

    private suspend fun conPendienteEnLaCopia() = copia.alLeer("v1", listOf(cuenta("A1")), Lectura.LISTA_COMPLETA)
    private fun OrdersViewModel.pintadas() = lista.value.filas.map { it.id }
    private val tapada = ListaDePedidos(emptyList(), TextosDeCuentaSinRed.BUSQUEDA_SIN_RED)
    private val avisoDeLasGuardadas get() = TextosDeCuentaSinRed.copiaDeLas(horaDeLaCopia(1_000_000_000L, storage.venueTimezone))

    /** Guardadas en «Todos» sin red → «Completados» sale y falla: lista vacía con su aviso y la compuerta en su espera. */
    private suspend fun TestScope.completadosFallo(): OrdersViewModel {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.autoRefresh() // sin red: las guardadas en «Todos»
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())
        reloj += 5.minutes // la consulta de «Completados» sí sale…
        pedidos.setStatusFilter("COMPLETED") // …y falla
        runCurrent()
        assertEquals(tapada, pedidos.lista.value)
        return pedidos
    }

    // a
    @Test fun `Completados salio y fallo, de regreso a Todos se ven las guardadas sin pedir nada`() = runTest {
        val pedidos = completadosFallo()
        val antes = pedidas

        pedidos.setStatusFilter(null) // «Todos», con la compuerta en su espera tras el fallo
        runCurrent()

        assertEquals(listOf("A1"), pedidos.pintadas())
        assertEquals(avisoDeLasGuardadas, pedidos.lista.value.aviso)
        assertEquals("no se le pide nada al servidor", antes, pedidas)
    }

    // b
    @Test fun `Completados salio y fallo, en Abiertas se ven las guardadas`() = runTest {
        val pedidos = completadosFallo()
        val antes = pedidas

        pedidos.setStatusFilter(OPEN_ORDERS_STATUS_FILTER)
        runCurrent()

        assertEquals(listOf("A1"), pedidos.pintadas())
        assertEquals(avisoDeLasGuardadas, pedidos.lista.value.aviso)
        assertEquals(antes, pedidas)
    }

    // c
    @Test fun `una busqueda sin red sale y falla, al borrar el texto se ven las guardadas`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        reloj += 5.minutes
        pedidos.updateSearch("mesa")
        advanceTimeBy(401); runCurrent() // la búsqueda sale y falla
        assertEquals(tapada, pedidos.lista.value)

        pedidos.updateSearch("")
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())
        assertEquals(avisoDeLasGuardadas, pedidos.lista.value.aviso)
        advanceTimeBy(401); runCurrent() // la consulta del texto vacío se salta en su espera
        assertEquals(listOf("A1"), pedidos.pintadas())
    }

    // d
    @Test fun `si contesta el servidor mientras se lee el disco, queda lo del servidor`() = runTest {
        val pedidos = completadosFallo()
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        pedidos.setStatusFilter(null) // empieza a leer el disco
        runCurrent()
        assertTrue(entro.isCompleted)
        contesta = { _, _, _ -> Result.success(OrderPage(listOf(cuenta("S1")), total = 1, page = 1, pageCount = 1)) }
        pedidos.manualRefresh() // volvió la red y alguien jala para recargar

        soltar.complete(Unit)
        runCurrent()

        assertEquals("manda la respuesta del servidor", listOf("S1"), pedidos.pintadas())
        assertNull("sin aviso de copia", pedidos.lista.value.aviso)
    }

    // e
    @Test fun `si mientras se lee el disco vuelve a Completados, no se pintan`() = runTest {
        val pedidos = completadosFallo()
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        pedidos.setStatusFilter(null)
        runCurrent()
        assertTrue(entro.isCompleted)
        pedidos.setStatusFilter("COMPLETED")

        soltar.complete(Unit)
        runCurrent()

        assertEquals(tapada, pedidos.lista.value)
    }

    // f
    @Test fun `con red, tocar Todos o borrar el texto no lee lo guardado`() = runTest {
        contesta = { _, _, _ -> Result.success(OrderPage(listOf(cuenta("S1")), total = 1, page = 1, pageCount = 1)) }
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()

        pedidos.setStatusFilter("COMPLETED"); runCurrent()
        pedidos.setStatusFilter(null); runCurrent()
        pedidos.updateSearch("mesa"); advanceTimeBy(401); runCurrent()
        pedidos.updateSearch(""); advanceTimeBy(401); runCurrent()

        coVerify(exactly = 0) { repository.ensenarLoGuardadoSinRed() }
        assertEquals(listOf("S1"), pedidos.pintadas())
        assertNull(pedidos.lista.value.aviso)
    }

    // g
    @Test fun `el relevo por PIN vacia la busqueda sin enseñar lo guardado ni pedir nada`() = runTest {
        conPendienteEnLaCopia()
        val pedidos = vm()
        pedidos.autoRefresh()
        runCurrent()
        reloj += 5.minutes
        pedidos.updateSearch("mesa")
        advanceTimeBy(401); runCurrent() // sin red: la búsqueda sale y falla
        val antes = pedidas

        entra() // la mesera entra por PIN: el relevo vacía la búsqueda por el campo, no por updateSearch
        runCurrent()
        advanceTimeBy(1_000); runCurrent()

        coVerify(exactly = 0) { repository.ensenarLoGuardadoSinRed() }
        assertEquals(antes, pedidas)
    }

    // h
    @Test fun `tras volver a Todos la guardada se abre y se cobra en efectivo sin red`() = runTest {
        val pedidos = completadosFallo()
        pedidos.setStatusFilter(null)
        runCurrent()
        assertEquals(listOf("A1"), pedidos.pintadas())

        pedidos.selectOrder("A1") // sin red: se abre con la copia
        runCurrent()

        val paraCobrar = copiaParaCobrar(pedidos.detalleDeLaCopia.value, pedidos.detalleSinRed.value)
        assertNotNull("la copia cobra mientras el pedido está sin red", paraCobrar)
        assertTrue("cobrable en efectivo sin red", esCobrableSinRed(paraCobrar!!.cuenta))
    }

    // i
    @Test fun `si entra otra persona mientras se lee el disco, lo leido no se pinta`() = runTest {
        val pedidos = completadosFallo()
        val entro = CompletableDeferred<Unit>()
        val soltar = CompletableDeferred<Unit>()
        retenerLectura = entro to soltar
        pedidos.setStatusFilter(null)
        runCurrent()
        assertTrue(entro.isCompleted)
        entra()
        runCurrent()

        soltar.complete(Unit)
        runCurrent()

        assertEquals(emptyList<String>(), pedidos.pintadas())
        assertNull(pedidos.lista.value.aviso)
    }
}
