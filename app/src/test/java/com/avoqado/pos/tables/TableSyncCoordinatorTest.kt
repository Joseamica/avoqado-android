package com.avoqado.pos.tables

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

class TableSyncCoordinatorTest {
    @Test fun `kitchen acknowledgements never read tables or reset active order version`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val session = TableSession().also { it.start(TableSession.Active("t", "8", null, "order", "24", 7, 8000, TableSession.Mode.ORDERING)) }
        val intents = mockk<SyncIntentDao>()
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), session, repository, storage, intents)
        for (type in listOf("KDS_ITEM_PROGRESS", "KDS_TICKET_MARK")) {
            coEvery { intents.preparationStatuses("v", listOf("a")) } returns listOf(SyncIntentEntity("a", "v", seq = 1, type = type, payloadJson = "{}"))
            coordinator.handle(SyncAck("a", "ACKED", result = buildJsonObject { put("orderId", "order"); put("items", JsonArray(emptyList())) }))
            assertEquals(7, session.current()!!.version)
        }
        coVerify(exactly = 0) { repository.refresh(any()) }
    }

    @Test fun `table acknowledgements reconcile the floor and advance only a supplied version`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val session = TableSession().also { it.start(TableSession.Active("t", "8", null, "order", "24", 7, 8000, TableSession.Mode.ORDERING)) }
        val intents = mockk<SyncIntentDao>(relaxed = true)
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), session, repository, storage, intents)
        coordinator.handle(SyncAck("a", "ACKED", result = buildJsonObject { put("orderId", "order"); put("version", 8) }))
        assertEquals(8, session.current()!!.version)
        coordinator.handle(SyncAck("b", "ACKED", result = buildJsonObject { put("orderId", "order") }))
        assertEquals(8, session.current()!!.version)
        coVerify(exactly = 2) { repository.refresh("v") }
    }

    /** hz:0555ee15:D28: «Cancelar cuenta» que subió por la cola también le avisa a la cocina, aunque ya haya entrado otra persona; rechazada, no. */
    @Test fun `a cancelled order that went through the queue tells the kitchen`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), TableSession(), repository, storage, mockk<SyncIntentDao>(relaxed = true))
        val hecha = SyncAck("a", "ACKED", result = buildJsonObject { put("orderId", "o") }, contextoDeSesion = 99, tipo = "CANCEL_ORDER")
        coordinator.handle(hecha)
        coordinator.handle(hecha.copy(status = "REJECTED", errorCode = "ORDER_MOVED"))
        coordinator.handle(hecha.copy(tipo = "MOVE_ORDER"))
        coVerify(exactly = 1) { repository.cuentaCanceladaPorLaCola(any(), any()) }
        coVerify { repository.cuentaCanceladaPorLaCola("v", "o") }
    }

    /** D20 (hz:0c7658c1:D20): un rechazo rebasea el plano al SERVIDOR (la mesa cuya apertura se rechazó deja de verse «Por sincronizar»). */
    @Test fun `a rejection reconciles the offline marks and re-reads the floor`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), TableSession(), repository, storage, mockk<SyncIntentDao>(relaxed = true))
        coordinator.handle(SyncAck("a", "REJECTED", errorCode = "INVALID_PAYLOAD"))
        coVerify { repository.reconciliarMarcasSinRed("v") }
        coVerify(timeout = 5_000, exactly = 1) { repository.refresh("v") } // aparte: no frena la entrega de acuses
        coordinator.handle(SyncAck("b", "RETRY", errorCode = "BUSY")) // un reintento no es rechazo: no relee el plano
        Thread.sleep(200)
        coVerify(exactly = 1) { repository.refresh("v") }
    }

    /**
     * hz:7f6c365e:D3: el mesero abre una mesa sin red, entra la de cocina y vuelve la red. La cola sube la mesa y la caja relee el plano sola:
     * va en fondo, o a la de cocina le sale «Se necesita autorización · Para ver las mesas».
     */
    @Test fun `P2 el plano que se relee solo al subir la cola va en fondo`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val enFondo = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val repository = mockk<TableServiceRepository>(relaxed = true)
        coEvery { repository.refresh("v") } coAnswers { enFondo += com.avoqado.pos.core.data.network.CargaDeFondo.activa(); Result.success(emptyList()) }
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), TableSession(), repository, storage, mockk<SyncIntentDao>(relaxed = true))
        coordinator.handle(SyncAck("a", "ACKED", result = buildJsonObject { put("orderId", "order") }))
        coordinator.handle(SyncAck("b", "REJECTED", errorCode = "INVALID_PAYLOAD"))
        coVerify(timeout = 5_000, exactly = 2) { repository.refresh("v") }
        assertEquals(listOf(true, true), enFondo.toList())
    }

    /** D20 · Codex r2 #1: una relectura que quedó en espera no carga la sucursal anterior si ya se cambió de sucursal. */
    @Test fun `a queued re-read of another venue is skipped`() = runTest {
        val storage = mockk<SecureStorage>(); var actual = "a"; every { storage.venueId } answers { actual }
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val listo = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { repository.reconciliarMarcasSinRed("a") } coAnswers { actual = "b"; listo.complete(Unit) }
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), TableSession(), repository, storage, mockk<SyncIntentDao>(relaxed = true))
        coordinator.handle(SyncAck("a", "REJECTED", errorCode = "INVALID_PAYLOAD"))
        listo.await(); Thread.sleep(300)
        coVerify(exactly = 0) { repository.refresh(any()) }
    }

    /** hz:14c40593:D4 (A10): el saldo del acuse es el de la cuenta donde entró el dinero, no el de la que se pidió. */
    @Test fun `a cash payment that landed in another account says where and never touches the requested balance`() = runTest {
        val storage = mockk<SecureStorage>(); every { storage.venueId } returns "v"
        val repository = mockk<TableServiceRepository>(relaxed = true)
        val session = TableSession().also { it.start(TableSession.Active("t", "4", null, "order", "1002", 7, 12870, TableSession.Mode.ORDERING)) }
        val intents = mockk<SyncIntentDao>()
        coEvery { intents.preparationStatuses("v", any()) } returns listOf(SyncIntentEntity("a", "v", seq = 1, type = "PAY_CASH", payloadJson = "{}"))
        val coordinator = TableSyncCoordinator(mockk<SyncOutbox>(), session, repository, storage, intents)
        fun cobro(aparte: JsonObject?) = SyncAck("a", "ACKED", result = buildJsonObject {
            put("orderId", "order"); put("remainingBalanceCents", 11880); aparte?.let { put("cuentaAparte", it) }
        })
        coordinator.handle(cobro(buildJsonObject { put("orderId", "o1"); put("orderNumber", "1001") }))
        assertEquals(12870, session.current()!!.totalCents)
        verify(exactly = 1) { repository.avisarAlPlano("El cobro quedó en la cuenta #1001. Ábrela desde el plano.") }
        coordinator.handle(cobro(buildJsonObject { put("orderId", "o1") }))
        verify(exactly = 1) { repository.avisarAlPlano("El cobro quedó en otra cuenta. Ábrela desde el plano.") }

        coordinator.handle(cobro(null)) // el de siempre
        assertEquals(11880, session.current()!!.totalCents)
        verify(exactly = 2) { repository.avisarAlPlano(any()) }
    }
}
