package com.avoqado.pos.tables.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:52819893:D7 · MESAS → PAGAR, pago mixto: la CAJERA cobra un abono de $40 con $50, sale «Entrega el cambio $10» y, sin tocar
 * «Listo», regresa a la cuenta. La cuenta de la mesa enseña el MISMO aviso (lo anotó el cobro en [AvisosDeCambioDeMesa]) hasta
 * «Listo», y mientras tanto «Dividir la cuenta» espera (la pantalla lo lee de [TableOrderViewModel.cambiosPorEntregar]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CambioPorEntregarEnLaMesaTest {
    @get:Rule val main = MainDispatcherRule()

    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val syncOutbox = mockk<SyncOutbox>(relaxed = true)
    private val tableSession = TableSession()
    private var ahora = 1_000_000L
    private val avisos = AvisosDeCambioDeMesa { ahora }
    private val abono = CambioDeMesa("p-abono", cents = 1_000, pagadoCents = 4_000, recibidoCents = 5_000)

    private fun cuenta(orderId: String) = TableSession.Active(
        tableId = "t1", tableNumber = "5", areaName = null, orderId = orderId, orderNumber = "ORD-$orderId",
        version = 3, totalCents = 10_000, mode = TableSession.Mode.ORDERING,
    )

    private fun vm(): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { syncOutbox.acks } returns MutableSharedFlow()
        every { syncOutbox.pendingCount } returns MutableStateFlow(0)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        val printConfig = mockk<PrintConfigRepository>(relaxed = true)
        every { printConfig.getCurrentConfig() } returns PrintConfig()
        tableSession.start(cuenta("o1"))
        return TableOrderViewModel(
            repository = repository, tableSession = tableSession, printConfigRepository = printConfig,
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-1" },
            syncOutbox = syncOutbox, productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity,
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true),
            draftStore = TableRoundDraftStore(java.nio.file.Files.createTempDirectory("cambio-mesa").toFile()),
            avisosDeCambio = avisos,
        )
    }

    @Test fun `la cuenta enseña el cambio que el cobro dejó sin Listo`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        assertEquals(listOf(abono), mesa.cambiosPorEntregar.value)
    }

    @Test fun `el cobro anota con la cuenta abierta y la cuenta lo ve sin reabrirla`() = runTest {
        val mesa = vm(); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
        avisos.anotar("venue-1", "o1", abono); advanceUntilIdle()
        assertEquals(listOf(abono), mesa.cambiosPorEntregar.value)
    }

    @Test fun `el cambio de OTRA cuenta no sale en esta`() = runTest {
        avisos.anotar("venue-1", "o2", abono)
        avisos.anotar("venue-2", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
    }

    @Test fun `Listo en la cuenta lo quita aqui y en el cobro`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        mesa.entregarCambios(mesa.cambiosPorEntregar.value); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
        assertTrue(avisos.leer("venue-1", "o1").isEmpty())
    }

    @Test fun `Listo quita solo los que estaban a la vista`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        val aLaVista = mesa.cambiosPorEntregar.value
        val otro = CambioDeMesa("p-otro", 500, 1_500, 2_000)
        avisos.anotar("venue-1", "o1", otro)
        mesa.entregarCambios(aLaVista); advanceUntilIdle()
        assertEquals(listOf(otro), mesa.cambiosPorEntregar.value)
    }

    @Test fun `el relevo por PIN lo quita de la cuenta abierta`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        avisos.vaciar(); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
    }

    // Codex D7 r1 #3: lo vencido (12 h) que descarta otra lectura (p. ej. «Pagar») tampoco se queda en la cuenta.
    @Test fun `lo vencido que descarta el cobro se va tambien de la cuenta`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        ahora += AvisosDeCambioDeMesa.VIGENCIA_MS
        assertTrue(avisos.leer("venue-1", "o1").isEmpty()); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
    }

    // Codex D7 r2 #2: tras «Listo», «Primero entrega el cambio…» ya no es cierto: se va. Otro motivo no se toca.
    @Test fun `al irse el aviso se va tambien el motivo de Dividir`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        mesa.showBlockedReason(PRIMERO_ENTREGA_EL_CAMBIO)
        mesa.entregarCambios(mesa.cambiosPorEntregar.value); advanceUntilIdle()
        assertNull(mesa.blockedNotice.value)
    }

    @Test fun `al irse el aviso otro motivo se queda`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        mesa.showBlockedReason("Primero envía la ronda a cocina.")
        mesa.entregarCambios(mesa.cambiosPorEntregar.value); advanceUntilIdle()
        assertEquals("Primero envía la ronda a cocina.", mesa.blockedNotice.value)
    }

    @Test fun `al cambiar de cuenta se lee la nueva`() = runTest {
        avisos.anotar("venue-1", "o1", abono)
        val mesa = vm(); advanceUntilIdle()
        tableSession.start(cuenta("o2")); advanceUntilIdle()
        assertTrue(mesa.cambiosPorEntregar.value.isEmpty())
        tableSession.start(cuenta("o1")); advanceUntilIdle()
        assertEquals(listOf(abono), mesa.cambiosPorEntregar.value)
    }
}
