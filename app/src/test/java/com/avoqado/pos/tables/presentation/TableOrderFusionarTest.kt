package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * «Fusionar cuentas» nunca ofrece la cuenta abierta (29-nov, tableta real): una ficha recién abierta va siempre por la cola, así que su
 * sesión guarda el id LOCAL mientras el plano ya trae el del SERVIDOR. Se reconoce por todos sus ids, como hace la cola.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderFusionarTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val tableSession = TableSession()
    private val ana = OpenCheckSummary(id = "o-srv", orderNumber = "ORD-2", name = "Ana")
    private val juan = OpenCheckSummary(id = "o-juan", orderNumber = "ORD-1", name = "Juan")
    private fun ficha(n: Int, vararg cuentas: OpenCheckSummary) =
        DiningTable(id = "f$n", number = "Barra $n", capacity = 1, isTabSlot = true, status = "OCCUPIED", openOrders = cuentas.toList())

    private fun vm(plano: List<DiningTable>, orderId: String, provisional: Boolean, ligas: Map<String, String>): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(plano)
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { repository.idVigente(any(), any()) } answers { ligas[secondArg()] ?: secondArg() }
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = orderId, orderNumber = "ORD-2", items = emptyList()))
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        val printConfig = mockk<PrintConfigRepository>(relaxed = true)
        every { printConfig.getCurrentConfig() } returns PrintConfig()
        tableSession.start(
            TableSession.Active(
                tableId = "f1", tableNumber = "Barra 1", areaName = null, orderId = orderId, orderNumber = "ORD-2",
                version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = provisional,
                esFicha = true, nombreDeCuenta = "Ana",
            ),
        )
        return TableOrderViewModel(
            repository = repository, tableSession = tableSession, printConfigRepository = printConfig,
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-1" },
            syncOutbox = syncOutbox, productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true), draftStore = TableRoundDraftStore(java.nio.file.Files.createTempDirectory("fusionar").toFile()),
        ).also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    @Test fun `una ficha recien abierta con id local no sale en su propia lista, aunque el plano ya traiga el del servidor`() = runTest {
        val s = vm(listOf(ficha(1, ana), ficha(2, juan)), orderId = "local-1", provisional = true, ligas = mapOf("local-1" to "o-srv"))
        assertEquals(listOf("o-juan"), s.cuentasParaFusionar().map { it.second.id })
    }

    @Test fun `con la sesion ya en el id del servidor tampoco sale la provisional del plano que la cola ligo a ella`() = runTest {
        val provisional = ana.copy(id = "local-1", isProvisional = true)
        val s = vm(listOf(ficha(1, provisional), ficha(2, juan)), orderId = "o-srv", provisional = false, ligas = mapOf("local-1" to "o-srv"))
        assertEquals(listOf("o-juan"), s.cuentasParaFusionar().map { it.second.id })
    }

    @Test fun `una mesa del plano sin ligas se filtra como hoy, por su id`() = runTest {
        val s = vm(listOf(ficha(1, ana), ficha(2, juan)), orderId = "o-srv", provisional = false, ligas = emptyMap())
        assertEquals(listOf("o-juan"), s.cuentasParaFusionar().map { it.second.id })
    }

    @Test fun `al abrir las listas de cuentas se relee el plano del negocio (D3)`() = runTest {
        val s = vm(listOf(ficha(1, ana), ficha(2, juan)), orderId = "o-srv", provisional = false, ligas = emptyMap())
        s.releerCuentasDelPlano()
        testScheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 1) { repository.refresh("venue-1") }
    }

    @Test fun `el rechazo consigo misma no lleva la pista de reversar el pago, los demas si`() {
        assertNull(pistaDeFusionar("No se puede fusionar una cuenta consigo misma"))
        assertNotNull(pistaDeFusionar("La cuenta origen ya tiene pagos; no se puede fusionar"))
    }
}
