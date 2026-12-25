package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.*
import io.mockk.*
import java.io.File
import kotlinx.coroutines.CompletableDeferred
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
 * D5 · B2a: una mesa abierta SIN internet se cobra con el número de disco (borrador ↔ cola), se reinicie o no la app (7b), y una
 * mesa ya cobrada sin internet no se vuelve a cobrar (9b, `hz:e5ee98bc:D13`). VM, sesión y borrador reales; la cola es una lista
 * que se llena con lo que la app encola, como la lee `SyncOutbox`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MesaSinRedTrasReinicioTest {
    @get:Rule val main = MainDispatcherRule()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 4)
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v-b2a" }
    private val root = java.nio.file.Files.createTempDirectory("b2a").toFile()
    private val drafts = TableRoundDraftStore(root)
    /** La cola de esta tablet. La mesa se abrió sin internet: su `OPEN_TABLE` ya está. */
    private val cola = mutableListOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null))
    private val productos = mockk<com.avoqado.pos.pos.data.ProductsRepository>(relaxed = true)
    private val despachador = mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>(relaxed = true)

    @After fun limpiar() { root.deleteRecursively() }

    private val cuentaPagada = "Esta cuenta ya está pagada: falta subirla. Se sube sola cuando vuelva la conexión; no la cobres otra vez."
    private val seActualiza = "La cuenta se está actualizando. Intenta en un momento."
    private val noRecuperado = "No se pudo recuperar el saldo completo de esta cuenta. Conéctate y reabre la cuenta antes de cobrar; tus productos siguen guardados."

    private fun vm(keepSession: Boolean = false, borradores: TableRoundDraftStore = drafts): TableOrderViewModel {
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
            TrabajoSinResolver(cola.size, cola.count { it.estado == "REJECTED" }, cola.map { it.tipo }.toSet(), cola.sumOf { it.importeCents ?: 0 })
        }
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(false)
        if (!keepSession) session.start(TableSession.Active("t1", "5", "Patio", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true, localOrderId = "local-1"))
        return TableOrderViewModel(repository, session, config, mockk(relaxed = true), mockk<PrinterService>(relaxed = true), storage,
            outbox, productos, connectivity, mockk(relaxed = true), despachador, mockk(relaxed = true), draftStore = borradores)
    }

    /** El cobro en efectivo lo guarda el flujo de pago (B0): aquí sólo su fila en la cola. */
    private fun cobrado(cents: Int) { cola += FilaDeLaOrden("cobro-${cola.size}", "PAY_CASH", "PENDING", cents) }

    /** «Matar la app»: la sesión vive sólo en memoria; el borrador y la cola siguen en disco. Se reabre desde el plano. */
    private fun reiniciar(antes: TableOrderViewModel): TableOrderViewModel {
        antes.viewModelScope.cancel()
        session.clear()
        session.abrirDesdePiso("v-b2a", TableSession.Active("t1", "5", null, "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true))
        return vm(keepSession = true)
    }

    private fun TestScope.ronda(vm: TableOrderViewModel, cents: Int) { vm.addCustomAmount("Ronda", cents); vm.sendRound(); advanceUntilIdle() }

    /**
     * hz:f04f51bf:D3 (auditoría r1): un corte de luz justo después de «Enviar». La cola ya está firme en el disco; el borrador regresa a lo
     * último que se mandó al disco. La mesa no puede volver a ofrecer la misma ronda: saldría doble en la cocina y en la cuenta.
     */
    @Test fun `tras un corte de luz la ronda mandada no vuelve a por enviar`() = runTest {
        val disco = File(root.parentFile, "${root.name}-disco").apply { mkdirs() }
        val subject = vm(borradores = TableRoundDraftStore(root) { disco.deleteRecursively(); root.copyRecursively(disco) })
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.addCustomAmount("Ronda", 3000)
            root.copyRecursively(disco, overwrite = true) // lo capturado hace un minuto ya estaba en el disco, como «Sin mandar»
            assertEquals(1, TableRoundDraftStore(disco).load("v-b2a", "local-1").pending.size)
            subject.sendRound(); advanceUntilIdle()
            assertEquals(1, cola.count { it.tipo == "ADD_ITEMS" })
            root.deleteRecursively(); disco.copyRecursively(root)
            val tras = reiniciar(subject)
            try {
                tras.loadCheck(); advanceUntilIdle()
                assertTrue("vuelve a ofrecerla: ${tras.pending.value}", tras.pending.value.isEmpty())
                assertEquals(1, tras.queued.value.size)
                tras.sendRound(); advanceUntilIdle()
                assertEquals(1, cola.count { it.tipo == "ADD_ITEMS" })
            } finally { tras.viewModelScope.cancel() }
        } finally { subject.viewModelScope.cancel(); disco.deleteRecursively() }
    }

    // MARK: - El camino de hoy (sin reiniciar) sigue igual

    @Test fun `camino de hoy abrir sin red mandar ronda y cobrar`() = runTest {
        val subject = vm()
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Café", priceValue = 50.0), 2,
                listOf(SelectedModifier("g", "Opciones", "m", "Extra", 500)), null)
            subject.sendRound(); advanceUntilIdle()
            var cobro: Int? = null; prepararPagoDeMesa(subject) { cobro = session.current()!!.totalCents }
            assertEquals(11000, cobro)
            assertEquals(TableSession.Mode.PAYING, session.current()!!.mode)
            assertTrue(session.current()!!.isProvisional)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `Pagar mientras la ronda se guarda dice que se actualiza y el segundo toque cobra`() = runTest {
        val subject = vm()
        try {
            val compuerta = CompletableDeferred<Unit>()
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers {
                compuerta.await(); arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
            }
            subject.addCustomAmount("Ronda", 3000); subject.sendRound(); runCurrent()
            assertFalse(subject.preparePagar())
            assertEquals(seActualiza, subject.blockedNotice.value)
            compuerta.complete(Unit); advanceUntilIdle()
            assertTrue(subject.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `la memoria no decide el cobro de una mesa provisional`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 3000)
            // Un número de memoria que no sale de disco (más o menos) no se cobra: manda el disco.
            for (memoria in listOf(9999, 0)) {
                session.start(session.current()!!.copy(mode = TableSession.Mode.ORDERING, valorRondasSinRedCents = memoria))
                assertTrue(subject.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
                assertEquals(3000, session.current()!!.valorRondasSinRedCents)
            }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `Codex r2 marcar resuelta en la cuarentena borra las filas y la mesa ya no se cobra con la memoria`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 3000)
            assertTrue(session.current()!!.saldoSinRedConocido)
            // Al volver la red el SERVIDOR rechazó la apertura y la ronda; el gerente las marcó resueltas: sus filas se borran.
            cola.clear()
            assertFalse(subject.preparePagar())
            assertEquals(noRecuperado, subject.blockedNotice.value)
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
        } finally { subject.viewModelScope.cancel() }
    }

    // MARK: - 9b y A5: una mesa cobrada aquí no se vuelve a cobrar ni recibe otra ronda

    @Test fun `9b mesa cobrada sin red no ofrece otro cobro en cero`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 5500); cobrado(5500)
            subject.loadCheck(); advanceUntilIdle()
            assertTrue(subject.cuentaCobradaAqui)
            assertFalse(subject.preparePagar())
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
            assertEquals(cuentaPagada, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `9b cierre de cero ya cobrado no se cobra otra vez`() = runTest {
        val subject = vm()
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Agua", priceValue = 20.0), 1, emptyList(), null,
                isCortesia = true, cortesiaReason = "Cortesía autorizada")
            subject.sendRound(); advanceUntilIdle()
            assertTrue(subject.preparePagar()); assertEquals(0, session.current()!!.totalCents) // el primer cierre de $0 sí
            session.start(session.current()!!.copy(mode = TableSession.Mode.ORDERING))
            cobrado(0)
            assertFalse(subject.preparePagar())
            assertEquals(cuentaPagada, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `abono parcial sin red deja cobrar el resto`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 10000); cobrado(4000)
            assertTrue(subject.preparePagar()); assertEquals(6000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `A5 mesa ya cobrada aqui no recibe otra ronda`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 5500); cobrado(5500)
            subject.loadCheck(); advanceUntilIdle()
            val antes = cola.size
            var enviada: Boolean? = null
            subject.addCustomAmount("Postre", 2000); subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals(false, enviada)
            assertEquals(antes, cola.size)
            assertEquals(cuentaPagada, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // MARK: - 7b: la app se reinicia sin internet

    @Test fun `7b mesa abierta sin red con una ronda se cobra tras reiniciar la app`() = runTest {
        val a = vm()
        a.addProductWithModifiers(Product(id = "p", name = "Café", priceValue = 50.0), 2,
            listOf(SelectedModifier("g", "Opciones", "m", "Extra", 500)), null)
        a.sendRound(); advanceUntilIdle()
        val b = reiniciar(a)
        try {
            b.loadCheck(); advanceUntilIdle()
            assertTrue(session.current()!!.saldoSinRedConocido)
            assertEquals(11000, b.payableTotalCents)
            var cobro: Int? = null; prepararPagoDeMesa(b) { cobro = session.current()!!.totalCents }
            assertEquals(11000, cobro)
            assertEquals(TableSession.Mode.PAYING, session.current()!!.mode)
            assertTrue(session.current()!!.isProvisional)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `7b abono y resto tras reiniciar y despues ya pagada`() = runTest {
        val a = vm()
        ronda(a, 10000)
        val b = reiniciar(a)
        cobrado(4000)
        assertTrue(b.preparePagar()); assertEquals(6000, session.current()!!.totalCents)
        val c = reiniciar(b)
        try {
            cobrado(6000)
            c.loadCheck(); advanceUntilIdle()
            assertTrue(c.cuentaCobradaAqui)
            assertFalse(c.preparePagar())
            assertEquals(cuentaPagada, c.blockedNotice.value)
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
        } finally { c.viewModelScope.cancel() }
    }

    @Test fun `7b borrador sin fila espera y al volver a encolarse al abrir se cobra`() = runTest {
        val a = vm()
        ronda(a, 3000)
        cola.removeAll { it.tipo == "ADD_ITEMS" } // la app murió entre guardar el borrador y encolar la ronda
        val b = reiniciar(a)
        try {
            assertFalse(b.preparePagar())
            assertEquals(seActualiza, b.blockedNotice.value)
            b.loadCheck(); advanceUntilIdle() // `restoreDraft` la vuelve a encolar con la misma llave
            assertEquals(1, cola.count { it.tipo == "ADD_ITEMS" })
            assertTrue(b.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `7b ronda ajena en la cola o cambio sin red no se cobra con lo de este aparato`() = runTest {
        val a = vm()
        ronda(a, 3000)
        val b = reiniciar(a)
        try {
            cola += FilaDeLaOrden("sin-borrador", "ADD_ITEMS", "PENDING", null)
            assertFalse(b.preparePagar())
            assertEquals(noRecuperado, b.blockedNotice.value)
            cola.removeAll { it.id == "sin-borrador" }
            cola += FilaDeLaOrden("d", "APPLY_DISCOUNT", "PENDING", null)
            assertFalse(b.preparePagar())
            assertEquals("Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen.", b.blockedNotice.value)
            assertFalse(session.current()!!.saldoSinRedConocido)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `7b mesa que el servidor ya conoce no se cobra con lo de este aparato`() = runTest {
        val a = vm()
        ronda(a, 3000)
        drafts.promote("v-b2a", "local-1", "real-1")
        val b = reiniciar(a)
        try {
            assertFalse(b.preparePagar())
            assertFalse(session.current()!!.saldoSinRedConocido)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `7b una ronda que se esta mandando no se cuenta dos veces`() = runTest {
        val a = vm()
        ronda(a, 3000)
        val b = reiniciar(a)
        try {
            b.loadCheck(); advanceUntilIdle()
            val compuerta = CompletableDeferred<Unit>()
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers {
                arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null); compuerta.await() }
            }
            var enviada: Boolean? = null
            b.addCustomAmount("Segunda", 2000); b.sendRound { ok, _ -> enviada = ok }; runCurrent()
            // La fila de la segunda ya está en la cola, pero su suma en memoria todavía no.
            assertFalse(b.preparePagar())
            assertEquals(seActualiza, b.blockedNotice.value)
            compuerta.complete(Unit); advanceUntilIdle()
            assertEquals(true, enviada)
            assertTrue(b.preparePagar()); assertEquals(5000, session.current()!!.totalCents)
            assertEquals(5000, session.current()!!.valorRondasSinRedCents)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `7b el saldo de disco al abrir se ve sin otro toque`() = runTest {
        val a = vm()
        ronda(a, 3000)
        val b = reiniciar(a)
        val observer = SnapshotStateObserver { it() }
        var visto = -1
        try {
            observer.start()
            observer.observeReads(Unit, { visto = b.payableTotalCents }) { visto = b.payableTotalCents }
            b.loadCheck(); advanceUntilIdle()
            Snapshot.sendApplyNotifications()
            assertEquals(3000, visto)
        } finally { observer.stop(); observer.clear(); b.viewModelScope.cancel() }
    }

    // MARK: - Codex b2a-r1

    @Test fun `7b la apertura que el servidor confirma mientras se lee la cola deja la mesa en gris`() = runTest {
        val a = vm()
        ronda(a, 3000)
        val b = reiniciar(a)
        try {
            // El replay guarda la promoción en disco y la apertura sigue PENDING en la cola mientras esta lectura espera.
            coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } coAnswers { drafts.promote("v-b2a", "local-1", "real-1"); cola.toList() }
            assertFalse(b.preparePagar())
            assertFalse(session.current()!!.saldoSinRedConocido)
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `ronda que entra a la cola y falla despues no deja cobrar sin ella`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 3000)
            // La fila entra a la cola y algo después del INSERT falla (p. ej. contar pendientes).
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                cola += FilaDeLaOrden(arg(3), arg(1), "PENDING", null); error("refreshCounts")
            }
            var enviada: Boolean? = null
            subject.addCustomAmount("Segunda", 2000); subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            // D16: la fila ya está en la cola, así que la ronda está guardada (antes decía error y el borrador la soltaba).
            assertEquals(true, enviada)
            subject.clearPending()
            assertTrue(subject.preparePagar()); assertEquals("se cobra CON la segunda ronda", 5000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    // MARK: - D16 (`hz:e5ee98bc:D16`): una ronda que ya entró a la cola nunca vuelve a «por enviar»

    private fun rondasEnCola() = cola.filter { it.tipo == "ADD_ITEMS" }
    private fun cafe(subject: TableOrderViewModel) =
        subject.addProductWithModifiers(Product(id = "p", name = "Café", priceValue = 30.0), 1, emptyList(), null)

    @Test fun `D16 la ronda que entro a la cola y luego fallo no se manda dos veces`() = runTest {
        val subject = vm()
        try {
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                if (cola.none { it.id == arg<String>(3) }) cola += FilaDeLaOrden(arg(3), arg(1), "PENDING", null); error("refreshCounts")
            }
            var enviada: Boolean? = null
            cafe(subject); subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals("la fila está en la cola: la ronda está guardada", true, enviada)
            assertTrue("sus renglones ya no están por enviar", subject.pending.value.isEmpty())
            assertEquals(1, subject.queued.value.size)
            subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals("una sola ronda en la cola", 1, rondasEnCola().size)
            verify(exactly = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
            assertTrue(subject.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
            val b = reiniciar(subject)
            try {
                b.loadCheck(); advanceUntilIdle()
                assertTrue(b.pending.value.isEmpty())
                assertEquals(1, rondasEnCola().size)
            } finally { b.viewModelScope.cancel() }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D16 si la ronda no entro a la cola vuelve a por enviar y sube una vez`() = runTest {
        val subject = vm()
        try {
            var fallar = true
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                if (fallar) { fallar = false; error("disco lleno") }
                arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
            }
            var enviada: Boolean? = null
            cafe(subject); subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals(false, enviada)
            assertEquals("los productos siguen por enviar", 1, subject.pending.value.size)
            assertEquals(0, rondasEnCola().size)
            subject.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals(true, enviada)
            assertEquals(1, rondasEnCola().size)
            assertTrue(subject.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D16 la mesa cambio mientras se guardaba la ronda queda guardada y no se repite`() = runTest {
        val subject = vm()
        try {
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                cola += FilaDeLaOrden(arg(3), arg(1), "PENDING", null)
                // A media escritura llega el acuse de la apertura (TableSyncCoordinator): la sesión ya no es la misma.
                session.confirmarCambio("v-b2a", setOf("local-1"), 2, null, session.contextoActual())
                arg(3)
            }
            var texto: String? = null
            cafe(subject); subject.sendRound { _, t -> texto = t }; advanceUntilIdle()
            assertTrue("no se dice que hay que reenviar: $texto", texto!!.startsWith("Ronda guardada"))
            assertTrue(subject.pending.value.isEmpty())
            assertEquals(1, subject.queued.value.size)
            subject.sendRound(); advanceUntilIdle()
            assertEquals(1, rondasEnCola().size)
            verify(exactly = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
            assertFalse("el dinero de una mesa que cambió no se suma en memoria", session.current()!!.saldoSinRedConocido)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D16 si el disco no deja deshacer la ronda no se queda por enviar`() = runTest {
        val subject = vm()
        try {
            var fallar = true
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                if (fallar) { fallar = false; root.setWritable(false); error("disco lleno") }
                arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
            }
            var enviada: Boolean? = null
            var texto: String? = null
            try { cafe(subject); subject.sendRound { ok, t -> enviada = ok; texto = t }; advanceUntilIdle() } finally { root.setWritable(true) }
            assertEquals(false, enviada)
            assertFalse("no pide reenviar: $texto", texto!!.contains("intenta de nuevo"))
            assertTrue("la ronda sigue en el borrador: no puede estar también por enviar", subject.pending.value.isEmpty())
            subject.sendRound(); advanceUntilIdle()
            val b = reiniciar(subject)
            try {
                b.loadCheck(); advanceUntilIdle() // el borrador la encola con SU llave
                assertEquals("una sola ronda", 1, rondasEnCola().size)
                assertTrue(b.pending.value.isEmpty())
            } finally { b.viewModelScope.cancel() }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D16 cerrar la pantalla mientras la ronda entra a la cola no la deja por enviar al reabrir`() = runTest {
        val subject = vm()
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            cola += FilaDeLaOrden(arg(3), arg(1), "PENDING", null); throw kotlinx.coroutines.CancellationException("se cerró la pantalla")
        }
        cafe(subject); subject.sendRound(); advanceUntilIdle()
        verify(exactly = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            arg<String>(3).also { id -> if (cola.none { it.id == id }) cola += FilaDeLaOrden(id, arg(1), "PENDING", null) }
        }
        val b = reiniciar(subject)
        try {
            b.loadCheck(); advanceUntilIdle()
            assertTrue("al reabrir no hay nada por enviar", b.pending.value.isEmpty())
            b.sendRound(); advanceUntilIdle()
            assertEquals(1, rondasEnCola().size)
            assertTrue(b.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
        } finally { b.viewModelScope.cancel() }
    }

    /** El replay confirma la apertura A MEDIA ronda: guarda la promoción en disco y avisa; la pantalla recarga el borrador. */
    private suspend fun TestScope.aperturaConfirmada() {
        drafts.promote("v-b2a", "local-1", "real-1")
        acks.emit(SyncAck("open", "ACKED", result = kotlinx.serialization.json.buildJsonObject {
            put("localOrderId", kotlinx.serialization.json.JsonPrimitive("local-1"))
            put("orderId", kotlinx.serialization.json.JsonPrimitive("real-1"))
        }))
        runCurrent()
    }

    /**
     * Codex r0 #1, r1 #1 (misma familia: dos escritores de la misma ronda): la recarga del borrador NO le quita a «Enviar» la ronda
     * que está guardando: ni sus productos de la pantalla, ni la recupera por su cuenta. Si la escritura falla, vuelven a «por enviar».
     */
    @Test fun `D16 la apertura confirmada a media ronda no le quita la ronda a Enviar`() = runTest {
        val subject = vm()
        try {
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            val falla = CompletableDeferred<Unit>()
            var llamadas = 0
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers {
                if (llamadas++ == 0) { falla.await(); error("disco") } // la escritura de «Enviar» tarda y falla sin dejar fila
                arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
            }
            var texto: String? = null
            cafe(subject); subject.sendRound { _, t -> texto = t }; runCurrent()
            aperturaConfirmada()
            assertEquals("la recarga no le quita los productos a «Enviar»", 1, subject.pending.value.size)
            assertTrue("ni los pinta como «Por sincronizar»", subject.queued.value.isEmpty())
            assertEquals("ni la recupera por su cuenta", 0, rondasEnCola().size)
            falla.complete(Unit); advanceUntilIdle()
            assertEquals("no entró: vuelve a «por enviar»", 1, subject.pending.value.size)
            assertTrue("$texto", texto!!.contains("intenta de nuevo"))
            subject.sendRound(); advanceUntilIdle()
            assertEquals("una sola ronda", 1, rondasEnCola().size)
            verify(exactly = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    /** Codex r2 #1: el acuse de la apertura llega MIENTRAS «Enviar» pregunta a la cola si su ronda entró. */
    @Test fun `D16 la recarga que llega mientras se pregunta a la cola no deja perder la ronda`() = runTest {
        val subject = vm()
        try {
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            var llamadas = 0
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
                if (llamadas++ == 0) error("disco") // la escritura de «Enviar» falla sin dejar fila
                arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
            }
            val consulta = CompletableDeferred<Unit>()
            every { outbox.observarEstado(any()) } answers {
                val id = firstArg<String>()
                kotlinx.coroutines.flow.flow { consulta.await(); emit(cola.firstOrNull { it.id == id }?.estado) }
            }
            var texto: String? = null
            cafe(subject); subject.sendRound { _, t -> texto = t }; runCurrent() // «Enviar» espera la respuesta de la cola
            aperturaConfirmada()
            consulta.complete(Unit); advanceUntilIdle()
            assertEquals("no entró: vuelve a «por enviar», no se pierde", 1, subject.pending.value.size)
            assertTrue("$texto", texto!!.contains("intenta de nuevo"))
            assertEquals(0, rondasEnCola().size)
            subject.sendRound(); advanceUntilIdle()
            assertEquals("una sola ronda", 1, rondasEnCola().size)
            verify(exactly = 1) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    /** Codex r3 #1: la ronda entró, el SERVIDOR la rechazó y el gerente la marcó resuelta mientras «Enviar» seguía: sin comanda. */
    @Test fun `D16 la ronda rechazada y marcada resuelta a media escritura no imprime comanda`() = runTest {
        val subject = vm()
        try {
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            val sigue = CompletableDeferred<Unit>()
            coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers {
                cola += FilaDeLaOrden(arg(3), arg(1), "PENDING", null)
                sigue.await(); error("refreshCounts") // algo después del INSERT falla
            }
            var texto: String? = null
            cafe(subject); subject.sendRound { _, t -> texto = t }; runCurrent()
            aperturaConfirmada()
            val llave = rondasEnCola().single().id
            cola.removeAll { it.id == llave } // rechazada por el SERVIDOR y «Marcar resuelta» (D29): fuera del borrador y de la cola
            drafts.descartarRonda("v-b2a", "real-1", llave)
            sigue.complete(Unit); advanceUntilIdle()
            verify(exactly = 0) { despachador.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
            assertTrue("$texto", texto!!.contains("intenta de nuevo"))
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D16 si falla descontar el stock local la ronda sigue guardada`() = runTest {
        val subject = vm()
        try {
            coEvery { productos.applyLocalSale(any()) } throws IllegalStateException("disco")
            val avisos = mutableListOf<Boolean>()
            cafe(subject); subject.sendRound { ok, _ -> avisos += ok }; advanceUntilIdle()
            assertEquals(listOf(true), avisos)
            assertEquals(1, drafts.load("v-b2a", "local-1").rounds.size)
            assertTrue(subject.preparePagar()); assertEquals(3000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    // MARK: - Codex b2a-r3

    @Test fun `r3 la apertura que el servidor confirma durante la segunda lectura no se cobra`() = runTest {
        val subject = vm()
        try {
            ronda(subject, 3000)
            // `saldoSinRedDeDisco` ya pasó; mientras `leerTrabajo` espera, el replay guarda la promoción en disco.
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers {
                drafts.promote("v-b2a", "local-1", "real-1")
                TrabajoSinResolver(cola.size, 0, cola.map { it.tipo }.toSet(), 0)
            }
            assertFalse(subject.preparePagar())
            assertEquals(noRecuperado, subject.blockedNotice.value)
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `r3 A5 tras reiniciar una cuenta cobrada no recibe otra ronda antes de terminar la primera lectura`() = runTest {
        val a = vm()
        ronda(a, 5500); cobrado(5500)
        val b = reiniciar(a)
        try {
            val primera = CompletableDeferred<Unit>()
            var lecturas = 0
            coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } coAnswers { if (lecturas++ < 2) primera.await(); cola.toList() } // el saldo y lo que frena «Separar»
            b.loadCheck(); runCurrent()
            assertFalse("La memoria todavía no sabe que está pagada", b.cuentaCobradaAqui)
            val rondasAntes = cola.count { it.tipo == "ADD_ITEMS" }
            var enviada: Boolean? = null
            b.addCustomAmount("Postre", 2000); b.sendRound { ok, _ -> enviada = ok }; advanceUntilIdle()
            assertEquals(false, enviada)
            assertEquals(rondasAntes, cola.count { it.tipo == "ADD_ITEMS" })
            assertEquals(cuentaPagada, b.blockedNotice.value)
            primera.complete(Unit); advanceUntilIdle()
        } finally { b.viewModelScope.cancel() }
    }

    // MARK: - hz:28d26371:D2 · Un cobro por servicio puesto a mano sin internet

    private val servicio = ServiceChargeOption("diez", "Servicio 10 %", "PERCENTAGE", 10.0)
    private val descorche = ServiceChargeOption("descorche", "Descorche", "FIXED_AMOUNT", 150.0)

    /** La cola guarda el cobro como la app lo mandó: con lo que valía al tocarlo. */
    private fun TestScope.conCobros(vm: TableOrderViewModel, vararg toques: String) {
        coEvery { repository.getServiceCharges(any(), any()) } returns Result.success(listOf(servicio, descorche))
        coEvery { repository.applyServiceCharge(any(), any(), any(), any()) } answers {
            cola += FilaDeLaOrden("s-${cola.size}", "APPLY_SERVICE_CHARGE", "PENDING", null, seq = 1, cobro = arg(3))
            Result.success(Aplicado.AL_SINCRONIZAR)
        }
        vm.loadServiceCharges(); advanceUntilIdle()
        for (id in toques) { vm.applyServiceCharge(id); advanceUntilIdle() }
    }

    @Test fun `D2 el MESERO pone el 10 por ciento sin red y Pagar cobra la cuenta con su servicio`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        val subject = vm()
        try {
            ronda(subject, 10000)
            conCobros(subject, "diez")
            assertTrue(subject.saldoDeMesaConocido)
            assertEquals(11000, subject.saldoDeMesa.totalCents)
            assertEquals(1000, subject.saldoDeMesa.cargosCents)
            assertEquals("ya no se ofrece", listOf(servicio), subject.cobrosPorSincronizar)
            assertTrue(subject.blockedNotice.value, subject.preparePagar())
            assertEquals(11000, session.current()!!.totalCents)
            assertEquals("el ticket lo separa", 1000, session.current()!!.serviceChargeCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 la ronda que se manda despues tambien paga servicio, y se ve sin tocar nada`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez"); ronda(subject, 5000)
            assertEquals(16500, subject.saldoDeMesa.totalCents)
            assertEquals(1500, subject.saldoDeMesa.cargosCents)
            assertTrue(subject.preparePagar()); assertEquals(16500, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 tras reiniciar la app la mesa sigue con su cobro, aunque el catalogo ya no se pueda leer`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        val a = vm()
        ronda(a, 10000); conCobros(a, "descorche")
        val b = reiniciar(a)
        try {
            b.loadCheck(); advanceUntilIdle()
            assertEquals(25000, b.saldoDeMesa.totalCents)
            assertEquals(listOf(descorche), b.cobrosPorSincronizar)
            assertTrue(b.preparePagar()); assertEquals(25000, session.current()!!.totalCents)
        } finally { b.viewModelScope.cancel() }
    }

    @Test fun `D2 con un abono el resto cobra lo que falta y su ticket no enseña los productos`() = runTest { cobraElRestoTrasUnAbono(4000) }

    @Test fun `D2 un abono que vale lo mismo que el cobro tampoco enseña los productos sin su servicio`() = runTest { cobraElRestoTrasUnAbono(1000) }

    private suspend fun TestScope.cobraElRestoTrasUnAbono(abono: Int) {
        every { storage.venuePermissions } returns listOf("orders:update")
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez")
            val enCola = subject.queued.value.map { it.item }
            cola += FilaDeLaOrden("abono", "PAY_CASH", "PENDING", abono, seq = 9)
            assertTrue(subject.preparePagar())
            val viva = session.current()!!
            assertEquals(11000 - abono, viva.totalCents)
            assertEquals(10000, enCola.sumOf { it.grossPrice })
            assertEquals(emptyList<Any>(), renglonesDelPapelSinRed(viva, enCola, viva.totalCents))
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 sin permiso y con el PIN de gerente apagado no lo pone, porque se cobraria antes de que el SERVIDOR lo rechace`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:read")
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez")
            assertEquals(0, cola.count { it.tipo == "APPLY_SERVICE_CHARGE" })
            assertEquals("No tienes permiso para aplicar cobros por servicio.", subject.actionMessage.value)
            assertEquals(10000, subject.saldoDeMesa.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 en una mesa del SERVIDOR no se quita uno en camino, ni se intenta - el toque mismo pudo llevarlo`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez")
            session.start(session.current()!!.copy(orderId = "real-1", isProvisional = false))
            subject.quitarCobroPorSincronizar("diez"); advanceUntilIdle()
            coVerify(exactly = 0) { outbox.quitarCargoSinMandar(any(), any()) }
            assertEquals(1, cola.count { it.tipo == "APPLY_SERVICE_CHARGE" })
            assertEquals("Se está sincronizando: quítalo cuando vuelva la conexión.", subject.mensajeSinRed.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 Quitar lo que no ha salido baja el total, y lo que quiza ya salio se queda y lo dice`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez", "descorche")
            assertEquals(26000, subject.saldoDeMesa.totalCents)
            var marca: String? = null
            coEvery { outbox.quitarCargoSinMandar(any(), any()) } answers {
                marca = subject.botonEnCurso.value
                cola.removeAll { it.id == secondArg<String>() }
            }
            subject.quitarCobroPorSincronizar("descorche"); advanceUntilIdle()
            assertEquals("con ella la ventana dice «Quitando…»", "${QUITAR_POR_SINCRONIZAR}descorche:local-1", marca)
            assertEquals(11000, subject.saldoDeMesa.totalCents)
            assertEquals(listOf(servicio), subject.cobrosPorSincronizar)

            coEvery { outbox.quitarCargoSinMandar(any(), any()) } returns false
            subject.quitarCobroPorSincronizar("diez"); advanceUntilIdle()
            assertEquals("Se está sincronizando: quítalo cuando vuelva la conexión.", subject.mensajeSinRed.value)
            assertEquals(11000, subject.saldoDeMesa.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 con un efectivo sin subir ya no se quita (hz 14c40593 D14) - el cliente ya pago con el servicio puesto`() = runTest {
        every { storage.venuePermissions } returns listOf("orders:update")
        val subject = vm()
        try {
            ronda(subject, 10000); conCobros(subject, "diez")
            cola += FilaDeLaOrden("abono", "PAY_CASH", "PENDING", 4000, seq = 9)
            subject.quitarCobroPorSincronizar("diez"); advanceUntilIdle()
            coVerify(exactly = 0) { outbox.quitarCargoSinMandar(any(), any()) }
            assertEquals("No se pudo quitar el cobro", subject.actionMessage.value)
            assertEquals(MESA_COBRO_SIN_SINCRONIZAR, subject.actionHint.value)
            assertTrue(subject.preparePagar()); assertEquals(7000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D2 la lista guardada sale mientras el SERVIDOR no contesta, y sin ella no dice que no hay cobros`() = runTest {
        val subject = vm()
        try {
            val colgado = CompletableDeferred<Result<List<ServiceChargeOption>>>()
            coEvery { repository.cobrosGuardados(any()) } returns listOf(descorche)
            coEvery { repository.getServiceCharges(any(), any()) } coAnswers { colgado.await() }
            subject.loadServiceCharges(); runCurrent()
            assertEquals(listOf(descorche), subject.serviceCharges.value)
            colgado.complete(Result.failure(java.io.IOException("sin red"))); advanceUntilIdle()
            assertEquals(true, subject.cobrosLeidos.value)
        } finally { subject.viewModelScope.cancel() }
        val sinLista = vm(keepSession = true)
        try {
            coEvery { repository.cobrosGuardados(any()) } returns null
            coEvery { repository.getServiceCharges(any(), any()) } returns Result.failure(java.io.IOException("sin red"))
            assertEquals("Cargando…", textoSinCobrosPorServicio(hayLista = false, sinLista.cobrosLeidos.value))
            sinLista.loadServiceCharges(); advanceUntilIdle()
            assertEquals("No se pudieron cargar los cobros por servicio. Vuelve a abrir esta ventana cuando haya conexión.",
                textoSinCobrosPorServicio(hayLista = false, sinLista.cobrosLeidos.value))
        } finally { sinLista.viewModelScope.cancel() }
    }
}
