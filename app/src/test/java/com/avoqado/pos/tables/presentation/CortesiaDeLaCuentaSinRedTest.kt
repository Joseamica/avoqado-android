package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.CompItemRequest
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.coloresDeMesaEnMemoria
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

private const val VENUE = "test-cortesia-sin-red"
private const val CUENTA = "cuenta-del-servidor"
private val MESA_5 = TableSession.Active(tableId = "mesa", tableNumber = "5", areaName = null, orderId = CUENTA, orderNumber = "1",
    version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING)

/**
 * hz:1c2e2347:D7: «Cortesía en la cuenta» de quien tiene el permiso, dada SIN internet. Se guarda con los renglones que la caja veía al abrir
 * la ventana del motivo: al subir, el SERVIDOR regala ésos y no el postre que otra tablet agregó mientras tanto. El repositorio es el de
 * verdad: se mira lo que queda en la cola y lo que llega al SERVIDOR.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CortesiaDeLaCuentaSinRedTest {
    @get:Rule val main = MainDispatcherRule()

    /** Los renglones de la cuenta como los tiene el SERVIDOR. */
    private var enElServidor = listOf("agua", "tacos")
    private var alRegalar: suspend () -> SimpleSuccessResponse = { throw IOException("sin red") }
    private val cuerpos = mutableListOf<CompItemRequest>()
    private val cola = mutableListOf<Pair<String, JsonObject>>()
    /** Lo de esta cuenta que sigue en la cola de esta tablet. */
    private var filas = emptyList<FilaDeLaOrden>()
    private val sesion = TableSession()

    private val api = mockk<ApiService>(relaxed = true) {
        coEvery { getOrderDetail(VENUE, any()) } answers {
            OrderDetailResponse(order = OrderDetail(id = secondArg(), total = 100.0, version = 3,
                items = enElServidor.map { OrderDetailItem(id = it, productName = it, quantity = 1, unitPrice = 50.0, total = 50.0) }))
        }
        coEvery { addOrderItems(any(), any(), any()) } throws IOException("sin red")
        coEvery { compWholeOrder(VENUE, any(), capture(cuerpos)) } coAnswers { alRegalar() }
        // El plano no es de esta prueba: con una respuesta, o con su copia en disco ilegible, dejaría un hilo de fondo que tumba a la que siga.
        coEvery { getTables(any()) } coAnswers { awaitCancellation() }
    }
    private val outbox = mockk<SyncOutbox>(relaxed = true) {
        every { acks } returns MutableSharedFlow()
        every { pendingCount } returns MutableStateFlow(0)
        coEvery { trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { filasSinResolverDeLaOrden(any(), any()) } answers { if (CUENTA in secondArg<Set<String>>()) filas else emptyList() }
        coEvery { enqueue(any(), any(), any(), any(), any(), any()) } answers { cola += secondArg<String>() to thirdArg<JsonObject>(); arg(3) }
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns VENUE
        every { venuePermissions } returns listOf("orders:comp")
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    /** El mismo para la pantalla y el repositorio, como en la app: el plano lee de ahí las otras llaves de la cuenta. */
    private val borradores = TableRoundDraftStore(Files.createTempDirectory("cortesia-sin-red").toFile())
    private val repo = TableServiceRepository(api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true).also { coEvery { it.get(any()) } returns null }), outbox, sesion, mockk(relaxed = true), borradores,
        coloresDeMesaEnMemoria())

    private fun conLaCuenta(prueba: suspend TestScope.(TableOrderViewModel) -> Unit) = runTest {
        sesion.start(MESA_5, VENUE)
        val vm = TableOrderViewModel(repository = repo, tableSession = sesion,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true) { every { getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = almacen, syncOutbox = outbox,
            productsRepository = mockk(relaxed = true), connectivityMonitor = red, timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true),
            draftStore = borradores)
        vm.loadCheck()
        advanceUntilIdle()
        try { prueba(vm) } finally { vm.viewModelScope.cancel() }
    }

    private fun TestScope.enviaUnFlan(vm: TableOrderViewModel) {
        vm.addProduct(Product(id = "flan", name = "Flan", priceValue = 90.0))
        vm.sendRound()
        advanceUntilIdle()
    }

    private fun enCola(tipo: String) = cola.filter { it.first == tipo }.map { it.second }

    /** El intento de `develop` y, si va, la lista. */
    private fun intento(vistos: List<String>? = null) = JsonObject(mapOf("orderId" to JsonPrimitive(CUENTA), "reason" to JsonPrimitive("Queja")) +
        vistos?.let { mapOf("baseItemIds" to JsonArray(it.map { id -> JsonPrimitive(id) })) }.orEmpty())

    @Test fun `sin red, la cortesía de la cuenta encola los renglones que se veían al abrir la ventana`() = conLaCuenta { vm ->
        enviaUnFlan(vm) // sin internet: ya se ve en la cuenta, con la llave que lleva en la cola
        vm.addCustomAmount("Sin mandar", 12_000)
        val vistos = vm.renglonesALaVista()
        vm.compWholeCheck("Queja", vistos)
        advanceUntilIdle()
        val flan = enCola("ADD_ITEMS").single()["items"]!!.jsonArray.single().jsonObject["externalId"]!!.jsonPrimitive.content
        assertEquals("lo sin mandar no va", listOf(intento(listOf("agua", "tacos", flan))), enCola("COMP_ORDER"))
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, vm.actionMessage.value)
    }

    @Test fun `otra caja agrega algo con la ventana del motivo abierta, o mientras el SERVIDOR no contesta - no entra a la lista`() {
        conLaCuenta { vm ->
            val vistos = vm.renglonesALaVista()
            enElServidor = listOf("agua", "tacos", "postre-de-otra-caja")
            vm.loadCheck()
            advanceUntilIdle()
            assertTrue("ya se ve detrás de la ventana", "postre-de-otra-caja" in vm.renglonesALaVista())
            vm.compWholeCheck("Queja", vistos)
            advanceUntilIdle()
            assertEquals(listOf(intento(listOf("agua", "tacos"))), enCola("COMP_ORDER"))
        }
        enElServidor = listOf("agua", "tacos")
        cola.clear()
        conLaCuenta { vm ->
            val seRinde = CompletableDeferred<Unit>()
            alRegalar = { seRinde.await(); throw java.net.SocketTimeoutException("sin respuesta") }
            vm.compWholeCheck("Queja")
            enElServidor = listOf("agua", "tacos", "postre-de-otra-caja")
            vm.loadCheck()
            enviaUnFlan(vm) // y desde esta misma caja, otra ronda
            assertTrue("la cuenta en pantalla ya creció", vm.renglonesALaVista().size > 2)
            seRinde.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(intento(listOf("agua", "tacos"))), enCola("COMP_ORDER"))
        }
    }

    /** El plano no tiene los renglones a la vista. */
    @Test fun `el lote del plano encola lo mismo que en develop`() = runTest {
        val mesa = DiningTable("mesa", "5", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary(CUENTA, "1", total = 100.0)))
        val conLaMesa = spyk(repo) { every { tables } returns MutableStateFlow(listOf(mesa)) } // sólo se regala si sigue en su mesa
        val plano = TablesViewModel(conLaMesa, mockk(relaxed = true), sesion, mockk(relaxed = true), almacen, outbox, mockk(relaxed = true),
            FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        try {
            plano.bulkCortesia(listOf(mesa), "Queja") { _, _, _ -> }
            esperarHasta("encolar la cortesía") { enCola("COMP_ORDER").isNotEmpty() } // antes lee del disco qué hay en la cola
            assertEquals(listOf(intento()), enCola("COMP_ORDER"))
            esperarHasta("terminar el lote") { plano.loteEnCurso.value == null } // si sigue en su hilo del disco, truena en la prueba que siga
        } finally { plano.viewModelScope.cancel() }
    }

    @Test fun `en línea, el cuerpo es el de develop`() = conLaCuenta { vm ->
        alRegalar = { SimpleSuccessResponse() }
        vm.compWholeCheck("Queja")
        advanceUntilIdle()
        assertEquals(listOf(CompItemRequest("Queja")), cuerpos)
        assertEquals("Cuenta de cortesía — Queja", vm.actionMessage.value)
        assertEquals(emptyList<Any>(), cola)
    }

    /** El SERVIDOR acepta 500; recortada, cobraría lo que la caja sí veía. */
    @Test fun `501 renglones - sin lista`() = runTest {
        val vistos = List(501) { "r-$it" }
        repo.compWholeOrder(VENUE, CUENTA, "Queja", vistos.dropLast(1))
        repo.compWholeOrder(VENUE, CUENTA, "Queja", vistos)
        assertEquals(listOf(intento(vistos.dropLast(1)), intento()), enCola("COMP_ORDER"))
    }

    @Test fun `la lista viaja sin vacíos ni repetidos, y vacía también viaja`() = runTest {
        repo.compWholeOrder(VENUE, CUENTA, "Queja", listOf("agua", "sync:r7:0", "agua", ""))
        repo.compWholeOrder(VENUE, CUENTA, "Queja", emptyList())
        assertEquals(listOf(intento(listOf("agua", "sync:r7:0")), intento(emptyList())), enCola("COMP_ORDER"))
    }

    /**
     * Lo dividido por puesto sigue a la vista: el SERVIDOR recibe primero la división, hallaría eso en otra cuenta y rechazaría toda la
     * cortesía. Lo que se fue con «Separar» ya no está a la vista (hz:14c40593:D4): sin la lista regalaría lo que agregó otra caja.
     */
    @Test fun `con la cuenta dividida por puesto sin subir no viaja la lista - rechazada, separada, o con otra cosa en la cola, sí`() = runTest {
        val vistos = listOf("agua", "tacos")
        suspend fun encolada(tipo: String, estado: String): JsonObject {
            filas = listOf(FilaDeLaOrden("f", tipo, estado, null))
            cola.clear()
            repo.compWholeOrder(VENUE, CUENTA, "Queja", vistos)
            return enCola("COMP_ORDER").single()
        }
        for (estado in listOf("PENDING", "HELD")) {
            assertEquals("por puesto $estado", intento(), encolada("SPLIT_BY_SEAT", estado))
            assertEquals("separada $estado", intento(vistos), encolada("SPLIT_ORDER", estado))
        }
        assertEquals("rechazada: sigue todo aquí", intento(vistos), encolada("SPLIT_BY_SEAT", "REJECTED"))
        assertEquals(intento(vistos), encolada("ADD_ITEMS", "PENDING"))
    }

    @Test fun `dividen la cuenta por puesto mientras el SERVIDOR no contesta la cortesía - sin lista`() = runTest {
        alRegalar = {
            filas = listOf(FilaDeLaOrden("f", "SPLIT_BY_SEAT", "PENDING", null))
            throw IOException("sin red")
        }
        repo.compWholeOrder(VENUE, CUENTA, "Queja", listOf("agua", "tacos"))
        assertEquals(listOf(intento()), enCola("COMP_ORDER"))
    }

    @Test fun `la mesa abierta sin internet se confirma y el mesero sale mientras el SERVIDOR no contesta - sigue yendo con su id local`() = runTest {
        sesion.start(MESA_5.copy(orderId = "cuenta-local", localOrderId = "cuenta-local", isProvisional = true), VENUE)
        alRegalar = {
            sesion.promoteProvisional("cuenta-local", CUENTA, "1", 2)
            assertTrue(sesion.estacionar(VENUE, sesion.current()!!))
            throw IOException("sin red")
        }
        assertEquals(Aplicado.AL_SINCRONIZAR, repo.compWholeOrder(VENUE, "cuenta-local", "Queja", listOf("sync:r1:0")).getOrThrow())
        val intento = enCola("COMP_ORDER").single()
        assertEquals("cuenta-local", intento["localOrderId"]?.jsonPrimitive?.content)
        assertEquals(setOf("localOrderId", "reason", "baseItemIds"), intento.keys)
    }
}
