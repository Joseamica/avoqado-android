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
}
