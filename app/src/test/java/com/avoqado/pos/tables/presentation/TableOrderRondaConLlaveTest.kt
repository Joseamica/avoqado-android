package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * La ronda de mesa con llave (spec 2026-09-27 §5): la ronda en línea y su red de seguridad llevan las MISMAS llaves
 * `sync:<roundKey>:<idx>`; el intent es UNO (id = `roundKey`) y nunca se encola una segunda copia. Así, si la respuesta
 * se pierde y la ronda se reproduce, el servidor la deduplica y arma UNA comanda `round:<roundKey>`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderRondaConLlaveTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val tableSession = TableSession()
    private val payloads = mutableListOf<JsonObject>()
    private val ids = mutableListOf<String>()
    private val enviados = mutableListOf<List<AddOrderItemRequest>>()
    private val dispatcher = mockk<ComandaDispatcher>(relaxed = true)

    private fun vm(
        store: ComandasPendientesStore = mockk(relaxed = true),
        despachador: ComandaDispatcher = dispatcher,
        secureStorage: SecureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-1" },
        draftStore: com.avoqado.pos.tables.data.TableRoundDraftStore? = null,
    ): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList()))
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        coEvery { syncOutbox.enqueue(any(), any(), capture(payloads), capture(ids), any()) } answers { arg(3) }
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.sinRespuesta } returns MutableStateFlow(false)
        val printConfig = mockk<PrintConfigRepository>(relaxed = true)
        every { printConfig.getCurrentConfig() } returns PrintConfig()
        tableSession.start(
            TableSession.Active(
                tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1",
                version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING,
            ),
        )
        return TableOrderViewModel(
            repository = repository, tableSession = tableSession, printConfigRepository = printConfig,
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = secureStorage,
            syncOutbox = syncOutbox, productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = despachador, comandasPendientesStore = store,
            draftStore = draftStore,
        ).apply {
            addCustomAmount("Pan", 3000)
            addCustomAmount("Café", 4500)
        }
    }

    private fun llavesDe(payload: JsonObject) = payload["items"]!!.jsonArray.map { it.jsonObject["externalId"]!!.jsonPrimitive.content }

    @Test fun `open ack reloads moved combo draft with either coordinator ordering and after cold restart`() = runTest {
        for (coordinatorFirst in listOf(false, true)) {
            val root = java.nio.file.Files.createTempDirectory("table-identity").toFile()
            var subject: TableOrderViewModel? = null
            var cold: TableOrderViewModel? = null
            try {
                val store = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
                val lines = (1..2).map { index -> TableOrderViewModel.PendingLine(
                    com.avoqado.pos.pos.data.model.CartItem(id = "component-$index", type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem("coffee"), name = "Café", unitPrice = 4950,
                        promotionInstanceId = "instance", promotionId = "combo", promotionGroupId = "group-$index", promotionOptionId = "option-$index",
                        serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("desserts", "Con el postre", "STANDARD")), "Con el postre") }
                store.save("venue-1", "local", lines, emptyMap())
                subject = vm(draftStore = store)
                val acks = syncOutbox.acks as MutableSharedFlow<com.avoqado.pos.core.data.sync.SyncAck>
                tableSession.start(tableSession.current()!!.copy(orderId = "local", isProvisional = true))
                subject.loadCheck(); advanceUntilIdle()
                assertEquals(9900, subject.pendingTotalCents)
                coEvery { repository.getOrderDetail("venue-1", "real") } returns Result.success(OrderDetail(id = "real", total = 0.0, version = 1))
                if (coordinatorFirst) {
                    tableSession.promoteProvisional("local", "real", "ORD-real", 1)
                    subject.loadCheck(); advanceUntilIdle()
                }
                store.promote("venue-1", "local", "real")
                acks.emit(com.avoqado.pos.core.data.sync.SyncAck(id = "open", status = "ACKED", result = kotlinx.serialization.json.buildJsonObject {
                    put("localOrderId", kotlinx.serialization.json.JsonPrimitive("local")); put("orderId", kotlinx.serialization.json.JsonPrimitive("real"))
                }))
                advanceUntilIdle()
                assertEquals("real", tableSession.current()!!.orderId)
                assertEquals(lines, subject.pending.value)
                assertEquals(9900, subject.pendingTotalCents)
                cold = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
                tableSession.start(tableSession.current()!!.copy(orderId = "real"))
                coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
                cold.loadCheck(); advanceUntilIdle()
                assertEquals(lines, cold.pending.value)
                assertEquals(9900, cold.pendingTotalCents)
                assertEquals("Unconfirmed products are preserved in the draft, not charged yet", 0, cold.payableTotalCents)
            } finally { subject?.viewModelScope?.cancel(); cold?.viewModelScope?.cancel(); root.deleteRecursively() }
        }
    }

    @Test fun `cold stale provisional floor reference resolves to real bill and retains unsent combo`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("table-cold-alias").toFile()
        var subject: TableOrderViewModel? = null
        try {
            val store = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val lines = (1..2).map { index -> TableOrderViewModel.PendingLine(
                com.avoqado.pos.pos.data.model.CartItem(id = "component-$index", type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem("coffee"), name = "Café", unitPrice = 4950,
                    promotionInstanceId = "instance", promotionId = "combo", promotionGroupId = "group-$index", promotionOptionId = "option-$index",
                    serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("desserts", "Con el postre", "STANDARD")), "Con el postre") }
            store.save("venue-1", "local", lines, emptyMap())
            store.promote("venue-1", "local", "real")
            store.save("venue-1", "real", lines, emptyMap(), OrderDetail(id = "real", total = 109.0, version = 3,
                payments = listOf(com.avoqado.pos.tables.data.OrderDetailPayment(amount = 50.0, tipAmount = 10.0, status = "COMPLETED"))))
            subject = vm(draftStore = store)
            tableSession.start(tableSession.current()!!.copy(orderId = "local", isProvisional = true))
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            subject.loadCheck(); advanceUntilIdle()
            assertEquals("real", tableSession.current()!!.orderId)
            assertEquals(false, tableSession.current()!!.isProvisional)
            assertEquals(lines, subject.pending.value)
            assertEquals(9900, subject.pendingTotalCents)
            assertEquals(4900, subject.payableTotalCents)
            coEvery { syncOutbox.trabajoSinResolverDeLaOrden("venue-1", any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            val beforePay = tableSession.current()
            assertEquals(false, subject.preparePagar())
            assertEquals(beforePay, tableSession.current())
            assertEquals(lines, store.load("venue-1", "real").pending)
            coEvery { repository.getOrderDetail("venue-1", "real") } returns Result.success(store.load("venue-1", "real").cachedCheck!!)
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(true, subject.preparePagar())
            assertEquals(4900, tableSession.current()!!.totalCents)
            assertEquals(lines, subject.pending.value)
        } finally { subject?.viewModelScope?.cancel(); root.deleteRecursively() }
    }

    @Test fun `cold offline restart keeps previous bill and completed partial payments beside new round`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("table-balance").toFile()
        try {
            coEvery { syncOutbox.trabajoSinResolverDeLaOrden("venue-1", any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            val warm = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(
                id = "o1", total = 109.0, subtotal = 99.0, version = 3,
                payments = listOf(com.avoqado.pos.tables.data.OrderDetailPayment(amount = 50.0, tipAmount = 10.0, status = "COMPLETED"),
                    com.avoqado.pos.tables.data.OrderDetailPayment(amount = 20.0, status = "FAILED")),
            ))
            warm.loadCheck(); advanceUntilIdle()
            warm.addCustomAmount("Pan", 3000)
            warm.addCustomAmount("Café", 4500)
            coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
            warm.sendRound(); advanceUntilIdle()
            coEvery { syncOutbox.trabajoSinResolverDeLaOrden("venue-1", any()) } returns TrabajoSinResolver(1, 0, setOf("ADD_ITEMS"), 0)
            assertEquals(4900, warm.payableTotalCents)
            val cold = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            coEvery { syncOutbox.observarEstado(any()) } returns MutableStateFlow("PENDING")
            cold.loadCheck(); advanceUntilIdle()
            assertEquals(4900, cold.payableTotalCents)
            assertEquals(2, cold.queued.value.size)
            assertEquals(109.0, cold.check.value!!.total, 0.0)
            val beforePay = tableSession.current()
            assertEquals(false, cold.preparePagar())
            assertEquals(beforePay, tableSession.current())
            coEvery { syncOutbox.trabajoSinResolverDeLaOrden("venue-1", any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            assertEquals(false, cold.preparePagar())
            assertEquals(beforePay, tableSession.current())
            val acknowledgedCold = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            coEvery { syncOutbox.observarEstado(any()) } returns MutableStateFlow("ACKED")
            acknowledgedCold.loadCheck(); advanceUntilIdle()
            assertEquals("An ack alone cannot replace the previous cached bill", 4900, acknowledgedCold.payableTotalCents)
            assertEquals(false, acknowledgedCold.preparePagar())
            val llavesDeLaRonda = acknowledgedCold.queued.value
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(acknowledgedCold.check.value!!)
            acknowledgedCold.loadCheck(); advanceUntilIdle()
            assertEquals("A detail without the round never adds it to the server balance", 4900, acknowledgedCold.payableTotalCents)
            // hz:cf2c4372:D1: confirmed before a good read that does not carry it ⇒ it lives in another check: it leaves «por sincronizar».
            assertEquals(0, acknowledgedCold.queued.value.size)
            val complete = acknowledgedCold.check.value!!.copy(total = 184.0,
                items = llavesDeLaRonda.mapIndexed { index, line -> com.avoqado.pos.tables.data.OrderDetailItem(id = "sent-$index", externalId = line.externalId) })
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(complete)
            acknowledgedCold.loadCheck(); advanceUntilIdle()
            assertEquals(12400, acknowledgedCold.payableTotalCents)
            assertEquals(0, acknowledgedCold.queued.value.size)
            assertEquals(true, acknowledgedCold.preparePagar())
            assertEquals(12400, tableSession.current()!!.totalCents)
            val reconciledCold = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            reconciledCold.loadCheck(); advanceUntilIdle()
            assertEquals("The fetched total must not also restore its staged round", 12400, reconciledCold.payableTotalCents)
            assertEquals(0, reconciledCold.queued.value.size)
        } finally { root.deleteRecursively() }
    }

    @Test fun `a late older check cannot replace the latest bill or its durable cache`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("table-check-race").toFile()
        try {
            val store = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val subject = vm(draftStore = store)
            val older = CompletableDeferred<Result<OrderDetail>>()
            val newer = CompletableDeferred<Result<OrderDetail>>()
            var reads = 0
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers {
                if (++reads == 1) older.await() else newer.await()
            }
            subject.loadCheck(); advanceUntilIdle()
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(2, reads)
            newer.complete(Result.success(OrderDetail(id = "o1", total = 184.0, version = 5)))
            advanceUntilIdle()
            assertEquals(18400, subject.payableTotalCents)
            older.complete(Result.success(OrderDetail(id = "o1", total = 109.0, version = 3)))
            advanceUntilIdle()
            assertEquals("An older GET must not reduce the bill", 18400, subject.payableTotalCents)
            assertEquals(5, tableSession.current()!!.version)
            assertEquals(184.0, store.load("venue-1", "o1").cachedCheck!!.total, 0.0)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `P1 la ronda en linea lleva las MISMAS llaves que su red de seguridad y con exito la descarta`() = runTest {
        coEvery { repository.addRound(any(), any(), capture(enviados), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        var ok: Boolean? = null
        val vm = vm()

        vm.sendRound { exito, _ -> ok = exito }
        advanceUntilIdle()

        val llave = ids.single()
        assertEquals(listOf("sync:$llave:0", "sync:$llave:1"), llavesDe(payloads.single()))
        assertEquals(listOf("sync:$llave:0", "sync:$llave:1"), enviados.single().map { it.externalId })
        coVerifyOrder {
            syncOutbox.enqueue("venue-1", "ADD_ITEMS", any(), llave, true)
            repository.addRound("venue-1", "o1", any(), 3)
            syncOutbox.descartar("venue-1", llave)
        }
        coVerify(exactly = 0) { syncOutbox.soltar(any(), any()) }
        assertEquals(true, ok)
    }

    @Test
    fun `P1 sin red la ronda NO se encola dos veces - se suelta la misma y las lineas quedan con su llave`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        var ok: Boolean? = null
        var mensaje: String? = null
        val vm = vm()

        vm.sendRound { exito, msg -> ok = exito; mensaje = msg }
        advanceUntilIdle()

        val llave = ids.single()
        coVerify(exactly = 1) { syncOutbox.enqueue(any(), any(), any(), any(), any()) }
        coVerify { syncOutbox.soltar("venue-1", llave) }
        coVerify(exactly = 0) { syncOutbox.descartar(any(), any()) }
        assertEquals(listOf("sync:$llave:0", "sync:$llave:1"), vm.queued.value.map { it.externalId })
        assertEquals(true, ok)
        assertEquals(TableOrderViewModel.MENSAJE_RONDA_SIN_CONEXION, mensaje)
        org.junit.Assert.assertFalse("Guardar la ronda no confirma que salió en papel",
            mensaje.orEmpty().contains("impresa") || mensaje.orEmpty().contains("imprimió"))
    }

    @Test
    fun `un rechazo DEFINITIVO (422) descarta la red de seguridad y deja las lineas para reintentar`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns
            Result.failure(HttpException(Response.error<Any>(422, "{}".toResponseBody(null))))
        var ok: Boolean? = null
        val vm = vm()

        vm.sendRound { exito, _ -> ok = exito }
        advanceUntilIdle()

        coVerify { syncOutbox.descartar("venue-1", ids.single()) }
        coVerify(exactly = 0) { syncOutbox.soltar(any(), any()) }
        assertEquals(2, vm.pending.value.size)
        assertEquals(false, ok)
    }

    @Test
    fun `P1 un 409 NO descarta - la ronda pudo quedar escrita a medias, se suelta con la MISMA llave`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns
            Result.failure(HttpException(Response.error<Any>(409, "{}".toResponseBody(null))))
        var ok: Boolean? = null
        var mensaje: String? = null
        val vm = vm()

        vm.sendRound { exito, msg -> ok = exito; mensaje = msg }
        advanceUntilIdle()

        val llave = ids.single()
        coVerify(exactly = 1) { syncOutbox.enqueue(any(), any(), any(), any(), any()) }
        coVerify { syncOutbox.soltar("venue-1", llave) }
        coVerify(exactly = 0) { syncOutbox.descartar(any(), any()) }
        assertEquals(listOf("sync:$llave:0", "sync:$llave:1"), vm.queued.value.map { it.externalId })
        assertEquals(true, ok)
        assertEquals(TableOrderViewModel.MENSAJE_RONDA_INCIERTA, mensaje)
    }

    @Test
    fun `P1 un 500 tampoco descarta y NO dice Sin conexion - se suelta con la MISMA llave`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns
            Result.failure(HttpException(Response.error<Any>(500, "{}".toResponseBody(null))))
        var mensaje: String? = null
        val vm = vm()

        vm.sendRound { _, msg -> mensaje = msg }
        advanceUntilIdle()

        val llave = ids.single()
        coVerify { syncOutbox.soltar("venue-1", llave) }
        coVerify(exactly = 0) { syncOutbox.descartar(any(), any()) }
        assertEquals(TableOrderViewModel.MENSAJE_RONDA_INCIERTA, mensaje)
    }

    // MARK: - Etapa 3 del KDS (fase 3.4): presupuesto corto, un reintento tras 409 y el despachador del mostrador

    private val cafe = Product(id = "prod-cafe", name = "Café", priceValue = 30.0)
    private fun http(codigo: Int, cuerpo: String = "{}") = HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody(null)))

    @Test
    fun `P1 una ronda colgada se rinde a los 15 s - la suelta con su llave y dice Sin conexion`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers {
            delay(60_000)
            Result.success(UpdatedOrder(id = "o1", version = 4))
        }
        var mensaje: String? = null
        val vm = vm()

        vm.sendRound { _, msg -> mensaje = msg }
        advanceUntilIdle()

        assertEquals(TableOrderViewModel.MENSAJE_RONDA_SIN_CONEXION, mensaje)
        coVerify { syncOutbox.soltar("venue-1", ids.single()) }
        // El reloj virtual es determinista: se rinde EXACTAMENTE en el presupuesto, no «antes del minuto».
        assertEquals(TableOrderViewModel.PRESUPUESTO_RONDA_MS, currentTime)
    }

    /** m-5 de la revisión final: tras el 409 hay UN solo reintento — un bucle retendría la cola del aparato. */
    @Test
    fun `P1 dos 409 seguidos - UN solo reintento y se suelta con la MISMA llave`() = runTest {
        coEvery { repository.addRound(any(), any(), capture(enviados), any()) } returnsMany listOf(
            Result.failure(http(409)),
            Result.failure(http(409)),
            Result.success(UpdatedOrder(id = "o1", version = 9)),
        )
        var mensaje: String? = null
        val vm = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList(), version = 7))

        vm.sendRound { _, msg -> mensaje = msg }
        advanceUntilIdle()

        coVerify(exactly = 2) { repository.addRound(any(), any(), any(), any()) }
        val llave = ids.single()
        assertEquals(enviados[0].map { it.externalId }, enviados[1].map { it.externalId })
        coVerify { syncOutbox.soltar("venue-1", llave) }
        coVerify(exactly = 0) { syncOutbox.descartar(any(), any()) }
        assertEquals(listOf("sync:$llave:0", "sync:$llave:1"), vm.queued.value.map { it.externalId })
        assertEquals(TableOrderViewModel.MENSAJE_RONDA_INCIERTA, mensaje)
    }

    @Test
    fun `P1 un 409 reintenta UNA vez con la version fresca y la MISMA llave`() = runTest {
        val versiones = mutableListOf<Int>()
        coEvery { repository.addRound(any(), any(), capture(enviados), capture(versiones)) } returnsMany listOf(
            Result.failure(http(409)),
            Result.success(UpdatedOrder(id = "o1", version = 8)),
        )
        var ok: Boolean? = null
        val vm = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList(), version = 7))

        vm.sendRound { exito, _ -> ok = exito }
        advanceUntilIdle()

        assertEquals(listOf(3, 7), versiones)
        assertEquals(enviados[0].map { it.externalId }, enviados[1].map { it.externalId })
        coVerify { syncOutbox.descartar("venue-1", ids.single()) }
        coVerify(exactly = 0) { syncOutbox.soltar(any(), any()) }
        assertEquals(true, ok)
    }

    @Test
    fun `P1 un 409 y luego cuenta pagada descarta y NO imprime`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(http(409)),
            Result.failure(http(400, """{"message":"Cannot add items to a paid order"}""")),
        )
        var ok: Boolean? = null
        val vm = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList(), version = 9))
        vm.addProduct(cafe)

        vm.sendRound { exito, _ -> ok = exito }
        advanceUntilIdle()

        assertEquals(false, ok)
        coVerify { syncOutbox.descartar("venue-1", ids.single()) }
        verify(exactly = 0) { dispatcher.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 cuenta ya cobrada en otro aparato se avisa como ERROR en espanol y las lineas se quedan`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(http(409)),
            Result.failure(http(400, """{"message":"Cannot add items to a paid order"}""")),
        )
        var mensaje: String? = null
        val vm = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList(), version = 9))

        vm.sendRound { _, texto -> mensaje = texto }
        advanceUntilIdle()

        val esperado = "Esta cuenta ya se cobró en otro aparato. La ronda no se envió."
        assertEquals(esperado, mensaje)
        assertEquals(esperado, vm.actionMessage.value)
        assertEquals(true, vm.actionIsError.value)
        assertEquals(2, vm.pending.value.size)
    }

    @Test
    fun `un rechazo definitivo cualquiera tampoco se pinta como exito`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(http(422, """{"message":"Producto inactivo"}"""))
        val vm = vm()

        vm.sendRound { _, _ -> }
        advanceUntilIdle()

        assertEquals(true, vm.actionIsError.value)
        assertEquals(2, vm.pending.value.size)
    }

    @Test
    fun `P1 sin red la ronda imprime por el despachador como envio que el servidor NO tiene`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        val vm = vm()
        vm.addProduct(cafe)

        vm.sendRound { _, _ -> }
        advanceUntilIdle()

        val llave = ids.single()
        verify {
            dispatcher.despacharEnFondo(
                venueId = "venue-1", orderNumber = "ORD-1",
                pedidos = match { pedidos -> pedidos.map { it.orderType } == listOf("Mesa 5") },
                orderId = "o1", servidorLaTiene = false, origenDelFolio = "round:$llave", alCambiarEstado = any(),
            )
        }
    }

    @Test
    fun `P1 con la ronda en linea el despachador sabe que el servidor ya la tiene`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        val vm = vm()
        vm.addProduct(cafe)

        vm.sendRound { _, _ -> }
        advanceUntilIdle()

        val llave = ids.single()
        verify {
            dispatcher.despacharEnFondo(
                venueId = "venue-1", orderNumber = "ORD-1",
                pedidos = match { pedidos ->
                    pedidos.map { it.orderType } == listOf("Mesa 5") && pedidos.map { it.etiquetaPantalla } == listOf("Mesa 5") &&
                        pedidos.map { it.curso } == listOf(null) &&
                        // «No lleva comanda»: la ronda es una venta del POS.
                        pedidos.all { it.omitirSinComanda }
                },
                orderId = "o1", servidorLaTiene = true, origenDelFolio = "round:$llave", alCambiarEstado = any(),
            )
        }
    }

    @Test
    fun `P1 si la comanda de la ronda no sale se avisa en la mesa y se guarda para el reintento`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        val store = mockk<ComandasPendientesStore>(relaxed = true)
        val noSalio = EstadoDeComanda.NoSalio(
            estaciones = listOf("Barra"),
            causa = "offline",
            orderNumber = "ORD-1",
            trabajo = TrabajoPendiente(
                planes = emptyList(), config = PrintConfig(), orderNumber = "ORD-1", orderType = "Mesa 5",
                serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = null,
            ),
        )
        every { dispatcher.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            arg<(EstadoDeComanda) -> Unit>(7).invoke(noSalio)
            Job()
        }
        val vm = vm(store)
        vm.addProduct(cafe)

        vm.sendRound { _, _ -> }
        advanceUntilIdle()

        verify(exactly = 1) { store.hoja(any(), any()) } // la guarda el despachador, desde antes de imprimir
        assertEquals("No salió la comanda de: Barra", vm.actionMessage.value)
        assertEquals(true, vm.actionIsError.value)
    }

    /** D6 de Flautas (20-nov): la pantalla de cocina ya tiene la ronda por el servidor y no hay impresora: la mesa no avisa. */
    @Test
    fun `D6 una comanda que su pantalla ya recibe por el servidor no se avisa en la mesa`() = runTest {
        val (vm, store) = rondaQueTermina(
            EstadoDeComanda.NoSalio(estaciones = listOf("COCINA 1"), causa = null, orderNumber = "ORD-1", pantallaLaRecibe = true),
        )

        assertNotEquals("No salió la comanda de: COCINA 1", vm.actionMessage.value)
        verify(exactly = 0) { store.guardar(any(), any()) }
    }

    /**
     * Codex r1 #4: la marca D2 («negocio sin cocina») NO calla la mesa. Una caja que todavía no descargó la config la pone
     * aunque el negocio sí tenga cocina; sin red, el mesero perdería el único aviso de que la ronda no llegó.
     */
    @Test
    fun `D6 la marca de negocio sin cocina sigue avisando en la mesa`() = runTest {
        val (vm, _) = rondaQueTermina(
            EstadoDeComanda.NoSalio(estaciones = listOf("Cocina"), causa = null, orderNumber = "ORD-1", sinImpresoraDeCocina = true),
        )

        assertEquals("No salió la comanda de: Cocina", vm.actionMessage.value)
    }

    /** Manda una ronda en línea cuyo despacho termina en [estado]; devuelve la mesa y el almacén de pendientes. */
    private fun kotlinx.coroutines.test.TestScope.rondaQueTermina(estado: EstadoDeComanda): Pair<TableOrderViewModel, ComandasPendientesStore> {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        val store = mockk<ComandasPendientesStore>(relaxed = true)
        every { dispatcher.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            arg<(EstadoDeComanda) -> Unit>(7).invoke(estado)
            Job()
        }
        val vm = vm(store)
        vm.addProduct(cafe)
        vm.sendRound { _, _ -> }
        advanceUntilIdle()
        return vm to store
    }

    /**
     * 🔴 El mesero manda la ronda y regresa al plano en ese momento (la pantalla de la mesa muere con su
     * `viewModelScope`). Si la comanda de la ronda corriera ahí, se cancelaría a media espera de la impresora: ni
     * reintento, ni aviso, ni pendiente guardado — una comanda perdida sin que nadie se entere. Con el despachador
     * REAL (su ámbito vive con la app) la comanda sigue, se rinde, se GUARDA y se avisa.
     *
     * La impresora espera una puerta que la prueba abre DESPUÉS de cerrar la pantalla: así el despacho está en vuelo
     * cuando se cancela el `viewModelScope` (sin la puerta todo terminaría antes y la prueba no mordería).
     */
    @Test
    fun `P1 cerrar la pantalla de la mesa NO cancela la comanda de la ronda - la que no sale se guarda y se avisa`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        val store = ComandasPendientesStore(object : com.avoqado.pos.printing.data.AlmacenDeTexto {
            @Volatile var texto: String? = null
            override fun leer() = texto
            override fun escribir(texto: String): Boolean { this.texto = texto; return true }
            override fun borrar() { texto = null }
        }).also { it.cargar("venue-1") }
        val configDeBarra = mockk<PrintConfigRepository>(relaxed = true)
        every { configDeBarra.getCurrentConfig() } returns PrintConfig(
            stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_1", active = true)),
            defaultStationId = "st_barra",
        )
        coEvery { configDeBarra.savedConfig(any()) } coAnswers { configDeBarra.getCurrentConfig() }
        val puerta = CompletableDeferred<Unit>()
        val impresora = mockk<ComandaPrinter>(relaxed = true)
        coEvery { impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            puerta.await()
            ComandaPrinter.Result(
                attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "offline",
                failedStations = listOf("Barra"), failedPlans = firstArg(),
            )
        }
        val despachadorReal = ComandaDispatcher(
            configDeBarra,
            ReintentoDeComanda(impresora, esperar = {}, reporteDeComandas = mockk(relaxed = true)),
            mockk(relaxed = true) { every { savedPrinters } returns MutableStateFlow(emptyList()) },
        )
        val vm = vm(store = store, despachador = despachadorReal)
        vm.addProduct(cafe)

        vm.sendRound { _, _ -> }
        advanceUntilIdle()
        vm.viewModelScope.cancel() // el mesero regresó al plano: la pantalla de la mesa ya no existe
        puerta.complete(Unit)

        val limite = System.currentTimeMillis() + 5_000
        while (store.pendiente.value == null && System.currentTimeMillis() < limite) Thread.sleep(5)
        assertEquals(listOf("Barra"), store.pendiente.value?.estaciones)
    }

    /**
     * Task 9 review, ronda 1, m-2: `despacharEnFondo` vive en el ámbito de la app y puede seguir insistiendo
     * minutos después de que el mesero cambie de sucursal. 🔴 D1 (Codex r3 #3): antes no se guardaba (la libreta era de
     * una ranura y la habría enseñado en la sucursal actual) y esa comanda se perdía. Ahora se guarda: la libreta la
     * deja SUSPENDIDA para su sucursal (no la enseña ni la imprime en la nueva; `ComandasPendientesStoreTest` «P1 un
     * trabajo de OTRA sucursal no se publica pero queda suspendido…»).
     */
    @Test
    fun `P1 el venue cambio antes de que la comanda terminara - se guarda y la libreta la suspende`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.success(UpdatedOrder(id = "o1", version = 4))
        val store = mockk<ComandasPendientesStore>(relaxed = true)
        var venueActual = "venue-1"
        val secureStorage = mockk<SecureStorage>(relaxed = true)
        every { secureStorage.venueId } answers { venueActual }
        val noSalioDeVenue1 = EstadoDeComanda.NoSalio(
            estaciones = listOf("Barra"),
            causa = "offline",
            orderNumber = "ORD-1",
            trabajo = TrabajoPendiente(
                planes = emptyList(), config = PrintConfig(), orderNumber = "ORD-1", orderType = "Mesa 5",
                serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = null,
            ),
        )
        every { dispatcher.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            // El mesero ya cambió de sucursal para cuando el despacho (en fondo) por fin reporta.
            venueActual = "venue-2"
            arg<(EstadoDeComanda) -> Unit>(7).invoke(noSalioDeVenue1)
            Job()
        }
        val vm = vm(store = store, secureStorage = secureStorage)
        vm.addProduct(cafe)

        vm.sendRound { _, _ -> }
        advanceUntilIdle()

        verify(exactly = 1) { store.hoja(any(), any()) } // la guarda el despachador, con la sucursal de la ronda
        // El aviso en pantalla SÍ sale — la mesa que sigue abierta no tiene por qué mentir del todo.
        assertEquals("No salió la comanda de: Barra", vm.actionMessage.value)
    }

    // MARK: - D16 (`hz:e5ee98bc:D16`): una ronda guardada nunca vuelve a «por enviar»

    @Test
    fun `D16 la mesa del servidor cambio durante el envio y la ronda encolada no vuelve a por enviar`() = runTest {
        coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers {
            // Mientras la ronda viaja, el acuse de OTRA ronda de esta cuenta cambia la sesión (TableSyncCoordinator).
            tableSession.confirmarCambio("venue-1", setOf("o1"), 4, null, tableSession.contextoActual())
            Result.failure(IOException("sin red"))
        }
        var texto: String? = null
        val vm = vm()
        try {
            vm.sendRound { _, t -> texto = t }
            advanceUntilIdle()
            org.junit.Assert.assertTrue("no pide reenviar: $texto", texto!!.startsWith("Ronda guardada"))
            org.junit.Assert.assertTrue("ya no está por enviar", vm.pending.value.isEmpty())
            assertEquals(ids.single().let { listOf("sync:$it:0", "sync:$it:1") }, vm.queued.value.map { it.externalId })
            vm.sendRound()
            advanceUntilIdle()
            assertEquals("una sola red de seguridad", 1, ids.size)
            coVerify(exactly = 1) { repository.addRound(any(), any(), any(), any()) }
        } finally { vm.viewModelScope.cancel() }
    }

    @Test
    fun `D16 enviada con el disco fallando no deja la ronda por enviar`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("d16-enviada").toFile()
        try {
            coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers {
                root.setWritable(false) // el servidor ya la tiene; el borrador ya no se puede guardar
                Result.success(UpdatedOrder(id = "o1", version = 4))
            }
            val vm = vm(draftStore = com.avoqado.pos.tables.data.TableRoundDraftStore(root))
            try {
                vm.sendRound(); advanceUntilIdle()
                root.setWritable(true)
                org.junit.Assert.assertTrue("ya está en el servidor: no puede seguir por enviar", vm.pending.value.isEmpty())
                vm.sendRound(); advanceUntilIdle()
                coVerify(exactly = 1) { repository.addRound(any(), any(), any(), any()) }
            } finally { vm.viewModelScope.cancel() }
        } finally { root.setWritable(true); root.deleteRecursively() }
    }

    /**
     * Codex r3 #2: mientras la ronda viaja, un acuse viejo de esta cuenta (nació sin red) recarga el borrador; después el SERVIDOR la
     * rechaza. Los productos vuelven a «por enviar»: la recarga no se los quitó a «Enviar».
     */
    @Test
    fun `D16 la recarga durante el envio no se lleva los productos de una ronda rechazada`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("d16-rechazada").toFile()
        try {
            val store = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val vm = vm(draftStore = store)
            try {
                tableSession.start(tableSession.current()!!.copy(localOrderId = "local-0"))
                @Suppress("UNCHECKED_CAST") val acks = syncOutbox.acks as MutableSharedFlow<com.avoqado.pos.core.data.sync.SyncAck>
                coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers {
                    acks.emit(com.avoqado.pos.core.data.sync.SyncAck(id = "ronda-vieja", status = "ACKED", result = kotlinx.serialization.json.buildJsonObject {
                        put("localOrderId", kotlinx.serialization.json.JsonPrimitive("local-0")); put("orderId", kotlinx.serialization.json.JsonPrimitive("o1"))
                    }))
                    Result.failure(HttpException(Response.error<Any>(422, "{}".toResponseBody(null))))
                }
                vm.sendRound()
                advanceUntilIdle()
                assertEquals("el rechazo devuelve los productos", listOf("Pan", "Café"), vm.pending.value.map { it.item.name })
                assertEquals("y la ronda sale del borrador", 0, store.load("venue-1", "o1").rounds.size)
            } finally { vm.viewModelScope.cancel() }
        } finally { root.deleteRecursively() }
    }

    // MARK: - D55 (`hz:8024bc1c:D55`): lo que se toca mientras dice «Enviando…» no se pierde ni cambia la ronda en vuelo

    /** El mesero vuelve a tocar Café mientras la ronda (que ya lleva 1 Café) se manda: esa unidad queda por enviar, también en el disco. */
    @Test
    fun `D55 tocar otra vez un producto mientras se envia no pierde esa unidad`() = runTest {
        for (sinRed in listOf(true, false)) {
            val root = java.nio.file.Files.createTempDirectory("d55-toque").toFile()
            val rondas = mutableListOf<List<AddOrderItemRequest>>()
            val puerta = CompletableDeferred<Unit>()
            coEvery { repository.addRound(any(), any(), capture(rondas), any()) } coAnswers {
                if (rondas.size == 1) puerta.await()
                if (sinRed) Result.failure(IOException("sin red")) else Result.success(UpdatedOrder(id = "o1", version = 4 + rondas.size))
            }
            val store = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val vm = vm(draftStore = store)
            try {
                vm.clearPending(); vm.addProduct(cafe)
                vm.sendRound()
                runCurrent()
                org.junit.Assert.assertTrue("la ronda sigue en vuelo", vm.isSending.value)
                vm.addProduct(cafe)
                assertEquals("sinRed=$sinRed: la unidad nueva ya está guardada en el aparato", 1,
                    store.load("venue-1", "o1").pending.sumOf { it.item.quantity })
                puerta.complete(Unit)
                advanceUntilIdle()
                assertEquals("sinRed=$sinRed: queda 1 Café por enviar", listOf(1), vm.pending.value.map { it.item.quantity })
                vm.sendRound(); advanceUntilIdle()
                assertEquals("sinRed=$sinRed: cada ronda llevó 1 Café", listOf(1, 1), rondas.map { r -> r.sumOf { it.quantity } })
            } finally { vm.viewModelScope.cancel(); root.deleteRecursively() }
        }
    }

    /**
     * Quitar, cambiar de asiento o de cantidad, o «Borrar nuevos artículos» sobre lo que ya se está mandando no lo cambia y dice por
     * qué (la ronda ya va con lo que capturó «Enviar»); lo agregado durante el envío sí se puede quitar.
     */
    @Test
    fun `D55 quitar o cambiar un renglon que ya se esta enviando no lo cambia y dice por que`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers { puerta.await(); Result.failure(http(422)) }
        val vm = vm()
        try {
            val enVuelo = vm.pending.value
            vm.sendRound()
            runCurrent()
            val (pan, cafeLibre) = enVuelo.map { it.item.id }
            vm.removePending(pan)
            vm.cyclePendingSeat(cafeLibre, 4)
            vm.updatePendingQuantity(cafeLibre, 3)
            assertEquals("lo que va en la ronda no cambia", enVuelo, vm.pending.value)
            assertEquals(TableOrderViewModel.RENGLON_EN_VUELO, vm.blockedNotice.value)
            vm.clearPending()
            assertEquals("Borrar nuevos productos deja lo que se está mandando", enVuelo, vm.pending.value)
            org.junit.Assert.assertNotEquals("no dice que borró lo que dejó", "Productos sin enviar borrados", vm.actionMessage.value)
            vm.addCustomAmount("Agua", 2000)
            val agua = vm.pending.value.last().item.id
            vm.cyclePendingSeat(agua, 4)
            assertEquals("lo agregado durante el envío sí se cambia", 1, vm.pending.value.last().seat)
            vm.clearPending()
            assertEquals("y sí se borra", enVuelo, vm.pending.value)
            assertEquals("Productos sin enviar borrados", vm.actionMessage.value)
            assertEquals("y dice qué quedó", TableOrderViewModel.RENGLON_EN_VUELO, vm.blockedNotice.value)
            puerta.complete(Unit)
            advanceUntilIdle()
            assertEquals("el rechazo devuelve lo que se mandó, sin cambios", enVuelo, vm.pending.value)
            org.junit.Assert.assertNull("al terminar, «Ya se está enviando…» ya no es cierto", vm.blockedNotice.value)
        } finally { vm.viewModelScope.cancel() }
    }

    /**
     * hz:61702e3d:D4 (red lenta, OrderPAD): «Pagar» gris tocado mientras «Enviar» va en camino dice que ya se está enviando, y al
     * terminar el envío los dos avisos de «Pagar» se van solos; antes «Toca «Enviar»…» se quedaba junto a «Pagar $90.00» y «Guardar».
     */
    @Test
    fun `D4 el aviso de Pagar gris se va solo cuando termina el envio`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repository.addRound(any(), any(), any(), any()) } coAnswers { puerta.await(); Result.success(UpdatedOrder(id = "o1", version = 4)) }
        val vm = vm()
        try {
            vm.showBlockedReason(TableOrderViewModel.PRIMERO_ENVIA_PARA_COBRAR)
            runCurrent()
            assertEquals("con productos por enviar el aviso sigue siendo cierto", TableOrderViewModel.PRIMERO_ENVIA_PARA_COBRAR, vm.blockedNotice.value)
            vm.sendRound()
            runCurrent()
            vm.showBlockedReason(TableOrderViewModel.PAGAR_EN_VUELO)
            runCurrent()
            assertEquals(TableOrderViewModel.PAGAR_EN_VUELO, vm.blockedNotice.value)
            puerta.complete(Unit)
            advanceUntilIdle()
            assertEquals("ya se envió todo", emptyList<Any>(), vm.pending.value)
            org.junit.Assert.assertNull("al terminar, el aviso de «Pagar» ya no es cierto", vm.blockedNotice.value)
            vm.showBlockedReason(TableOrderViewModel.PAGAR_EN_VUELO) // toque tardío con el texto del dibujo anterior (Codex r1 #1)
            org.junit.Assert.assertNull("un toque tardío no lo revive", vm.blockedNotice.value)

            vm.addCustomAmount("Agua", 2000)
            vm.showBlockedReason(TableOrderViewModel.PAGAR_EN_VUELO)
            assertEquals("sin envío en curso dice lo de hoy", TableOrderViewModel.PRIMERO_ENVIA_PARA_COBRAR, vm.blockedNotice.value)
            vm.clearPending()
            runCurrent()
            org.junit.Assert.assertNull("sin nada por enviar, «Toca «Enviar»» tampoco", vm.blockedNotice.value)
        } finally { vm.viewModelScope.cancel() }
    }

    /** D59 (Codex r2): tras releer una cuenta que el servidor ya marcó pagada, el botón dice «Ya pagada» (no «Pagar $0.00»). */
    @Test
    fun `D59 la cuenta que el servidor ya marco pagada pinta Ya pagada en el boton`() = runTest {
        val vm = vm()
        try {
            coEvery { repository.getOrderDetail(any(), any()) } returns
                Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", paymentStatus = "PAID", items = emptyList()))
            vm.loadCheck()
            advanceUntilIdle()
            assertEquals(MESA_YA_PAGADA, vm.motivoCobradaAqui)
        } finally { vm.viewModelScope.cancel() }
    }

    /** hz:0dc01bdd:D3 (Codex, código r1 #2): el botón decía «Ya pagada» y junto a la mesa se seguía pudiendo elegir «Para llevar». */
    @Test
    fun `D3 el tipo de una cuenta ya pagada no se cambia y se dice por que`() = runTest {
        val vm = vm()
        try {
            org.junit.Assert.assertTrue("abierta, se puede", vm.puedeCambiarElTipo())
            coEvery { repository.getOrderDetail(any(), any()) } returns
                Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", paymentStatus = "PAID", items = emptyList()))
            vm.loadCheck()
            advanceUntilIdle()
            org.junit.Assert.assertFalse(vm.puedeCambiarElTipo())
            assertEquals("La cuenta ya se pagó: el tipo de pedido ya no se cambia.", vm.actionMessage.value)
            // Codex r2 #2: la ventana ya estaba abierta cuando la cobraron en otra caja, y el MESERO toca «Guardar».
            vm.consumeActionMessage()
            vm.updateDetails(orderType = "PICKUP")
            advanceUntilIdle()
            io.mockk.coVerify(exactly = 0) { repository.updateOrderDetails(any(), any(), any(), any()) }
            assertEquals("La cuenta ya se pagó: el tipo de pedido ya no se cambia.", vm.actionMessage.value)
        } finally { vm.viewModelScope.cancel() }
        // La pantalla completa no se monta aquí: se vigila que la pastilla y Acciones abran la ventana por la misma puerta.
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        assertEquals(1, Regex("showFulfillmentDialog = true").findAll(pantalla).count())
        assertEquals(1, Regex("puedeCambiarElTipo\\(\\)\\) showFulfillmentDialog = true").findAll(pantalla).count())
    }

    /**
     * D72 (D3, 13-nov): «Borrar nuevos artículos» salió con el círculo ROJO y «Esa estación no tiene impresora…» aunque borró
     * bien. Ese rojo y esa pista eran de la comanda anterior que no salió: un aviso escrito a mano no los limpiaba.
     */
    @Test
    fun `D72 un aviso que salio bien no hereda el rojo ni la pista de un error anterior`() = runTest {
        val vm = vm()
        try {
            vm.showError("No salió la comanda de: Cocina", TableOrderViewModel.PISTA_COMANDA_SIN_IMPRESORA)
            vm.consumeActionMessage()
            vm.clearPending()
            assertEquals("Productos sin enviar borrados", vm.actionMessage.value)
            org.junit.Assert.assertFalse("salió bien: no va en rojo", vm.actionIsError.value)
            org.junit.Assert.assertNull("y sin la pista de la impresora", vm.actionHint.value)

            // Igual si el error todavía estaba en pantalla cuando llega el aviso nuevo.
            vm.showError("No salió la comanda de: Cocina", TableOrderViewModel.PISTA_COMANDA_SIN_IMPRESORA)
            vm.sortPending(TableOrderViewModel.CartSort.NOMBRE)
            assertEquals("Carrito ordenado — por nombre", vm.actionMessage.value)
            org.junit.Assert.assertFalse(vm.actionIsError.value)
            org.junit.Assert.assertNull(vm.actionHint.value)
        } finally { vm.viewModelScope.cancel() }
    }
}
