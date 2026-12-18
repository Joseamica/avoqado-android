package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:bddf63f4:D1 (Codex r11 #2 y r12 #1): un disparo que llega con un aviso rojo en la cuenta («No salió la comanda») entra, como siempre
 * entró con el lector de la Sunmi, pero su «marcaba 0» no tapa el aviso rojo: la cuenta guarda UN aviso y el de cocina hay que leerlo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PistolaConAvisoEnLaMesaTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val tableSession = TableSession()
    private val agotada = Product(id = "prod-coca", name = "Coca-Cola 600ml", priceValue = 25.0, trackInventory = true, availableQuantity = 0)

    private fun vm(root: java.io.File): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(OrderDetail(id = "o1", orderNumber = "ORD-1", items = emptyList()))
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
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
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-1" },
            syncOutbox = syncOutbox, productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true), draftStore = TableRoundDraftStore(root),
        )
    }

    private fun conDirectorio(body: (java.io.File) -> Unit) {
        val root = java.nio.file.Files.createTempDirectory("pistola-con-aviso").toFile()
        try { body(root) } finally { root.deleteRecursively() }
    }

    @Test fun `P1 con un aviso rojo el producto agotado entra y no tapa el aviso`() = runTest {
        conDirectorio { root ->
            val subject = vm(root)
            subject.showError("No salió la comanda de: Cocina")
            subject.addProduct(agotada)
            assertEquals(1, subject.pending.value.sumOf { it.item.quantity })
            assertEquals("No salió la comanda de: Cocina", subject.actionMessage.value)
            assertTrue(subject.actionIsError.value)
            subject.viewModelScope.cancel()
        }
    }

    /** Codex r13 #2: tampoco tapa un aviso que se lee sin ser rojo (el del descuento que se quitó al cambiar de cliente dura 5 s). */
    @Test fun `P1 con un aviso que se lee el producto agotado entra y no lo tapa`() = runTest {
        conDirectorio { root ->
            val subject = vm(root)
            val aviso = "Se quitó el descuento «Promoción» porque era del cliente anterior."
            subject.showMessage(aviso)
            subject.addProduct(agotada)
            assertEquals(1, subject.pending.value.sumOf { it.item.quantity })
            assertEquals(aviso, subject.actionMessage.value)
            subject.viewModelScope.cancel()
        }
    }

    @Test fun `sin aviso o con uno de la pistola el de agotado sale como siempre`() = runTest {
        conDirectorio { root ->
            val subject = vm(root)
            subject.addProduct(agotada)
            assertTrue(subject.actionMessage.value!!.endsWith(TableOrderViewModel.AVISO_DE_AGOTADO))
            subject.consumeActionMessage()
            subject.showMessage("${TableOrderViewModel.RONDA_ENVIADA}Mesa 5")
            subject.addProduct(agotada)
            assertEquals(2, subject.pending.value.sumOf { it.item.quantity })
            assertTrue(subject.actionMessage.value!!.endsWith(TableOrderViewModel.AVISO_DE_AGOTADO))
            subject.viewModelScope.cancel()
        }
    }
}
