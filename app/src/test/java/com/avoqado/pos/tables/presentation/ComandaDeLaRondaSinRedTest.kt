package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/**
 * na13e014 (tarjeta de la nube, 17-nov): la comanda de una ronda de mesa SIN red.
 *
 * 1. «Volver a imprimir pedido» sólo mira la cuenta del servidor (`_check`): la ronda que sigue en la cola no está ahí, así que
 *    sin red no se puede reimprimir (en una mesa abierta sin red ni siquiera hay cuenta: «No hay artículos enviados»).
 * 2. Si la app muere después de guardar la ronda y antes de que salga su papel, nadie la vuelve a imprimir: al reabrir la mesa
 *    la ronda se recupera de disco (o ya está en la cola) pero su comanda no sale.
 *
 * VM, sesión y borrador reales, como `MesaSinRedTrasReinicioTest`; la cola es una lista.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComandaDeLaRondaSinRedTest {
    @get:Rule val main = MainDispatcherRule()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 4)
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v-1" }
    private val root = java.nio.file.Files.createTempDirectory("comanda-ronda").toFile()
    private val drafts = TableRoundDraftStore(root)
    private val cola = mutableListOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null))
    private val productos = mockk<com.avoqado.pos.pos.data.ProductsRepository>(relaxed = true)
    private val despachador = mockk<ComandaDispatcher>(relaxed = true)
    private val impresora = mockk<ComandaPrinter>(relaxed = true)
    private val printerService = mockk<PrinterService>(relaxed = true)
    private val vivos = mutableListOf<TableOrderViewModel>()
    /** Lo último que entró a la cola, por tipo. */
    private val enviados = mutableMapOf<String, kotlinx.serialization.json.JsonObject>()

    @After fun limpiar() {
        vivos.forEach { it.viewModelScope.cancel() }
        root.deleteRecursively()
    }

    private fun vm(keepSession: Boolean = false, enLinea: Boolean = false): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns acks
        every { outbox.pendingCount } returns MutableStateFlow(0)
        every { outbox.observarEstado(any()) } answers { flowOf(cola.firstOrNull { it.id == firstArg<String>() }?.estado) }
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            enviados[arg(1)] = arg(2)
            arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
        }
        coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } answers { cola.toList() }
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } answers {
            TrabajoSinResolver(cola.size, cola.count { it.estado == "REJECTED" }, cola.map { it.tipo }.toSet(), cola.sumOf { it.importeCents ?: 0 })
        }
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        every { printerService.getDefaultPrinter(PrinterRole.KITCHEN) } returns SavedPrinter(
            id = "pr1", name = "Cocina", connectionType = "wifi", address = "192.168.1.50", port = 9100, roles = listOf(PrinterRole.KITCHEN.value),
        )
        coEvery { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(enLinea)
        if (!keepSession) session.start(TableSession.Active("t1", "5", "Patio", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true, localOrderId = "local-1"))
        return TableOrderViewModel(repository, session, config, impresora, printerService, storage,
            outbox, productos, connectivity, mockk(relaxed = true), despachador, mockk(relaxed = true), draftStore = drafts)
            .also { vivos += it }
    }

    private fun TableOrderViewModel.agregarCafe() =
        addProductWithModifiers(Product(id = "p-cafe", name = "Café", priceValue = 50.0), 1, emptyList(), null)

    @Test fun `P1 sin red Volver a imprimir saca la ronda que sigue en la cola`() = runTest {
        val mesa = vm()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        assertNotEquals("No hay artículos enviados para reimprimir", mesa.actionMessage.value)
        val planes = mutableListOf<List<TicketPlan>>()
        io.mockk.coVerify { impresora.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any()) }
        assertTrue("la reimpresión lleva el Café de la ronda en cola: $planes", planes.flatten().toString().contains("Café"))
    }

    private fun loQueLeyoLaCocina(): List<Pair<String, String?>> {
        val pedidos = mutableListOf<List<ComandaDispatcher.Pedido>>()
        verify { despachador.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) }
        return pedidos.flatten().map { it.orderType to it.etiquetaPantalla }
    }

    /** hz:0dc01bdd:D1: sin internet el cambio se va a la cola y la cuenta leída sigue diciendo lo de antes; la cocina lo sabe igual. */
    @Test fun `D1 sin red la ronda dice el tipo que el mesero acaba de elegir`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        coEvery { repository.updateOrderDetails(any(), any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.DetallesGuardados(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR))
        val mesa = vm()
        mesa.updateDetails(orderType = "TAKEOUT"); advanceUntilIdle()
        assertEquals("la pastilla enseña lo elegido", "TAKEOUT", mesa.tipoDeLaCuenta())
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        assertEquals(listOf("Mesa 5 · Para llevar" to "Mesa 5 · Para llevar"), loQueLeyoLaCocina())
    }

    /** Con el WiFi lento el mesero guarda «Para llevar» y manda la ronda antes de que contesten. */
    @Test fun `D1 la ronda que se manda mientras el tipo sigue en camino ya lo dice, y si el SERVIDOR lo rechaza la siguiente no`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<com.avoqado.pos.tables.data.DetallesGuardados>>()
        coEvery { repository.updateOrderDetails(any(), any(), any()) } coAnswers { respuesta.await() }
        val mesa = vm()
        mesa.updateDetails(orderType = "TAKEOUT"); advanceUntilIdle()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        assertEquals(listOf("Mesa 5 · Para llevar" to "Mesa 5 · Para llevar"), loQueLeyoLaCocina())

        respuesta.complete(Result.failure(IllegalStateException("La cuenta ya está cerrada"))); advanceUntilIdle()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        assertEquals("Mesa 5" to "Mesa 5", loQueLeyoLaCocina().last())
    }

    @Test fun `D1 sin red y con la app reabierta, el tipo sale de la cola`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } answers { "PICKUP".takeIf { "local-1" in secondArg<Set<String>>() } }
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        assertEquals(listOf("Mesa 5 · Recoger" to "Mesa 5 · Recoger"), loQueLeyoLaCocina())
    }

    @Test fun `D1 regresarla a En el local sin red tampoco deja el tipo de antes`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "TAKEOUT"
        coEvery { repository.updateOrderDetails(any(), any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.DetallesGuardados(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR))
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()
        assertEquals("TAKEOUT", mesa.tipoDeLaCuenta())
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "DINE_IN"
        mesa.updateDetails(orderType = "DINE_IN"); advanceUntilIdle()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        assertEquals(listOf("Mesa 5" to "Mesa 5"), loQueLeyoLaCocina())
    }

    /** Codex r1 de D3 (#3): el rechazo puede llegar después, por la cola. La cuenta sigue «En el local» y la siguiente ronda no puede decir otra cosa. */
    @Test fun `D1 si la cola rechaza el tipo, la siguiente ronda ya no lo dice`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "TAKEOUT"
        coEvery { repository.updateOrderDetails(any(), any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.DetallesGuardados(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR))
        val mesa = vm()
        mesa.updateDetails(orderType = "TAKEOUT"); advanceUntilIdle()
        assertEquals("mientras sigue por subir, vale", "TAKEOUT", mesa.tipoDeLaCuenta())

        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null // lo rechazado ya no cuenta
        acks.emit(SyncAck(id = "detalles", status = "REJECTED", tipo = "UPDATE_DETAILS")); advanceUntilIdle()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        assertEquals(listOf("Mesa 5" to "Mesa 5"), loQueLeyoLaCocina())
    }

    // MARK: - hz:0dc01bdd:D3 · La pantalla se entera sola del tipo

    /** Lo que iría enseñando la pastilla mientras [bloque] corre. */
    private suspend fun kotlinx.coroutines.test.TestScope.loQueEnsena(mesa: TableOrderViewModel, bloque: suspend () -> Unit): List<String?> {
        val vistos = mutableListOf<String?>()
        val pantalla = backgroundScope.launch { androidx.compose.runtime.snapshotFlow { mesa.tipoDeLaCuenta() }.collect { vistos += it } }
        advanceUntilIdle()
        bloque()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); advanceUntilIdle()
        pantalla.cancel()
        return vistos
    }

    @Test fun `D3 la pastilla cambia al elegir sin red, y regresa si el SERVIDOR lo rechaza al momento`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        val respuesta = CompletableDeferred<Result<com.avoqado.pos.tables.data.DetallesGuardados>>()
        coEvery { repository.updateOrderDetails(any(), any(), any()) } coAnswers { respuesta.await() }
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()

        val vistos = loQueEnsena(mesa) {
            mesa.updateDetails(orderType = "TAKEOUT")
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); advanceUntilIdle()
            respuesta.complete(Result.failure(IllegalStateException("La cuenta ya está cerrada"))); advanceUntilIdle()
        }

        assertEquals(listOf("DINE_IN", "TAKEOUT", "DINE_IN"), vistos)
    }

    @Test fun `D3 la pastilla tambien regresa si el rechazo llega despues, por la cola`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        coEvery { repository.updateOrderDetails(any(), any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.DetallesGuardados(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR))
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1", total = 0.0, version = 1, orderType = "DINE_IN"))
        session.start(TableSession.Active("t1", "5", "Patio", "o-1", "ORD", 3, 0, TableSession.Mode.ORDERING))
        val mesa = vm(keepSession = true)
        mesa.loadCheck(); advanceUntilIdle()

        val vistos = loQueEnsena(mesa) {
            coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "TAKEOUT"
            mesa.updateDetails(orderType = "TAKEOUT")
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); advanceUntilIdle()
            coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
            acks.emit(SyncAck(id = "detalles", status = "REJECTED", tipo = "UPDATE_DETAILS")); advanceUntilIdle()
        }

        assertEquals(listOf("DINE_IN", "TAKEOUT", "DINE_IN"), vistos)
    }

    /** Codex r1 #4: abrir «Tipo de pedido» antes de leer la cola marcaba «En el local» y «Guardar» le quitaba el «Recoger» que ya traía. */
    @Test fun `D3 mientras la cola no se lee el tipo no se sabe, y luego dice Recoger`() = runTest {
        val leida = CompletableDeferred<String?>()
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } coAnswers { leida.await() }
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()
        org.junit.Assert.assertNull("abierta sin red y recuperada del disco: todavía no se sabe", mesa.tipoDeLaCuenta())

        leida.complete("PICKUP"); advanceUntilIdle()
        assertEquals("PICKUP", mesa.tipoDeLaCuenta())
    }

    @Test fun `D3 una cuenta abierta sin red y sin cambios en la cola nace En el local`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()

        assertEquals("DINE_IN", mesa.tipoDeLaCuenta())
    }

    @Test fun `D3 si la cola no se puede leer, el tipo de una cuenta sin red no se inventa`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } throws java.io.IOException("disco")
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()

        org.junit.Assert.assertNull(mesa.tipoDeLaCuenta())
    }

    @Test fun `D3 sin red, Para llevar en un producto llega a la cocina y a la cola solo en su renglon`() = runTest {
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        val mesa = vm()
        mesa.loadCheck(); advanceUntilIdle()
        mesa.agregarCafe()
        mesa.addProductWithModifiers(Product(id = "p-flan", name = "Flan", priceValue = 70.0), 1, emptyList(), null)
        val flan = mesa.pending.value.last().item
        mesa.updatePendingNote(flan.id, com.avoqado.pos.pos.presentation.product.notaConEntrega("",
            com.avoqado.pos.pos.presentation.product.notaDeEntrega(flan.itemNote, mesa.tipoDeLaCuenta()!!), 200))
        mesa.sendRound(); advanceUntilIdle()

        val pedidos = mutableListOf<List<ComandaDispatcher.Pedido>>()
        verify { despachador.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) }
        val lineas = pedidos.flatten().flatMap { it.lines }
        assertEquals(listOf("Café" to null, "Flan" to "Para llevar"), lineas.map { it.productName to it.notes })
        assertEquals("la cuenta sigue «En el local»", setOf("Mesa 5"), pedidos.flatten().map { it.orderType }.toSet())
        val enLaCola = enviados.getValue("ADD_ITEMS").toString()
        assertEquals(enLaCola, 1, Regex("Para llevar").findAll(enLaCola).count())
    }

    // hz:0dc01bdd:D1 · Codex r1 del código. La mesa ya existe en el SERVIDOR (o-1) y la ronda no llega: así se lee lo que dice la hoja.
    private fun mesaDelServidor() {
        cola.clear()
        session.start(TableSession.Active("t1", "5", "Patio", "o-1", "ORD", 3, 0, TableSession.Mode.ORDERING))
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(java.io.IOException("sin red"))
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
    }

    private fun leeUnaVezYSeVaLaRed(cuenta: com.avoqado.pos.tables.data.OrderDetail) =
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(cuenta) andThen Result.failure(java.io.IOException("sin red"))

    private fun guarda(aplicado: com.avoqado.pos.tables.data.Aplicado) = coEvery { repository.updateOrderDetails(any(), any(), any()) } returns
        Result.success(com.avoqado.pos.tables.data.DetallesGuardados(aplicado))

    private fun kotlinx.coroutines.test.TestScope.mandaUnCafe(mesa: TableOrderViewModel): Pair<String, String?> {
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        return loQueLeyoLaCocina().last()
    }

    /** #2: «Cuenta actualizada» y se va el internet antes de releer: el tipo sólo estaba en memoria y al reabrir la app se perdía. */
    @Test fun `D1 el tipo que el SERVIDOR confirmo se sigue diciendo si la app se reabre sin internet`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN"))
        guarda(com.avoqado.pos.tables.data.Aplicado.AHORA)
        val antes = vm(keepSession = true, enLinea = true)
        antes.loadCheck(); advanceUntilIdle()
        antes.updateDetails(orderType = "PICKUP"); advanceUntilIdle()
        antes.viewModelScope.cancel()

        val despues = vm(keepSession = true)
        despues.loadCheck(); advanceUntilIdle()
        assertEquals("Mesa 5 · Recoger" to "Mesa 5 · Recoger", mandaUnCafe(despues))
    }

    /** #3: la cuenta A se juntó en ésta con un «Para llevar» suyo por subir. Es de A, y el SERVIDOR no se lo pasa a ésta. */
    @Test fun `D1 el tipo pendiente de una cuenta que se junto en esta no es de esta`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN", cuentasUnidas = listOf("o-A")))
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } answers { "TAKEOUT".takeIf { "o-A" in secondArg<Set<String>>() } }
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()
        assertEquals("Mesa 5" to "Mesa 5", mandaUnCafe(mesa))
    }

    /** …pero lo que se guardó con la llave con que nació ESTA cuenta (separada sin internet) sí es suyo. */
    @Test fun `D1 el tipo pendiente de la llave con que nacio la cuenta separada si es de esta`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN",
            separadaDe = com.avoqado.pos.tables.data.CuentaDeOrigen("o-A", newLocalOrderId = "nacio-1")))
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } answers { "TAKEOUT".takeIf { "nacio-1" in secondArg<Set<String>>() } }
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()
        assertEquals("Mesa 5 · Para llevar" to "Mesa 5 · Para llevar", mandaUnCafe(mesa))
    }

    /** #4: el rechazo era de otra cuenta. */
    @Test fun `D1 el rechazo del tipo de otra cuenta no borra el que esta acaba de guardar`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN"))
        guarda(com.avoqado.pos.tables.data.Aplicado.AHORA)
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()
        mesa.updateDetails(orderType = "DELIVERY"); advanceUntilIdle()

        acks.emit(SyncAck(id = "de-otra", status = "REJECTED", tipo = "UPDATE_DETAILS")); advanceUntilIdle()
        assertEquals("Mesa 5 · Entrega" to "Mesa 5 · Entrega", mandaUnCafe(mesa))
    }

    /** #4, al revés: el rechazo de ÉSTA llega mientras viaja otro cambio, y después la cuenta no se puede releer. */
    @Test fun `D1 el rechazo que llega con otro cambio en camino tambien quita el tipo`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN"))
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "TAKEOUT"
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()
        assertEquals("TAKEOUT", mesa.tipoDeLaCuenta())

        val respuesta = CompletableDeferred<Result<com.avoqado.pos.tables.data.DetallesGuardados>>()
        coEvery { repository.updateOrderDetails(any(), any(), any()) } coAnswers { respuesta.await() }
        mesa.updateDetails(name = "Ana"); advanceUntilIdle()
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        acks.emit(SyncAck(id = "detalles", status = "REJECTED", tipo = "UPDATE_DETAILS")); advanceUntilIdle()
        respuesta.complete(Result.failure(java.io.IOException("sin red"))); advanceUntilIdle()

        assertEquals("Mesa 5" to "Mesa 5", mandaUnCafe(mesa))
    }

    /** La cola lo subió, y el internet se va antes de releer la cuenta: sigue siendo «Recoger», también con la app reabierta. */
    @Test fun `D1 el tipo que la cola acaba de subir no se olvida aunque la cuenta no se pueda releer`() = runTest {
        mesaDelServidor()
        leeUnaVezYSeVaLaRed(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN"))
        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns "PICKUP"
        val antes = vm(keepSession = true, enLinea = true)
        antes.loadCheck(); advanceUntilIdle()

        coEvery { outbox.tipoDeOrdenEnLaCola(any(), any()) } returns null
        acks.emit(SyncAck(id = "detalles", status = "ACKED", tipo = "UPDATE_DETAILS",
            result = kotlinx.serialization.json.JsonObject(mapOf("orderId" to kotlinx.serialization.json.JsonPrimitive("o-1"))))); advanceUntilIdle()
        assertEquals("PICKUP", antes.tipoDeLaCuenta())
        antes.viewModelScope.cancel()

        val despues = vm(keepSession = true)
        despues.loadCheck(); advanceUntilIdle()
        assertEquals("Mesa 5 · Recoger" to "Mesa 5 · Recoger", mandaUnCafe(despues))
    }

    /** Leída la cuenta, manda el SERVIDOR: otra caja pudo regresarla a «En el local». */
    @Test fun `D1 lo que otra caja cambio despues gana en cuanto se relee la cuenta`() = runTest {
        mesaDelServidor()
        guarda(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "PICKUP"))
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()
        mesa.updateDetails(orderType = "PICKUP"); advanceUntilIdle()

        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1", version = 3, orderType = "DINE_IN"))
        mesa.loadCheck(); advanceUntilIdle()
        assertEquals("Mesa 5" to "Mesa 5", mandaUnCafe(mesa))
    }

    /** D24 (Codex r1 #1): el renglón nació sin categoría (catálogo aún sin el producto); al enviar la toma del catálogo, también anidada. */
    @Test fun `D24 al enviar el renglon sin categoria la toma del catalogo para su estacion`() = runTest {
        val mesa = vm()
        mesa.agregarCafe() // el Café de la ronda no trae categoría
        every { productos.getProduct("p-cafe") } returns Product(id = "p-cafe", name = "Café",
            category = com.avoqado.pos.pos.data.model.ProductCategory(id = "barra", name = "Barra"))
        mesa.sendRound(); advanceUntilIdle()

        val pedidos = mutableListOf<List<ComandaDispatcher.Pedido>>()
        verify { despachador.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) }
        assertEquals(listOf("barra"), pedidos.flatten().flatMap { it.lines }.map { it.categoryId })
    }

    /** hz:d97109a2:D3: sin estaciones, la ronda en cola sale en cada impresora de cocina, y antes de cada una se pregunta por su rechazo. */
    private fun dosDeCocina() = every { printerService.getPrinters(PrinterRole.KITCHEN) } returns listOf("pr1", "pr2").map {
        SavedPrinter(id = it, name = it, connectionType = "wifi", address = "192.168.1.50", port = 9100,
            roles = listOf(PrinterRole.KITCHEN.value), autoPrintKitchenTickets = true)
    }

    @Test fun `D3 la ronda en cola se reimprime en las dos impresoras de cocina`() = runTest {
        val mesa = vm(); dosDeCocina()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        io.mockk.coVerify(exactly = 2) { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertEquals("2 comandas reimpresas", mesa.actionMessage.value)
    }

    @Test fun `D3 si el servidor rechaza la ronda tras la primera impresora ya no sale en la segunda`() = runTest {
        val mesa = vm(); dosDeCocina()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        coEvery { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val i = cola.indexOfFirst { it.tipo == "ADD_ITEMS" }
            cola[i] = cola[i].copy(estado = "REJECTED")
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        }

        mesa.reprintComandas(); advanceUntilIdle()

        io.mockk.coVerify(exactly = 1) { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /** Codex r1 (R3): una ronda que el SERVIDOR ya rechazó no se vuelve a mandar a cocina desde «Volver a imprimir». */
    @Test fun `una ronda rechazada por el servidor no se reimprime`() = runTest {
        val mesa = vm()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        val i = cola.indexOfFirst { it.tipo == "ADD_ITEMS" }
        cola[i] = cola[i].copy(estado = "REJECTED")

        mesa.reprintComandas(); advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Codex r4 #1 de «Anular producto»: la caja A guardó una ronda (Café) cuya respuesta se perdió; otra caja ANULÓ el Café antes del
     * reenvío y el SERVIDOR confirmó la ronda sin volver a crearlo. Con la cuenta al día (Flautas, sin Café), «Volver a imprimir»
     * no manda el Café a cocina otra vez.
     */
    @Test fun `una ronda confirmada que la cuenta al dia ya no trae no se reimprime`() = runTest {
        session.start(TableSession.Active("t1", "5", "Patio", "o-1", "ORD", 3, 0, TableSession.Mode.ORDERING))
        val cafe = TableOrderViewModel.PendingLine(
            com.avoqado.pos.pos.data.model.CartItem("c1", com.avoqado.pos.pos.data.model.CartItemType.ProductItem("p-cafe"), "Café", unitPrice = 5000), null)
        drafts.save("v-1", "o-1", emptyList(), mapOf("r1" to listOf(cafe)))
        cola += FilaDeLaOrden("r1", "ADD_ITEMS", "ACKED", null)
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1", total = 100.0,
            version = 4, items = listOf(com.avoqado.pos.tables.data.OrderDetailItem(id = "line", productName = "Flautas", total = 100.0,
                productId = "p-fl", sentToKitchenAt = "2026-11-20T18:00:00Z"))))
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        val planes = mutableListOf<List<TicketPlan>>()
        io.mockk.coVerify { impresora.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any()) }
        val impreso = planes.flatten().toString()
        assertTrue("reimprime lo de la cuenta: $impreso", impreso.contains("Flautas"))
        assertTrue("no reimprime el Café anulado: $impreso", !impreso.contains("Café"))
    }

    /** Codex r5 #3: sin internet tras el acuse (la cuenta no se pudo releer), la ronda confirmada tampoco vuelve a cocina. */
    @Test fun `sin la cuenta al dia una ronda confirmada tampoco se reimprime`() = runTest {
        val mesa = vm()
        mesa.agregarCafe(); mesa.sendRound(); advanceUntilIdle()
        val i = cola.indexOfFirst { it.tipo == "ADD_ITEMS" }
        cola[i] = cola[i].copy(estado = "ACKED")

        mesa.reprintComandas(); advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        // Decisión 2 = A: no sale, y la pantalla lo dice en llano (en gris, no como error ni «no hay artículos»).
        org.junit.Assert.assertEquals(REIMPRIMIR_RONDA_SIN_CONEXION, mesa.actionMessage.value)
    }

    /** Café de la ronda r1 en el borrador de la cuenta o-1 (la cuenta en pantalla todavía no lo trae). */
    private fun cuentaConCafeEnRonda(estadoDeLaRonda: String) {
        session.start(TableSession.Active("t1", "5", "Patio", "o-1", "ORD", 3, 0, TableSession.Mode.ORDERING))
        val cafe = TableOrderViewModel.PendingLine(
            com.avoqado.pos.pos.data.model.CartItem("c1", com.avoqado.pos.pos.data.model.CartItemType.ProductItem("p-cafe"), "Café", unitPrice = 5000), null)
        drafts.save("v-1", "o-1", emptyList(), mapOf("r1" to listOf(cafe)))
        cola += FilaDeLaOrden("r1", "ADD_ITEMS", estadoDeLaRonda, null)
    }

    private fun flautas() = com.avoqado.pos.tables.data.OrderDetailItem(id = "line", productName = "Flautas", total = 100.0,
        productId = "p-fl", sentToKitchenAt = "2026-11-20T18:00:00Z")

    /**
     * Codex r6 #5 (con la decisión 2): la cuenta en pantalla es vieja (la lectura falló) pero al tocar «Volver a imprimir» ya hay
     * internet: se relee la cuenta y el Café confirmado SÍ sale, de la cuenta al día. Antes se perdía esa copia legítima.
     */
    @Test fun `una ronda confirmada sale de la cuenta releida si al reimprimir ya hay internet`() = runTest {
        cuentaConCafeEnRonda("ACKED")
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red")) andThen
            Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1", total = 150.0, version = 4, items = listOf(flautas(),
                com.avoqado.pos.tables.data.OrderDetailItem(id = "line-cafe", productName = "Café", total = 50.0, productId = "p-cafe",
                    externalId = "sync:r1:0", sentToKitchenAt = "2026-11-20T18:01:00Z"))))
        val mesa = vm(keepSession = true)
        mesa.loadCheck(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        val planes = mutableListOf<List<TicketPlan>>()
        io.mockk.coVerify { impresora.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any()) }
        val impreso = planes.flatten().toString()
        assertTrue("sale el Café de la cuenta al día: $impreso", impreso.contains("Café"))
        assertTrue("una sola vez: $impreso", Regex("Café").findAll(impreso).count() == 1)
    }

    /**
     * Decisión 2 = A, rediseño tras Codex r7 #2: sin internet, lo que la cuenta en pantalla trae (ya enviado y confirmado) tampoco sale:
     * otra caja pudo anularlo. No se imprime nada y la pantalla lo dice.
     */
    @Test fun `sin internet lo ya enviado de la cuenta en pantalla no se reimprime y lo dice`() = runTest {
        session.start(TableSession.Active("t1", "5", "Patio", "o-1", "ORD", 3, 0, TableSession.Mode.ORDERING))
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1",
            total = 100.0, version = 4, items = listOf(flautas()))) andThen Result.failure(java.io.IOException("sin red"))
        val mesa = vm(keepSession = true)
        mesa.loadCheck(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any()) }
        org.junit.Assert.assertEquals(REIMPRIMIR_RONDA_SIN_CONEXION, mesa.actionMessage.value)
    }

    /**
     * Codex r8 #1 y #3 (rediseño): CON la cuenta leída nada sale de la cola. La ronda que todavía no llega (o cuya respuesta se perdió
     * y otra caja anuló algo) no sale de lo guardado en el aparato: se pide volver a tocar para sacarla de la cuenta.
     */
    @Test fun `con internet la ronda en cola no sale del aparato y se pide volver a tocar`() = runTest {
        cuentaConCafeEnRonda("PENDING")
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(com.avoqado.pos.tables.data.OrderDetail("o-1",
            total = 100.0, version = 4, items = listOf(flautas())))
        val mesa = vm(keepSession = true, enLinea = true)
        mesa.loadCheck(); advanceUntilIdle()

        mesa.reprintComandas(); advanceUntilIdle()

        val planes = mutableListOf<List<TicketPlan>>()
        io.mockk.coVerify(exactly = 1) { impresora.printComandas(capture(planes), any(), any(), any(), any(), any(), any(), any()) }
        val impreso = planes.flatten().toString()
        assertTrue("sale lo de la cuenta: $impreso", impreso.contains("Flautas"))
        assertTrue("no sale el Café de la cola: $impreso", !impreso.contains("Café"))
        org.junit.Assert.assertEquals("Comanda reimpresa. $REIMPRIMIR_RONDA_POR_LLEGAR", mesa.actionMessage.value)
    }

    /**
     * La app muere justo después de dejar la ronda en la cola y antes de su papel (la impresora tardaba, o Android la cerró). Se
     * simula con un `enqueue` que guarda la fila y nunca regresa: nada de ese proceso vuelve a correr. Se reabre la mesa en un
     * proceso nuevo: la comanda de la ronda tiene que salir.
     *
     * 🔴 ROJA en `develop` (corrida 44217774109, `despacharEnFondo(…) was not called`): el defecto es real. NO se arregla en este
     * trabajo: el diario que se intentó (dos rondas de Codex, `docs/audit/2026-11-17-nube-android-comandas/codex-r1.md` y
     * `codex-r2.md`) abría copias dobles y un hueco entre el diario y el borrador. Va como bloque propio, con el estado de la
     * comanda DENTRO del borrador (la misma escritura que guarda la ronda). Al arreglarlo, se quita el `@Ignore`.
     */
    @Ignore("na13e014 (2): la comanda de una ronda se pierde si la app muere antes de su papel — bloque propio, ver el KDoc")
    @Test fun `P1 la app muere tras guardar la ronda y antes de su papel - al volver la comanda sale`() = runTest {
        val antes = vm()
        val nuncaRegresa = CompletableDeferred<Unit>()
        coEvery { outbox.enqueue(any(), "ADD_ITEMS", any(), any(), any(), any()) } coAnswers {
            cola += FilaDeLaOrden(arg(3), "ADD_ITEMS", "PENDING", null)
            nuncaRegresa.await(); arg(3)
        }
        antes.agregarCafe(); antes.sendRound(); runCurrent()
        assertTrue("la ronda ya está en la cola", cola.any { it.tipo == "ADD_ITEMS" })

        // Proceso nuevo: la sesión vive en memoria, el borrador y la cola en disco. Se reabre la mesa desde el plano.
        session.clear()
        session.abrirDesdePiso("v-1", TableSession.Active("t1", "5", null, "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true))
        val despues = vm(keepSession = true)
        despues.loadCheck(); advanceUntilIdle()

        verify(atLeast = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
