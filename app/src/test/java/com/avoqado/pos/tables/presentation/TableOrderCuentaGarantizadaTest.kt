package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import okhttp3.ResponseBody.Companion.toResponseBody

/** VMs/estado reales; IO controlado. La durabilidad de la consulta se prueba en TrabajoDeLaOrdenTest. */
@OptIn(ExperimentalCoroutinesApi::class)
class TableOrderCuentaGarantizadaTest {
    @get:Rule val main = MainDispatcherRule()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 4)
    private val printer = mockk<PrinterService>(relaxed = true)
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v-cuenta-garantizada" }
    private val empty = TrabajoSinResolver(0, 0, emptySet(), 0)
    /** D5 · B2a: una mesa provisional se cobra con lo de disco. Borrador real y la cola de esta tablet (lo que se encoló + su apertura). */
    private val raizDisco = java.nio.file.Files.createTempDirectory("cuenta-garantizada").toFile()
    private val disco = TableRoundDraftStore(raizDisco)
    private val cola = mutableListOf<FilaDeLaOrden>()
    @After fun limpiarDisco() { raizDisco.deleteRecursively() }
    private fun detail(total: Double = 100.0, id: String = "o1") = OrderDetail(id = id, orderNumber = "ORD-1", total = total, items = emptyList(), version = 3)

    private fun vm(provisional: Boolean = false, keepSession: Boolean = false, drafts: TableRoundDraftStore? = null,
        servidorMudo: Boolean = false): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns acks
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers {
            arg<String>(3).also { cola += FilaDeLaOrden(it, arg(1), "PENDING", null) }
        }
        coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } answers { listOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null)) + cola }
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns empty
        every { printer.getDefaultPrinter(PrinterRole.RECEIPT) } returns mockk(relaxed = true)
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.sinRespuesta } returns MutableStateFlow(servidorMudo)
        if (!keepSession) session.start(TableSession.Active("t1", "5", "Patio", "o1", "ORD-1", 3, 10000, TableSession.Mode.ORDERING,
            isProvisional = provisional, localOrderId = "local-origin"))
        return TableOrderViewModel(repository, session, config, mockk(relaxed = true), printer, storage, outbox,
            mockk(relaxed = true), connectivity, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), draftStore = drafts)
    }

    /** hz:f240839f:D18 (Codex r2 #1): su efectivo sube y la cierra mientras «Pagar» se prepara: lo dice, y no la vuelve a poner cobrándose. */
    @Test fun `D18 la mesa que se cierra mientras Pagar se prepara no revive`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers {
                session.finalizar("v-cuenta-garantizada", setOf("o1")); empty
            }
            assertFalse(subject.preparePagar())
            assertNull(session.current())
            assertEquals(CUENTA_CERRADA, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /** …y si se cierra en otro hilo justo antes de escribirla: `start` a secas, con una copia, la revivía ya cerrada (Codex r2 #1 y r3 #1). */
    @Test fun `D18 la pantalla de la mesa nunca escribe una copia de la cuenta sin comparar`() {
        assertFalse(File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderViewModel.kt").readText().contains("tableSession.start("))
        session.start(TableSession.Active("t1", "5", null, "o1", "ORD-1", 3, 10000, TableSession.Mode.PAYING))
        session.cambiar { it.copy(mode = TableSession.Mode.ORDERING) }
        assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
        session.finalizar("v-cuenta-garantizada", setOf("o1"))
        session.cambiar { it.copy(serviceChargeCents = 0) }
        assertNull(session.current())
    }

    @Test fun `mutacion invalida al empezar y el GET durante ella no garantiza la cuenta`() = runTest {
        val subject = vm()
        val write = CompletableDeferred<Result<com.avoqado.pos.tables.data.Aplicado>>()
        val during = CompletableDeferred<Result<OrderDetail>>()
        val after = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            coEvery { repository.applyServiceCharge(any(), any(), any()) } coAnswers { write.await() }
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { during.await() }
            subject.applyServiceCharge("s1"); runCurrent()
            assertTrue(subject.hayMutacionEnVuelo)
            assertFalse(subject.chequeAlDia.value)
            assertFalse(subject.preparePagar())
            subject.loadCheck(); runCurrent(); during.complete(Result.success(detail(105.0))); runCurrent()
            assertFalse(subject.chequeAlDia.value)
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { after.await() }
            write.complete(Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)); runCurrent()
            assertFalse(subject.chequeAlDia.value)
            assertFalse(subject.hayMutacionEnVuelo)
            after.complete(Result.success(detail(110.0))); advanceUntilIdle()
            assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar()); assertEquals(11000, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D2 dos toques en un cargo por servicio mandan uno, hasta releer la cuenta`() = runTest {
        val subject = vm()
        val write = CompletableDeferred<Result<Unit>>()
        val reread = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.removeServiceCharge(any(), any(), any()) } coAnswers { write.await() }
            coEvery { repository.applyServiceCharge(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { reread.await() }
            subject.removeServiceCharge("c1"); subject.removeServiceCharge("c1"); runCurrent()
            subject.applyServiceCharge("s1"); runCurrent()
            write.complete(Result.success(Unit)); runCurrent()
            // El SERVIDOR ya contestó, pero la hoja todavía enseña el cargo viejo: tampoco sale otro.
            subject.removeServiceCharge("c1"); runCurrent()
            coVerify(exactly = 1) { repository.removeServiceCharge(any(), any(), any()) }
            coVerify(exactly = 0) { repository.applyServiceCharge(any(), any(), any()) }
            reread.complete(Result.success(detail(90.0))); advanceUntilIdle()
            subject.applyServiceCharge("s1"); advanceUntilIdle()
            coVerify(exactly = 1) { repository.applyServiceCharge(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D2 si el cargo falla y la cuenta no se puede releer, se puede intentar otra vez`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.applyServiceCharge(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.applyServiceCharge("s1"); advanceUntilIdle()
            subject.applyServiceCharge("s1"); advanceUntilIdle()
            coVerify(exactly = 2) { repository.applyServiceCharge(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D2 quitado el cargo y sin poder releer la cuenta, no se vuelve a quitar`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.removeServiceCharge(any(), any(), any()) } returns Result.success(Unit)
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.removeServiceCharge("c1"); advanceUntilIdle()
            subject.removeServiceCharge("c1"); advanceUntilIdle()
            coVerify(exactly = 1) { repository.removeServiceCharge(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D2 un refresco lento del plano no detiene el siguiente cargo`() = runTest {
        val subject = vm()
        val plano = CompletableDeferred<Result<List<DiningTable>>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        coEvery { repository.applyServiceCharge(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repository.refresh(any()) } coAnswers { plano.await() }
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.applyServiceCharge("s1"); advanceUntilIdle()
            subject.applyServiceCharge("s2"); advanceUntilIdle()
            coVerify(exactly = 2) { repository.applyServiceCharge(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D5 dos toques en Quitar un descuento mandan uno, hasta releer la cuenta`() = runTest {
        val subject = vm()
        val write = CompletableDeferred<Result<Unit>>()
        val reread = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.removeOrderDiscount(any(), any(), any()) } coAnswers { write.await() }
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { reread.await() }
            subject.removeDiscount("d1"); subject.removeDiscount("d1"); runCurrent()
            write.complete(Result.success(Unit)); runCurrent()
            // El SERVIDOR ya contestó, pero la hoja todavía enseña el descuento viejo: tampoco sale otro.
            subject.removeDiscount("d1"); subject.removeDiscount("d2"); runCurrent()
            coVerify(exactly = 1) { repository.removeOrderDiscount(any(), any(), any()) }
            reread.complete(Result.success(detail(90.0))); advanceUntilIdle()
            subject.removeDiscount("d2"); advanceUntilIdle()
            coVerify(exactly = 2) { repository.removeOrderDiscount(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-39c8d06e-D2 dos toques en Aplicar un descuento mandan uno, hasta releer la cuenta`() = runTest {
        val subject = vm()
        val write = CompletableDeferred<Result<com.avoqado.pos.tables.data.Aplicado>>()
        val reread = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } coAnswers { write.await() }
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { reread.await() }
            subject.applyDiscount("d1"); subject.applyDiscount("d1"); runCurrent()
            assertEquals("d1", subject.botonEnCurso.value)
            write.complete(Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)); runCurrent()
            // El SERVIDOR ya contestó, pero la hoja todavía lo ofrece: tampoco sale otro.
            subject.applyDiscount("d1"); runCurrent()
            coVerify(exactly = 1) { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) }
            reread.complete(Result.success(detail(90.0))); advanceUntilIdle()
            assertEquals(null, subject.botonEnCurso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-39c8d06e-D2 un refresco lento del plano no deja Aplicando ni bloquea Quitar`() = runTest {
        val subject = vm()
        val plano = CompletableDeferred<Result<List<DiningTable>>>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repository.refresh(any()) } coAnswers { plano.await() }
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.applyDiscount("d1"); advanceUntilIdle()
            assertEquals(null, subject.botonEnCurso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-39c8d06e-D2 si el descuento falla se puede intentar otra vez`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.applyDiscount("d1"); advanceUntilIdle()
            subject.applyDiscount("d1"); advanceUntilIdle()
            coVerify(exactly = 2) { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D5 si quitar el descuento falla se puede intentar otra vez, y ya quitado no se repite`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.removeOrderDiscount(any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.removeDiscount("d1"); advanceUntilIdle()
            coEvery { repository.removeOrderDiscount(any(), any(), any()) } returns Result.success(Unit)
            subject.removeDiscount("d1"); advanceUntilIdle()
            subject.removeDiscount("d1"); advanceUntilIdle()
            coVerify(exactly = 2) { repository.removeOrderDiscount(any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `hz-26a49023-D5 al salir y volver a entrar a la mesa, lo ya quitado no se vuelve a quitar`() = runTest {
        val antes = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.removeOrderDiscount(any(), any(), any()) } returns Result.success(Unit)
        antes.loadCheck(); advanceUntilIdle()
        antes.removeDiscount("d1"); advanceUntilIdle()
        antes.viewModelScope.cancel()
        val despues = vm(keepSession = true)
        try {
            despues.loadCheck(); advanceUntilIdle()
            despues.removeDiscount("d1"); advanceUntilIdle()
            coVerify(exactly = 1) { repository.removeOrderDiscount(any(), any(), any()) }
        } finally { despues.viewModelScope.cancel() }
    }

    @Test fun `GET emitido antes de mutacion y recibido despues no sustituye cuenta vigente`() = runTest {
        val subject = vm()
        val old = CompletableDeferred<Result<OrderDetail>>()
        val fresh = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers { old.await() }
        coEvery { repository.applyServiceCharge(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        try {
            subject.loadCheck(); runCurrent()
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { fresh.await() }
            subject.applyServiceCharge("s1"); runCurrent()
            fresh.complete(Result.success(detail(110.0))); runCurrent()
            old.complete(Result.success(detail(100.0))); advanceUntilIdle()
            assertEquals(110.0, subject.check.value!!.total, 0.0)
            assertTrue(subject.chequeAlDia.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `respuesta de otra orden no habilita cobro ni pre cuenta`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(id = "otra"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertNull(subject.check.value); assertFalse(subject.chequeAlDia.value)
            assertEquals("La cuenta todavía no se puede leer del servidor. Sin conexión no se imprime la precuenta.", subject.motivoDePreCuentaAhora())
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `GET actual que no puede persistir conserva cuenta y draft anteriores pero no su frescura`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("check-persist-failure-").toFile()
        val directory = File(root, "drafts")
        val backup = File(root, "preserved-drafts")
        val drafts = TableRoundDraftStore(directory)
        val subject = vm(drafts = drafts)
        val response = CompletableDeferred<Result<OrderDetail>>()
        val started = CompletableDeferred<Unit>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertTrue(subject.chequeAlDia.value)
            val previous = drafts.load("v-cuenta-garantizada", "o1")
            assertEquals(100.0, previous.cachedCheck!!.total, 0.0)
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { started.complete(Unit); response.await() }
            subject.loadCheck(); started.await()
            // Restore ya terminó. El directorio previo se conserva; sólo la siguiente escritura falla.
            java.nio.file.Files.move(directory.toPath(), backup.toPath())
            directory.writeText("owned fixture blocks draft writes")
            response.complete(Result.success(detail(120.0))); advanceUntilIdle()
            assertTrue(directory.delete())
            java.nio.file.Files.move(backup.toPath(), directory.toPath())
            assertEquals(previous, drafts.load("v-cuenta-garantizada", "o1"))
            assertEquals(100.0, subject.check.value!!.total, 0.0)
            assertEquals("No se pudo guardar la cuenta en este aparato", subject.actionMessage.value)
            assertFalse(subject.chequeAlDia.value)
            assertNotNull(subject.motivoDePreCuentaAhora())
        } finally {
            response.complete(Result.failure(IOException("cleanup")))
            subject.viewModelScope.cancel()
            if (backup.exists()) { if (directory.isFile) directory.delete(); java.nio.file.Files.move(backup.toPath(), directory.toPath()) }
            root.deleteRecursively()
        }
    }

    @Test fun `GET actual de otra orden conserva cuenta anterior pero invalida pre cuenta`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("check-wrong-id-").toFile()
        val drafts = TableRoundDraftStore(root)
        val subject = vm(drafts = drafts)
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            val previous = drafts.load("v-cuenta-garantizada", "o1")
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(120.0, "other"))
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(previous, drafts.load("v-cuenta-garantizada", "o1"))
            assertEquals("o1", subject.check.value!!.id); assertEquals(100.0, subject.check.value!!.total, 0.0)
            assertFalse(subject.chequeAlDia.value)
            assertNotNull(subject.motivoDePreCuentaAhora())
        } finally { subject.viewModelScope.cancel(); root.deleteRecursively() }
    }

    @Test fun `segundo GET pendiente bloquea pre cuenta y exito persistido vuelve a habilitarla`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("check-refreshed-").toFile()
        val drafts = TableRoundDraftStore(root)
        val subject = vm(drafts = drafts)
        val response = CompletableDeferred<Result<OrderDetail>>()
        val started = CompletableDeferred<Unit>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { started.complete(Unit); response.await() }
            subject.loadCheck(); started.await()
            assertEquals(100.0, subject.check.value!!.total, 0.0)
            assertFalse(subject.chequeAlDia.value); assertNotNull(subject.motivoDePreCuentaAhora())
            response.complete(Result.success(detail(120.0))); advanceUntilIdle()
            assertEquals(120.0, subject.check.value!!.total, 0.0)
            assertEquals(120.0, drafts.load("v-cuenta-garantizada", "o1").cachedCheck!!.total, 0.0)
            assertTrue(subject.chequeAlDia.value); assertNull(subject.motivoDePreCuentaAhora())
        } finally { response.complete(Result.failure(IOException("cleanup"))); subject.viewModelScope.cancel(); root.deleteRecursively() }
    }

    @Test fun `GET de generacion vieja con id ajeno no invalida segundo GET valido`() = runTest {
        val subject = vm()
        val old = CompletableDeferred<Result<OrderDetail>>()
        val started = CompletableDeferred<Unit>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            coEvery { repository.getOrderDetail(any(), any()) } coAnswers { started.complete(Unit); old.await() }
            subject.loadCheck(); started.await()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(120.0))
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(120.0, subject.check.value!!.total, 0.0); assertTrue(subject.chequeAlDia.value)
            old.complete(Result.success(detail(80.0, "other"))); advanceUntilIdle()
            assertEquals("o1", subject.check.value!!.id); assertEquals(120.0, subject.check.value!!.total, 0.0)
            assertTrue(subject.chequeAlDia.value); assertNull(subject.motivoDePreCuentaAhora())
        } finally { old.complete(Result.failure(IOException("cleanup"))); subject.viewModelScope.cancel() }
    }

    // hz:08ce1314:D1 (Codex r2 #2, r3 #1): el menú de la mesa se saltaba la regla que en «Pagar» esconde «Dividir cuenta».
    @Test fun `con un pago preparado sin registrar la mesa no se divide y dice por que`() = runTest {
        val subject = vm()
        try {
            val orden = session.current()!!.orderId
            every { storage.leerPreparacionDeMesa("v-cuenta-garantizada", orden) } returns null
            assertTrue(subject.puedeDividirEnPartes())
            every { storage.leerPreparacionDeMesa("v-cuenta-garantizada", orden) } returns
                com.avoqado.pos.payment.domain.PreparacionDeMesa().agregar(10_000, com.avoqado.pos.payment.domain.FormaPreparadaDeMesa.Efectivo(null))
            assertFalse(subject.puedeDividirEnPartes())
            assertEquals(MESA_CON_PAGOS_PREPARADOS, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `ACK por alias local invalida y refresco fallido no recupera garantia`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            acks.emit(SyncAck("round", "ACKED", result = buildJsonObject { put("localOrderId", "local-origin") }))
            advanceUntilIdle()
            assertFalse(subject.chequeAlDia.value); assertTrue(subject.vioCambios)
            assertFalse(subject.preparePagar())
            assertEquals("No se pudo confirmar el saldo de esta cuenta con el servidor. Revisa que haya internet y vuelve a intentarlo.", subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // D3 (20-oct): volvió la red con la mesa abierta y Pagar seguía bloqueado — nada volvía a pedir la cuenta. El aviso dice
    // «vuelve a intentarlo» (D8; antes «intenta de nuevo en un momento»): el toque bloqueado la vuelve a pedir, y el siguiente
    // toque ya cobra.
    @Test fun `sin saldo fresco tocar Pagar vuelve a pedir la cuenta y el siguiente toque cobra`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            // Como en la D3: la cuenta ya se leyó una vez y al reabrirla sin red la lectura falla.
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            subject.loadCheck(); advanceUntilIdle()
            assertFalse(subject.chequeAlDia.value)
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
            assertFalse(subject.preparePagar())
            assertEquals(MESA_SALDO_SIN_CONFIRMAR, subject.blockedNotice.value)
            advanceUntilIdle()
            assertTrue("El toque bloqueado volvió a pedir la cuenta", subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
        } finally { subject.viewModelScope.cancel() }
    }

    // D8: el aviso no afirma la causa. Con un error del SERVIDOR (un 500 de verdad) dice lo mismo que sin red, y el toque bloqueado
    // vuelve a pedir la cuenta, como promete.
    @Test fun `D8 el aviso es el mismo si el servidor contesta con un error y el toque vuelve a pedir la cuenta`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(
                retrofit2.HttpException(retrofit2.Response.error<Any>(500, """{"message":"Internal Server Error"}""".toResponseBody())))
            subject.loadCheck(); advanceUntilIdle()
            assertFalse(subject.chequeAlDia.value)
            assertFalse(subject.preparePagar())
            assertEquals(MESA_SALDO_SIN_CONFIRMAR, subject.blockedNotice.value)
            advanceUntilIdle() // el toque bloqueado volvió a pedir la cuenta y el servidor contestó otro 500
            coVerify(atLeast = 3) { repository.getOrderDetail(any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `ACK de otra orden no invalida esta cuenta`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            acks.emit(SyncAck("foreign", "ACKED", result = buildJsonObject { put("orderId", "otra") }))
            advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            coVerify(exactly = 1) { repository.getOrderDetail(any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `HELD y REJECTED de la orden bloquean pagar y pre cuenta aunque pendingCount sea cero`() = runTest {
        for (rejected in listOf(0, 1)) {
            val subject = vm()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
            try {
                subject.loadCheck(); advanceUntilIdle()
                coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, rejected, setOf("ADD_ITEMS"), 0)
                assertFalse(subject.preparePagar())
                // hz:d8f737a3:D1: lo rechazado no se manda a esperar.
                assertEquals(if (rejected > 0) MESA_CAMBIO_RECHAZADO else CAMBIOS_SIN_SINCRONIZAR, subject.blockedNotice.value)
                assertEquals(if (rejected > 0) PRE_CUENTA_CON_RECHAZO else PRE_CUENTA_CON_PENDIENTES, subject.motivoDePreCuentaAhora())
            } finally { subject.viewModelScope.cancel() }
        }
    }

    // 🔴 hz:b7db38c8:D2: el MESERO mandó una ronda a la Mesa 7, el SERVIDOR la rechazó y la Mesa 7 se juntó con ésta. Lo rechazado sigue a
    // nombre de la Mesa 7: «Pagar», la pre-cuenta y el cupón de la cuenta donde quedó todo tienen que verlo (antes se cobraba sin la ronda).
    @Test fun `lo rechazado de una cuenta que se junto en esta frena pagar y pre cuenta`() = runTest {
        for (unidas in listOf(listOf("mesa-7"), emptyList())) {
            val subject = vm()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail().copy(cuentasUnidas = unidas))
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), match { "mesa-7" in it }) } returns
                TrabajoSinResolver(1, 1, setOf("ADD_ITEMS"), 0)
            try {
                subject.loadCheck(); advanceUntilIdle()
                assertEquals(unidas.isEmpty(), subject.preparePagar())
                if (unidas.isNotEmpty()) {
                    assertEquals(MESA_CAMBIO_RECHAZADO, subject.blockedNotice.value)
                    assertEquals(PRE_CUENTA_CON_RECHAZO, subject.motivoDePreCuentaAhora())
                }
            } finally { subject.viewModelScope.cancel() }
        }
    }

    @Test fun `lectura que falla significa no se y no autoriza dinero`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } throws IOException("disco ilegible")
            assertFalse(subject.preparePagar())
            assertEquals("No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo.", subject.blockedNotice.value)
            assertEquals(subject.blockedNotice.value, subject.motivoDePreCuentaAhora())
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `cambiar orden mientras se lee disco no prepara pago con resultado ajeno`() = runTest {
        val subject = vm()
        val read = CompletableDeferred<TrabajoSinResolver>()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers { read.await() }
            val pagar = async { subject.preparePagar() }; runCurrent()
            session.start(session.current()!!.copy(orderId = "otra", totalCents = 7500))
            read.complete(empty); runCurrent()
            assertFalse(pagar.await()); assertEquals("otra", session.current()!!.orderId)
            assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
        } finally { subject.viewModelScope.cancel() }
    }

    // QA de la 2.24 (14-oct): mesa abierta con red + ronda guardada sin red ⇒ el botón decía «Pagar $0.00» y el subtotal
    // «$0.00» aunque la ronda de $30 ya salió a cocina. El servidor todavía no la tiene: el saldo NO se conoce y se dice.
    @Test fun `ronda guardada sin red en mesa del servidor deja el saldo por confirmar, no en cero`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(0.0))
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertTrue("Cuenta al día y sin rondas en cola: el saldo sí se conoce", subject.saldoDeMesaConocido)
            subject.addCustomAmount("Agua", 3000); subject.sendRound(); advanceUntilIdle()
            assertEquals(1, subject.queued.value.size)
            assertFalse("Con una ronda que el servidor no tiene, el saldo no se conoce", subject.saldoDeMesaConocido)
        } finally { subject.viewModelScope.cancel() }
    }

    // Auditoría Codex (14-oct): si sin red se separa un artículo de la ronda guardada, al sincronizar ese renglón vive en
    // OTRA cuenta y la ronda nunca se retira de la tarjeta (debilidad previa). Una ronda que el servidor YA confirmó no
    // puede seguir ocultando el saldo: lo que cuenta es que esté confirmada, no que siga pintada.
    @Test fun `ronda ya confirmada por el servidor no oculta el saldo aunque su renglón se haya ido a otra cuenta`() = runTest {
        val subject = vm()
        val llaves = mutableListOf<String>()
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } answers { arg<String>(3).also { llaves += it } }
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(0.0))
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.addCustomAmount("Agua", 3000); subject.sendRound(); advanceUntilIdle()
            assertFalse(subject.saldoDeMesaConocido)
            acks.emit(SyncAck(llaves.last(), "ACKED", result = buildJsonObject { put("orderId", "o1") }))
            advanceUntilIdle()
            // hz:cf2c4372:D1: confirmada y la cuenta leída después no la trae ⇒ está guardada en otra cuenta; aquí ya no se pinta.
            assertEquals("La tarjeta sale: el SERVIDOR la guardó en otra cuenta", 0, subject.queued.value.size)
            assertTrue("Confirmada y con la cuenta recién leída, el saldo sí se conoce", subject.saldoDeMesaConocido)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r2 (14-oct): al REABRIR, la confirmación de la ronda llega por una consulta que puede terminar después de pintar
    // la cuenta. La pantalla tiene que enterarse sola (mismo patrón que el saldo leído de disco), no quedarse en «por confirmar».
    @Test fun `la confirmacion de la ronda leida al reabrir notifica a la pantalla sin otro toque`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("ronda-confirmada").toFile(); val drafts = TableRoundDraftStore(root)
        val a = vm(drafts = drafts); var b: TableOrderViewModel? = null
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(0.0))
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        val estado = CompletableDeferred<String?>()
        val observer = SnapshotStateObserver { it() }
        var mostrado: Boolean? = null
        try {
            a.loadCheck(); advanceUntilIdle()
            a.addCustomAmount("Agua", 3000); a.sendRound(); advanceUntilIdle()
            a.viewModelScope.cancel()
            every { outbox.observarEstado(any()) } returns flow { emit(estado.await()) }
            b = vm(keepSession = true, drafts = drafts)
            b.loadCheck(); advanceUntilIdle()
            assertEquals(1, b.queued.value.size)
            observer.start()
            observer.observeReads(Unit, { mostrado = b.saldoDeMesaConocido }) { mostrado = b.saldoDeMesaConocido }
            assertEquals(false, mostrado)
            estado.complete("ACKED"); advanceUntilIdle()
            Snapshot.sendApplyNotifications()
            assertTrue(b.saldoDeMesaConocido)
            assertEquals("La UI debe enterarse de la confirmación sin un toque que fuerce recomponer", true, mostrado)
        } finally { estado.complete(null); observer.stop(); observer.clear(); a.viewModelScope.cancel(); b?.viewModelScope?.cancel(); root.deleteRecursively() }
    }

    @Test fun `el subtotal cuenta sólo los artículos que su importe incluye`() {
        val check = detail().copy(items = listOf(OrderDetailItem(id = "a", quantity = 2, unitPrice = 50.0, total = 100.0),
            OrderDetailItem(id = "b", quantity = 1, unitPrice = 30.0, total = 30.0)))
        assertEquals(3, articulosEnElSubtotal(check))
        assertEquals(0, articulosEnElSubtotal(null))
    }

    @Test fun `servidor con rondas pendientes espera y luego cobra saldo sin volver a sumar UI`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(110.0))
        coEvery { repository.addRound(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            subject.addCustomAmount("Artículo", 3300); subject.sendRound(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf("ADD_ITEMS"), 0)
            assertFalse(subject.preparePagar())
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns empty
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(146.30))
            subject.loadCheck(); advanceUntilIdle()
            assertEquals(1, subject.queued.value.size)
            assertTrue(subject.preparePagar()); assertEquals(14630, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r1 (texto-cuenta-y-camara): cancelar «Dividir importe» o girar el aparato deja la sesión en PAYING con el cobro
    // ya cerrado. La guarda de la cámara vive en la pantalla (cobro visible), no aquí: la cuenta no puede tragarse productos en silencio.
    @Test fun `con la sesion colgada en PAYING y el cobro cerrado los productos si entran`() = runTest {
        val subject = vm()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            subject.addProduct(Product(id = "p", name = "Artículo", priceValue = 50.0))
            subject.addProductWithModifiers(Product(id = "q", name = "Otro", priceValue = 20.0), 1, emptyList(), null)
            assertEquals(2, subject.pending.value.size)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `provisional suma total real con modificadores y conserva valor al recrear VM`() = runTest {
        val subject = vm(provisional = true, drafts = disco)
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2,
                listOf(SelectedModifier("g", "Opciones", "m", "Extra", 500)), null)
            subject.sendRound(); advanceUntilIdle()
            assertEquals(11000, session.current()!!.valorRondasSinRedCents)
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(2, 0, setOf("OPEN_TABLE", "ADD_ITEMS"), 0)
            assertTrue(subject.preparePagar()); assertEquals(11000, session.current()!!.totalCents)
            val recreated = vm(keepSession = true, drafts = disco, servidorMudo = true)
            try {
                cola += FilaDeLaOrden("cobro", "PAY_CASH", "PENDING", 3300)
                coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(3, 0, setOf("OPEN_TABLE", "ADD_ITEMS", "PAY_CASH"), 3300)
                assertTrue(recreated.preparePagar()); assertEquals(7700, session.current()!!.totalCents)
                assertTrue(session.current()!!.isProvisional)
            } finally { recreated.viewModelScope.cancel() }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `provisional con ajuste o rechazo no autoriza cobrar`() = runTest {
        val subject = vm(provisional = true)
        session.start(session.current()!!.copy(valorRondasSinRedCents = 5000))
        try {
            for (work in listOf(TrabajoSinResolver(1, 0, setOf("APPLY_DISCOUNT"), 0), TrabajoSinResolver(1, 1, setOf("ADD_ITEMS"), 0))) {
                coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns work
                assertFalse(subject.preparePagar())
                assertEquals(TableSession.Mode.ORDERING, session.current()!!.mode)
            }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `otra sucursal con el mismo orderId no hereda prueba de frescura`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            every { storage.venueId } returns "otra-sucursal"
            assertFalse(subject.preparePagar())
            assertEquals("Esta cuenta ya no es la que está abierta en este aparato: vuelve a abrir la mesa para cobrarla.", subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `limite de Int32 conserva borrador y no persiste la ronda provisional`() = runTest {
        val subject = vm(provisional = true)
        try {
            session.start(session.current()!!.copy(valorRondasSinRedCents = Int.MAX_VALUE))
            subject.addCustomAmount("Artículo", 1)
            var ok: Boolean? = null
            subject.sendRound { success, _ -> ok = success }; advanceUntilIdle()
            assertEquals(false, ok); assertEquals(1, subject.pending.value.size)
            assertEquals(Int.MAX_VALUE, session.current()!!.valorRondasSinRedCents)
            coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any()) }
            assertEquals("El importe de esta ronda excede el límite de la cuenta. Ajusta la ronda antes de enviarla.", subject.actionMessage.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `precio por cantidad desbordado no envuelve a un importe pequeño`() = runTest {
        val subject = vm(provisional = true)
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 10000000.0), 5, emptyList(), null)
            var ok: Boolean? = null
            subject.sendRound { success, _ -> ok = success }; advanceUntilIdle()
            assertEquals(false, ok); assertEquals(1, subject.pending.value.size)
            assertEquals(0, session.current()!!.valorRondasSinRedCents)
            coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `cortesia enviada vale cero y permite registrar cierre de cero`() = runTest {
        val subject = vm(provisional = true, drafts = disco)
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2, emptyList(), null,
                isCortesia = true, cortesiaReason = "Cortesía autorizada")
            subject.sendRound(); advanceUntilIdle()
            assertEquals(0, session.current()!!.valorRondasSinRedCents)
            assertTrue(subject.preparePagar()); assertEquals(0, session.current()!!.totalCents)
            assertTrue(session.current()!!.isProvisional)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `consulta suspendida tras sumar ronda no borra el borrador de una sesion nueva`() = runTest {
        val subject = vm(provisional = true)
        val read = CompletableDeferred<TrabajoSinResolver>()
        var readStarted = false
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers { readStarted = true; read.await() }
        try {
            subject.addCustomAmount("Ronda A", 100)
            var completed: Boolean? = null
            subject.sendRound { ok, _ -> completed = ok }; runCurrent()
            assertTrue("La consulta debe estar suspendida después de sumar", readStarted)
            assertEquals(100, session.current()!!.valorRondasSinRedCents)
            val b = TableSession.Active("t2", "8", "Patio", "b", "B", 1, 4500, TableSession.Mode.ORDERING,
                isProvisional = true, localOrderId = "local-b", valorRondasSinRedCents = 77)
            session.start(b); subject.clearPending(); subject.addCustomAmount("Borrador B", 4500)
            val draftB = subject.pending.value
            val queuedB = subject.queued.value
            read.complete(empty); advanceUntilIdle()
            assertEquals(false, completed)
            assertEquals(b, session.current())
            assertEquals(draftB, subject.pending.value)
            assertEquals(queuedB, subject.queued.value)
        } finally { read.complete(empty); subject.viewModelScope.cancel() }
    }

    /** hz:14c40593:D14: lo que la ventana de regresar el saldo le dice a la mesa al terminar. */
    @Test fun `regresado el saldo, una cuenta que subio con la pantalla abierta se cierra con su id de ahora`() = runTest {
        val alAbrir = TableSession.Active("t1", "5", "Patio", "local-1", "", 0, 10000, TableSession.Mode.ORDERING, isProvisional = true)
        session.start(alAbrir)
        val subject = vm(keepSession = true)
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            session.promoteProvisional("local-1", "o1", "ORD-1", 3)
            subject.regresoDeSaldoConfirmado(alAbrir.orderId)
            assertNotNull("con el id de cuando se abrió, la mesa se quedaba abierta", session.current())
            subject.regresoDeSaldoConfirmado(alAbrir.alDia(session.current()).orderId)
            assertNull(session.current())
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `cambiar cuenta no hereda alias contador ni apertura de split y ACK viejo no afecta B`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(localOrderId = "local-a", valorRondasSinRedCents = 7000, openSplitOnArrival = true))
        coEvery { repository.getOrderDetail(any(), "b") } returns Result.success(detail(75.0, "b"))
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } answers {
            if ("local-a" in arg<Set<String>>(1)) TrabajoSinResolver(1, 0, setOf("ADD_ITEMS"), 0) else empty
        }
        try {
            val next = subject.switchToCheck(OpenCheckSummary(id = "b", orderNumber = "B", total = 75.0, version = 4))!!
            advanceUntilIdle()
            assertNull(next.localOrderId); assertEquals(0, next.valorRondasSinRedCents)
            assertFalse(next.openSplitOnArrival); assertTrue(subject.chequeAlDia.value)
            acks.emit(SyncAck("old-a", "ACKED", result = buildJsonObject { put("localOrderId", "local-a") }))
            advanceUntilIdle()
            assertTrue(subject.chequeAlDia.value)
            coVerify(exactly = 1) { repository.getOrderDetail(any(), "b") }
            assertTrue(subject.preparePagar()); assertEquals(7500, session.current()!!.totalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `volver a la misma cuenta conserva alias y valor provisional`() = runTest {
        val subject = vm(provisional = true)
        session.start(session.current()!!.copy(valorRondasSinRedCents = 7000, openSplitOnArrival = true))
        try {
            val next = subject.switchToCheck(OpenCheckSummary(id = "o1", total = 70.0, isProvisional = true))!!
            assertEquals("local-origin", next.localOrderId)
            assertEquals(7000, next.valorRondasSinRedCents); assertTrue(next.openSplitOnArrival)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `caller real de Pagar usa saldo con modificadores y deja borrador separado`() = runTest {
        val subject = vm(provisional = true, drafts = disco)
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2,
                listOf(SelectedModifier("g", "Opciones", "m", "Extra", 500)), null)
            subject.sendRound(); advanceUntilIdle()
            subject.addCustomAmount("Borrador aparte", 2300)
            val shown = subject.payableTotalCents
            var charged: Int? = null
            prepararPagoDeMesa(subject) { charged = session.current()!!.totalCents }
            assertEquals(11000, shown); assertEquals(shown, charged)
            assertEquals(2300, subject.pendingTotalCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `caller real de Pagar llega al cierre cero por cortesia enviada`() = runTest {
        val subject = vm(provisional = true, drafts = disco)
        try {
            subject.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2, emptyList(), null,
                isCortesia = true, cortesiaReason = "Cortesía autorizada")
            subject.sendRound(); advanceUntilIdle()
            assertTrue(subject.queued.value.isNotEmpty()); assertTrue(subject.pending.value.isEmpty())
            val shown = subject.payableTotalCents
            var charged: Int? = null
            prepararPagoDeMesa(subject) { charged = session.current()!!.totalCents }
            assertEquals(0, shown); assertEquals(shown, charged)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `caller real de Pagar muestra y prepara saldo despues de abono`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail().copy(
            items = listOf(OrderDetailItem(id = "i1", quantity = 1, unitPrice = 100.0, total = 100.0)),
            payments = listOf(OrderDetailPayment(id = "paid", amount = 50.0, status = "COMPLETED"))))
        try {
            subject.loadCheck(); advanceUntilIdle()
            val shown = subject.payableTotalCents
            var charged: Int? = null
            prepararPagoDeMesa(subject) { charged = session.current()!!.totalCents }
            assertEquals(5000, shown); assertEquals(shown, charged)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `ambos paneles reales muestran el saldo de VM y llaman al handler probado`() {
        val path = "src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        // 19-oct: el panel recibe el saldo completo del VM (Total/Ya pagado/Por pagar); Pagar sigue con lo que se cobra.
        assertEquals(2, source.componentsCount("saldo = viewModel.saldoDeMesa,"))
        assertTrue(source.contains("prepararPagoDeMesa(viewModel, onReady)"))
        assertTrue(source.contains("val subtotalCents = saldo.porPagarCents"))
        assertFalse(source.contains("checkTotalCents(check) + pendingTotalCents + queuedCents"))
    }

    private fun String.componentsCount(value: String): Int = split(value).size - 1

    /**
     * Ola 8 (Codex r12 #1): «Anular» ya no libera la mesa aparte, así que esta pantalla ya no llama `clearTable`. Permisos 4e-5
     * (hz:1c2e2347:D7): entran `cargoEnLinea` y `cortesiaEnLinea`, las dos con el PIN de un gerente.
     */
    @Test fun `las dieciocho llamadas de escritura reales llevan la barrera de generacion`() {
        val path = "src/main/java/com/avoqado/pos/tables/presentation/TableOrderViewModel.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        assertEquals("anular ya no libera la mesa aparte", 0, Regex("repository\\.clearTable\\(").findAll(source).count())
        val names = listOf("addRound", "applyManualOrderDiscount", "applyOrderDiscount", "applyServiceCharge", "assignOrder", "cancelOrder", "cargoEnLinea", "compItem", "compWholeOrder", "cortesiaEnLinea", "mergeOrders", "moveOrder", "redeemLoyaltyPointsDeLaMesa", "removeOrderDiscount", "removeServiceCharge", "splitOrder", "splitOrderBySeat", "updateOrderDetails")
        for (name in names) {
            val real = Regex("repository\\.$name\\(").findAll(source).count()
            // hz:0dc01bdd:D1: la única excepción. Cambiar SÓLO el tipo no mueve importe ni versión, así que no da la cuenta por vieja.
            val porSuFuncion = name == "updateOrderDetails" && "suspend fun guardar() = repository.updateOrderDetails(" in source &&
                "if (soloElTipo) guardar() else mutar { guardar() }" in source && Regex("\\bguardar\\(\\)").findAll(source).count() == 3
            val wrapped = if (porSuFuncion) 1 else Regex("mutar\\s*\\{\\s*repository\\.$name\\(").findAll(source).count()
            assertEquals(name, real, wrapped); assertTrue(name, real > 0)
        }
    }

    private val ownedVenue = "v-cuenta-garantizada"
    private fun floor(puedeMesas: Boolean = false): TablesViewModel {
        every { repository.isLoading } returns MutableStateFlow(false)
        return TablesViewModel(repository, mockk(relaxed = true), session, mockk(relaxed = true), storage, outbox, mockk(relaxed = true), com.avoqado.pos.tables.data.FloorPlanRepository(io.mockk.mockk(relaxed = true), io.mockk.mockk(relaxed = true)),
            mockk(relaxed = true) { every { canUpdateTables } returns puedeMesas }, io.mockk.mockk<com.avoqado.pos.tables.data.ApiFuenteDeVersiones>(relaxed = true), io.mockk.mockk(relaxed = true))
            .also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }
    private fun table(id: String = "o1", tableId: String = "t1", provisional: Boolean = true) =
        DiningTable(tableId, "5", openOrders = listOf(OpenCheckSummary(id, "LOCAL", total = 0.0, isProvisional = provisional)))
    private fun coordinator(type: String, read: (suspend () -> Unit)? = null): TableSyncCoordinator {
        val dao = mockk<SyncIntentDao>()
        coEvery { dao.preparationStatuses(any(), any()) } coAnswers {
            read?.invoke()
            listOf(SyncIntentEntity(secondArg<List<String>>().firstOrNull() ?: "ack", ownedVenue, seq = 1, type = type, payloadJson = "{}"))
        }
        // Consulta controlada de IO, coordinador/Session/VM reales.
        return TableSyncCoordinator(outbox, session, repository, storage, dao)
    }

    @Test fun `Guardar piso reabrir restaura ronda real con modificadores y alias`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("parking-round").toFile()
        val drafts = TableRoundDraftStore(root)
        val a = vm(provisional = true, drafts = drafts)
        val f = floor(); var b: TableOrderViewModel? = null
        try {
            a.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2,
                listOf(SelectedModifier("g", "Opciones", "m", "Extra", 500)), null)
            a.sendRound(); advanceUntilIdle()
            assertTrue(a.exitToFloor()); assertNull(session.current())
            var ready = false; f.startOrdering(table()) { ready = true }; assertTrue(ready)
            assertEquals(11000, session.current()!!.valorRondasSinRedCents)
            assertEquals("local-origin", session.current()!!.localOrderId)
            b = vm(keepSession = true, drafts = drafts); b.loadCheck(); advanceUntilIdle()
            assertEquals(1, b.queued.value.size)
            assertEquals(11000, b.payableTotalCents)
            var charge: Int? = null; prepararPagoDeMesa(b) { charge = session.current()!!.totalCents }
            assertEquals(11000, charge)
        } finally { a.viewModelScope.cancel(); b?.viewModelScope?.cancel(); f.viewModelScope.cancel(); root.deleteRecursively() }
    }

    @Test fun `el saldo leido de disco al reabrir notifica a la pantalla sin otro toque`() = runTest {
        val subject = vm(provisional = true)
        session.start(session.current()!!.copy(totalCents = 0, valorRondasSinRedCents = 8000))
        val disk = CompletableDeferred<TrabajoSinResolver>()
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers { disk.await() }
        val observer = SnapshotStateObserver { it() }
        var displayed = -1
        try {
            observer.start()
            observer.observeReads(Unit, { displayed = subject.payableTotalCents }) {
                displayed = subject.payableTotalCents
            }
            assertEquals(0, displayed)
            subject.loadCheck(); runCurrent()
            disk.complete(empty); advanceUntilIdle()
            Snapshot.sendApplyNotifications()
            assertEquals(8000, subject.payableTotalCents)
            assertEquals("La UI debe enterarse sin un toque que fuerce recomponer", 8000, displayed)
        } finally { observer.stop(); observer.clear(); subject.viewModelScope.cancel() }
    }

    @Test fun `cortesia real conserva cero conocido al guardar y reabrir`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("parking-free").toFile(); val drafts = TableRoundDraftStore(root)
        val a = vm(provisional = true, drafts = drafts); val f = floor(); var b: TableOrderViewModel? = null
        try {
            a.addProductWithModifiers(Product(id = "p", name = "Artículo", priceValue = 50.0), 2, emptyList(), null,
                isCortesia = true, cortesiaReason = "Cortesía autorizada")
            a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor()); f.startOrdering(table()) {}
            b = vm(keepSession = true, drafts = drafts); b.loadCheck(); advanceUntilIdle()
            assertTrue(session.current()!!.saldoSinRedConocido); assertTrue(b.preparePagar())
            assertEquals(0, session.current()!!.totalCents)
        } finally { a.viewModelScope.cancel(); b?.viewModelScope?.cancel(); f.viewModelScope.cancel(); root.deleteRecursively() }
    }

    @Test fun `alternar cuentas conserva A y B sin heredar dinero entre ellas`() = runTest {
        val a = vm(provisional = true); val f = floor(); val opened = mutableListOf<TableOrderViewModel>()
        try {
            a.addCustomAmount("Ronda A", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            f.startOrdering(table("b", "t2")) {}
            // Abrir desde un resumen sin snapshot no inventa dinero conocido.
            assertFalse(session.current()!!.saldoSinRedConocido)
            session.start(session.current()!!.copy(saldoSinRedConocido = true, localOrderId = "local-b"))
            val b = vm(keepSession = true).also { opened += it }
            b.addCustomAmount("Ronda B", 7000); b.sendRound(); advanceUntilIdle(); assertTrue(b.exitToFloor())
            f.startOrdering(table()) {}; assertEquals(11000, session.current()!!.valorRondasSinRedCents)
            assertEquals("local-origin", session.current()!!.localOrderId)
            assertTrue(vm(keepSession = true).also { opened += it }.exitToFloor()); f.startOrdering(table("b", "t2")) {}
            assertEquals(7000, session.current()!!.valorRondasSinRedCents); assertEquals("local-b", session.current()!!.localOrderId)
        } finally { a.viewModelScope.cancel(); opened.forEach { it.viewModelScope.cancel() }; f.viewModelScope.cancel() }
    }

    @Test fun `abono de outbox se resta una vez despues de reabrir contador bruto`() = runTest {
        val a = vm(provisional = true, drafts = disco, servidorMudo = true); val f = floor()
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); advanceUntilIdle()
            assertTrue(a.exitToFloor()); f.startOrdering(table()) {}
            cola += FilaDeLaOrden("abono", "PAY_CASH", "PENDING", 5000)
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf("PAY_CASH"), 5000)
            assertTrue(a.preparePagar()); assertEquals(6000, session.current()!!.totalCents)
            assertEquals(11000, session.current()!!.valorRondasSinRedCents)
            assertTrue(a.exitToFloor()); f.startOrdering(table()) {}
            assertTrue(a.preparePagar()); assertEquals(6000, session.current()!!.totalCents)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `ACK OPEN desde piso promueve sin activar y GET fallido no permite fallback cero`() = runTest {
        val a = vm(provisional = true); val f = floor()
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            val c = coordinator("OPEN_TABLE")
            val ack = SyncAck("open", "ACKED", result = buildJsonObject { put("localOrderId", "o1"); put("orderId", "real"); put("version", 2) })
            c.handle(ack); c.handle(ack); assertNull(session.current())
            f.startOrdering(table("real", provisional = false)) {}
            assertEquals("local-origin", session.current()!!.localOrderId); assertTrue(session.current()!!.requiereLecturaServidor)
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            a.loadCheck(); advanceUntilIdle(); assertFalse(a.preparePagar())
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(110.0, "real"))
            a.loadCheck(); advanceUntilIdle(); assertTrue(a.preparePagar()); assertEquals(11000, session.current()!!.totalCents)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `salir o cambiar durante enqueue suspendido conserva la ronda y sesion propia`() = runTest {
        val a = vm(provisional = true); val enqueue = CompletableDeferred<String>()
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers { enqueue.await() }
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); runCurrent()
            assertTrue(a.hayMutacionEnVuelo); assertFalse(a.exitToFloor())
            assertNull(a.switchToCheck(OpenCheckSummary("b", isProvisional = true)))
            assertEquals("o1", session.current()!!.orderId)
            enqueue.complete("round"); advanceUntilIdle(); assertTrue(a.exitToFloor())
            floor().also { f -> try { f.startOrdering(table()) {}; assertEquals(11000, session.current()!!.valorRondasSinRedCents) } finally { f.viewModelScope.cancel() } }
        } finally { enqueue.complete("round"); a.viewModelScope.cancel() }
    }

    @Test fun `finalizacion tardia A no borra B ni restaura A pagada desde piso viejo`() = runTest {
        val a = vm(provisional = true); val f = floor(); val done = CompletableDeferred<Result<Unit>>()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } coAnswers { done.await() }
            f.finishTableAfterPayment(); runCurrent()
            assertTrue(a.exitToFloor()); f.startOrdering(table("b", "t2")) {}
            val b = session.current(); done.complete(Result.success(Unit)); advanceUntilIdle()
            assertEquals(b, session.current())
            assertTrue(a.exitToFloor()); f.startOrdering(table()) {}
            assertFalse(session.current()!!.saldoSinRedConocido); assertFalse(a.preparePagar())
        } finally { done.complete(Result.success(Unit)); a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    // D24 (hz:e5ee98bc:D24): con el efectivo de la mesa en la cola de cobros, «liberar mesa» llegaba al servidor antes que su pago.
    @Test fun `D24 con el cobro en la cola de cobros no se pide liberar la mesa y su sesion se cierra`() = runTest {
        val a = vm(); val f = floor()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.success(Unit)
            f.finishTableAfterPayment(cobroEnCola = true); advanceUntilIdle()
            coVerify(exactly = 0) { repository.clearTable(any(), any(), any()) }
            assertNull(session.current())
            // Pagada aquí y sin subir: al volver a abrirla no se cobra otra vez sin leer la cuenta del servidor.
            f.startOrdering(table(provisional = false)) {}
            assertTrue(session.current()!!.requiereLecturaServidor)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `D24 con el cobro confirmado por el servidor la mesa se sigue liberando`() = runTest {
        val a = vm(); val f = floor()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.success(Unit)
            f.finishTableAfterPayment(); advanceUntilIdle()
            coVerify(exactly = 1) { repository.clearTable("v-cuenta-garantizada", "t1", "o1") }
            assertNull(session.current())
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    // D87 (hz:8024bc1c:D87): mesa con dos cuentas; se cobra completa UNA y «liberar mesa» sale 400 porque la OTRA sigue debiendo.
    // La sesión se quedaba en PAYING y «Cobrar» sembraba «Cuenta Mesa N» con la cuenta ya pagada hasta reiniciar la app.
    private val rechazoPorOtraCuenta = retrofit2.HttpException(retrofit2.Response.error<Any>(400,
        """{"message":"Cannot clear table with unpaid order ORD-o2"}""".toResponseBody()))

    @Test fun `D87 cuenta cobrada con otra cuenta debiendo cierra su sesion aunque liberar la mesa se rechace`() = runTest {
        val a = vm(); val f = floor()
        try {
            // Sesión ascendida (cuenta real o1, abierta como local-origin): se pregunta por la real.
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.failure(rechazoPorOtraCuenta)
            coEvery { repository.cuentaCobradaEnServidor("v-cuenta-garantizada", "o1") } returns true
            f.finishTableAfterPayment(); advanceUntilIdle()
            coVerify(exactly = 1) { repository.clearTable("v-cuenta-garantizada", "t1", "o1") }
            // Sin sesión, «Cobrar» (`CartViewModel.consumePendingTableCobrar`) no tiene ninguna mesa que regresar al piso.
            assertNull(session.current())
            // Y si alguien la vuelve a abrir, se relee del servidor antes de cobrar.
            assertTrue(session.requiereRevisarSaldo("v-cuenta-garantizada", setOf("o1")))
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `D87 si el servidor no la tiene cobrada el rechazo deja la sesion viva como hoy`() = runTest {
        val a = vm(); val f = floor()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.failure(rechazoPorOtraCuenta)
            coEvery { repository.cuentaCobradaEnServidor(any(), any()) } returns false
            f.finishTableAfterPayment(); advanceUntilIdle()
            assertEquals(TableSession.Mode.PAYING, session.current()?.mode)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `D87 si liberar la mesa pasa no se pregunta por la cuenta`() = runTest {
        val a = vm(); val f = floor()
        try {
            session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.success(Unit)
            f.finishTableAfterPayment(); advanceUntilIdle()
            f.finishTableAfterPayment(cobroEnCola = true); advanceUntilIdle()
            coVerify(exactly = 0) { repository.cuentaCobradaEnServidor(any(), any()) }
            assertNull(session.current())
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7, Codex r1 #8): la cuenta se abrió sin red, se pagó en efectivo y la red ya volvió. Ese efectivo va en la
     * cola de mesas detrás de su apertura: el SERVIDOR todavía contesta que debe, y sin permiso para liberar la sesión se quedaba en PAYING.
     */
    private fun pagadaConElEfectivoEnLaCola() {
        session.start(session.current()!!.copy(mode = TableSession.Mode.PAYING))
        coEvery { outbox.trabajoEnCamino("v-cuenta-garantizada", setOf("o1", "local-origin")) } returns true
        coEvery { repository.clearTable(any(), any(), any()) } returns Result.failure(IllegalStateException("La cuenta todavía debe"))
        coEvery { repository.cuentaCobradaEnServidor(any(), any()) } returns false
    }

    @Test fun `liberar sin permiso - abierta sin red y pagada en efectivo con la red ya de vuelta, la sesión se cierra`() = runTest {
        val a = vm(provisional = true); val f = floor(puedeMesas = false)
        try {
            pagadaConElEfectivoEnLaCola()
            f.finishTableAfterPayment(); advanceUntilIdle()
            assertNull(session.current())
            coVerify(exactly = 0) { repository.clearTable(any(), any(), any()) }
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `liberar con permiso - con el efectivo en la cola de mesas, se pide como hoy`() = runTest {
        val a = vm(provisional = true); val f = floor(puedeMesas = true)
        try {
            pagadaConElEfectivoEnLaCola()
            f.finishTableAfterPayment(); advanceUntilIdle()
            coVerify(exactly = 1) { repository.clearTable("v-cuenta-garantizada", "t1", "o1") }
            assertEquals("el SERVIDOR dijo que no", TableSession.Mode.PAYING, session.current()?.mode)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `liberar sin permiso - si la cola no se puede leer, se pregunta por la cuenta`() = runTest {
        val a = vm(); val f = floor(puedeMesas = false)
        try {
            pagadaConElEfectivoEnLaCola()
            coEvery { outbox.trabajoEnCamino(any(), any()) } throws IllegalStateException("base ocupada")
            f.finishTableAfterPayment(); advanceUntilIdle()
            coVerify(exactly = 1) { repository.clearTable("v-cuenta-garantizada", "t1", "o1") }
            assertEquals(TableSession.Mode.PAYING, session.current()?.mode)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `D24 los dos llamadores reales avisan si el cobro quedo en la cola de cobros`() {
        for (path in listOf("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt",
            "src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt")) {
            val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
            assertEquals(path, 1, source.componentsCount("finishTableAfterPayment("))
            assertTrue(path, source.contains("finishTableAfterPayment(cobroEnCola = completion.parteEnCola != null)"))
        }
    }

    // D26 (hz:e5ee98bc:D26): en la terminal de mano el buscador de la mesa no cabía con el teclado y los avisos, y abría con el texto viejo.
    @Test fun `D26 el buscador de la mesa ocupa toda la cuenta en telefono y se vacia al elegir un producto`() {
        val path = "src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        assertTrue(source.contains("} else if (showSearch && !showCombos) {"))
        assertEquals(1, source.componentsCount("onProductTap = { p, automatico -> handleProductTap(p, automatico); catalogViewModel.updateSearchQuery(\"\"); showSearch = false }"))
        // En tableta el campo conserva el texto a propósito: la cajera agrega varios productos de la misma búsqueda.
        assertEquals(1, source.componentsCount("onProductTap = { p, automatico -> handleProductTap(p, automatico); showSearch = false }"))
        // hz:cc708532:D3: también en tableta el buscador ocupa todo su panel (ya no va metido debajo de la barra y las pestañas).
        assertEquals(2, source.componentsCount("if (showSearch && !showCombos) {"))
        assertEquals(0, source.componentsCount("} else if (showSearch) {"))
    }

    @Test fun `ACK cash completo desde piso invalida solo cuenta pagada y parcial la conserva`() = runTest {
        val a = vm(provisional = true); val f = floor()
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            val c = coordinator("PAY_CASH")
            c.handle(SyncAck("partial", "ACKED", result = buildJsonObject { put("orderId", "o1"); put("remainingBalanceCents", 6000) }))
            f.startOrdering(table()) {}; assertEquals(11000, session.current()!!.valorRondasSinRedCents)
            assertFalse(session.current()!!.saldoSinRedConocido); assertFalse(a.preparePagar())
            assertTrue(a.exitToFloor())
            c.handle(SyncAck("paid", "ACKED", result = buildJsonObject { put("orderId", "o1"); put("remainingBalanceCents", 0) }))
            f.startOrdering(table()) {}; assertFalse(session.current()!!.saldoSinRedConocido); assertFalse(a.preparePagar())
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `ACK suspendido del contexto anterior no finaliza la sesion nueva con mismo id`() = runTest {
        val a = vm(provisional = true); val read = CompletableDeferred<Unit>()
        session.sincronizarContexto("staff", ownedVenue)
        session.start(TableSession.Active("t1", "5", null, "o1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true), ownedVenue)
        val c = coordinator("PAY_CASH") { read.await() }
        try {
            val task = async { c.handle(SyncAck("old", "ACKED", result = buildJsonObject { put("orderId", "o1"); put("remainingBalanceCents", 0) })) }
            runCurrent(); session.clear(); session.sincronizarContexto("staff", ownedVenue)
            val fresh = TableSession.Active("t1", "5", null, "o1", "NEW", 1, 0, TableSession.Mode.ORDERING, isProvisional = true)
            session.start(fresh, ownedVenue); read.complete(Unit); task.await()
            assertEquals(fresh, session.current())
        } finally { read.complete(Unit); a.viewModelScope.cancel() }
    }

    @Test fun `provisional sin snapshot no interpreta cero por default como cortesia`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("parking-unknown").toFile(); val drafts = TableRoundDraftStore(root)
        val a = vm(provisional = true, drafts = drafts); val f = floor(); var reopened: TableOrderViewModel? = null
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); advanceUntilIdle()
            session.clear(); f.startOrdering(table()) {}
            reopened = vm(keepSession = true, drafts = drafts)
            // D5 · B2a (7b): sin la evidencia en la cola no hay número: gris, nunca cero ni «cortesía».
            val enLaCola = cola.toList(); cola.clear()
            coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } returns emptyList()
            reopened.loadCheck(); advanceUntilIdle()
            assertFalse(session.current()!!.saldoSinRedConocido)
            var enteredPayment = false; prepararPagoDeMesa(reopened) { enteredPayment = true }
            assertFalse(reopened.saldoDeMesaConocido); assertFalse(enteredPayment)
            assertEquals("No se pudo recuperar el saldo completo de esta cuenta. Conéctate y reabre la cuenta antes de cobrar; tus productos siguen guardados.", reopened.blockedNotice.value)
            // Con su apertura y su ronda en la cola, el número sale de disco: 11000, no cero (antes de B2a quedaba en gris).
            coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } returns listOf(FilaDeLaOrden("open", "OPEN_TABLE", "PENDING", null)) + enLaCola
            var cobro: Int? = null; prepararPagoDeMesa(reopened) { cobro = session.current()!!.totalCents }
            assertEquals(11000, cobro)
        } finally { a.viewModelScope.cancel(); reopened?.viewModelScope?.cancel(); f.viewModelScope.cancel(); root.deleteRecursively() }
    }


    @Test fun `enqueue viejo no marca desconocida una apertura nueva del mismo id despues de logout`() = runTest {
        val a = vm(provisional = true); val enqueue = CompletableDeferred<String>()
        coEvery { outbox.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers { enqueue.await() }
        try {
            a.addCustomAmount("Ronda", 11000); a.sendRound(); runCurrent()
            session.clear()
            val fresh = TableSession.Active("t1", "5", null, "o1", "NEW", 1, 0, TableSession.Mode.ORDERING, isProvisional = true)
            session.start(fresh, ownedVenue); enqueue.complete("round"); advanceUntilIdle()
            assertEquals(fresh, session.current())
        } finally { enqueue.complete("round"); a.viewModelScope.cancel() }
    }


    /** Ola 6 (r10): anular desde la cuenta una provisional no libera su mesa por HTTP; y el rechazo no sale con la palomita (WARN-1). */
    @Test fun `r10-1 anular una cuenta provisional desde su pantalla no libera la mesa y un rechazo se pinta como fallo`() = runTest {
        val subject = vm(provisional = true)
        coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        try {
            var hecho: Boolean? = null
            subject.anularCuenta("Error") { ok, _ -> hecho = ok }
            advanceUntilIdle()
            assertEquals(true, hecho)
            coVerify(exactly = 1) { repository.cancelOrder(any(), "o1", "Error", any()) }
            coVerify(exactly = 0) { repository.clearTable(any(), any(), any()) }
            subject.mostrarResultado(false, com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR)
            assertTrue(subject.actionIsError.value)
            assertEquals(com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR, subject.actionMessage.value)
            subject.mostrarResultado(true, "Cuenta movida")
            assertFalse(subject.actionIsError.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /**
     * hz:dcc82294:D6 (auditoría r1 #1): con el SERVIDOR mudo, releer el plano tarda hasta 30 s más, y quien salía de la mesa en ese rato no se
     * enteraba de nada.
     */
    @Test fun `D6 lo que paso se dice antes de releer el plano`() = runTest {
        fun dice(toca: TableOrderViewModel.((Boolean, String) -> Unit) -> Unit): Pair<String?, Boolean> {
            val s = vm(provisional = true)
            s.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext
            coEvery { repository.refresh(any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
            try { s.toca(s::mostrarResultado); advanceUntilIdle(); return s.actionMessage.value to s.actionIsError.value } finally { s.viewModelScope.cancel() }
        }
        val enCola = Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
        val aviso = com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
        coEvery { repository.moveOrder(any(), any(), any()) } returns enCola
        coEvery { repository.assignOrder(any(), any(), any()) } returns enCola
        coEvery { repository.mergeOrders(any(), any(), any(), any(), any()) } returns enCola
        coEvery { repository.splitOrderBySeat(any(), any(), any()) } returns enCola
        coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns enCola
        assertEquals("asignar", aviso to false, dice { assignWaiter("staff-2", "Ana") })
        assertEquals("juntar", aviso to false, dice { mergeFrom("o2", onDone = it) })
        assertEquals("mover", aviso to false, dice { moveTable("t2", it) })
        assertEquals("dividir por puesto", aviso to false, dice { splitBySeat(it) })
        assertEquals("cancelar", aviso to false, dice { anularCuenta("Error", it) })

        // Una respuesta por toque: su texto sólo se lee una vez.
        fun no() = Result.failure<com.avoqado.pos.tables.data.Aplicado>(retrofit2.HttpException(retrofit2.Response.error<Any>(400,
            """{"message":"La cuenta ya está pagada"}""".toResponseBody(null))))
        coEvery { repository.mergeOrders(any(), any(), any(), any(), any()) } returns no()
        coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns no()
        assertEquals("juntar, no", "La cuenta ya está pagada" to true, dice { mergeFrom("o2", onDone = it) })
        assertEquals("cancelar, no", "La cuenta ya está pagada" to true, dice { anularCuenta("Error", it) })
    }

    /** D19 (hz:0c7658c1:D19): «Mover» encolado sin red no dice «Cuenta movida»: dice el aviso neutral. Con red, igual que antes. */
    @Test fun `D19 mover encolado sin red no se anuncia como movida`() = runTest {
        val sinRed = vm(provisional = true)
        coEvery { repository.moveOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
        var texto: Pair<Boolean, String>? = null
        try {
            sinRed.moveTable("t2") { ok, msg -> texto = ok to msg }
            advanceUntilIdle()
            assertEquals(true to com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, texto)
            sinRed.mostrarResultado(texto!!.first, texto!!.second)
            assertFalse(sinRed.actionIsError.value)
        } finally { sinRed.viewModelScope.cancel() }
        val conRed = vm(provisional = true)
        io.mockk.clearMocks(repository, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
        coEvery { repository.moveOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        texto = null
        try {
            conRed.moveTable("t2") { ok, msg -> texto = ok to msg }
            advanceUntilIdle()
            assertTrue(texto!!.first)
            assertTrue(texto!!.second, texto!!.second.startsWith("Cuenta movida"))
        } finally { conRed.viewModelScope.cancel() }
    }

    @Test fun `D19 mover desde el plano encolado sin red no se anuncia como movida`() = runTest {
        val f = floor()
        every { repository.tables } returns MutableStateFlow(listOf(table(provisional = false))) // H74: la cuenta sigue en su mesa
        try {
            coEvery { repository.moveOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
            var texto: Pair<Boolean, String>? = null
            f.bulkMover(table(provisional = false), "t2") { ok, msg -> texto = ok to msg }
            advanceUntilIdle()
            assertEquals(true to com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, texto)
            coEvery { repository.moveOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            texto = null
            f.bulkMover(table(provisional = false), "t2") { ok, msg -> texto = ok to msg }
            advanceUntilIdle()
            assertEquals(true to "Cuenta movida", texto)
        } finally { f.viewModelScope.cancel() }
    }

    /** D24 (hz:0c7658c1:D24): «Asignar» encolado sin red no dice «Cuenta asignada a …»: aviso gris. Con red, igual que antes; un rechazo, fallo. */
    @Test fun `D24 asignar encolado sin red no se anuncia como asignada`() = runTest {
        val s = vm(provisional = true)
        try {
            coEvery { repository.assignOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
            s.assignWaiter("staff-2", "Ana")
            advanceUntilIdle()
            assertEquals(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, s.actionMessage.value)
            assertFalse(s.actionIsError.value)
            coEvery { repository.assignOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            s.assignWaiter("staff-2", "Ana")
            advanceUntilIdle()
            assertEquals("Cuenta asignada a Ana", s.actionMessage.value)
            assertFalse(s.actionIsError.value)
            coEvery { repository.assignOrder(any(), any(), any()) } returns Result.failure(java.io.IOException("x"))
            s.assignWaiter("staff-2", "Ana")
            advanceUntilIdle()
            assertTrue(s.actionIsError.value)
        } finally { s.viewModelScope.cancel() }
    }

    @Test fun `D24 asignar desde el plano encolado sin red no se cuenta como asignada`() = runTest {
        val f = floor()
        every { repository.tables } returns MutableStateFlow(listOf(table(provisional = false))) // H74: la cuenta sigue en su mesa
        try {
            coEvery { repository.assignOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
            var enCola = -1; var lote: Pair<Int, Int>? = null
            f.bulkAsignar(listOf(table(provisional = false)), "staff-2", alEncolar = { enCola = it }) { ok, fail, _ -> lote = ok to fail }
            advanceUntilIdle()
            assertEquals(1, enCola); assertEquals(0 to 0, lote)
            coEvery { repository.assignOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            f.bulkAsignar(listOf(table(provisional = false)), "staff-2", alEncolar = { enCola = it }) { ok, fail, _ -> lote = ok to fail }
            advanceUntilIdle()
            assertEquals(0, enCola); assertEquals(1 to 0, lote)
        } finally { f.viewModelScope.cancel() }
    }

    @Test fun `anulacion masiva desde piso invalida A estacionada sin borrar B`() = runTest {
        val a = vm(provisional = true); val f = floor()
        try {
            a.addCustomAmount("Ronda A", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            f.startOrdering(table("b", "t2")) {}; val b = session.current()
            coEvery { repository.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            coEvery { repository.clearTable(any(), any(), any()) } returns Result.success(Unit)
            var completed = false
            every { repository.tables } returns MutableStateFlow(listOf(table(), table("b", "t2"))) // r7: la cuenta sigue en su mesa
            f.bulkAnular(listOf(table()), "Cancelación autorizada") { ok, fail, _ -> assertEquals(1, ok); assertEquals(0, fail); completed = true }
            advanceUntilIdle(); assertTrue(completed); assertEquals(b, session.current())
            assertTrue(a.exitToFloor()); f.startOrdering(table()) {}; assertFalse(session.current()!!.saldoSinRedConocido)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }


    @Test fun `GET anterior al logout no actualiza version de nueva sesion con misma identidad`() = runTest {
        val old = vm(); val pending = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers { pending.await() }
        try {
            old.loadCheck(); runCurrent(); session.clear()
            val fresh = TableSession.Active("t1", "5", null, "o1", "NEW", 77, 7000, TableSession.Mode.ORDERING)
            session.start(fresh, ownedVenue); pending.complete(Result.success(detail(100.0))); advanceUntilIdle()
            assertEquals(fresh, session.current()); assertNull(old.check.value); assertFalse(old.chequeAlDia.value)
        } finally { pending.complete(Result.failure(IOException("cleanup"))); old.viewModelScope.cancel() }
    }

    @Test fun `merge desde piso invalida origen estacionado y saldo del destino sin borrar otra cuenta`() = runTest {
        val a = vm(provisional = true); val f = floor()
        try {
            a.addCustomAmount("Ronda A", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            f.startOrdering(table("target", "t2")) {}
            val target = session.current()!!.copy(saldoSinRedConocido = true, valorRondasSinRedCents = 7000)
            session.start(target, ownedVenue); assertTrue(a.exitToFloor())
            f.startOrdering(table("other", "t3")) {}; val other = session.current()
            coEvery { repository.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            var finished = false
            every { repository.tables } returns MutableStateFlow(listOf(table(), table("target", "t2"))) // r7: siguen en su mesa
            f.bulkUnir(table("target", "t2"), listOf(table())) { ok, fail, _ -> assertEquals(1, ok); assertEquals(0, fail); finished = true }
            advanceUntilIdle(); assertTrue(finished); assertEquals(other, session.current())
            assertTrue(a.exitToFloor()); f.startOrdering(table()) {}; assertFalse(session.current()!!.saldoSinRedConocido)
            assertTrue(a.exitToFloor()); f.startOrdering(table("target", "t2")) {}; assertFalse(session.current()!!.saldoSinRedConocido)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `move desde piso invalida contador de la mesa anterior y exige reconciliacion`() = runTest {
        val a = vm(provisional = true); val f = floor()
        try {
            a.addCustomAmount("Ronda A", 11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            coEvery { repository.moveOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            every { repository.tables } returns MutableStateFlow(listOf(table())) // H74: la cuenta sigue en su mesa
            var finished = false; f.bulkMover(table(), "t2") { ok, _ -> assertTrue(ok); finished = true }
            advanceUntilIdle(); assertTrue(finished); assertNull(session.current())
            f.startOrdering(table()) {}; assertFalse(session.current()!!.saldoSinRedConocido)
            assertFalse(a.preparePagar())
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `Cobrar directo desde piso no salta GET despues de ACK estacionado`() = runTest {
        val a=vm(provisional=true); val f=floor()
        try {
            a.addCustomAmount("Ronda",11000); a.sendRound(); advanceUntilIdle(); assertTrue(a.exitToFloor())
            coordinator("OPEN_TABLE").handle(SyncAck("open","ACKED",result=buildJsonObject { put("localOrderId","o1"); put("orderId","real"); put("version",2) }))
            val summary=table("real",provisional=false)
            every { repository.tables } returns MutableStateFlow(listOf(summary))
            var ready=false; f.startCobrar(summary) { ready=true }; advanceUntilIdle()
            assertFalse(ready); assertNull(session.current())
            assertEquals("Abre esta cuenta para revisar el saldo antes de cobrar.",(f.actionState.value as TableActionState.Error).message)
        } finally { a.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `Pagar con Room suspendido no cruza logout aunque Active nueva sea identica`() = runTest {
        val old=vm(provisional=true); val query=CompletableDeferred<TrabajoSinResolver>()
        val original=session.current()!!
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(),any()) } coAnswers { query.await() }
        try {
            val payment=async { old.preparePagar() }; runCurrent()
            session.clear(); session.start(original,ownedVenue); query.complete(empty)
            assertFalse(payment.await()); assertEquals(original,session.current())
        } finally { query.complete(empty); old.viewModelScope.cancel() }
    }

    @Test fun `Cobrar de piso con Room suspendido no cruza logout cuando ambas Active son nil`() = runTest {
        val old=vm(); val f=floor(); val query=CompletableDeferred<TrabajoSinResolver>()
        val summary=table(provisional=false)
        every { repository.tables } returns MutableStateFlow(listOf(summary)); session.clear()
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(),any()) } coAnswers { query.await() }
        try {
            var ready=false; f.startCobrar(summary) { ready=true }; runCurrent()
            session.clear(); query.complete(empty); advanceUntilIdle()
            assertFalse(ready); assertNull(session.current())
        } finally { query.complete(empty); old.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `Pre cuenta de piso con GET suspendido no cruza logout de misma sucursal`() = runTest {
        val old=vm(); val f=floor(); val get=CompletableDeferred<Result<OrderDetail>>()
        val summary=table(provisional=false)
        every { repository.tables } returns MutableStateFlow(listOf(summary))
        coEvery { repository.getOrderDetail(any(),any()) } coAnswers { get.await() }
        try {
            val print=async { f.prepararPreCuenta(summary) }; runCurrent()
            session.clear(); get.complete(Result.success(detail())); assertNull(print.await())
        } finally { get.complete(Result.failure(IOException("cleanup"))); old.viewModelScope.cancel(); f.viewModelScope.cancel() }
    }

    @Test fun `ACK retenido de antes del logout no invalida VM nueva de la misma orden`() = runTest {
        session.sincronizarContexto("same-user", ownedVenue)
        val oldEpoch = session.contextoActual()
        val previous = vm()
        session.clear(); session.sincronizarContexto("same-user", ownedVenue)
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            val fresh = session.current()
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
            acks.emit(SyncAck("old-round", "ACKED", result = buildJsonObject { put("orderId", "o1"); put("version", 9) }, contextoDeSesion = oldEpoch))
            advanceUntilIdle()
            assertTrue(subject.chequeAlDia.value); assertFalse(subject.vioCambios)
            assertEquals(fresh, session.current())
            coVerify(exactly = 1) { repository.getOrderDetail(any(), any()) }
        } finally { previous.viewModelScope.cancel(); subject.viewModelScope.cancel() }
    }

    @Test fun `VM anterior al logout no promueve nueva Active al recibir ACK de sesion vigente`() = runTest {
        session.sincronizarContexto("same-user", ownedVenue)
        val old = vm(provisional = true)
        runCurrent() // The real collector is subscribed before this session is replaced.
        session.clear(); session.sincronizarContexto("same-user", ownedVenue)
        val fresh = TableSession.Active("t1", "5", null, "o1", "NEW", 77, 7000, TableSession.Mode.ORDERING,
            isProvisional = true, localOrderId = "o1", valorRondasSinRedCents = 7000)
        session.start(fresh, ownedVenue)
        try {
            acks.emit(SyncAck("new-open", "ACKED", result = buildJsonObject {
                put("localOrderId", "o1"); put("orderId", "real-order"); put("version", 9)
            }, contextoDeSesion = session.contextoActual()))
            advanceUntilIdle()
            assertEquals(fresh, session.current()); assertFalse(old.vioCambios)
        } finally { old.viewModelScope.cancel() }
    }





    @Test fun `T4 Pagar lleva cargo del cheque garantizado sin abonos y conserva total exacto`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(115.0).copy(serviceChargeAmount = 15.0))
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertEquals(11500, session.current()!!.totalCents)
            assertEquals(1500, session.current()!!.serviceChargeCents)
            assertEquals(TableSession.Mode.PAYING, session.current()!!.mode)
        } finally { subject.viewModelScope.cancel() }
    }

    /** D4 (mesas40): quién ESCRIBE el «Atendió» del ticket — «Pagar» lo copia del cheque que acaba de leer, también tras un abono. */
    @Test fun `D4 Pagar lleva el mesero del cheque leido, tambien tras un abono`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(115.0).copy(
            waiter = TableWaiter("w-ana", "Ana"), payments = listOf(OrderDetailPayment("p1", 50.0, 0.0, "COMPLETED")),
        ))
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertEquals("Ana", session.current()!!.meseroNombre)
        } finally { subject.viewModelScope.cancel() }
    }

    /** D4, ronda 2 de Codex (P2): cambiar a otra cuenta no hereda el mesero de la anterior (el ticket diría «Atendió: Ana»). */
    @Test fun `D4 cambiar de la cuenta de Ana a una sin mesero - ni el cambio ni Pagar llevan a Ana`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(meseroNombre = "Ana"))
        coEvery { repository.getOrderDetail(any(), "b") } returns Result.success(detail(75.0, "b"))
        try {
            val next = subject.switchToCheck(OpenCheckSummary(id = "b", orderNumber = "B", total = 75.0, version = 4))!!
            assertNull("la cuenta B no tiene mesero", next.meseroNombre)
            advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertNull("«Atendió» cae a quien cobra, no a Ana", session.current()!!.meseroNombre)
        } finally { subject.viewModelScope.cancel() }
    }

    /** D4, ronda 2: si el detalle de ESTA cuenta dice que ya no tiene mesero (se quitó la asignación), manda el detalle. */
    @Test fun `D4 asignacion quitada - Pagar respeta el detalle sin mesero y no el nombre guardado`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(meseroNombre = "Ana"))
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(115.0))
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertNull(session.current()!!.meseroNombre)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `T4 Pagar saldo tras abono no vuelve a separar cargo de la cuenta original`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(115.0).copy(
            serviceChargeAmount = 15.0, payments = listOf(OrderDetailPayment("p1", 50.0, 0.0, "COMPLETED")),
        ))
        try {
            subject.loadCheck(); advanceUntilIdle(); assertTrue(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertEquals(6500, session.current()!!.totalCents)
            assertEquals(0, session.current()!!.serviceChargeCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `T4 el fallback del plano sin cheque no acredita un cargo viejo`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(totalCents = 11500, serviceChargeCents = 1500))
        try {
            assertNull(subject.check.value); assertFalse(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertEquals(11500, session.current()!!.totalCents)
            assertEquals(0, session.current()!!.serviceChargeCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `T4 la cuenta provisional conserva saldo sin inventar cargo de un cheque inexistente`() = runTest {
        val subject = vm(provisional = true, drafts = disco)
        // D5 · B2a: el saldo de la provisional sale de disco (una ronda real), no de un número puesto en memoria.
        subject.addCustomAmount("Ronda", 11500); subject.sendRound(); advanceUntilIdle()
        session.start(session.current()!!.copy(serviceChargeCents = 1500))
        try {
            assertNull(subject.check.value); assertFalse(subject.chequeAlDia.value)
            assertTrue(subject.preparePagar())
            assertTrue(session.current()!!.isProvisional)
            assertEquals(11500, session.current()!!.totalCents)
            assertEquals(0, session.current()!!.serviceChargeCents)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `T4 el GET retenido descarta cargo anterior antes de leer y el error no lo resucita`() = runTest {
        val subject = vm()
        val response = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers { response.await() }
        session.start(session.current()!!.copy(serviceChargeCents = 1500))
        try {
            subject.loadCheck(); runCurrent()
            assertFalse(subject.chequeAlDia.value)
            assertEquals("El nuevo GET aún no acredita dinero", 0, session.current()!!.serviceChargeCents)
            response.complete(Result.failure(IOException("sin red"))); advanceUntilIdle()
            assertEquals(0, session.current()!!.serviceChargeCents)
            assertEquals(10000, session.current()!!.totalCents)
        } finally { response.complete(Result.failure(IOException("cleanup"))); subject.viewModelScope.cancel() }
    }

    @Test fun `T4 un cargo no representable no se transforma en centavos al habilitar pago`() = runTest {
        val subject = vm()
        try {
            for (cargo in listOf(Double.NaN, Double.POSITIVE_INFINITY, -15.0, 200.0)) {
                session.start(session.current()!!.copy(mode = TableSession.Mode.ORDERING))
                coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(115.0).copy(serviceChargeAmount = cargo))
                subject.loadCheck(); advanceUntilIdle()
                assertTrue(subject.preparePagar()); assertEquals(11500, session.current()!!.totalCents)
                assertEquals(0, session.current()!!.serviceChargeCents)
            }
        } finally { subject.viewModelScope.cancel() }
    }

    // D3 (11-nov, ensayo 27): sin internet, la caja abrió una mesa que tomó otro aparato. Sin poder leer su cuenta decía
    // «no tiene cargos. Agrega productos…»; la cajera recapturó y al volver la red el SERVIDOR sumó las dos rondas ($90 por $45).
    private val sinLeer = "La cuenta todavía no se puede leer del servidor, así que este aparato no ve lo que ya tiene. " +
        "No vuelvas a capturar lo que ya se pidió: cóbrala cuando vuelva la conexión."
    private val sinCargos = "Esta cuenta todavía no tiene cargos. Agrega productos y envíalos antes de cobrar."

    @Test fun `P1 sin leer la cuenta del servidor no dice que no tiene cargos ni invita a recapturar`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(totalCents = 0))
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertFalse(subject.cuentaCompletaAqui)
            assertFalse(subject.preparePagar())
            assertEquals(sinLeer, subject.blockedNotice.value)
            assertEquals("Mismo texto en el botón Pagar de la pantalla", sinLeer, motivoSinArticulos(subject.cuentaCompletaAqui, cargando = false))
            // Codex r2 #3: vuelve la red y se lee la cuenta (el toque bloqueado la vuelve a pedir): el aviso deja de ser cierto.
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(25.0))
            subject.loadCheck(); advanceUntilIdle()
            assertTrue(subject.cuentaCompletaAqui)
            assertNull(subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `cuenta vacia leida al dia o abierta sin red aqui sigue diciendo que no tiene cargos`() = runTest {
        val subject = vm()
        session.start(session.current()!!.copy(totalCents = 0))
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail(0.0))
        try {
            subject.loadCheck(); advanceUntilIdle()
            assertTrue(subject.cuentaCompletaAqui)
            assertFalse(subject.preparePagar())
            assertEquals(sinCargos, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
        val provisional = vm(provisional = true)
        try { assertTrue("La mesa abierta sin red en este aparato es toda local", provisional.cuentaCompletaAqui) }
        finally { provisional.viewModelScope.cancel() }
        assertEquals(sinCargos, motivoSinArticulos(cuentaCompletaAqui = true, cargando = true))
        assertEquals("La cuenta se está actualizando. Intenta en un momento.", motivoSinArticulos(cuentaCompletaAqui = false, cargando = true))
    }

    // 27c (11-nov): ya sincronizado todo, la caja seguía mostrando «cambios sin sincronizar: cóbrala cuando se sincronicen»
    // junto a «Pagar $90.00». El acuse de ESTA cuenta cambia ese estado; el siguiente toque vuelve a decidir.
    @Test fun `acuse de la ronda de esta cuenta quita el aviso viejo de cambios sin sincronizar`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf("ADD_ITEMS"), 0)
            assertFalse(subject.preparePagar())
            val aviso = "Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen."
            assertEquals(aviso, subject.blockedNotice.value)
            acks.emit(SyncAck("ajena", "ACKED", result = buildJsonObject { put("orderId", "otra") })); advanceUntilIdle()
            acks.emit(SyncAck("rechazada", "REJECTED", result = buildJsonObject { put("orderId", "o1") })); advanceUntilIdle()
            assertEquals("Un acuse ajeno o un rechazo no lo quitan", aviso, subject.blockedNotice.value)
            acks.emit(SyncAck("primera", "ACKED", result = buildJsonObject { put("orderId", "o1") })); advanceUntilIdle()
            assertEquals("Codex r1: con otra ronda todavía en la cola, el aviso sigue siendo cierto", aviso, subject.blockedNotice.value)
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns empty
            acks.emit(SyncAck("ronda", "ACKED", result = buildJsonObject { put("orderId", "o1") })); advanceUntilIdle()
            assertNull(subject.blockedNotice.value)
            assertTrue(subject.preparePagar())
            subject.showBlockedReason("No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.")
            acks.emit(SyncAck("otra-ronda", "ACKED", result = buildJsonObject { put("orderId", "o1") })); advanceUntilIdle()
            assertEquals("Codex r2: el acuse sólo quita su propio aviso",
                "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón.", subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // hz:d8f737a3:D1 (Codex r1 #1): el SERVIDOR rechaza el cambio con el aviso «cuando se sincronicen» todavía en pantalla.
    @Test fun `el rechazo cambia el aviso de espera que ya estaba en pantalla`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf("APPLY_DISCOUNT"), 0)
            assertFalse(subject.preparePagar())
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 1, setOf("APPLY_DISCOUNT"), 0)
            acks.emit(SyncAck("descuento", "REJECTED")); advanceUntilIdle() // un rechazo puede llegar sin resultado
            assertEquals(MESA_CAMBIO_RECHAZADO, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r2 #2: el rechazo llegó entre que «Pagar» leyó la cola y escribió el aviso.
    @Test fun `un aviso escrito con una lectura vieja se corrige solo`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 1, setOf("APPLY_DISCOUNT"), 0)
            subject.showBlockedReason(CAMBIOS_SIN_SINCRONIZAR); advanceUntilIdle()
            assertEquals(MESA_CAMBIO_RECHAZADO, subject.blockedNotice.value)
            // Codex r2 #1: el botón gris de «Imprimir cuenta» sin red tampoco manda a esperar la conexión.
            subject.showBlockedReason(PRE_CUENTA_SIN_CONEXION); advanceUntilIdle()
            assertEquals(PRE_CUENTA_CON_RECHAZO, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r4 #1: la lectura lenta de antes de «Marcar resuelta» no revive el rechazo.
    @Test fun `una lectura vieja no revive un rechazo ya resuelto`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers {
                kotlinx.coroutines.delay(100); TrabajoSinResolver(1, 1, setOf("APPLY_DISCOUNT"), 0)
            }
            subject.showBlockedReason(CAMBIOS_SIN_SINCRONIZAR); testScheduler.runCurrent()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            subject.ponerAlDiaElAvisoDeLaCola(); advanceUntilIdle()
            assertEquals(CAMBIOS_SIN_SINCRONIZAR, subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

    // Codex r2 #3: «Marcar resuelta» no manda acuse.
    @Test fun `resuelto el rechazo el aviso pasa a lo que sigue o se quita`() = runTest {
        val subject = vm()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detail())
        try {
            subject.loadCheck(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(2, 1, setOf("APPLY_DISCOUNT"), 0)
            subject.showBlockedReason(CAMBIOS_SIN_SINCRONIZAR); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf("APPLY_DISCOUNT"), 0)
            subject.ponerAlDiaElAvisoDeLaCola(); advanceUntilIdle()
            assertEquals(CAMBIOS_SIN_SINCRONIZAR, subject.blockedNotice.value)
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 1, setOf("APPLY_DISCOUNT"), 0)
            subject.ponerAlDiaElAvisoDeLaCola(); advanceUntilIdle()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            subject.ponerAlDiaElAvisoDeLaCola(); advanceUntilIdle()
            assertNull(subject.blockedNotice.value)
        } finally { subject.viewModelScope.cancel() }
    }

}
