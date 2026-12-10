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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    /** La cola de esta tablet, viva como la de Room: cada cambio de una fila avisa a quien la observa. */
    private val colaViva = MutableStateFlow<List<FilaDeLaOrden>>(emptyList())
    private val cola: List<FilaDeLaOrden> get() = colaViva.value
    private val products = mockk<com.avoqado.pos.pos.data.ProductsRepository>(relaxed = true)
    private fun estado(llave: String, nuevo: String?) {
        colaViva.value = if (nuevo == null) cola.filterNot { it.id == llave } else cola.map { if (it.id == llave) it.copy(estado = nuevo) else it }
    }

    @After fun limpiar() { root.deleteRecursively() }

    private fun vm(): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns acks
        every { outbox.pendingCount } returns MutableStateFlow(0)
        every { outbox.observarEstado(any()) } answers {
            val llave = firstArg<String>()
            colaViva.map { filas -> filas.firstOrNull { it.id == llave }?.estado }.distinctUntilChanged()
        }
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            arg<String>(3).also { colaViva.value = cola + FilaDeLaOrden(it, arg(1), "PENDING", null) }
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
            outbox, products, connectivity, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            draftStore = drafts)
    }

    /** MESERO agrega «Papas» sin red y toca «Guardar»: la ronda queda «por sincronizar». Devuelve su llave. */
    private fun TestScope.rondaSinRed(subject: TableOrderViewModel): String {
        subject.loadCheck(); advanceUntilIdle()
        subject.addCustomAmount("Papas", 2500); subject.sendRound(); advanceUntilIdle()
        assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
        return cola.single { it.tipo == "ADD_ITEMS" }.id
    }

    /** Vuelve la red y el SERVIDOR rechaza la ronda: la fila queda REJECTED (su acuse puede no llegar a esta pantalla). */
    private fun rechazar(llave: String) = estado(llave, "REJECTED")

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

    // Codex r1 #1: el rechazo llega mientras «Guardar» todavía no termina; al terminar, la ronda sale marcada igual.
    @Test fun `un rechazo que llega antes de que termine Guardar tambien sale marcado`() = runTest {
        val subject = vm()
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                arg<String>(3).also { colaViva.value = cola + FilaDeLaOrden(it, arg(1), "REJECTED", null) }
            }
            subject.addCustomAmount("Papas", 2500); subject.sendRound(); advanceUntilIdle()
            val llave = cola.single().id
            assertEquals(setOf(llave), subject.rondasRechazadas.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r2 #1: el gerente la resuelve mientras «Guardar» todavía termina (descuenta el stock local): al terminar, se quita.
    @Test fun `resuelta mientras Guardar termina tambien se quita al terminar`() = runTest {
        val subject = vm()
        try {
            subject.loadCheck(); advanceUntilIdle()
            val fin = kotlinx.coroutines.CompletableDeferred<Unit>()
            coEvery { products.applyLocalSale(any()) } coAnswers { fin.await() }
            subject.addCustomAmount("Papas", 2500); subject.sendRound(); advanceUntilIdle()
            val llave = cola.single().id
            rechazar(llave); advanceUntilIdle()
            assertEquals(setOf(llave), subject.rondasRechazadas.value)
            drafts.descartarRonda("v-d3", "o1", llave); estado(llave, null); advanceUntilIdle()
            fin.complete(Unit); advanceUntilIdle()
            assertEquals(emptyList<String>(), subject.queued.value.map { it.item.name })
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r1 #5 / r2 #3: al quitar la ronda resuelta, el saldo es «por confirmar» hasta que la relectura llegue (aquí falla).
    @Test fun `tras marcarla resuelta el saldo espera la relectura`() = runTest {
        val subject = vm()
        try {
            val llave = rondaSinRed(subject)
            rechazar(llave); advanceUntilIdle()
            subject.loadCheck(); advanceUntilIdle() // una lectura al día con la ronda rechazada todavía pintada
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            drafts.descartarRonda("v-d3", "o1", llave); estado(llave, null); advanceUntilIdle()
            assertEquals(emptyList<String>(), subject.queued.value.map { it.item.name })
            assertEquals(false, subject.saldoDeMesaConocido)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `marcar resuelta la quita de la pantalla abierta y relee la cuenta`() = runTest {
        val subject = vm()
        try {
            val llave = rondaSinRed(subject)
            rechazar(llave); advanceUntilIdle()
            clearMocks(repository, answers = false, recordedCalls = true, childMocks = false)
            // GERENTE toca «Marcar resuelta»: sale del borrador en disco ANTES que su fila (SyncOutbox.dismissRejected), sin acuse.
            // Codex r1 #2: sin acuse ni cambio del contador de rechazos (otro rechazo pudo llegar a la vez): basta que cambie SU fila.
            drafts.descartarRonda("v-d3", "o1", llave); estado(llave, null); advanceUntilIdle()
            assertEquals(emptyList<String>(), subject.queued.value.map { it.item.name })
            assertEquals(emptySet<String>(), subject.rondasRechazadas.value)
            coVerify(atLeast = 1) { repository.getOrderDetail("v-d3", "o1") }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `una ronda que todavia espera la red no se toca`() = runTest {
        val subject = vm()
        try {
            val llave = rondaSinRed(subject)
            // Sin fila pero todavía en el borrador (la app no alcanzó a encolarla): se recupera al reabrir, no se quita.
            estado(llave, null); advanceUntilIdle()
            assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
            assertEquals(emptySet<String>(), subject.rondasRechazadas.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `al reabrir la mesa la ronda rechazada sale marcada`() = runTest {
        val antes = vm()
        val llave = rondaSinRed(antes)
        antes.viewModelScope.cancel()
        rechazar(llave)
        val subject = vm()
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(listOf("Papas"), subject.queued.value.map { it.item.name })
            assertEquals(setOf(llave), subject.rondasRechazadas.value)
        } finally { subject.viewModelScope.cancel() }
    }
}
