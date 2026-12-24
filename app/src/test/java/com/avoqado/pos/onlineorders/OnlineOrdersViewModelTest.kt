package com.avoqado.pos.onlineorders

import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.domain.TarjetaPorAbrir
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.presentation.textoDeAbrir
import com.avoqado.pos.onlineorders.presentation.conCobrandoEnOtraCaja
import com.avoqado.pos.onlineorders.presentation.sePuedeAbrir
import com.avoqado.pos.onlineorders.presentation.sinLosYaAtendidos
import com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.debeAbrirBandeja
import com.avoqado.pos.onlineorders.presentation.entradaDePedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.formatoPesos
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import com.avoqado.pos.onlineorders.presentation.sePuedeAceptar
import com.avoqado.pos.onlineorders.presentation.textoDeDinero
import com.avoqado.pos.onlineorders.presentation.pedidoDelDialogo
import com.avoqado.pos.onlineorders.presentation.TipoDeDialogo
import org.junit.Test

/** Task A3: la pantalla «Pedidos en línea». Repositorio falso (mockk) y reloj virtual: nada de red ni de tiempo real. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnlineOrdersViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val repo = mockk<OnlineOrdersRepository>()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun pedido(
        id: String,
        estado: OnlineOrderStatus,
        total: Long = 20000,
        restante: Long = 20000,
        pago: String = "PENDING",
        needsPrint: Boolean = false,
        modo: String = "PAY_AT_PICKUP",
        tarjeta: String? = null,
    ) = OnlineOrder(
        orderId = id, onlineOrderId = "o-$id", orderNumber = id, status = estado,
        paymentMode = modo, paymentStatus = pago, customerName = "Ana", customerPhone = "5512345678", note = null,
        createdAt = Instant.parse("2026-10-22T10:00:00Z"), acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = total, remainingCents = restante, needsPrint = needsPrint, items = emptyList(), cardStatus = tarjeta,
    )

    private fun bandeja(
        vararg pedidos: OnlineOrder,
        truncated: Boolean = false,
        nextCursor: String? = null,
        storeOff: Boolean = false,
    ) = Inbox(
        serverTime = Instant.parse("2026-10-22T10:00:00Z"),
        pending = pedidos.count { it.status == OnlineOrderStatus.PENDING_ACCEPTANCE },
        active = pedidos.count { it.status == OnlineOrderStatus.ACCEPTED || it.status == OnlineOrderStatus.READY },
        done = 0, orders = pedidos.toList(), storeOff = storeOff, truncated = truncated, nextCursor = nextCursor,
    )

    private class Permisos(var actualizar: Boolean = true, var cancelar: Boolean = true)

    private fun armar(
        permisos: Permisos = Permisos(),
        ventana: MutableStateFlow<Boolean> = MutableStateFlow(true),
        tienePlan: Boolean = true,
        hayAbiertos: Boolean = false,
    ) = OnlineOrdersViewModel(
        repositorio = repo,
        permisoActualizar = { permisos.actualizar },
        permisoCancelar = { permisos.cancelar },
        tienePlan = { tienePlan },
        hayPedidosAbiertos = { hayAbiertos },
        ventanaALaVista = ventana,
        sondearVigilante = { sondeosYa++ },
        imprimirSiToca = { impresiones += it.orderId; impresas += it; resultadoImpresion },
        reimprimirPedido = { reimpresiones += it.orderId; resultadoReimpresion },
    )

    private val impresiones = mutableListOf<String>()
    private val impresas = mutableListOf<OnlineOrder>()
    private val reimpresiones = mutableListOf<String>()
    private var resultadoReimpresion: ResultadoImpresion = ResultadoImpresion.Impresa
    private var resultadoImpresion: ResultadoImpresion = ResultadoImpresion.Impresa

    private var sondeosYa = 0

    @Test
    fun `groups orders into the four sections`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(
            bandeja(
                pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE),
                pedido("a1", OnlineOrderStatus.ACCEPTED),
                pedido("a2", OnlineOrderStatus.ACCEPTED),
                pedido("r1", OnlineOrderStatus.READY),
                pedido("c1", OnlineOrderStatus.COMPLETED),
                pedido("x1", OnlineOrderStatus.REJECTED),
                pedido("e1", OnlineOrderStatus.EXPIRED),
                pedido("k1", OnlineOrderStatus.CANCELLED_BY_CUSTOMER),
            ),
        )
        val vm = armar()
        vm.refrescar()
        val s = vm.secciones.value
        assertEquals(listOf("p1"), s.porAceptar.map { it.orderId })
        assertEquals(listOf("a1", "a2"), s.enPreparacion.map { it.orderId })
        assertEquals(listOf("r1"), s.listos.map { it.orderId })
        assertEquals(listOf("c1", "x1", "e1", "k1"), s.hoy.map { it.orderId })
    }

    @Test
    fun `accept sends minutes and rereads`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE))),
            Result.success(bandeja(pedido("p1", OnlineOrderStatus.ACCEPTED))),
        )
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        vm.aceptar("p1", 15)
        runCurrent()
        coVerify(exactly = 1) { repo.accept("p1", 15) }
        coVerify(exactly = 2) { repo.inbox("all", any(), any()) }
        // Relee, no actualiza a ciegas: el pedido está donde lo dijo el servidor.
        assertTrue(vm.secciones.value.porAceptar.isEmpty())
        assertEquals(listOf("p1"), vm.secciones.value.enPreparacion.map { it.orderId })
        assertNull(vm.aviso.value)
    }

    @Test
    fun `Hecho from a second device accept is success and shows no error`() = runTest(dispatcher) {
        // Sólo prueba que el VM trata Hecho como éxito sin aviso. El mapeo 409 ORDER_STATE_CHANGED -> Hecho (OP-D6) lo prueba el
        // repositorio: OnlineOrdersRepositoryTest «409 ... wanted status is Hecho» (A1).
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("p1", OnlineOrderStatus.ACCEPTED)))
        coEvery { repo.accept("p1", 10) } returns AccionResultado.Hecho
        val vm = armar()
        vm.aceptar("p1", 10)
        runCurrent()
        assertNull("sin error ni aviso", vm.aviso.value)
        assertEquals(listOf("p1"), vm.secciones.value.enPreparacion.map { it.orderId })
    }

    @Test
    fun `late accept on expired shows ya no disponible`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("p1", OnlineOrderStatus.EXPIRED)))
        coEvery { repo.accept("p1", 15) } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED)
        val vm = armar()
        vm.aceptar("p1", 15)
        runCurrent()
        assertEquals(TextosPedidosEnLinea.YA_NO_DISPONIBLE, vm.aviso.value)
        // Y relee: el pedido ya aparece en «Hoy», no en «Por aceptar».
        coVerify(atLeast = 1) { repo.inbox("all", any(), any()) }
        assertEquals(listOf("p1"), vm.secciones.value.hoy.map { it.orderId })
    }

    @Test
    fun `offline action shows neutral retry text and does not queue`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repo.accept("p1", 15) } returns AccionResultado.SinConexion
        val vm = armar()
        vm.aceptar("p1", 15)
        runCurrent()
        assertEquals(TextosPedidosEnLinea.REINTENTA, vm.aviso.value)
        assertTrue("el banner neutro de sin conexión", vm.sinConexion.value)
        // Ni se reintenta solo ni se encola: una sola llamada, aunque pase el tiempo.
        advanceTimeBy(60_000); runCurrent()
        coVerify(exactly = 1) { repo.accept("p1", 15) }
    }

    @Test
    fun `tray header only while screen visible`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        val vm = armar()
        runCurrent()
        coVerify(exactly = 0) { repo.inbox(any(), any(), any()) } // no arranca solo: sólo mientras se ve
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        coVerify(exactly = 1) { repo.inbox("all", true, null) }
        advanceTimeBy(10_000); runCurrent()
        coVerify(exactly = 2) { repo.inbox("all", true, null) } // late cada 10 s con la cabecera
        job.cancel()
        runCurrent()
        advanceTimeBy(60_000); runCurrent()
        coVerify(exactly = 2) { repo.inbox(any(), any(), any()) } // cerrada la pantalla, ni una más
    }

    @Test
    fun `no tray header while the desktop window is minimized`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        val ventana = MutableStateFlow(true)
        val vm = armar(ventana = ventana)
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        coVerify(exactly = 1) { repo.inbox("all", true, null) }
        ventana.value = false // WINDOWS: la ventana se minimiza; el ciclo de vida de Compose sigue en RESUMED
        advanceTimeBy(10_000); runCurrent()
        coVerify(exactly = 1) { repo.inbox("all", false, null) }
        coVerify(exactly = 1) { repo.inbox("all", true, null) } // la cabecera no volvió a mandarse
        ventana.value = true
        advanceTimeBy(10_000); runCurrent()
        coVerify(exactly = 2) { repo.inbox("all", true, null) }
        job.cancel()
    }

    @Test
    fun `buttons hidden without orders update`() = runTest(dispatcher) {
        val permisos = Permisos(actualizar = false)
        val vm = armar(permisos)
        assertFalse(vm.puedeActualizar)
        // Aunque alguien llame a la acción, no llega al servidor.
        vm.aceptar("p1", 15); vm.rechazar("p1", "CLOSED"); vm.marcarListo("p1"); vm.marcarEntregado("p1")
        runCurrent()
        coVerify(exactly = 0) { repo.accept(any(), any()) }
        coVerify(exactly = 0) { repo.reject(any(), any(), any()) }
        coVerify(exactly = 0) { repo.ready(any()) }
        coVerify(exactly = 0) { repo.delivered(any()) }
        permisos.actualizar = true
        assertTrue(vm.puedeActualizar)
    }

    @Test
    fun `cancel requires orders cancel-unpaid`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.cancel("a1") } returns AccionResultado.Hecho
        val permisos = Permisos(cancelar = false)
        val vm = armar(permisos)
        assertFalse(vm.puedeCancelar)
        vm.cancelar("a1")
        runCurrent()
        coVerify(exactly = 0) { repo.cancel(any()) }
        permisos.cancelar = true
        vm.cancelar("a1")
        runCurrent()
        coVerify(exactly = 1) { repo.cancel("a1") }
        coVerify(exactly = 1) { repo.inbox("all", any(), any()) } // y relee
    }

    @Test
    fun `reject sends the server reason code and rereads`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.reject("p1", "OUT_OF_ITEMS", null) } returns AccionResultado.Hecho
        val vm = armar()
        vm.rechazar("p1", "OUT_OF_ITEMS")
        runCurrent()
        coVerify(exactly = 1) { repo.reject("p1", "OUT_OF_ITEMS", null) }
        coVerify(exactly = 1) { repo.inbox("all", any(), any()) }
    }

    @Test
    fun `ready and delivered reread`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.ready("a1") } returns AccionResultado.Hecho
        coEvery { repo.delivered("r1") } returns AccionResultado.Hecho
        val vm = armar()
        vm.marcarListo("a1"); runCurrent()
        vm.marcarEntregado("r1"); runCurrent()
        coVerify(exactly = 1) { repo.ready("a1") }
        coVerify(exactly = 1) { repo.delivered("r1") }
        coVerify(exactly = 2) { repo.inbox("all", any(), any()) }
    }

    @Test
    fun `a second tap while the action is in flight is ignored`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.accept("p1", 15) } coAnswers { kotlinx.coroutines.delay(1_000); AccionResultado.Hecho }
        val vm = armar()
        vm.aceptar("p1", 15)
        runCurrent()
        assertTrue(vm.ocupados.value.contains("p1"))
        vm.aceptar("p1", 15) // doble toque
        runCurrent()
        advanceTimeBy(2_000); runCurrent()
        coVerify(exactly = 1) { repo.accept("p1", 15) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `load more appends the next active page by cursor`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), null) } returns Result.success(
            bandeja(pedido("a1", OnlineOrderStatus.ACCEPTED), nextCursor = "c1"),
        )
        coEvery { repo.inbox("active", any(), "c1") } returns Result.success(
            bandeja(pedido("a2", OnlineOrderStatus.ACCEPTED), pedido("r2", OnlineOrderStatus.READY), nextCursor = null),
        )
        val vm = armar()
        vm.refrescar()
        assertTrue(vm.hayMas.value)
        vm.cargarMas()
        runCurrent()
        assertEquals(listOf("a1", "a2"), vm.secciones.value.enPreparacion.map { it.orderId })
        assertEquals(listOf("r2"), vm.secciones.value.listos.map { it.orderId })
        assertFalse(vm.hayMas.value)
        coVerify(exactly = 1) { repo.inbox("active", any(), "c1") }
    }

    @Test
    fun `a refresh keeps the pages already loaded`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), null) } returns Result.success(
            bandeja(pedido("a1", OnlineOrderStatus.ACCEPTED), nextCursor = "c1"),
        )
        coEvery { repo.inbox("active", any(), "c1") } returns Result.success(
            bandeja(pedido("a2", OnlineOrderStatus.ACCEPTED), nextCursor = null),
        )
        val vm = armar()
        vm.refrescar()
        vm.cargarMas(); runCurrent()
        vm.refrescar() // el latido de 10 s no tira lo que ya se cargó
        assertEquals(listOf("a1", "a2"), vm.secciones.value.enPreparacion.map { it.orderId })
    }

    @Test
    fun `truncated shows the last 50 line flag`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(truncated = true))
        val vm = armar()
        vm.refrescar()
        assertTrue(vm.hoyRecortado.value)
    }

    @Test
    fun `pause goes to the server even without the pause permission so the PIN flow can ask`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.pause(30) } returns AccionResultado.Hecho
        coEvery { repo.pause(null) } returns AccionResultado.Hecho
        val vm = armar(Permisos(actualizar = false, cancelar = false))
        vm.pausar(30); runCurrent()
        vm.pausar(null); runCurrent()
        coVerify(exactly = 1) { repo.pause(30) }
        coVerify(exactly = 1) { repo.pause(null) }
    }

    @Test
    fun `D662 the auto pause notice comes from the tray read and Reanudar clears it and nudges the global banner`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja().copy(autoPaused = true))
        coEvery { repo.pause(null) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        assertTrue(vm.pausadaSola.value)
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        vm.pausar(null); runCurrent()
        assertFalse("la relectura de después de «Reanudar» ya no la trae", vm.pausadaSola.value)
        assertEquals("el banner de las otras pantallas relee ya", 1, sondeosYa)
    }

    @Test
    fun `a failed pause shows the server message`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.pause(15) } returns AccionResultado.Error("No tienes permiso")
        val vm = armar()
        vm.pausar(15); runCurrent()
        assertEquals("No tienes permiso", vm.aviso.value)
    }

    @Test
    fun `accept and reject nudge the global watcher to poll now`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        coEvery { repo.accept("p2", 15) } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED)
        coEvery { repo.reject("p3", "CLOSED", null) } returns AccionResultado.Hecho
        coEvery { repo.ready("a1") } returns AccionResultado.Hecho
        val vm = armar()
        vm.aceptar("p1", 15); runCurrent()
        assertEquals(1, sondeosYa)
        vm.aceptar("p2", 15); runCurrent()
        assertEquals(2, sondeosYa)
        vm.rechazar("p3", "CLOSED"); runCurrent()
        assertEquals(3, sondeosYa)
        vm.marcarListo("a1"); runCurrent()
        assertEquals("Listo no cambia lo que suena", 3, sondeosYa)
    }

    @Test
    fun `empty text only after one good read`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.failure(IllegalStateException("HTTP 500"))
        val vm = armar()
        vm.refrescar()
        assertFalse(vm.leyoAlgunaVez.value)
        assertTrue("fallo que no es de red: aviso neutro", vm.noSePudoLeer.value)
        assertFalse(vm.sinConexion.value)
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        vm.refrescar()
        assertTrue(vm.leyoAlgunaVez.value)
        assertFalse(vm.noSePudoLeer.value)
    }

    @Test
    fun `offline first load shows only the offline banner and no empty text`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.failure(IOException("sin red"))
        val vm = armar()
        vm.refrescar()
        assertTrue(vm.sinConexion.value)
        assertFalse("sin lectura buena no hay texto de vacío", vm.leyoAlgunaVez.value)
        assertFalse("y no es un fallo ajeno a la red", vm.noSePudoLeer.value)
    }

    @Test
    fun `tray header goes only with the visible cycle - action reread and load more send false`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), null) } returns Result.success(
            bandeja(pedido("a1", OnlineOrderStatus.ACCEPTED), nextCursor = "c1"),
        )
        coEvery { repo.inbox("active", any(), "c1") } returns Result.success(bandeja(nextCursor = null))
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        val vm = armar() // la ventana se ve (true), pero no corre el ciclo «mientras se ve»
        vm.refrescar()
        vm.aceptar("p1", 15); runCurrent()
        vm.cargarMas(); runCurrent()
        coVerify(exactly = 0) { repo.inbox(any(), true, any()) }
        coVerify(atLeast = 1) { repo.inbox("all", false, null) }
        coVerify(exactly = 1) { repo.inbox("active", false, "c1") }
    }

    @Test
    fun `entry visible without plan while orders exist`() {
        // Con plan: abierta.
        assertEquals(EntradaPedidosEnLinea.ABIERTA, entradaDePedidosEnLinea(puedeLeer = true, tienePlan = true, hayPedidosAbiertos = false))
        // Sin plan y CON pedidos abiertos: se puede atender lo que ya existe (R14).
        assertEquals(EntradaPedidosEnLinea.ABIERTA, entradaDePedidosEnLinea(puedeLeer = true, tienePlan = false, hayPedidosAbiertos = true))
        // Sin plan y sin pedidos: teaser con candado, no desaparece.
        assertEquals(EntradaPedidosEnLinea.TEASER, entradaDePedidosEnLinea(puedeLeer = true, tienePlan = false, hayPedidosAbiertos = false))
        // Sin orders:read no hay nada.
        assertEquals(EntradaPedidosEnLinea.OCULTA, entradaDePedidosEnLinea(puedeLeer = false, tienePlan = true, hayPedidosAbiertos = true))
        assertEquals(EntradaPedidosEnLinea.OCULTA, entradaDePedidosEnLinea(puedeLeer = false, tienePlan = false, hayPedidosAbiertos = false))
    }

    @Test
    fun `screen without plan and without open orders is the teaser`() {
        assertTrue(armar(tienePlan = false, hayAbiertos = false).esTeaser)
        assertFalse(armar(tienePlan = false, hayAbiertos = true).esTeaser)
        assertFalse(armar(tienePlan = true, hayAbiertos = false).esTeaser)
    }

    @Test
    fun `ver opens the tray from any screen - the flag survives until attended`() = runTest {
        val vigilante = VigilanteDePedidosEnLinea(
            consultar = { _, _ -> Result.success(bandeja()) },
            puedeLeer = { true }, tienePlan = { true }, sonar = {}, scope = backgroundScope,
        )
        assertFalse(vigilante.bandejaSolicitada.value)
        vigilante.pedirAbrirBandeja() // el banner «Ver», aunque «Más» todavía no esté compuesta
        assertTrue(vigilante.bandejaSolicitada.value)
        assertTrue(debeAbrirBandeja(solicitada = true, entrada = EntradaPedidosEnLinea.ABIERTA))
        assertTrue("el teaser también abre su pantalla", debeAbrirBandeja(true, EntradaPedidosEnLinea.TEASER))
        assertFalse("sin orders:read no se abre nada, pero la solicitud se atiende", debeAbrirBandeja(true, EntradaPedidosEnLinea.OCULTA))
        assertFalse(debeAbrirBandeja(solicitada = false, entrada = EntradaPedidosEnLinea.ABIERTA))
        vigilante.bandejaAtendida()
        assertFalse(vigilante.bandejaSolicitada.value)
        vigilante.pedirAbrirBandeja() // y se puede pedir otra vez
        assertTrue(vigilante.bandejaSolicitada.value)
    }

    @Test
    fun `money is shown in pesos from exact cents`() {
        assertEquals("\$185.50", formatoPesos(18550))
        assertEquals("\$0.29", formatoPesos(29))
        assertEquals("\$1,234.00", formatoPesos(123400))
    }

    // MARK: - Task A4: impresión

    @Test
    fun `accept success prints the accepted order once`() = runTest(dispatcher) {
        val lista = Instant.parse("2026-10-22T20:30:00Z")
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE))),
            Result.success(bandeja(pedido("p1", OnlineOrderStatus.ACCEPTED, needsPrint = true).copy(estimatedReadyAt = lista))),
        )
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        assertTrue(impresiones.isEmpty())
        vm.aceptar("p1", 15)
        runCurrent()
        // Se imprime el pedido RELEÍDO (aceptado, con su hora estimada), nunca la foto de antes de aceptar. Una sola vez.
        assertEquals(listOf("p1"), impresiones)
        assertEquals(OnlineOrderStatus.ACCEPTED, impresas.single().status)
        assertEquals(lista, impresas.single().estimatedReadyAt)
    }

    @Test
    fun `accept with a failed reread prints nothing from the stale snapshot`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE))),
            Result.failure(java.io.IOException("sin red")),
        )
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        vm.aceptar("p1", 15)
        runCurrent()
        assertTrue(impresiones.isEmpty())
    }

    @Test
    fun `a rejected or failed accept prints nothing`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE)))
        coEvery { repo.accept("p1", 10) } returns AccionResultado.SinConexion
        coEvery { repo.reject("p1", "CLOSED", null) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        vm.aceptar("p1", 10)
        runCurrent()
        vm.rechazar("p1", "CLOSED")
        runCurrent()
        assertTrue(impresiones.isEmpty())
    }

    @Test
    fun `each visible poll prints only open orders that need print`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(
            bandeja(
                pedido("a1", OnlineOrderStatus.ACCEPTED, needsPrint = true),
                pedido("a2", OnlineOrderStatus.ACCEPTED, needsPrint = false),
                pedido("r1", OnlineOrderStatus.READY, needsPrint = true),
                pedido("x1", OnlineOrderStatus.REJECTED, needsPrint = true),
            ),
        )
        val vm = armar()
        vm.refrescar()
        runCurrent()
        assertEquals(listOf("a1", "r1"), impresiones)
        vm.refrescar()
        runCurrent()
        // Cada latido lo vuelve a pedir (la clase de impresión es la que no repite al mismo tiempo / el servidor el que ya no lo marca).
        assertEquals(listOf("a1", "r1", "a1", "r1"), impresiones)
    }

    @Test
    fun `reprint goes to the reprint path and tells the result`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("a1", OnlineOrderStatus.ACCEPTED)))
        val vm = armar()
        vm.refrescar()
        vm.reimprimir("a1")
        runCurrent()
        assertEquals(listOf("a1"), reimpresiones)
        assertTrue(impresiones.isEmpty())
        assertEquals(TextosPedidosEnLinea.REIMPRESA, vm.aviso.value)
        resultadoReimpresion = ResultadoImpresion.NoSalio
        vm.reimprimir("a1")
        runCurrent()
        assertEquals(TextosPedidosEnLinea.REIMPRESION_FALLO, vm.aviso.value)
        resultadoReimpresion = ResultadoImpresion.Parcial(listOf("Barra"))
        vm.reimprimir("a1")
        runCurrent()
        assertEquals(TextosPedidosEnLinea.noSalioEn(pedido("a1", OnlineOrderStatus.ACCEPTED).orderNumber, listOf("Barra")), vm.aviso.value)
    }

    @Test
    fun `reprint needs orders update`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("a1", OnlineOrderStatus.ACCEPTED)))
        val vm = armar(Permisos(actualizar = false))
        vm.refrescar()
        vm.reimprimir("a1")
        runCurrent()
        assertTrue(reimpresiones.isEmpty())
    }

    @Test
    fun `after a 409 CONFIRMING the order stays unacceptable even if the reread fails, until a good read without CONFIRMING`() = runTest(dispatcher) {
        fun tarjeta(t: String) = pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE, modo = "CARD_ONLINE", tarjeta = t)
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(tarjeta("AUTHORIZED"))),
            Result.failure(java.io.IOException("500")),
            Result.success(bandeja(tarjeta("CONFIRMING"))),
            Result.success(bandeja(tarjeta("AUTHORIZED"))),
        )
        coEvery { repo.accept("p1", 15) } returns AccionResultado.ConfirmandoPago("El banco aún confirma")
        val vm = armar()
        vm.refrescar()
        assertTrue(sePuedeAceptar(vm.secciones.value.porAceptar.single()))
        vm.aceptar("p1", 15)
        runCurrent()
        assertEquals("El banco aún confirma", vm.aviso.value)
        assertFalse(sePuedeAceptar(vm.secciones.value.porAceptar.single()))
        assertNull(pedidoDelDialogo("p1", TipoDeDialogo.ACEPTAR, vm.secciones.value))
        vm.refrescar() // sigue CONFIRMING en el servidor
        assertFalse(sePuedeAceptar(vm.secciones.value.porAceptar.single()))
        vm.refrescar() // lectura buena sin CONFIRMING
        assertTrue(sePuedeAceptar(vm.secciones.value.porAceptar.single()))
    }

    @Test
    fun `a 409 CONFIRMING received when rejecting also blocks accepting if the reread fails`() = runTest(dispatcher) {
        fun tarjeta(t: String) = pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE, modo = "CARD_ONLINE", tarjeta = t)
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(tarjeta("AUTHORIZED"))),
            Result.failure(RuntimeException("500")),
        )
        coEvery { repo.reject("p1", "OTHER", null) } returns AccionResultado.ConfirmandoPago("El banco aún confirma")
        val vm = armar()
        vm.refrescar()
        vm.rechazar("p1", "OTHER")
        runCurrent()
        assertEquals("El banco aún confirma", vm.aviso.value)
        val visto = vm.secciones.value.porAceptar.single()
        assertEquals("CONFIRMING", visto.cardStatus)
        assertFalse(sePuedeAceptar(visto))
        vm.aceptar("p1", 15)
        runCurrent()
        coVerify(exactly = 0) { repo.accept(any(), any()) }
    }

    @Test
    fun `a read started before the 409 cannot lift the block, only one started after it can`() = runTest(dispatcher) {
        fun tarjeta(t: String) = pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE, modo = "CARD_ONLINE", tarjeta = t)
        val enElAire = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { repo.inbox("all", any(), any()) } coAnswers {
            when (++lecturas) {
                // El sondeo que ya iba en el aire: una foto de antes del 409.
                2 -> { enElAire.await(); Result.success(bandeja(tarjeta("AUTHORIZED"))) }
                // La relectura de la acción: un 500, no falta de red (no apaga los botones por «sin conexión»).
                3 -> Result.failure(RuntimeException("500"))
                else -> Result.success(bandeja(tarjeta("AUTHORIZED")))
            }
        }
        coEvery { repo.accept("p1", 15) } returns AccionResultado.ConfirmandoPago("El banco aún confirma")
        val vm = armar()
        vm.refrescar()
        val sondeo = launch { vm.refrescar() }
        runCurrent()
        vm.aceptar("p1", 15)
        runCurrent()
        assertFalse(sePuedeAceptar(vm.secciones.value.porAceptar.single()))
        assertEquals("la relectura de la acción espera su turno", setOf("p1"), vm.ocupados.value)

        enElAire.complete(Unit)
        sondeo.join()
        runCurrent()
        assertEquals(3, lecturas)
        assertTrue("ya terminó la relectura de la acción", vm.ocupados.value.isEmpty())
        val visible = vm.secciones.value.porAceptar.single()
        assertFalse("la foto de antes del 409 no lo suelta", sePuedeAceptar(visible))
        assertEquals("ni le devuelve el texto de antes", "Confirmando el pago…", textoDeDinero(visible))
        vm.aceptar("p1", 15)
        runCurrent()
        coVerify(exactly = 1) { repo.accept(any(), any()) }

        vm.refrescar() // Ésta sí salió después del 409.
        val leido = vm.secciones.value.porAceptar.single()
        assertTrue(sePuedeAceptar(leido))
        assertEquals("Con tarjeta: se cobra al aceptar", textoDeDinero(leido))
    }

    @Test
    fun `aceptar never reaches the server once the current order is confirming`() = runTest(dispatcher) {
        // Los minutos de un diálogo ya abierto: el sondeo trajo CONFIRMING de otro aparato después de abrirlo.
        fun tarjeta(t: String) = pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE, modo = "CARD_ONLINE", tarjeta = t)
        coEvery { repo.inbox("all", any(), any()) } returnsMany listOf(
            Result.success(bandeja(tarjeta("AUTHORIZED"))),
            Result.success(bandeja(tarjeta("CONFIRMING"))),
        )
        coEvery { repo.accept(any(), any()) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        vm.refrescar()
        vm.aceptar("p1", 15)
        runCurrent()
        coVerify(exactly = 0) { repo.accept(any(), any()) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `aceptar after the 409 never reaches the server again, even without a list`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.failure(RuntimeException("500"))
        coEvery { repo.accept(any(), any()) } returns AccionResultado.ConfirmandoPago("El banco aún confirma")
        val vm = armar()
        vm.aceptar("p1", 15)
        runCurrent()
        vm.aceptar("p1", 20)
        runCurrent()
        coVerify(exactly = 1) { repo.accept(any(), any()) }
    }

    @Test
    fun `pay at pickup accepts as always`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja(pedido("p1", OnlineOrderStatus.PENDING_ACCEPTANCE)))
        coEvery { repo.accept("p1", 15) } returns AccionResultado.Hecho
        val vm = armar()
        vm.refrescar()
        vm.aceptar("p1", 15)
        runCurrent()
        coVerify(exactly = 1) { repo.accept("p1", 15) }
    }

    // MARK: - D661 (Task 11): «Pagados en línea · ábrelo para cobrar»

    private fun tarjeta(id: String, cobrando: Boolean = false) = TarjetaPorAbrir(
        orderId = id, orderNumber = "T-$id", customerName = "Ana N.", totalCents = 25050,
        createdAt = Instant.parse("2026-11-20T18:00:00Z"), cobrando = cobrando,
    )

    private fun listaD661(
        tarjetas: List<TarjetaPorAbrir> = emptyList(),
        porEntregar: List<OnlineOrder> = emptyList(),
        cursorPorEntregar: String? = null,
    ) = ListaPorPagar(
        true, true, 30, ConteosPorPagar(0, porEntregar.size), emptyList(), porEntregar, CursoresPorPagar(null, cursorPorEntregar),
        tarjetasPorAbrir = tarjetas,
    )

    private var foliosDelServidor: ListaPorPagar = listaD661()
    /** R2-6: cuando no es null, la lectura de «Por pagar» falla con esto (p. ej. un 5xx del SERVIDOR). */
    private var falloDeFolios: Exception? = null
    private val lecturasDeFolios = mutableListOf<Pair<String?, String?>>()
    private var sondeosDeFolios = 0

    private fun armarD661(permisos: Permisos = Permisos()) = OnlineOrdersViewModel(
        repositorio = repo,
        permisoActualizar = { permisos.actualizar },
        permisoCancelar = { permisos.cancelar },
        tienePlan = { true },
        hayPedidosAbiertos = { false },
        ventanaALaVista = MutableStateFlow(true),
        sondearVigilante = { sondeosYa++ },
        sondearFoliosDelVigilante = { sondeosDeFolios++ },
        leerPorPagar = { _, seccion, cursor ->
            lecturasDeFolios += seccion to cursor
            falloDeFolios?.let { Result.failure(it) } ?: Result.success(foliosDelServidor)
        },
    )

    @Test
    fun `only tapping open on that order calls accept - entering the screen or paginating never does`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        coEvery { repo.abrirPagadoEnLinea("t1") } returns AccionResultado.Hecho
        foliosDelServidor = listaD661(listOf(tarjeta("t1"), tarjeta("t2")), porEntregar = listOf(pedido("e1", OnlineOrderStatus.ACCEPTED)), cursorPorEntregar = "c2")
        val vm = armarD661()
        // Entrar a la pantalla, releer y «Cargar más»: nada de eso abre (= cobra) un pedido.
        vm.descubrirPorPagar()
        vm.refrescar()
        vm.cargarMasFolios(OnlineOrdersViewModel.SECCION_POR_ENTREGAR); runCurrent()
        assertTrue("sí se pidió la página extra", lecturasDeFolios.any { it.second == "c2" })
        assertEquals(listOf("t1", "t2"), vm.porPagar.value!!.tarjetasPorAbrir.map { it.orderId })
        coVerify(exactly = 0) { repo.abrirPagadoEnLinea(any()) }
        coVerify(exactly = 0) { repo.accept(any(), any()) }
        // Sólo el toque en «Abrir y cobrar» de ESE pedido.
        vm.abrirYCobrar("t1"); runCurrent()
        coVerify(exactly = 1) { repo.abrirPagadoEnLinea("t1") }
        coVerify(exactly = 0) { repo.abrirPagadoEnLinea("t2") }
        coVerify(exactly = 0) { repo.accept(any(), any()) }
        assertEquals("el vigilante relee ya: el sonido para sin esperar su compás", 1, sondeosDeFolios)
        // Un pedido que no está en la lista, o sin orders:update, no se abre.
        vm.abrirYCobrar("nadie"); runCurrent()
        val sinPermiso = armarD661(Permisos(actualizar = false))
        sinPermiso.refrescar()
        sinPermiso.abrirYCobrar("t2"); runCurrent()
        coVerify(exactly = 0) { repo.abrirPagadoEnLinea("t2") }
        coVerify(exactly = 0) { repo.abrirPagadoEnLinea("nadie") }
    }

    @Test
    fun `two devices open at once - the second shows the order already in por entregar`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        foliosDelServidor = listaD661(listOf(tarjeta("t1"), tarjeta("t2")))
        val vm = armarD661()
        vm.refrescar()

        // La otra caja está cobrando t2 en este momento: 409 «confirmando el pago». No es un error: se relee y se ve «cobrando».
        coEvery { repo.abrirPagadoEnLinea("t2") } returns AccionResultado.ConfirmandoPago("Se está confirmando el pago")
        foliosDelServidor = listaD661(listOf(tarjeta("t1"), tarjeta("t2", cobrando = true)))
        vm.abrirYCobrar("t2"); runCurrent()
        assertEquals("Se está confirmando el pago", vm.aviso.value)
        assertTrue(vm.porPagar.value!!.tarjetasPorAbrir.first { it.orderId == "t2" }.cobrando)
        // Cobrándose en otra caja no se vuelve a abrir.
        vm.abrirYCobrar("t2"); runCurrent()
        coVerify(exactly = 1) { repo.abrirPagadoEnLinea("t2") }

        // La otra caja ya abrió t1: el servidor contesta 409 con el pedido ACCEPTED, que el repositorio da por hecho.
        coEvery { repo.abrirPagadoEnLinea("t1") } returns AccionResultado.Hecho
        val pagado = pedido("t1", OnlineOrderStatus.ACCEPTED, restante = 0, pago = "PAID", modo = "CARD_ONLINE").copy(requiresAcceptance = false)
        foliosDelServidor = listaD661(porEntregar = listOf(pagado))
        vm.abrirYCobrar("t1"); runCurrent()
        val lista = vm.porPagar.value!!
        assertTrue("ya no está por abrir", lista.tarjetasPorAbrir.isEmpty())
        assertEquals("está donde quedó: «Por entregar»", listOf("t1"), lista.porEntregar.map { it.orderId })
        assertEquals(TextosPedidosEnLinea.abiertoEnPorEntregar("T-t1"), vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())
    }

    /** Revisión del PR #308 (menor 1): el 409 STALE de la segunda caja dice dónde quedó el pedido, no «ya no está disponible». */
    @Test
    fun `opening an order another register already moved on says where it ended up`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        foliosDelServidor = listaD661(listOf(tarjeta("t1"), tarjeta("t2"), tarjeta("t3")))
        val vm = armarD661()
        vm.refrescar()
        // Otra caja lo abrió y ya lo marcó «Listo»: sigue en «Por entregar».
        coEvery { repo.abrirPagadoEnLinea("t1") } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.READY)
        vm.abrirYCobrar("t1"); runCurrent()
        assertEquals("El pedido T-t1 ya está en «Por entregar».", vm.aviso.value)
        // Ya se entregó o el cierre del día lo cerró: ya no hay nada que abrir.
        coEvery { repo.abrirPagadoEnLinea("t2") } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.COMPLETED)
        vm.abrirYCobrar("t2"); runCurrent()
        assertEquals("El pedido T-t2 ya está cerrado: no hay nada que abrir.", vm.aviso.value)
        // Nadie lo abrió a tiempo y se liberó: ése sí ya no está disponible (como antes).
        coEvery { repo.abrirPagadoEnLinea("t3") } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED)
        vm.abrirYCobrar("t3"); runCurrent()
        assertEquals(TextosPedidosEnLinea.YA_NO_DISPONIBLE, vm.aviso.value)
        // Las demás acciones no cambian: un «Listo» de un pedido que ya se entregó sigue diciendo «ya no está disponible».
        foliosDelServidor = listaD661(porEntregar = listOf(pedido("e1", OnlineOrderStatus.ACCEPTED)))
        vm.refrescar()
        coEvery { repo.ready("e1") } returns AccionResultado.YaNoDisponible(OnlineOrderStatus.COMPLETED)
        vm.marcarListo("e1"); runCurrent()
        assertEquals(TextosPedidosEnLinea.YA_NO_DISPONIBLE, vm.aviso.value)
    }

    /** R2-6 (Codex «Resto del recorrido»): tras un 409 «Confirmando» y una relectura con 5xx, el botón viejo no vuelve. */
    @Test
    fun `R2-6 after Confirmando and a failed re-read the order keeps waiting until a good read says where it is`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        foliosDelServidor = listaD661(listOf(tarjeta("t1")))
        val vm = armarD661()
        vm.refrescar()
        // Otra caja lo está cobrando (409 «Confirmando»), y la relectura falla con un 5xx: la lista vieja lo trae sin `cobrando`.
        coEvery { repo.abrirPagadoEnLinea("t1") } returns AccionResultado.ConfirmandoPago("Se está confirmando el pago")
        falloDeFolios = RuntimeException("Error del servidor (503)")
        vm.abrirYCobrar("t1"); runCurrent()
        assertFalse("la lista de la pantalla es la vieja", vm.porPagar.value!!.tarjetasPorAbrir.single().cobrando)
        assertEquals("pero el pedido sigue esperando", setOf("t1"), vm.cobrandoEnOtraCaja.value)
        assertEquals(TextosPedidosEnLinea.COBRANDO_EN_OTRA_CAJA,
            textoDeAbrir(conCobrandoEnOtraCaja(vm.porPagar.value!!.tarjetasPorAbrir.single(), vm.cobrandoEnOtraCaja.value), sinConexion = false, ocupado = false))
        vm.abrirYCobrar("t1"); runCurrent()
        coVerify(exactly = 1) { repo.abrirPagadoEnLinea("t1") }
        // Una lectura buena posterior dice dónde quedó (ya no está por abrir): se suelta la marca.
        falloDeFolios = null
        foliosDelServidor = listaD661()
        vm.refrescar(); runCurrent()
        assertTrue(vm.cobrandoEnOtraCaja.value.isEmpty())
    }

    @Test
    fun `opening without network says it needs a connection and is never queued`() = runTest(dispatcher) {
        coEvery { repo.inbox("all", any(), any()) } returns Result.success(bandeja())
        foliosDelServidor = listaD661(listOf(tarjeta("t1")))
        val vm = armarD661()
        vm.refrescar()
        coEvery { repo.abrirPagadoEnLinea("t1") } returns AccionResultado.SinConexion
        vm.abrirYCobrar("t1"); runCurrent()
        assertEquals(TextosPedidosEnLinea.ABRIR_SIN_CONEXION, vm.aviso.value)
        advanceTimeBy(60_000); runCurrent()
        coVerify(exactly = 1) { repo.abrirPagadoEnLinea("t1") }
        // El botón lo dice antes de tocarlo.
        assertEquals(TextosPedidosEnLinea.ABRIR_NECESITA_CONEXION, textoDeAbrir(tarjeta("t1"), sinConexion = true, ocupado = false))
        assertEquals(TextosPedidosEnLinea.COBRANDO_EN_OTRA_CAJA, textoDeAbrir(tarjeta("t1", cobrando = true), sinConexion = false, ocupado = false))
        assertEquals(TextosPedidosEnLinea.ABRIR_Y_COBRAR, textoDeAbrir(tarjeta("t1"), sinConexion = false, ocupado = false))
        assertTrue(sePuedeAbrir(tarjeta("t1"), sinConexion = false, ocupado = false))
        assertFalse(sePuedeAbrir(tarjeta("t1"), sinConexion = true, ocupado = false))
        assertFalse(sePuedeAbrir(tarjeta("t1", cobrando = true), sinConexion = false, ocupado = false))
        assertFalse(sePuedeAbrir(tarjeta("t1"), sinConexion = false, ocupado = true))
    }

    // MARK: - «Se prepara al llegar»: «Ya llegó», cambio de total, sin red, permisos, cancelar y búsqueda en el SERVIDOR

    private fun guardado(id: String = "g1", folio: String = "W4K7", nombre: String? = "Ana") =
        com.avoqado.pos.onlineorders.domain.GuardadoParaCaja(id, folio, nombre, 8400, emptyList(), null, null, null, null)

    private val folioO1 = pedido("o1", OnlineOrderStatus.PENDING_ACCEPTANCE, total = 8400, restante = 8400)
        .copy(orderNumber = "W4K7", requiresAcceptance = false)

    private fun listaAL(
        guardados: List<com.avoqado.pos.onlineorders.domain.GuardadoParaCaja> = emptyList(),
        porPagar: List<OnlineOrder> = emptyList(),
        cursor: String? = null,
        coincidencias: Int? = null,
    ) = ListaPorPagar(
        true, false, 30, ConteosPorPagar(porPagar.size, 0, guardados.size, coincidencias), porPagar, emptyList(),
        CursoresPorPagar(null, null, cursor), alLlegar = guardados,
    )

    /** Lo que contesta la lectura de «Por pagar» de la pantalla; cada lectura se anota. */
    private var lecturaAL: Result<ListaPorPagar> = Result.success(listaAL(listOf(guardado())))
    private val lecturasAL = mutableListOf<String?>()

    private fun armarAlLlegar(
        cobrar: Boolean = true,
        actualizar: Boolean = true,
        cancelar: Boolean = true,
        efectivo: com.avoqado.pos.payment.data.EfectivoDelPedido = com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO,
        permisoCobrar: () -> Boolean = { cobrar },
    ): OnlineOrdersViewModel {
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(bandeja())
        return OnlineOrdersViewModel(
            repositorio = repo,
            permisoActualizar = { actualizar },
            permisoCancelar = { cancelar },
            tienePlan = { true },
            hayPedidosAbiertos = { true },
            permisoCobrar = permisoCobrar,
            efectivoDelPedido = { efectivo },
            leerPorPagar = { _, seccion, _ -> lecturasAL += seccion; compuertaAL?.await(); lecturaAL },
        )
    }

    /** Si no es null, cada lectura de «Por pagar» espera a que se complete (para mirar la ventana de en medio). */
    private var compuertaAL: CompletableDeferred<Unit>? = null

    private val llave = "ya-llego:g1"

    @Test
    fun yaLlegoOkAbreElCobroDelFolio() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))

        vm.yaLlego(guardado()); advanceUntilIdleAL()

        val cobro = vm.cobroAbierto.value
        assertEquals("o1", cobro?.orderId)
        assertEquals("W4K7", cobro?.orderNumber)
        assertTrue("es el cobro de folio de siempre", cobro?.esFolio == true)
        assertEquals(8400, cobro?.saldoCents)
        assertFalse(llave in vm.ocupados.value)
        coVerify(exactly = 0) { repo.pedidoEnLinea(any()) }
    }

    @Test
    fun yaLlegoDeOtraCajaAbreElMismoFolio() = runTest(dispatcher) {
        // El SERVIDOR contestó YA_LLEGO + POR_PAGAR (otra caja ya lo convirtió): el repositorio lo da como Cobrar del MISMO folio.
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))

        vm.yaLlego(guardado()); advanceUntilIdleAL()

        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        coVerify(exactly = 1) { repo.yaLlego(any(), any(), any()) }
    }

    @Test
    fun folioFueraDeLaPagina1SeLeePorSuRuta() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL()) // la relectura no trae o1
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.pedidoEnLinea("o1") } returns Result.success(folioO1)
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))

        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        coVerify(exactly = 1) { repo.pedidoEnLinea("o1") }

        // Si tampoco se puede leer por su ruta: no se adivina; el aviso de sin confirmar (otro «Ya llegó» es seguro).
        val vm2 = armarAlLlegar()
        vm2.descubrirPorPagar()
        coEvery { repo.pedidoEnLinea("o1") } returns Result.failure(IOException("sin red"))
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm2.cobroAbierto.value)
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm2.aviso.value)
        assertFalse(llave in vm2.ocupados.value)
    }

    @Test
    fun dobleToqueUnaSolaPeticion() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val compuerta = CompletableDeferred<Unit>()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            compuerta.await()
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        }
        vm.yaLlego(guardado()); runCurrent()
        assertTrue(llave in vm.ocupados.value)
        vm.yaLlego(guardado()); runCurrent()
        coVerify(exactly = 1) { repo.yaLlego(any(), any(), any()) }
        compuerta.complete(Unit); advanceUntilIdleAL()
        assertEquals("Este pedido se canceló", vm.aviso.value)
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun abriendoDuraHastaAbrirElCobro() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        val saldo = CompletableDeferred<Result<com.avoqado.pos.onlineorders.domain.SaldoDelPedido>>()
        coEvery { repo.saldoDelPedido("o1") } coAnswers { saldo.await() }

        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertTrue("sigue «Abriendo…» mientras el cobro lee el saldo", llave in vm.ocupados.value)
        assertNull(vm.cobroAbierto.value)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlego(any(), any(), any()) }

        saldo.complete(Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        assertFalse("la llave se suelta ya con el cobro abierto", llave in vm.ocupados.value)

        // El saldo no se pudo leer: la llave se suelta con su aviso.
        val vm2 = armarAlLlegar()
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        coEvery { repo.saldoDelPedido("o1") } returns Result.failure(IllegalStateException("500"))
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm2.cobroAbierto.value)
        // Codex r1 #3: desde «Ya llegó» nunca el aviso heredado del cobro: el de sin confirmar.
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm2.aviso.value)
        assertFalse(llave in vm2.ocupados.value)

        // Dinero sin confirmar de este aparato (efectivo en la cola): no abre, suelta la llave y su aviso gana (Codex r2).
        val vm3 = armarAlLlegar(efectivo = com.avoqado.pos.payment.data.EfectivoDelPedido.EN_COLA)
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm3.descubrirPorPagar()
        vm3.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm3.cobroAbierto.value)
        assertEquals(TextosPedidosEnLinea.COBRO_EN_EFECTIVO_GUARDADO, vm3.aviso.value)
        assertFalse(llave in vm3.ocupados.value)
    }

    @Test
    fun retornoTempranoSueltaLaLlave() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado()), porPagar = listOf(folioO1)))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val saldo = CompletableDeferred<Result<com.avoqado.pos.onlineorders.domain.SaldoDelPedido>>()
        coEvery { repo.saldoDelPedido("o1") } coAnswers { saldo.await() }
        vm.cobrarFolio(folioO1); runCurrent()
        assertTrue("otro cobro de ese folio en curso", "o1" in vm.ocupados.value)
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")

        vm.yaLlego(guardado()); advanceUntilIdleAL()

        assertFalse(llave in vm.ocupados.value)
        assertTrue("o1" in vm.ocupados.value)
        saldo.complete(Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))); advanceUntilIdleAL()
    }

    @Test
    fun sinConexionNoLlamaYaLlego() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        lecturaAL = Result.failure(IOException("sin red"))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertTrue(vm.sinConexion.value)
        assertEquals("la sección se ve con la copia", listOf("g1"), vm.porPagar.value?.alLlegar?.map { it.guardadoId })

        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.yaLlego(any(), any(), any()) }
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun sinPermisoNoHayYaLlego() = runTest(dispatcher) {
        val vm = armarAlLlegar(cobrar = false)
        vm.descubrirPorPagar()
        assertFalse(vm.puedeYaLlego)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.yaLlego(any(), any(), any()) }
        assertFalse("sin orders:update tampoco", armarAlLlegar(actualizar = false).puedeYaLlego)
    }

    @Test
    fun cambioDeTotalPideConfirmarYReenvia() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(9000))

        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)
        assertEquals("g1", vm.cambioDeTotal.value?.guardado?.guardadoId)
        assertNull("no se abre el cobro sin confirmar", vm.cobroAbierto.value)
        assertFalse(llave in vm.ocupados.value)

        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) }
        assertNull(vm.cambioDeTotal.value)
        assertEquals(9000, vm.cobroAbierto.value?.saldoCents)

        // «No cobrar»: se cierra sin llamar.
        val vm2 = armarAlLlegar()
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        vm2.noCobrarElTotalNuevo(); advanceUntilIdleAL()
        assertNull(vm2.cambioDeTotal.value)
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) }
    }

    @Test
    fun sinRespuestaYLaTarjetaYaNoEstaSeCobraDesdePorPagar() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1))) // la relectura ya no trae g1: su folio está en «Por pagar»
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        }
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm.aviso.value)
        assertTrue(vm.porPagar.value?.alLlegar.orEmpty().isEmpty())
        assertEquals(listOf("o1"), vm.porPagar.value?.porPagar?.map { it.orderId })

        // «búscalo en «Por pagar»»: su «Cobrar» de siempre.
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm.cobrarFolio(folioO1); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)

        // La tarjeta sigue y quedó pagado en $0 mientras tanto: otro «Ya llegó» → YA_LLEGO + POR_ENTREGAR.
        val vm2 = armarAlLlegar()
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Entregar("o1", "W4K7", enCero = false)
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("Ya quedó pagado: entrégalo", vm2.aviso.value)
        assertNull(vm2.cobroAbierto.value)
    }

    @Test
    fun desconocidoPideRevisarConElGerente() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Desconocido
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("No sé cómo quedó el pedido W4K7: revisa con el gerente antes de cobrar", vm.aviso.value)
        assertNull(vm.cobroAbierto.value)
    }

    @Test
    fun sinPermisoEscondeYaLlego() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinPermiso
        assertTrue(vm.puedeYaLlego)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("Tu puesto ya no puede cobrar pedidos en línea", vm.aviso.value)
        assertFalse("aunque los permisos del aparato sigan en true", vm.puedeYaLlego)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlego(any(), any(), any()) }

        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.SIN_PERMISO
        assertTrue(vm.puedeCancelarGuardado)
        vm.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Tu puesto ya no puede cancelar pedidos", vm.aviso.value)
        assertFalse(vm.puedeCancelarGuardado)
        vm.cancelarGuardado(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.cancelarGuardado(any()) }

        // Volver a abrir la pantalla los regresa (el SERVIDOR vuelve a decidir).
        vm.descubrirPorPagar()
        assertTrue(vm.puedeYaLlego)
        assertTrue(vm.puedeCancelarGuardado)
    }

    @Test
    fun cambioDeTotalSinRedApagaCobrar() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertTrue(vm.cambioDeTotal.value != null)

        lecturaAL = Result.failure(IOException("sin red"))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertTrue(vm.sinConexion.value)
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlego(any(), any(), any()) }
        assertTrue("el diálogo sigue abierto, en gris", vm.cambioDeTotal.value != null)
    }

    @Test
    fun cancelarGuardadoReleeYAvisa() = runTest(dispatcher) {
        // CANCELADO: se relee.
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.CANCELADO
        val antes = lecturasAL.size
        vm.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertTrue("relee", lecturasAL.size > antes)
        assertFalse(llave in vm.ocupados.value)

        // YA_LLEGO con permisos de cobro: manda «Ya llegó» del MISMO guardado; su folio no está en la página 1 → por su ruta.
        val vm2 = armarAlLlegar()
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.YA_LLEGO
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        coEvery { repo.pedidoEnLinea("o1") } returns Result.success(folioO1)
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm2.cancelarGuardado(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlego("g1", null, null) }
        assertEquals("o1", vm2.cobroAbierto.value?.orderId)
        assertFalse(llave in vm2.ocupados.value)

        // YA_LLEGO y ya se entregó.
        val vm3 = armarAlLlegar()
        vm3.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.YaEntregado
        vm3.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Este pedido ya se entregó", vm3.aviso.value)

        // Sin permisos de cobro: el texto del coordinador, sin llamar «Ya llegó».
        val vm4 = armarAlLlegar(cobrar = false)
        vm4.descubrirPorPagar()
        vm4.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Este pedido ya llegó a caja como folio W4K7. Pide a un gerente que lo revise.", vm4.aviso.value)
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null) } // las de vm2 y vm3, ninguna de vm4

        // Los demás desenlaces de cancelar.
        val vm5 = armarAlLlegar()
        vm5.descubrirPorPagar()
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.CANCELADO_POR_CLIENTA
        vm5.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("La clienta ya lo había cancelado", vm5.aviso.value)
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.VENCIDO
        vm5.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Este pedido ya venció", vm5.aviso.value)
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.YA_NO_ESTA
        vm5.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Este pedido ya no está en la lista", vm5.aviso.value)
    }

    @Test
    fun busquedaVaSiempreAlServidor() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Ana"), guardado("g2", "W9P2", "Luis"), guardado("g5", "W5A5", "Ana"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "ana") } returns
            Result.success(listaAL(listOf(guardado("g1", nombre = "Ana"), guardado("g3", "W3X3", "Ana")), cursor = "c2", coincidencias = 3))
        coEvery { repo.porPagar(false, "alLlegar", "c2", any(), "ana") } returns
            Result.success(listaAL(listOf(guardado("g4", "W4X4", "Ana")), coincidencias = 3))

        vm.buscarFolio("ana"); advanceUntilIdleAL()

        coVerify(exactly = 1) { repo.porPagar(false, "alLlegar", null, any(), "ana") }
        assertEquals(3, vm.coincidenciasAlLlegar.value?.counts?.alLlegarCoincidencias)
        assertEquals("c2", vm.coincidenciasAlLlegar.value?.nextCursors?.alLlegar)
        assertEquals(
            "lo cargado que coincide y lo del SERVIDOR, sin repetir",
            listOf("g1", "g5", "g3"),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )

        vm.cargarMasFolios("alLlegar"); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.porPagar(false, "alLlegar", "c2", any(), "ana") }
        assertEquals(
            listOf("g1", "g5", "g3", "g4"),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )

        vm.buscarFolio("an"); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.porPagar(false, "alLlegar", any(), any(), any()) }
        assertNull(vm.coincidenciasAlLlegar.value)
    }

    @Test
    fun busquedaConTildeNoBorraLoLocal() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "José"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "Jose") } returns Result.success(listaAL(coincidencias = 0))
        vm.buscarFolio("Jose"); advanceUntilIdleAL()
        assertEquals(
            listOf("g1"),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )
    }

    @Test
    fun busquedaLargaSeCortaA60() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val q = io.mockk.slot<String>()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), capture(q)) } returns Result.success(listaAL())
        vm.buscarFolio("  " + "a".repeat(80) + " "); advanceUntilIdleAL()
        assertEquals("a".repeat(60), q.captured)
    }

    @Test
    fun cargarMasDeLaSeccionSinBusquedaSumaGuardados() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1")), cursor = "c2"))
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true }, hayPedidosAbiertos = { true },
            leerPorPagar = { _, seccion, cursor ->
                if (seccion == "alLlegar" && cursor == "c2") Result.success(listaAL(listOf(guardado("g2", "W9P2"))))
                else lecturaAL
            },
        )
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(bandeja())
        vm.descubrirPorPagar()
        vm.cargarMasFolios("alLlegar"); advanceUntilIdleAL()
        assertEquals(listOf("g1", "g2"), vm.porPagar.value?.alLlegar?.map { it.guardadoId })
        assertNull(vm.porPagar.value?.nextCursors?.alLlegar)
    }

    // MARK: - «Se prepara al llegar» · fix r1 (revisión de Task 3)

    @Test
    fun busquedaNuevaNoEnseñaLaAnterior() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Ana"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "ana") } returns
            Result.success(listaAL(listOf(guardado("g3", "W3X3", "Ana")), cursor = "c2", coincidencias = 2))
        vm.buscarFolio("ana"); advanceUntilIdleAL()
        assertEquals("c2", vm.coincidenciasAlLlegar.value?.nextCursors?.alLlegar)

        // «anab»: mientras llega (y si falla) no se enseña lo de «ana», ni «Cargar más» manda «anab» con el cursor de «ana».
        val compuerta = CompletableDeferred<Result<ListaPorPagar>>()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "anab") } coAnswers { compuerta.await() }
        vm.buscarFolio("anab"); runCurrent()
        assertNull(vm.coincidenciasAlLlegar.value)
        vm.cargarMasFolios("alLlegar"); runCurrent()
        coVerify(exactly = 0) { repo.porPagar(false, "alLlegar", "c2", any(), any()) }
        advanceTimeBy(1_000); runCurrent()
        compuerta.complete(Result.failure(IOException("sin red"))); advanceUntilIdleAL()
        assertEquals(
            listOf<String>(),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )
    }

    @Test
    fun trasYaLlegoSeVuelveABuscar() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Ana"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "ana") } returns
            Result.success(listaAL(listOf(guardado("g3", "W3X3", "Ana")), coincidencias = 1))
        vm.buscarFolio("ana"); advanceUntilIdleAL()
        coEvery { repo.yaLlego("g3", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        vm.yaLlego(guardado("g3", "W3X3", "Ana")); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.porPagar(false, "alLlegar", null, any(), "ana") }

        coEvery { repo.cancelarGuardado("g3") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.CANCELADO
        vm.cancelarGuardado(guardado("g3", "W3X3", "Ana")); advanceUntilIdleAL()
        coVerify(exactly = 3) { repo.porPagar(false, "alLlegar", null, any(), "ana") }
    }

    @Test
    fun yaLlegoConOtroCobroAbiertoDiceDondeQuedo() = runTest(dispatcher) {
        val folioO2 = pedido("o2", OnlineOrderStatus.PENDING_ACCEPTANCE, total = 5000, restante = 5000).copy(requiresAcceptance = false)
        lecturaAL = Result.success(listaAL(listOf(guardado()), porPagar = listOf(folioO1, folioO2)))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.saldoDelPedido("o2") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(5000))
        vm.cobrarFolio(folioO2); advanceUntilIdleAL()
        assertEquals("o2", vm.cobroAbierto.value?.orderId)
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")

        vm.yaLlego(guardado()); advanceUntilIdleAL()

        assertEquals("El folio W4K7 ya está en «Por pagar»: cóbralo desde ahí", vm.aviso.value)
        assertEquals("o2", vm.cobroAbierto.value?.orderId)
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun cancelarYaLlegoSinRedAvisaSinConfirmar() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val compuerta = CompletableDeferred<com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado>()
        coEvery { repo.cancelarGuardado("g1") } coAnswers { compuerta.await() }
        vm.cancelarGuardado(guardado()); runCurrent()
        lecturaAL = Result.failure(IOException("sin red"))
        vm.reintentarFolios(); runCurrent()
        assertTrue(vm.sinConexion.value)
        compuerta.complete(com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.YA_LLEGO); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.yaLlego(any(), any(), any()) }
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm.aviso.value)
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun cancelarYaLlegoSinPermisoDeCobroRelee() = runTest(dispatcher) {
        val vm = armarAlLlegar(cobrar = false)
        vm.descubrirPorPagar()
        coEvery { repo.cancelarGuardado("g1") } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.YA_LLEGO
        val antes = lecturasAL.size
        vm.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("Este pedido ya llegó a caja como folio W4K7. Pide a un gerente que lo revise.", vm.aviso.value)
        assertTrue("relee", lecturasAL.size > antes)
    }

    @Test
    fun rechazoNoEnseñaElTextoDelServidor() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Rechazo("Validation error: body.x")
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("No se pudo abrir el pedido W4K7: intenta de nuevo", vm.aviso.value)
    }

    @Test
    fun sinSeccionNoSeBuscaEnElServidor() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL())
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        vm.buscarFolio("ana"); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.porPagar(any(), "alLlegar", any(), any(), any()) }
        assertNull(vm.coincidenciasAlLlegar.value)
    }

    // MARK: - «Se prepara al llegar» · Codex r1

    @Test
    fun sinRedYSinCopiaTrasCobrarAvisaSinConfirmar() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.failure(IOException("sin red"))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm.cobroAbierto.value)
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm.aviso.value)
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun cobrarManualNoSeAdelantaMientrasYaLlegoAbre() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            compuertaAL = CompletableDeferred()
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm.yaLlego(guardado()); runCurrent()
        assertTrue("«Ya llegó» sigue en curso", llave in vm.ocupados.value)
        vm.cobrarFolio(folioO1); runCurrent()
        compuertaAL!!.complete(Unit); compuertaAL = null
        advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        coVerify(exactly = 1) { repo.saldoDelPedido("o1") }
        assertFalse("o1" in vm.ocupados.value)
        assertFalse(llave in vm.ocupados.value)
    }

    @Test
    fun elSondeoRepiteLaBusqueda() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Luis"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns
            Result.success(listaAL(listOf(guardado("g3", "W3X3", "Ana")), coincidencias = 1))
        vm.buscarFolio("W3X"); advanceUntilIdleAL()
        assertEquals(listOf("g3"), vm.coincidenciasAlLlegar.value?.alLlegar?.map { it.guardadoId })

        // Otra caja lo convirtió: la siguiente lectura normal también vuelve a buscar.
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns Result.success(listaAL(coincidencias = 0))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertEquals(emptyList<String>(), vm.coincidenciasAlLlegar.value?.alLlegar?.map { it.guardadoId })
    }

    // MARK: - «Se prepara al llegar» · Codex r2 (un solo «Ya llegó» a la vez)

    @Test
    fun dosYaLlegoALaVezSoloSaleUno() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1"), guardado("g2", "W9P2"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val compuerta = CompletableDeferred<com.avoqado.pos.onlineorders.domain.ResultadoYaLlego>()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers { compuerta.await() }
        vm.yaLlego(guardado("g1")); runCurrent()
        vm.yaLlego(guardado("g2", "W9P2")); runCurrent()
        vm.cancelarGuardado(guardado("g2", "W9P2")); runCurrent()
        coVerify(exactly = 0) { repo.yaLlego("g2", any(), any()) }
        coVerify(exactly = 0) { repo.cancelarGuardado(any()) }
        assertTrue(com.avoqado.pos.onlineorders.presentation.hayYaLlegoEnCurso(vm.ocupados.value))
        compuerta.complete(com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo); advanceUntilIdleAL()
        assertFalse(com.avoqado.pos.onlineorders.presentation.hayYaLlegoEnCurso(vm.ocupados.value))
    }

    @Test
    fun cobrarManualApagadoMientrasYaLlego() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g2", "W9P2")), porPagar = listOf(folioO1)))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val compuerta = CompletableDeferred<com.avoqado.pos.onlineorders.domain.ResultadoYaLlego>()
        coEvery { repo.yaLlego("g2", null, null) } coAnswers { compuerta.await() }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm.yaLlego(guardado("g2", "W9P2")); runCurrent()
        vm.cobrarFolio(folioO1); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.saldoDelPedido("o1") }
        assertNull(vm.cobroAbierto.value)
        compuerta.complete(com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo); advanceUntilIdleAL()
        vm.cobrarFolio(folioO1); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
    }

    @Test
    fun dialogoDeOtroGuardadoNoConfirma() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1"), guardado("g2", "W9P2"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("90.00", "80.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g2", null, null) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("70.00", "75.00", listOf("CUPON"), false)
        vm.yaLlego(guardado("g1")); advanceUntilIdleAL()
        val visto = vm.cambioDeTotal.value!!
        vm.yaLlego(guardado("g2", "W9P2")); advanceUntilIdleAL()
        assertEquals("g2", vm.cambioDeTotal.value?.guardado?.guardadoId)

        // El botón todavía enseñaba la cotización de g1: no confirma la de g2 (ni la de g1, que ya no es la vigente).
        vm.cobrarConElTotalNuevo(visto); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.yaLlego("g2", "75.00", any()) }
        coVerify(exactly = 0) { repo.yaLlego("g1", "80.00", any()) }
        assertEquals("g2", vm.cambioDeTotal.value?.guardado?.guardadoId)
    }

    @Test
    fun avisoDeEfectivoPorRevisarGanaAlDeSinConfirmar() = runTest(dispatcher) {
        val vm = armarAlLlegar(efectivo = com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR)
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(TextosPedidosEnLinea.COBRO_EN_EFECTIVO_POR_REVISAR, vm.aviso.value)

        // Ya pagado (saldo 0): su aviso también gana.
        val vm2 = armarAlLlegar()
        vm2.descubrirPorPagar()
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(0))
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertTrue(vm2.aviso.value != null && vm2.aviso.value != TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA)
    }

    @Test
    fun busquedaFallidaConservaLoQueContestoParaEsaQ() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Luis"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns
            Result.success(listaAL(listOf(guardado("g3", "W3X3", "Ana"), guardado("g4", "W3X4", "Ana"), guardado("g5", "W3X5", "Ana")), coincidencias = 3))
        vm.buscarFolio("W3X"); advanceUntilIdleAL()

        // Otra caja convirtió W3X3 (la lista normal ya lo trae en «Por pagar»), W3X5 ya no está en la sección (completa) y la búsqueda
        // falla. Rumbo A: la caja no depura por su cuenta; se queda lo último del SERVIDOR para esa `q` (su «Ya llegó» lo decide él).
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Luis"), guardado("g4", "W3X4", "Ana")),
            porPagar = listOf(folioO1.copy(orderNumber = "W3X3"))))
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns Result.failure(IOException("sin red"))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertEquals(listOf("g3", "g4", "g5"), vm.coincidenciasAlLlegar.value?.alLlegar?.map { it.guardadoId })
    }

    @Test
    fun permisoQuitadoEnLaEsperaDiceSinPermiso() = runTest(dispatcher) {
        var puede = true
        val vm = armarAlLlegar(permisoCobrar = { puede })
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            puede = false // le quitan el permiso mientras espera
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm.cobroAbierto.value)
        assertEquals("nunca el de sin confirmar: otro toque no haría nada", TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO, vm.aviso.value)
        assertFalse(llave in vm.ocupados.value)
        assertFalse("o1" in vm.ocupados.value)

        // Sin respuesta y sin permiso: tampoco el de sin confirmar.
        puede = true
        val vm2 = armarAlLlegar(permisoCobrar = { puede })
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            puede = false
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        }
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO, vm2.aviso.value)
    }

    @Test
    fun permisoQuitadoConElCambioDeTotalAbiertoDiceSinPermisoYCierra() = runTest(dispatcher) {
        // Codex r4: le quitan el permiso con «Cobrar $90.00» a la vista: el toque no se queda en silencio.
        var puede = true
        val vm = armarAlLlegar(permisoCobrar = { puede })
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null) } returns cambio
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)

        puede = false
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertNull("el diálogo se cierra", vm.cambioDeTotal.value)
        assertEquals(TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO, vm.aviso.value)
        coVerify(exactly = 0) { repo.yaLlego("g1", "90.00", any()) }
        assertNull(vm.cobroAbierto.value)
    }

    // MARK: - «Se prepara al llegar» · Rumbo A (founder, 5-dic): el SERVIDOR es la única verdad del guardado; la caja no recuerda nada

    /** El aviso de toda salida sin confirmar de «Ya llegó» (el texto exacto: tocar «Ya llegó» otra vez es seguro, es idempotente). */
    private val sinConfirmar = "No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por pagar»"

    @Test
    fun sinRespuestaAvisaYElSiguienteToqueVaSinCuerpoAlMismoGuardado() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()

        assertEquals(sinConfirmar, vm.aviso.value)
        assertTrue("nada en curso: la tarjeta vuelve a tener «Ya llegó»", vm.ocupados.value.isEmpty())
        val tarjeta = vm.porPagar.value!!.alLlegar.single()
        assertTrue(
            com.avoqado.pos.onlineorders.presentation.yaLlegoHabilitado(tarjeta, vm.puedeYaLlego, vm.sinConexion.value, ocupado = false),
        )
        // «Entendido» lo cierra y no queda nada por revisar: volver a la pantalla no lo repone.
        vm.cerrarAviso()
        val sondeo = launch { vm.mientrasSeVe() }
        runCurrent()
        assertNull(vm.aviso.value)
        sondeo.cancel()

        // Otro toque en la misma tarjeta: el MISMO guardado, sin cuerpo; contesta el SERVIDOR.
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null) }
        coVerify(exactly = 2) { repo.yaLlego(any(), any(), any()) }
        assertEquals("Este pedido se canceló", vm.aviso.value)
    }

    @Test
    fun cobrarConfirmadoConRespuestaPerdidaElSiguienteVaSinCuerpo() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals(sinConfirmar, vm.aviso.value)
        assertNull(vm.cambioDeTotal.value)

        // «Ya llegó» otra vez: sin cuerpo (la caja no recuerda lo confirmado). El SERVIDOR vuelve a cotizar: otra vez el diálogo.
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null) }
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) }
        assertEquals("nunca se cobra sin confirmar", cambio, vm.cambioDeTotal.value?.cambio)
        assertNull(vm.cobroAbierto.value)

        // Si la cuenta sí nació con el «Cobrar $90.00» perdido, el SERVIDOR contesta YA_LLEGO + POR_PAGAR: se abre ese folio.
        vm.noCobrarElTotalNuevo()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(9000))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        assertEquals(9000, vm.cobroAbierto.value?.saldoCents)
        coVerify(exactly = 3) { repo.yaLlego("g1", null, null) }
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS")) }
    }

    @Test
    fun cuentaNacidaConFolioIlegibleAvisaSinConfirmar() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL()) // la relectura no trae o1
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.pedidoEnLinea("o1") } returns Result.failure(IOException("sin red"))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm.cobroAbierto.value)
        assertEquals(sinConfirmar, vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())

        // Volver a tocar «Ya llegó» es seguro: el SERVIDOR contesta el MISMO folio y esta vez se lee.
        coEvery { repo.pedidoEnLinea("o1") } returns Result.success(folioO1)
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("o1", vm.cobroAbierto.value?.orderId)
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null) }
    }

    @Test
    fun alTerminarSinAbrirElAvisoDeReintentoPasaASinConfirmarYElEspecificoSeQueda() = runTest(dispatcher) {
        // Aviso de reintento (no se pudo leer el saldo): el aviso de sin confirmar.
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7")
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.failure(IllegalStateException("500"))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm.cobroAbierto.value)
        assertEquals(sinConfirmar, vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())

        // Aviso específico (efectivo de este aparato por revisar): se queda; no lo tapa el de sin confirmar.
        val vm2 = armarAlLlegar(efectivo = com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR)
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        vm2.descubrirPorPagar()
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm2.cobroAbierto.value)
        assertEquals(TextosPedidosEnLinea.COBRO_EN_EFECTIVO_POR_REVISAR, vm2.aviso.value)
        assertTrue(vm2.ocupados.value.isEmpty())
    }

    @Test
    fun guardadoHalladoSoloPorElServidorSigueTrasUnaBusquedaFallida() = runTest(dispatcher) {
        // Codex r3 #3: la lista normal (completa, sin más páginas) es de antes de que existiera g3.
        lecturaAL = Result.success(listaAL(listOf(guardado("g1", nombre = "Luis"))))
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns
            Result.success(listaAL(listOf(guardado("g3", "W3X3", "Ana")), coincidencias = 1))
        vm.buscarFolio("W3X"); advanceUntilIdleAL()
        assertEquals(
            listOf("g3"),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )

        // La búsqueda del sondeo no contesta y la lista normal sigue sin g3: la coincidencia se queda.
        coEvery { repo.porPagar(false, "alLlegar", null, any(), "W3X") } returns Result.failure(IOException("sin red"))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertEquals(
            listOf("g3"),
            com.avoqado.pos.onlineorders.presentation.guardadosAVer(vm.porPagar.value, vm.coincidenciasAlLlegar.value, vm.busqueda.value).map { it.guardadoId },
        )
    }

    @Test
    fun volverALaAppTrasSinRespuestaNoReponeElAviso() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(sinConfirmar, vm.aviso.value)

        // La app va a segundo plano y vuelve: nada que reponer (la tarjeta sigue con su «Ya llegó», o el folio ya está en «Por pagar»).
        val sondeo = launch { vm.mientrasSeVe() }
        runCurrent()
        assertNull(vm.aviso.value)
        sondeo.cancel()
    }

    @Test
    fun ningunaSalidaSinConfirmarInvitaACobrarComoVentaNueva() = runTest(dispatcher) {
        // Codex r3 #1: «cóbralo como venta nueva» sólo sale de un desenlace del SERVIDOR, nunca de un fallo de la caja.
        assertFalse(sinConfirmar.contains("venta"))
        assertEquals(sinConfirmar, TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA)
        assertEquals(
            sinConfirmar,
            com.avoqado.pos.onlineorders.presentation.textoDeDesenlace(com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta, "W4K7"),
        )
    }

    // MARK: - Permisos 4e-1 (hz:1c2e2347:D7): la cajera ve las acciones y el gerente autoriza con su PIN atado al folio

    /** El teclado del gerente: anota cada vez que se abre; contesta lo que haya en [respuestas] o «tokN» (N = cuántas van). */
    private inner class Teclado {
        val pedidos = mutableListOf<Triple<String, String, String>>()
        val respuestas = ArrayDeque<String?>()
        var compuerta: CompletableDeferred<String?>? = null
        suspend fun pedir(permiso: String, llave: String, contexto: String): String? {
            pedidos += Triple(permiso, llave, contexto)
            compuerta?.let { return it.await() }
            return if (respuestas.isEmpty()) "tok${pedidos.size}" else respuestas.removeFirst()
        }
    }

    private val teclado = Teclado()
    private var personaActual: String? = "cajera-1"
    private var generacionActual = 1L
    private val recordadas = mutableListOf<Triple<String, String, String>>()
    private val orden = mutableListOf<String>()

    private fun armarConPin(
        actualizar: Boolean = false,
        cancelar: Boolean = false,
        cobrar: Boolean = true,
        pin: Boolean = true,
        permisoActualizar: () -> Boolean = { actualizar },
    ): OnlineOrdersViewModel {
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(bandeja(pedido("o1", OnlineOrderStatus.ACCEPTED)))
        return OnlineOrdersViewModel(
            repositorio = repo,
            permisoActualizar = permisoActualizar,
            permisoCancelar = { cancelar },
            tienePlan = { true },
            hayPedidosAbiertos = { true },
            permisoCobrar = { cobrar },
            leerPorPagar = { _, seccion, _ -> lecturasAL += seccion; compuertaAL?.await(); lecturaAL },
            pinPrendido = { pin },
            pedirPin = teclado::pedir,
            persona = { personaActual },
            generacion = { generacionActual },
            recordarAutorizacionDeComanda = { o, p, t -> recordadas += Triple(o, p, t); orden += "recordar" },
            sondearFoliosDelVigilante = { sondeosDeFolios++ },
            adelantadoAqui = { orden += "apuntar ${it.orderId}" },
            llegoAqui = { orden += "apuntar ${it.orderId}" },
            quedoRegistrada = { orden += "registrar $it" },
            noSeAdelanto = { orden += "desapuntar $it" },
        )
    }

    @Test
    fun `P1 sin orders update Listo pide el PIN atado al pedido y manda su token`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.ready("o1", any(), any()) } returns AccionResultado.Hecho
        assertFalse(vm.puedeActualizar)
        assertTrue(vm.muestraAccionesDePedido)

        vm.marcarListo("o1"); advanceUntilIdleAL()

        assertEquals(listOf("orders:update" to "pedido-en-linea:listo:o1"), teclado.pedidos.map { it.first to it.second })
        coVerify(exactly = 1) { repo.ready("o1", "tok1", 1L) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 con orders update no pide PIN y manda sin token`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        coEvery { repo.ready("o1") } returns AccionResultado.Hecho
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertTrue(teclado.pedidos.isEmpty())
        coVerify(exactly = 1) { repo.ready("o1", null, null) }
    }

    @Test
    fun `P1 sin red no pide PIN y dice que hace falta conexion`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar(); advanceUntilIdleAL()
        assertTrue(vm.sinConexion.value)

        vm.marcarListo("o1"); advanceUntilIdleAL()

        assertEquals("Necesitas conexión para pedir autorización", vm.aviso.value)
        assertTrue(teclado.pedidos.isEmpty())
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 el gerente cierra el teclado y no se manda nada`() = runTest(dispatcher) {
        val vm = armarConPin()
        teclado.respuestas.addLast(null)
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals(1, teclado.pedidos.size)
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        assertNull(vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 dos toques rapidos abren un solo teclado`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.ready("o1", any(), any()) } returns AccionResultado.Hecho
        val compuerta = CompletableDeferred<String?>()
        teclado.compuerta = compuerta
        vm.marcarListo("o1"); runCurrent()
        assertTrue("la llave entra antes de esperar al gerente", "o1" in vm.ocupados.value)
        vm.marcarListo("o1"); runCurrent()
        assertEquals(1, teclado.pedidos.size)
        compuerta.complete("tok1"); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.ready(any(), any(), any()) }
    }

    @Test
    fun `P1 respuesta perdida y segundo toque de la misma persona reusa el token aunque recupero el permiso`() = runTest(dispatcher) {
        var permiso = false
        val vm = armarConPin(permisoActualizar = { permiso })
        coEvery { repo.ready("o1", any(), any()) } returnsMany
            listOf(AccionResultado.SinConexion, AccionResultado.Hecho, AccionResultado.Hecho)
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals(TextosPedidosEnLinea.REINTENTA, vm.aviso.value)

        permiso = true // en la espera le devolvieron el permiso: el PIN guardado se manda igual
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals(1, teclado.pedidos.size)
        coVerify(exactly = 2) { repo.ready("o1", "tok1", 1L) }

        // «Hecho» lo olvidó: sin el permiso, el siguiente toque pide otro PIN.
        permiso = false
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.ready("o1", "tok2", 1L) }
    }

    @Test
    fun `P1 confirmando pago conserva el PIN y el segundo toque lo reusa`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.reject("o1", "TOO_BUSY", null, any(), any()) } returnsMany
            listOf(AccionResultado.ConfirmandoPago("Se está confirmando el pago"), AccionResultado.Hecho)
        vm.rechazar("o1", "TOO_BUSY"); advanceUntilIdleAL()
        vm.rechazar("o1", "TOO_BUSY"); advanceUntilIdleAL()
        assertEquals(listOf("pedido-en-linea:rechazar:o1"), teclado.pedidos.map { it.second })
        coVerify(exactly = 2) { repo.reject("o1", "TOO_BUSY", null, "tok1", 1L) }
    }

    @Test
    fun `P1 PinNoSirve dice el texto del SERVIDOR deja el boton y el siguiente toque pide otro PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.ready("o1", any(), any()) } returnsMany
            listOf(AccionResultado.PinNoSirve("Ese PIN ya no autoriza esta acción"), AccionResultado.Hecho)
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals("Ese PIN ya no autoriza esta acción", vm.aviso.value)
        assertTrue(vm.muestraAccionesDePedido)

        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.ready("o1", "tok2", 1L) }
    }

    @Test
    fun `P1 otra persona entra entre los dos toques y se pide otro PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.ready("o1", any(), any()) } returnsMany listOf(AccionResultado.SinConexion, AccionResultado.Hecho)
        vm.marcarListo("o1"); advanceUntilIdleAL()

        personaActual = "cajera-2"
        generacionActual = 2L
        vm.marcarListo("o1"); advanceUntilIdleAL()

        assertEquals(2, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.ready("o1", "tok1", 1L) }
        coVerify(exactly = 1) { repo.ready("o1", "tok2", 2L) }
    }

    @Test
    fun `P1 con el PIN de gerente apagado todo se ve como hoy`() = runTest(dispatcher) {
        val vm = armarConPin(pin = false)
        assertFalse(vm.muestraAccionesDePedido)
        assertFalse(vm.muestraCancelar)
        assertFalse(vm.muestraYaLlego)
        assertFalse(vm.muestraCancelarGuardado)
        vm.marcarListo("o1"); advanceUntilIdleAL()
        vm.cancelar("o1"); advanceUntilIdleAL()
        assertTrue(teclado.pedidos.isEmpty())
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        coVerify(exactly = 0) { repo.cancel(any(), any(), any()) }

        // Prendido: las cuatro se ven aunque falten los permisos propios.
        val vm2 = armarConPin(pin = true)
        assertTrue(vm2.muestraAccionesDePedido)
        assertTrue(vm2.muestraCancelar)
        assertTrue(vm2.muestraYaLlego)
        assertTrue(vm2.muestraCancelarGuardado)
    }

    @Test
    fun `P1 Cancelar folio pide el PIN de orders cancel-unpaid`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        coEvery { repo.cancel("o1", any(), any()) } returns AccionResultado.Hecho
        vm.cancelar("o1"); advanceUntilIdleAL()
        assertEquals(listOf("orders:cancel-unpaid" to "pedido-en-linea:cancelar:o1"), teclado.pedidos.map { it.first to it.second })
        coVerify(exactly = 1) { repo.cancel("o1", "tok1", 1L) }
    }

    @Test
    fun `P1 Ya llego y Cancelar pedido sin permiso propio llegan al repositorio con su token`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("orders:update" to "pedido-guardado:ya-llego:g1:t-:q-", teclado.pedidos[0].let { it.first to it.second })
        coVerify(exactly = 1) { repo.yaLlego("g1", null, null, "tok1", 1L) }

        coEvery { repo.cancelarGuardado("g1", any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.CANCELADO
        vm.cancelarGuardado(guardado()); advanceUntilIdleAL()
        assertEquals("orders:cancel-unpaid" to "pedido-guardado:cancelar:g1", teclado.pedidos[1].let { it.first to it.second })
        coVerify(exactly = 1) { repo.cancelarGuardado("g1", "tok2", 1L) }
        assertEquals(TextosPedidosEnLinea.CANCELADO, vm.aviso.value)
    }

    @Test
    fun `P1 Cobrar 90 con PIN y respuesta perdida vuelve a abrir ESE dialogo y reusa su token`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), any(), any()) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals("pedido-guardado:ya-llego:g1:t9000:qPUNTOS", teclado.pedidos[1].second)
        assertNull(vm.cambioDeTotal.value)
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm.aviso.value)

        // El siguiente «Ya llegó» de la misma persona vuelve a abrir ESE diálogo, sin mandar nada.
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)
        coVerify(exactly = 1) { repo.yaLlego("g1", null, null, any(), any()) }

        // Al confirmarlo, el MISMO token y ningún PIN nuevo.
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), any(), any()) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)
        coVerify(exactly = 2) { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), "tok2", 1L) }

        // La respuesta definitiva lo olvidó: «Ya llegó» va sin cuerpo (y con otro PIN).
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null, any(), any()) }
    }

    @Test
    fun `P1 No cobrar olvida el total confirmado con PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), any(), any()) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)

        vm.noCobrarElTotalNuevo()
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null, any(), any()) }
    }

    @Test
    fun `P1 Cobrar 90 con PIN y respuesta 2xx incompleta reabre ESE dialogo y reusa su token`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), any(), any()) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Desconocido
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)

        // El siguiente «Ya llegó» vuelve a abrir ESE diálogo, sin mandar nada.
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)
        coVerify(exactly = 1) { repo.yaLlego("g1", null, null, any(), any()) }

        // Al confirmarlo, el MISMO token y ningún PIN nuevo.
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)
        coVerify(exactly = 2) { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), "tok2", 1L) }
    }

    @Test
    fun `P1 No cobrar tambien olvida el PIN de ESE total y el mismo Cobrar vuelve a pedirlo`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        val cambio = com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns cambio
        coEvery { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), any(), any()) } returns
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals(2, teclado.pedidos.size)

        // El siguiente «Ya llegó» vuelve a abrir ESE diálogo (sin mandar nada) y la persona toca «No cobrar».
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(cambio, vm.cambioDeTotal.value?.cambio)
        assertEquals(2, teclado.pedidos.size)
        // «No cobrar» olvida el total y su PIN: el mismo «Cobrar $90.00» pide otro PIN, no reusa el token viejo.
        vm.noCobrarElTotalNuevo()
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(3, teclado.pedidos.size)
        vm.cobrarConElTotalNuevo(vm.cambioDeTotal.value!!); advanceUntilIdleAL()
        assertEquals("pedido-guardado:ya-llego:g1:t9000:qPUNTOS", teclado.pedidos[3].second)
        assertEquals(4, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), "tok2", 1L) }
        coVerify(exactly = 1) { repo.yaLlego("g1", "90.00", listOf("PUNTOS"), "tok4", 1L) }
    }

    @Test
    fun `P1 Ya llego con PIN y respuesta 2xx incompleta conserva el PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Desconocido
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNotNull(vm.aviso.value)
        // El siguiente toque reusa el MISMO PIN: no se pide otro.
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(1, teclado.pedidos.size)
        coVerify(exactly = 2) { repo.yaLlego("g1", null, null, "tok1", 1L) }
    }

    @Test
    fun `P1 cambia la sesion con el teclado abierto y no se manda nada`() = runTest(dispatcher) {
        val vm = armarConPin()
        val compuerta = CompletableDeferred<String?>()
        teclado.compuerta = compuerta
        vm.marcarListo("o1"); runCurrent()
        generacionActual = 2L
        personaActual = "cajera-2"
        compuerta.complete("tok1"); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.ready(any(), any(), any()) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 cambia la sesion con la peticion en camino y la respuesta se descarta con sus PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        val respuesta = CompletableDeferred<AccionResultado>()
        coEvery { repo.ready("o1", any(), any()) } coAnswers { respuesta.await() }
        vm.marcarListo("o1"); runCurrent()
        coVerify(exactly = 1) { repo.ready("o1", "tok1", 1L) }

        // Sale y vuelve a entrar la misma persona: otra sesión.
        generacionActual = 2L
        respuesta.complete(AccionResultado.SinConexion); advanceUntilIdleAL()
        assertNull("la respuesta de la sesión anterior no se pinta", vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())

        coEvery { repo.ready("o1", any(), any()) } returns AccionResultado.Hecho
        vm.marcarListo("o1"); advanceUntilIdleAL()
        assertEquals("el PIN de la sesión anterior se tiró", 2, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.ready("o1", "tok2", 2L) }
    }

    @Test
    fun `P1 Ya llego con PIN y respuesta perdida avisa sin confirmar nunca sin permiso`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA, vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 aceptar con PIN recuerda la autorizacion de la comanda antes de mandar`() = runTest(dispatcher) {
        val vm = armarConPin()
        coEvery { repo.accept("p1", 15, any(), any()) } coAnswers { orden += "aceptar"; AccionResultado.SinConexion }
        vm.aceptar("p1", 15); advanceUntilIdleAL()
        assertEquals(listOf("recordar", "aceptar"), orden)
        assertEquals(listOf(Triple("p1", "cajera-1", "tok1")), recordadas)
        assertEquals("pedido-en-linea:aceptar:p1", teclado.pedidos.single().second)
        coVerify(exactly = 1) { repo.accept("p1", 15, "tok1", 1L) }

        // Sin PIN (tiene el permiso): nada que recordar.
        val vm2 = armarConPin(actualizar = true)
        coEvery { repo.accept("p2", 15) } returns AccionResultado.Hecho
        vm2.aceptar("p2", 15); advanceUntilIdleAL()
        assertEquals(1, recordadas.size)
    }

    @Test
    fun `P1 Ya llego con PIN que no puede cobrar aqui deja el folio en Por pagar y lo dice`() = runTest(dispatcher) {
        // El SERVIDOR dice que esta caja no cobra (puedeCobrar=false).
        val vm = armarConPin()
        vm.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = false)
        }
        coEvery { repo.saldoDelPedido("o1") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertNull(vm.cobroAbierto.value)
        assertEquals("El folio W4K7 ya está en «Por pagar»: lo cobra alguien con permiso de cobrar", vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())
        coVerify(exactly = 0) { repo.saldoDelPedido(any()) }

        // El SERVIDOR dice que sí, pero esta caja no tiene sus permisos propios de cobrar: el mismo aviso, no el de sin confirmar.
        lecturaAL = Result.success(listaAL(listOf(guardado())))
        val vm2 = armarConPin(actualizar = true, cobrar = false)
        vm2.descubrirPorPagar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } coAnswers {
            lecturaAL = Result.success(listaAL(porPagar = listOf(folioO1)))
            com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = true)
        }
        vm2.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("payments:create", teclado.pedidos.last().first)
        assertNull(vm2.cobroAbierto.value)
        assertEquals("El folio W4K7 ya está en «Por pagar»: lo cobra alguien con permiso de cobrar", vm2.aviso.value)
    }

    // MARK: - «Ya llegó» de uno que se queda esperando la salida de su clase (hz:a5bfc2b4:D1)

    /** Se prepara solo el 22 de octubre a las 08:45 del negocio; la bandeja dice que en el SERVIDOR son las 04:00 de ese día. */
    private val enEspera = ResultadoYaLlego.EnEspera(Instant.parse("2026-10-22T14:45:00Z"))

    @Test
    fun `P1 Ya llego de uno pagado que espera dice cuando sale y ni cobra ni manda a entregarlo`() = runTest(dispatcher) {
        val vm = armarAlLlegar()
        vm.refrescar()
        val lecturas = lecturasAL.size
        coEvery { repo.yaLlego("g1", null, null) } coAnswers {
            lecturaAL = Result.success(listaD661(porEntregar = listOf(deSalida()))) // ya pagado, espera su hora en «Por entregar»
            enEspera
        }
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("Pagado · sale sola a las 08:45", vm.aviso.value)
        assertNull(vm.cobroAbierto.value)
        assertTrue("relee la lista", lecturasAL.size > lecturas)
        assertTrue(vm.porPagar.value!!.alLlegar.isEmpty())
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 con el PIN de un gerente dice lo mismo y ese PIN ya no se reusa`() = runTest(dispatcher) {
        val vm = armarConPin()
        vm.refrescar()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns enEspera
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("Pagado · sale sola a las 08:45", vm.aviso.value)
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals("ya se supo cómo quedó: otro toque pide otro PIN", 2, teclado.pedidos.size)
    }

    // MARK: - «Preparar ya» uno pagado que espera la hora de su salida (hz:a5bfc2b4:D1)

    /** Con [espera], como lo trae «Por entregar» antes de su hora; sin ella, ya suelto: el mismo estado y sin su salida. */
    private fun deSalida(espera: Boolean = true) = pedido("e1", OnlineOrderStatus.ACCEPTED, restante = 0, pago = "PAID").copy(
        requiresAcceptance = false, esDeSalida = true,
        salida = SalidaDeClase(Instant.parse("2026-10-22T15:00:00Z"), "Yoga", sale = Instant.parse("2026-10-22T14:45:00Z")).takeIf { espera },
    )

    private fun laListaTrae(vararg porEntregar: OnlineOrder) { lecturaAL = Result.success(listaD661(porEntregar = porEntregar.toList())) }

    /** Lo que se pinta en «Por entregar»: cada folio y si todavía espera. */
    private fun aLaVista(vm: OnlineOrdersViewModel) =
        sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar.map { it.orderId to (it.salida != null) }

    @Test
    fun `P1 Preparar ya pide su propio PIN, despierta al vigilante y ese PIN no se guarda para la comanda`() = runTest(dispatcher) {
        val vm = armarConPin()
        laListaTrae(deSalida())
        vm.refrescar()
        coEvery { repo.prepararYa("e1", any(), any()) } returns AccionResultado.Hecho

        vm.prepararYa(deSalida()); advanceUntilIdleAL()

        assertEquals(listOf(Triple("orders:update", "pedido-en-linea:preparar:e1", "Preparar ya el pedido e1")), teclado.pedidos)
        coVerify(exactly = 1) { repo.prepararYa("e1", "tok1", 1L) }
        assertEquals("e1 se está preparando", vm.aviso.value)
        assertEquals("el vigilante relee y saca el papel", 1, sondeosDeFolios)
        assertTrue("el SERVIDOR no lo acepta para imprimir", recordadas.isEmpty())
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 Preparar ya con la respuesta perdida no se da por hecho y al repetir manda el mismo PIN`() = runTest(dispatcher) {
        val vm = armarConPin()
        laListaTrae(deSalida())
        vm.refrescar()
        coEvery { repo.prepararYa("e1", any(), any()) } returnsMany listOf(AccionResultado.SinConexion, AccionResultado.Hecho)

        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals("Reintenta cuando vuelva la conexión", vm.aviso.value)
        assertEquals("sigue a la vista, con su botón", listOf("e1" to true), aLaVista(vm))

        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals(1, teclado.pedidos.size)
        coVerify(exactly = 2) { repo.prepararYa("e1", "tok1", 1L) }
        assertEquals("e1 se está preparando", vm.aviso.value)
    }

    @Test
    fun `P1 dos toques seguidos de Preparar ya mandan una sola peticion`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        val respuesta = CompletableDeferred<AccionResultado>()
        coEvery { repo.prepararYa("e1", any(), any()) } coAnswers { respuesta.await() }
        vm.prepararYa(deSalida()); runCurrent()
        vm.prepararYa(deSalida()); runCurrent()
        assertTrue("e1" in vm.ocupados.value)
        respuesta.complete(AccionResultado.Hecho); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.prepararYa("e1", null, null) }
        assertTrue("con su permiso no pide PIN", teclado.pedidos.isEmpty())
    }

    /** Así, si su papel no sale en esta caja, se avisa aunque la respuesta se haya perdido. */
    @Test
    fun `P1 lo adelantado aqui se apunta antes de mandarlo y no si el gerente cierra el teclado`() = runTest(dispatcher) {
        val vm = armarConPin()
        laListaTrae(deSalida())
        vm.refrescar()
        coEvery { repo.prepararYa("e1", any(), any()) } coAnswers { orden += "mandar"; AccionResultado.SinConexion }
        teclado.respuestas += null
        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertTrue("no se mandó nada", orden.isEmpty())

        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals(listOf("apuntar e1", "mandar"), orden)
    }

    /** Si no, esa caja diría a los 45 s que «no salió» uno que sigue esperando su hora. Sin respuesta pudo haberse hecho: se queda apuntado. */
    @Test
    fun `P1 si el SERVIDOR contesta que no, ya no se cuenta como adelantado aqui`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        laListaTrae(deSalida())
        vm.refrescar()
        for ((resultado, seDesapunta) in listOf(
            AccionResultado.Error("Devuelto: este pedido ya no se prepara.") to true,
            AccionResultado.YaNoDisponible(OnlineOrderStatus.CANCELLED_BY_STAFF) to true,
            AccionResultado.SinConexion to false,
            AccionResultado.Error("Internal").apply { sinSaber = true } to false,
            AccionResultado.PinNoSirve("Ese PIN ya no autoriza esta acción") to false,
            AccionResultado.Hecho to false,
        )) {
            orden.clear()
            coEvery { repo.prepararYa("e1", any(), any()) } returns resultado
            vm.prepararYa(deSalida()); advanceUntilIdleAL()
            assertEquals("$resultado", listOfNotNull("apuntar e1", "desapuntar e1".takeIf { seDesapunta }), orden)
        }
    }

    @Test
    fun `P1 el adelantado se ve ya suelto aunque la lista lo traiga esperando y una sola vez cuando llega la buena`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        laListaTrae(deSalida())
        vm.refrescar()
        coEvery { repo.prepararYa("e1", any(), any()) } returns AccionResultado.Hecho
        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals("a la vista y ya sin su botón", listOf("e1" to false), aLaVista(vm))

        laListaTrae(deSalida(espera = false))
        vm.refrescar()
        assertEquals(listOf("e1" to false), aLaVista(vm))
        assertTrue("la lista ya lo dice sola", vm.ocultos.value.isEmpty())

        // Otro aparato lo adelantó un segundo antes: esta caja ya leyó la lista nueva cuando el SERVIDOR contesta que ya estaba.
        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals("nunca se esconde uno que toca entregar", listOf("e1" to false), aLaVista(vm))
    }

    @Test
    fun `P1 Listo o Entregado de uno adelantado lo quitan aunque una lista atrasada lo traiga esperando o suelto`() = runTest(dispatcher) {
        coEvery { repo.prepararYa("e1", any(), any()) } returns AccionResultado.Hecho
        coEvery { repo.ready("e1", any(), any()) } returns AccionResultado.Hecho
        coEvery { repo.delivered("e1", any(), any()) } returns AccionResultado.Hecho
        for (accion in listOf<(OnlineOrdersViewModel) -> Unit>({ it.marcarListo("e1") }, { it.entregarFolio(deSalida(espera = false)) })) {
            val vm = armarConPin(actualizar = true)
            laListaTrae(deSalida())
            vm.refrescar()
            vm.prepararYa(deSalida()); advanceUntilIdleAL()
            assertEquals(listOf("e1" to false), aLaVista(vm))

            accion(vm); advanceUntilIdleAL()
            assertTrue("con la lista de antes de adelantarlo", aLaVista(vm).isEmpty())
            laListaTrae(deSalida(espera = false))
            vm.refrescar()
            assertTrue("con la de antes de «Listo»", aLaVista(vm).isEmpty())
        }
    }

    @Test
    fun `P1 Preparar ya de uno devuelto o que ya siguio su camino dice donde quedo`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        val devuelto = deSalida().copy(refundedAt = Instant.parse("2026-10-22T10:00:00Z"))
        laListaTrae(devuelto)
        vm.refrescar()
        coEvery { repo.prepararYa("e1", any(), any()) } returns AccionResultado.Error("Devuelto: este pedido ya no se prepara.")
        vm.prepararYa(deSalida()); advanceUntilIdleAL()
        assertEquals("Devuelto: este pedido ya no se prepara.", vm.aviso.value)
        assertTrue("se queda a la vista diciéndolo", vm.ocultos.value.isEmpty())

        laListaTrae(deSalida())
        for ((estado, texto, seVe) in listOf(
            Triple(OnlineOrderStatus.READY, "El pedido e1 ya está en «Por entregar».", true),
            Triple(OnlineOrderStatus.COMPLETED, "Este pedido ya se entregó", false),
            Triple(OnlineOrderStatus.CANCELLED_BY_STAFF, "Ese pedido ya no está disponible", false),
        )) {
            coEvery { repo.prepararYa("e1", any(), any()) } returns AccionResultado.YaNoDisponible(estado)
            vm.prepararYa(deSalida()); advanceUntilIdleAL()
            assertEquals(texto, vm.aviso.value)
            // La lista todavía lo trae esperando: el que falta entregar se ve como quedó; el que ya se fue, no.
            val vista = sinLosYaAtendidos(vm.porPagar.value!!, vm.ocultos.value).porEntregar
            assertEquals(if (seVe) listOf(estado to null) else emptyList(), vista.map { it.status to it.salida })
        }
    }

    /** La pregunta sólo vive mientras el pedido espere y se pueda adelantar. */
    @Test
    fun `P1 la pregunta de Preparar ya solo vale para uno que espera y trae su hora`() {
        fun abierta(p: OnlineOrder) = pedidoDelDialogo("e1", TipoDeDialogo.PREPARAR_YA, com.avoqado.pos.onlineorders.presentation.SeccionesBandeja(), porEntregar = listOf(p))
        assertEquals(deSalida(), abierta(deSalida()))
        assertNull("ya suelto", abierta(deSalida(espera = false)))
        assertNull("sin hora", abierta(deSalida().let { it.copy(salida = it.salida!!.copy(sale = null)) }))
        assertNull("devolviéndose", abierta(deSalida().copy(refundRequestedAt = Instant.parse("2026-10-22T10:00:00Z"))))
    }

    // MARK: - hz:be9ff982:D1: los ya pagados en línea que esperan a que la clienta llegue

    private fun pagado(orderId: String = "o1", folio: String = "W4K7") =
        guardado(folio = folio).copy(guardadoId = null, orderId = orderId, pagado = true)

    /** La lista vuelve con el folio en «Por pagar» y el SERVIDOR ofrece su saldo: si algo intentara cobrar, el cobro se abriría. */
    @Test
    fun `P1 Ya llego de un pagado nunca abre el cobro, conteste lo que conteste`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        lecturaAL = Result.success(listaAL(listOf(pagado()), porPagar = listOf(folioO1)))
        vm.descubrirPorPagar()
        coEvery { repo.saldoDelPedido(any()) } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        coEvery { repo.pedidoEnLinea(any()) } returns Result.success(folioO1)
        for (r in listOf(
            ResultadoYaLlegoPagado.Entregar, ResultadoYaLlegoPagado.YaEntregado, ResultadoYaLlegoPagado.SeCancelo, ResultadoYaLlegoPagado.Vencido,
            ResultadoYaLlegoPagado.ConfirmandoPago, ResultadoYaLlegoPagado.FaltaUnPago("Le falta un pago."), ResultadoYaLlegoPagado.YaNoEsta,
            ResultadoYaLlegoPagado.Desconocido, ResultadoYaLlegoPagado.SinRespuesta, ResultadoYaLlegoPagado.Rechazo,
            ResultadoYaLlegoPagado.NoSirveElPin("Ese PIN ya no sirve"), ResultadoYaLlegoPagado.SinPermiso,
        )) {
            coEvery { repo.yaLlegoPagado("o1", any(), any()) } returns r
            val lecturas = lecturasAL.size
            val sondeos = sondeosDeFolios
            // Aunque el renglón todavía diga que el banco confirma: lo que es lo dice su cuenta.
            vm.yaLlego(pagado().copy(pagado = r != ResultadoYaLlegoPagado.ConfirmandoPago)); advanceUntilIdleAL()
            assertEquals("$r", com.avoqado.pos.onlineorders.presentation.textoDelPagado(r, "W4K7", conPin = true), vm.aviso.value)
            assertNull("$r", vm.cobroAbierto.value)
            assertNull("$r", vm.cambioDeTotal.value)
            assertTrue("$r: se suelta", vm.ocupados.value.isEmpty())
            assertEquals("$r: la lista se relee", lecturas + 1, lecturasAL.size)
            assertEquals("$r: y el vigilante, que saca la comanda", sondeos + 1, sondeosDeFolios)
        }
        coVerify(exactly = 0) { repo.saldoDelPedido(any()) }
        coVerify(exactly = 0) { repo.yaLlego(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 quien actualiza y no cobra marca un pagado sin PIN, y un guardado lo sigue pidiendo`() = runTest(dispatcher) {
        coEvery { repo.yaLlegoPagado("o1", null, null) } returns ResultadoYaLlegoPagado.Entregar
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo
        val vm = armarConPin(actualizar = true, cobrar = false)
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertTrue(teclado.pedidos.isEmpty())
        coVerify(exactly = 1) { repo.yaLlegoPagado("o1", null, null) }
        vm.yaLlego(guardado()); advanceUntilIdleAL()
        assertEquals(listOf("payments:create" to "pedido-guardado:ya-llego:g1:t-:q-"), teclado.pedidos.map { it.first to it.second })

        val sinPin = armarConPin(actualizar = true, cobrar = false, pin = false)
        assertFalse(sinPin.muestraYaLlego)
        assertTrue(sinPin.muestraYaLlegoPagado)
        val nadie = armarConPin(actualizar = false, cobrar = true, pin = false)
        assertFalse(nadie.muestraYaLlegoPagado)
        nadie.yaLlego(pagado()); advanceUntilIdleAL()
        coVerify(exactly = 1) { repo.yaLlegoPagado(any(), any(), any()) }
    }

    @Test
    fun `P1 sin permiso el gerente autoriza un pagado con su PIN y sin respuesta o confirmando el pago no se vuelve a pedir`() = runTest(dispatcher) {
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } returnsMany listOf(
            ResultadoYaLlegoPagado.ConfirmandoPago, ResultadoYaLlegoPagado.SinRespuesta, ResultadoYaLlegoPagado.Desconocido,
            ResultadoYaLlegoPagado.Entregar, ResultadoYaLlegoPagado.NoSirveElPin("Ese PIN ya no sirve"), ResultadoYaLlegoPagado.Entregar,
        )
        val vm = armarConPin()
        assertTrue(vm.muestraYaLlegoPagado)
        repeat(4) { vm.yaLlego(pagado()); advanceUntilIdleAL() }
        assertEquals(listOf(Triple("orders:update", "pedido-en-linea:ya-llego:o1", "Ya llegó el pedido W4K7")), teclado.pedidos)
        coVerify(exactly = 4) { repo.yaLlegoPagado("o1", "tok1", 1L) }

        repeat(2) { vm.yaLlego(pagado()); advanceUntilIdleAL() }
        assertEquals("una respuesta definitiva lo olvida, y uno que no sirve también", 3, teclado.pedidos.size)
        coVerify(exactly = 1) { repo.yaLlegoPagado("o1", "tok2", 1L) }
        coVerify(exactly = 1) { repo.yaLlegoPagado("o1", "tok3", 1L) }
    }

    @Test
    fun `P1 si el SERVIDOR niega el permiso el siguiente toque de un pagado pide el PIN, sin quitarle el suyo al guardado`() = runTest(dispatcher) {
        coEvery { repo.yaLlegoPagado("o1", null, null) } returns ResultadoYaLlegoPagado.SinPermiso
        coEvery { repo.yaLlegoPagado("o1", "tok1", 1L) } returns ResultadoYaLlegoPagado.Entregar
        val vm = armarConPin(actualizar = true)
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals("Folio W4K7 · " + TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO_PAGADO_CON_PIN, vm.aviso.value)
        assertTrue(vm.puedeYaLlego)
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals(1, teclado.pedidos.size)
        assertEquals("Folio W4K7 · Ya está pagado: entrégalo", vm.aviso.value)

        val sinPin = armarConPin(actualizar = true, pin = false)
        sinPin.yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals("Folio W4K7 · Tu puesto ya no puede recibir pedidos en línea", sinPin.aviso.value)
        assertFalse(sinPin.muestraYaLlegoPagado)
        sinPin.descubrirPorPagar()
        assertTrue("al volver a abrir la pantalla el SERVIDOR vuelve a decidir", sinPin.muestraYaLlegoPagado)
    }

    @Test
    fun `P1 si cambia la persona con un pagado en camino no se pinta su respuesta y el PIN se olvida`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<ResultadoYaLlegoPagado>()
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { respuesta.await() }
        val vm = armarConPin()
        vm.yaLlego(pagado()); runCurrent()
        generacionActual = 2L
        respuesta.complete(ResultadoYaLlegoPagado.SinRespuesta); advanceUntilIdleAL()
        assertNull(vm.aviso.value)
        assertTrue(vm.ocupados.value.isEmpty())
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals("el de antes no se reusa", 2, teclado.pedidos.size)
    }

    /** Así, si su comanda no sale, esta caja lo dice aunque la respuesta se haya perdido. */
    @Test
    fun `P1 el Ya llego de un pagado se apunta antes de mandarlo y no si el gerente cierra el teclado`() = runTest(dispatcher) {
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { orden += "mandar"; throw IOException("sin respuesta") }
        val vm = armarConPin()
        teclado.respuestas += null
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertTrue("no se mandó nada", orden.isEmpty())

        vm.yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals(listOf("apuntar o1", "mandar"), orden)
    }

    /** Sin respuesta, o con una que esta versión no conoce, pudo haber entrado: se queda apuntado. */
    @Test
    fun `P1 si el SERVIDOR contesta que no, la comanda de ese pagado no se vigila`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true)
        for ((resultado, seDesapunta) in listOf(
            ResultadoYaLlegoPagado.Entregar to false, ResultadoYaLlegoPagado.SinRespuesta to false, ResultadoYaLlegoPagado.Desconocido to false,
            ResultadoYaLlegoPagado.ConfirmandoPago to true, ResultadoYaLlegoPagado.Vencido to true, ResultadoYaLlegoPagado.SeCancelo to true,
            ResultadoYaLlegoPagado.YaEntregado to true, ResultadoYaLlegoPagado.YaNoEsta to true, ResultadoYaLlegoPagado.Rechazo to true,
            ResultadoYaLlegoPagado.FaltaUnPago("Le falta un pago.") to true,
            // Un «no» a la persona no dice nada del pedido: el toque de antes, sin respuesta, pudo haber entrado.
            ResultadoYaLlegoPagado.NoSirveElPin("Ese PIN ya no sirve") to false, ResultadoYaLlegoPagado.SinPermiso to false,
        )) {
            orden.clear()
            coEvery { repo.yaLlegoPagado("o1", any(), any()) } returns resultado
            vm.yaLlego(pagado()); advanceUntilIdleAL()
            val seRegistra = resultado == ResultadoYaLlegoPagado.Entregar
            assertEquals("$resultado", listOfNotNull("apuntar o1", "registrar o1".takeIf { seRegistra }, "desapuntar o1".takeIf { seDesapunta }), orden)
        }

        // También si cambió la persona con la petición en camino: su respuesta no se pinta, pero sí cuenta.
        orden.clear()
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { generacionActual++; ResultadoYaLlegoPagado.SeCancelo }
        armarConPin().yaLlego(pagado()); advanceUntilIdleAL()
        assertEquals(listOf("apuntar o1", "desapuntar o1"), orden)
    }

    @Test
    fun `P1 un pagado en camino ocupa solo su renglon y un doble toque es una peticion`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<ResultadoYaLlegoPagado>()
        coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { respuesta.await() }
        coEvery { repo.yaLlegoPagado("o2", any(), any()) } returns ResultadoYaLlegoPagado.Entregar
        coEvery { repo.saldoDelPedido("o9") } returns Result.success(com.avoqado.pos.onlineorders.domain.SaldoDelPedido(8400))
        val vm = armarConPin(actualizar = true)
        lecturaAL = Result.success(listaAL(listOf(pagado(), pagado("o2"), guardado()), porPagar = listOf(folioO1.copy(orderId = "o9"))))
        vm.descubrirPorPagar()
        vm.yaLlego(pagado()); runCurrent()
        vm.yaLlego(pagado()); runCurrent()
        coVerify(exactly = 1) { repo.yaLlegoPagado("o1", any(), any()) }
        assertEquals(setOf("guardado:p:o1"), vm.ocupados.value)
        assertFalse("lo de los guardados no espera", com.avoqado.pos.onlineorders.presentation.hayYaLlegoEnCurso(vm.ocupados.value))

        vm.yaLlego(pagado("o2")); runCurrent()
        coVerify(exactly = 1) { repo.yaLlegoPagado("o2", any(), any()) }
        vm.cobrarFolio(folioO1.copy(orderId = "o9")); runCurrent()
        assertEquals("el «Cobrar» de los folios sigue", "o9", vm.cobroAbierto.value?.orderId)
        respuesta.complete(ResultadoYaLlegoPagado.Entregar); advanceUntilIdleAL()
        assertEquals("o9", vm.cobroAbierto.value?.orderId)
    }

    /**
     * Con el SERVIDOR colgado la relectura tarda lo mismo que la petición: el botón vuelve en cuanto sale el aviso que pide tocarlo otra vez. El
     * segundo toque sale con la relectura del primero todavía colgada, y cuando ésta acaba no le quita su «Avisando…».
     */
    private fun kotlinx.coroutines.test.TestScope.vuelveConElAviso(
        vm: OnlineOrdersViewModel, llave: String, texto: String,
        contestaSinSaber: () -> Unit, contestaTarde: () -> CompletableDeferred<Unit>, tocar: () -> Unit,
    ) {
        contestaSinSaber()
        val relectura = CompletableDeferred<Unit>()
        compuertaAL = relectura
        tocar(); runCurrent()
        assertEquals(texto, vm.aviso.value)
        assertEquals("$texto: el botón vuelve", emptySet<String>(), vm.ocupados.value)

        val segunda = contestaTarde()
        tocar(); runCurrent()
        assertEquals("$texto: el segundo toque sale", setOf(llave), vm.ocupados.value)
        relectura.complete(Unit); runCurrent()
        assertEquals("$texto: la relectura del primero no suelta la del segundo", setOf(llave), vm.ocupados.value)

        // Con una respuesta que sí dice cómo quedó, el botón no vuelve hasta releer.
        val otraRelectura = CompletableDeferred<Unit>()
        compuertaAL = otraRelectura
        segunda.complete(Unit); runCurrent()
        assertEquals("$texto: ya se sabe, espera la lista", setOf(llave), vm.ocupados.value)
        otraRelectura.complete(Unit); advanceUntilIdleAL()
        assertEquals("$texto: no se queda tomada", emptySet<String>(), vm.ocupados.value)
    }

    @Test
    fun `P1 un pagado sin saber como quedo vuelve con su aviso aunque la relectura no termine, y otro toque lo manda otra vez`() = runTest(dispatcher) {
        for (r in listOf(ResultadoYaLlegoPagado.SinRespuesta, ResultadoYaLlegoPagado.Desconocido)) {
            var mandadas = 0
            val vm = armarConPin(actualizar = true)
            vuelveConElAviso(
                vm, "guardado:p:o1", com.avoqado.pos.onlineorders.presentation.textoDelPagado(r, "W4K7", conPin = true),
                contestaSinSaber = { coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { mandadas++; r } },
                contestaTarde = {
                    CompletableDeferred<Unit>().also { tarde ->
                        coEvery { repo.yaLlegoPagado("o1", any(), any()) } coAnswers { mandadas++; tarde.await(); ResultadoYaLlegoPagado.Entregar }
                    }
                },
            ) { vm.yaLlego(pagado()) }
            assertEquals("$r", 2, mandadas)
            assertEquals("Folio W4K7 · Ya está pagado: entrégalo", vm.aviso.value)
        }
    }

    @Test
    fun `P1 un guardado sin saber como quedo tambien vuelve con su aviso, al llegar y al cancelar`() = runTest(dispatcher) {
        for (r in listOf(com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SinRespuesta, com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.Desconocido)) {
            val vm = armarConPin(actualizar = true)
            vuelveConElAviso(
                vm, llave, com.avoqado.pos.onlineorders.presentation.textoDeDesenlace(r, "W4K7")!!,
                contestaSinSaber = { coEvery { repo.yaLlego("g1", null, null, any(), any()) } returns r },
                contestaTarde = {
                    CompletableDeferred<Unit>().also { tarde ->
                        coEvery { repo.yaLlego("g1", null, null, any(), any()) } coAnswers { tarde.await(); com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo }
                    }
                },
            ) { vm.yaLlego(guardado()) }
        }

        val vm = armarConPin(cancelar = true)
        vuelveConElAviso(
            vm, "guardado:g:g1", TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_CANCELACION,
            contestaSinSaber = { coEvery { repo.cancelarGuardado("g1", any(), any()) } returns com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.SIN_RESPUESTA },
            contestaTarde = {
                CompletableDeferred<Unit>().also { tarde ->
                    coEvery { repo.cancelarGuardado("g1", any(), any()) } coAnswers { tarde.await(); com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado.CANCELADO }
                }
            },
        ) { vm.cancelarGuardado(guardado()) }
    }

    @Test
    fun `P1 con un guardado en camino el pagado espera, y sin red no se manda`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<com.avoqado.pos.onlineorders.domain.ResultadoYaLlego>()
        coEvery { repo.yaLlego("g1", null, null, any(), any()) } coAnswers { respuesta.await() }
        val vm = armarConPin(actualizar = true)
        vm.yaLlego(guardado()); runCurrent()
        vm.yaLlego(pagado()); runCurrent()
        respuesta.complete(com.avoqado.pos.onlineorders.domain.ResultadoYaLlego.SeCancelo); advanceUntilIdleAL()

        coEvery { repo.inbox(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar(); advanceUntilIdleAL()
        assertTrue(vm.sinConexion.value)
        vm.yaLlego(pagado()); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.yaLlegoPagado(any(), any(), any()) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 un pagado no se cancela desde la caja`() = runTest(dispatcher) {
        val vm = armarConPin(actualizar = true, cancelar = true)
        vm.cancelarGuardado(pagado()); advanceUntilIdleAL()
        coVerify(exactly = 0) { repo.cancelarGuardado(any(), any(), any()) }
        assertTrue(vm.ocupados.value.isEmpty())
    }

    @Test
    fun `P1 al cargar mas dos renglones con el mismo folio no se pisan`() = runTest(dispatcher) {
        lecturaAL = Result.success(listaAL(listOf(pagado("o1"), guardado("g1")), cursor = "c2"))
        var segunda: Result<ListaPorPagar> = Result.success(listaAL(listOf(guardado("g1"), pagado("o1"), pagado("o2"), guardado("g2"))))
        coEvery { repo.inbox(any(), any(), any()) } returns Result.success(bandeja())
        val vm = OnlineOrdersViewModel(
            repositorio = repo, permisoActualizar = { true }, permisoCancelar = { true }, tienePlan = { true }, hayPedidosAbiertos = { true },
            leerPorPagar = { _, seccion, cursor -> if (seccion == "alLlegar" && cursor == "c2") segunda else lecturaAL },
        )
        vm.descubrirPorPagar()
        val todos = listOf("p:o1", "g:g1", "p:o2", "g:g2")
        vm.cargarMasFolios("alLlegar"); advanceUntilIdleAL()
        assertEquals(todos, vm.porPagar.value?.alLlegar?.map { it.clave })

        // La siguiente lectura no alcanza a traer esa página: lo que ya se veía se queda.
        segunda = Result.failure(IOException("500"))
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertEquals(todos, vm.porPagar.value?.alLlegar?.map { it.clave })

        // Y el de esa página que mientras tanto llegó ya está en «Por entregar»: no sale en las dos.
        lecturaAL = lecturaAL.map { it.copy(porEntregar = listOf(folioO1.copy(orderId = "o2"))) }
        vm.reintentarFolios(); advanceUntilIdleAL()
        assertEquals(todos - "p:o2", vm.porPagar.value?.alLlegar?.map { it.clave })
    }

    /** `advanceUntilIdle` sin el compás infinito de la pantalla (aquí nadie llama `mientrasSeVe`). */
    private fun kotlinx.coroutines.test.TestScope.advanceUntilIdleAL() = testScheduler.advanceUntilIdle()
}
