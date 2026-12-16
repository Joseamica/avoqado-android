package com.avoqado.pos.orders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.LecturaFallida
import com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.domain.refresh.RelojDeRecarga
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.presentation.OrdersViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:6745134d:D2: al volver el WiFi, Cuentas leía la lista ANTES de que subiera lo vendido sin internet y no la volvía a leer: la venta no
 * salía hasta jalar la lista (medido en la CPAD: lista 09:34:28, venta arriba 09:34:30). El repositorio de aquí contesta lo que el servidor
 * tenía cuando SALIÓ la consulta, así que se comprueba lo que se ve, no cuántas veces se pidió.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CuentasTrasSubirLoGuardadoTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val avisos = AvisosDeVentasSubidas()
    private val enElServidor = mutableListOf("AYER-1")
    private val aLaVista = MutableStateFlow<List<OrderSummary>>(emptyList())
    private val pagina = MutableStateFlow(1)
    private val cargandoMas = MutableStateFlow(false)
    private val red = MutableStateFlow(true)
    private var falla: (() -> Throwable)? = null
    private var retener: CompletableDeferred<Unit>? = null
    private val pedidas = mutableListOf<String?>()
    private val enFondo = mutableListOf<Boolean>()
    private val hayMas = MutableStateFlow(false)
    private var vigente = 0

    private val folios get() = aLaVista.value.map { it.orderNumber }

    private fun armar(): OrdersViewModel {
        val repository = mockk<OrdersRepository>(relaxed = true) {
            every { orders } returns aLaVista
            every { avisoDeLaLista } returns MutableStateFlow(null)
            every { copiaVistaA } returns MutableStateFlow(null)
            every { lecturaDelServidorEn } returns MutableStateFlow(null)
            every { listaSinRed } returns MutableStateFlow(false)
            every { currentPage } returns pagina
            every { isLoadingMore } returns cargandoMas
            every { hasMore } returns hayMas
            coEvery { loadOrders(any(), any(), any(), eq(true), any()) } coAnswers {
                val consulta = vigente
                cargandoMas.value = true
                if (consulta == vigente) aLaVista.value += OrderSummary(id = "PAGINA-2", orderNumber = "PAGINA-2")
                pagina.value = firstArg()
                cargandoMas.value = false
                Result.success(Unit)
            }
            coEvery { loadOrders(any(), any(), any(), eq(false), any()) } coAnswers {
                val consulta = ++vigente
                pedidas += thirdArg<String?>()
                enFondo += arg<Boolean>(4)
                val alSalir = enElServidor.toList()
                val error = falla?.invoke()
                retener?.await()
                if (consulta != vigente) return@coAnswers if (error != null) Result.failure(error) else Result.success(Unit) // descartada
                if (error != null) return@coAnswers Result.failure(error)
                aLaVista.value = alSalir.map { OrderSummary(id = it, orderNumber = it) }
                pagina.value = 1
                Result.success(Unit)
            }
        }
        return OrdersViewModel(
            repository = repository,
            refreshGateFactory = mockk { every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 }) },
            comandaDispatcher = mockk(relaxed = true),
            secureStorage = mockk(relaxed = true) { every { venueId } returns "venue" },
            productsRepository = mockk(relaxed = true),
            red = mockk<ConnectivityMonitor>(relaxed = true) { every { isConnected } returns this@CuentasTrasSubirLoGuardadoTest.red },
            avisosDeVentas = avisos,
            reloj = object : RelojDeRecarga() { override fun ahora() = scheduler.currentTime },
        )
    }

    private fun TestScope.mirar(vm: OrdersViewModel) =
        backgroundScope.launch(UnconfinedTestDispatcher(scheduler)) { vm.recargarSolaMientrasSeVe() }

    private fun sube(folio: String) { enElServidor.add(0, folio); avisos.subio("venue") }
    private fun pasan(ms: Long) { scheduler.advanceTimeBy(ms); scheduler.runCurrent() }
    private fun http(codigo: Int): () -> Throwable =
        { LecturaFallida(FalloDeLectura.SERVIDOR, clases = listOf(ClaseDeFallo.deRespuesta(codigo, """{"error":"No"}"""))) }

    @Test
    fun `lo vendido sin red sale solo cuando el servidor lo confirma`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        pasan(60_000)
        assertEquals("sin nada que subir no se pide de más", 1, pedidas.size)

        sube("HOY-1")
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `sale aunque la lista se estuviera leyendo cuando subio`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        retener = CompletableDeferred()
        vm.invalidateAndRefresh() // la de «volvió la red»: salió antes que la venta
        sube("HOY-1")
        retener!!.complete(Unit)
        retener = null
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `varias que suben seguidas piden una sola lectura`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        repeat(5) { sube("HOY-$it"); pasan(100) }
        pasan(30_000)

        assertEquals(6, folios.size)
        assertEquals(2, pedidas.size)
    }

    @Test
    fun `lo que se vendio y subio con Cuentas cerrada sale al volver`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm).cancel()
        sube("HOY-1")
        pasan(5_000)
        assertEquals(listOf("AYER-1"), folios)

        mirar(vm)
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `si la lectura falla se insiste sola, y un no del servidor no se repite`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        falla = http(503)
        sube("HOY-1")
        pasan(1_100)
        assertEquals(listOf("AYER-1"), folios)
        falla = null
        pasan(5_100)
        assertEquals(listOf("HOY-1", "AYER-1"), folios)

        falla = http(401)
        sube("HOY-2")
        pasan(1_100)
        val hasta = pedidas.size
        pasan(120_000)
        assertEquals(hasta, pedidas.size)
    }

    @Test
    fun `a quien ya cargo mas paginas no se le quitan las filas`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        pagina.value = 2
        sube("HOY-1")
        pasan(60_000)
        assertEquals(1, pedidas.size)

        vm.manualRefresh() // jala la lista
        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `elegir Abiertas durante la lectura sola si se pide`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        retener = CompletableDeferred()
        sube("HOY-1")
        pasan(1_100)
        vm.setStatusFilter("OPEN")

        assertEquals(listOf(null, null, "OPEN"), pedidas)
        retener!!.complete(Unit)
    }

    @Test
    fun `una lectura que pidio la persona y el servidor contesto mal no se repite sola`() = runTest(scheduler) {
        val vm = armar()
        falla = http(503)
        vm.autoRefresh()
        mirar(vm)
        pasan(120_000)

        assertEquals(1, pedidas.size)
    }

    // Codex r2

    @Test
    fun `A · sale aunque la primera lectura de la pantalla haya fallado`() = runTest(scheduler) {
        val vm = armar()
        falla = http(503)
        vm.autoRefresh()
        mirar(vm)
        falla = null
        sube("HOY-1")
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `B · una respuesta que ya no manda no da la venta por vista`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        val lenta = CompletableDeferred<Unit>()
        retener = lenta
        sube("HOY-1")
        pasan(1_100) // la recarga sola va en camino
        retener = null
        falla = http(503)
        vm.manualRefresh() // la persona jala: manda ésta, y falla
        falla = null
        lenta.complete(Unit) // la primera contesta bien, pero se descarta
        pasan(31_000)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
        assertEquals("la descartada no cuenta: hace falta otra", listOf(false, true, false, true), enFondo)
    }

    @Test
    fun `C · Cargar mas espera a la recarga sola y no pierde filas`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        hayMas.value = true
        val lenta = CompletableDeferred<Unit>()
        retener = lenta
        sube("HOY-1")
        pasan(1_100)
        vm.loadMore()
        vm.loadMore() // la pantalla lo pide en cada vuelta del último renglón
        lenta.complete(Unit)

        assertEquals(listOf("HOY-1", "AYER-1", "PAGINA-2"), folios)
    }

    @Test
    fun `E · la recarga sola va de fondo, sin pedir el PIN de gerente, y la de la persona no`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        sube("HOY-1")
        pasan(1_100)

        assertEquals(listOf(false, true), enFondo)
    }

    @Test
    fun `F · un fiado se ve en Cuentas y no es venta nueva para Ventas`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        enElServidor.add(0, "FIADO-1")
        avisos.subioCuenta("venue")
        pasan(1_100)

        assertEquals(listOf("FIADO-1", "AYER-1"), folios)
        assertEquals(0L, avisos.de("venue"))
    }

    // Codex r3

    @Test
    fun `sale aunque subiera entre la primera lectura y que la pantalla empezara a mirar`() = runTest(scheduler) {
        val vm = armar()
        val lenta = CompletableDeferred<Unit>()
        retener = lenta
        vm.autoRefresh() // salió antes que la venta
        retener = null
        sube("HOY-1")
        mirar(vm)
        lenta.complete(Unit)
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }

    @Test
    fun `minimizar y restaurar a media recarga no la repite ni tira el Cargar mas que espera`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        val ventana = mirar(vm)
        hayMas.value = true
        val lenta = CompletableDeferred<Unit>()
        retener = lenta
        sube("HOY-1")
        pasan(1_100)
        vm.loadMore()
        ventana.cancel()
        mirar(vm)
        pasan(40_000)
        assertEquals("una sola recarga en camino", 2, pedidas.size)
        lenta.complete(Unit)

        assertEquals(listOf("HOY-1", "AYER-1", "PAGINA-2"), folios)
    }

    @Test
    fun `la recarga sola no le gana a la lectura que pidio la persona`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        mirar(vm)
        val conPin = CompletableDeferred<Unit>()
        retener = conPin
        vm.manualRefresh() // espera el PIN del gerente
        retener = null
        sube("HOY-1")
        pasan(60_000)
        assertEquals(listOf(false, false), enFondo)
        conPin.complete(Unit)
        pasan(1_100)

        assertEquals(listOf("HOY-1", "AYER-1"), folios)
    }
}
