package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * hz:61702e3d:D3 (9-dic, Sunmi OrderPAD, POS SOLO · Mesas): la ronda que el SERVIDOR rechazó seguía en la mesa como «Comanda
 * registrada — por sincronizar» (nunca va a sincronizar), y después de «Marcar resuelta» seguía ahí con «Saldo por confirmar» hasta
 * salir al plano. Ahora se pinta como rechazada mientras espera al gerente y se quita en cuanto él la resuelve. VM, sesión y
 * borrador reales; la cola es una lista, como la lee `SyncOutbox`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RondaRechazadaEnPantallaTest {
    @get:Rule val main = MainDispatcherRule()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 4)
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v-d3" }
    private val root = java.nio.file.Files.createTempDirectory("d3-rechazada").toFile()
    private val drafts = TableRoundDraftStore(root)
    private val cola = mutableListOf<FilaDeLaOrden>()

    @After fun limpiar() { root.deleteRecursively() }

    private fun vm(): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns acks
        every { outbox.pendingCount } returns MutableStateFlow(0)
        every { outbox.observarEstado(any()) } answers { flowOf(cola.firstOrNull { it.id == firstArg<String>() }?.estado) }
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
        }
        coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } answers { cola.toList() }
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } answers {
            TrabajoSinResolver(cola.size, cola.count { it.estado == "REJECTED" }, cola.map { it.tipo }.toSet(), 0)
        }
        coEvery { repository.getOrderDetail(any(), any()) } returns
            Result.success(OrderDetail("o1", orderNumber = "ORD-1", paymentStatus = "PENDING", items = emptyList()))
        // Sin internet: la ronda no llega en línea y se queda en la cola con su llave.
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(java.io.IOException("sin red"))
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(false)
        session.start(TableSession.Active("t1", "5", "Patio", "o1", "ORD-1", 1, 6000, TableSession.Mode.ORDERING))
        return TableOrderViewModel(repository, session, config, mockk(relaxed = true), mockk<PrinterService>(relaxed = true), storage,
            outbox, mockk(relaxed = true), connectivity, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            draftStore = drafts)
    }

    /** MESERO agrega «Papas» sin red y toca «Guardar»: la ronda queda «por sincronizar». Devuelve su llave. */
    private fun TestScope.rondaSinRed(subject: TableOrderViewModel): String {
        subject.loadCheck(); advanceUntilIdle()
        subject.addCustomAmount("Papas", 2500); subject.sendRound(); advanceUntilIdle()
        assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
        return cola.single { it.tipo == "ADD_ITEMS" }.id
    }

    /** Vuelve la red y el SERVIDOR rechaza la ronda: la fila queda REJECTED y llega su acuse (sin resultado). */
    private suspend fun rechazar(llave: String) {
        cola.replaceAll { if (it.id == llave) it.copy(estado = "REJECTED") else it }
        acks.emit(SyncAck(llave, "REJECTED"))
    }

    @Test fun `la ronda rechazada se pinta como rechazada, no como por sincronizar`() = runTest {
        val subject = vm()
        try {
            val llave = rondaSinRed(subject)
            assertEquals(emptySet<String>(), subject.rondasRechazadas.value)
            rechazar(llave); advanceUntilIdle()
            assertEquals(setOf(llave), subject.rondasRechazadas.value)
            // Sigue visible mientras el gerente no la resuelve (fue a cocina y no está en la cuenta del servidor).
            assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `marcar resuelta la quita de la pantalla abierta y relee la cuenta`() = runTest {
        val subject = vm()
        try {
            val llave = rondaSinRed(subject)
            rechazar(llave); advanceUntilIdle()
            clearMocks(repository, answers = false, recordedCalls = true, childMocks = false)
            // GERENTE toca «Marcar resuelta»: sale del borrador en disco ANTES que su fila (SyncOutbox.dismissRejected), sin acuse.
            drafts.descartarRonda("v-d3", "o1", llave); cola.removeAll { it.id == llave }
            subject.ponerAlDiaLasRondasDeLaCola(); advanceUntilIdle() // la pantalla lo pide al cambiar lo rechazado
            assertEquals(emptyList<String>(), subject.queued.value.map { it.item.name })
            assertEquals(emptySet<String>(), subject.rondasRechazadas.value)
            coVerify(atLeast = 1) { repository.getOrderDetail("v-d3", "o1") }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `una ronda que todavia espera la red no se toca`() = runTest {
        val subject = vm()
        try {
            rondaSinRed(subject)
            subject.ponerAlDiaLasRondasDeLaCola(); advanceUntilIdle()
            assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
            assertEquals(emptySet<String>(), subject.rondasRechazadas.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `al reabrir la mesa la ronda rechazada sale marcada`() = runTest {
        val antes = vm()
        val llave = rondaSinRed(antes)
        antes.viewModelScope.cancel()
        cola.replaceAll { if (it.id == llave) it.copy(estado = "REJECTED") else it }
        val subject = vm()
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
            assertEquals(setOf(llave), subject.rondasRechazadas.value)
        } finally { subject.viewModelScope.cancel() }
    }
}
