package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.RevisionCanceladoCero
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real outbox/SQLite paths. */
@OptIn(ExperimentalCoroutinesApi::class)
class CanceladoCeroQ16OutboxTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private fun Q16OutboxPrecioTest.Fixture.seedReviewed(orderId: String = "L", proofOverride: String? = null, key: String = "folio-cancelado", originalOrderId: String? = orderId) {
        val body = """{"externalId":"venta-cancelada","items":[{"productId":"bebida-A","quantity":2}],"total":0,"tip":0}"""
        disk.insertCaptured(PendingPaymentEntity(
            key, Q16PrecioCapturadoTest.VENUE, "staff-A", 0, 0, "CASH", "ORDER",
            orderId = originalOrderId, orderRequestJson = body, syncStatus = "FAILED", capturedOrderRef = originalOrderId ?: "venta-cancelada",
        ))
        val evidence = """{"cancelledPaymentEvidence":{"version":1,"venueId":"${Q16PrecioCapturadoTest.VENUE}","orderId":"$orderId","externalId":"venta-cancelada","orderStatus":"CANCELLED","hasPayments":false,"hasTerminalRequests":false,"verifiedAt":"2026-10-23T20:00:00.000Z"}}"""
        disk.sql("""UPDATE pending_payments SET q15Reason='CANCELLED_ZERO_PAYMENT',q15ResultJson=:proof,
            q15ReviewedAt=10,q15ReviewedBy='gerente-actual',q15ReviewRole='MANAGER' WHERE id=:key""",
            mapOf("key" to key,"proof" to (proofOverride ?: evidence)))
    }

    @Test fun `cancelado cero con prueba y gerente no retiene OPEN cuando falta historial de mesa`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.seedReviewed(); f.add("apertura-nueva", 1, type = SyncIntentTypes.OPEN_TABLE)
            f.drain()
            assertTrue("La revisión acreditada debe liberar la consulta global Q16", f.disk.server.requestCount > 0)
            assertNull(f.row("apertura-nueva")["q15Reason"])
            assertEquals("FAILED", f.disk.row("folio-cancelado")["syncStatus"])
            assertNotNull(f.disk.row("folio-cancelado")["q15ResultJson"])
        }
    }

    @Test fun `revision acreditada libera sus alias pero otro FAILED conserva su propia retencion`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.seedReviewed(orderId = "R")
            f.drafts.promote(Q16PrecioCapturadoTest.VENUE, "L", "R")
            f.disk.seed("otro-fallido", order = "S")
            f.disk.sql("UPDATE pending_payments SET syncStatus='FAILED' WHERE id='otro-fallido'")
            f.add("ronda-libre", 1, ref = "L")
            f.drain()
            assertTrue("La consulta por referencias debe excluir sólo el revisado de R", f.disk.server.requestCount > 0)
            assertNull(f.row("ronda-libre")["q15Reason"])
            assertEquals("FAILED", f.disk.row("otro-fallido")["syncStatus"])
        }
    }

    @Test fun `F3 revisado NULL libera Q16 global referencias y OPEN conservando FAILED y NULL`() = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            f.seedReviewed(originalOrderId=null)
            f.add("apertura-nueva",1,type=SyncIntentTypes.OPEN_TABLE);f.drain()
            assertTrue(f.disk.server.requestCount>0)
            assertEquals("FAILED",f.disk.row("folio-cancelado")["syncStatus"]);assertNull(f.disk.row("folio-cancelado")["orderId"])
        }
    }

    /** hz:d4a69b04:D1: sin prueba válida sigue por revisar, pero lo resuelve una persona: no detiene las rondas de las demás mesas. */
    @Test fun `marca de revision sin prueba valida sigue por revisar y no detiene OPEN ni ADD`() = runTest {
        for (bad in listOf("malformed", "{}", """{"cancelledPaymentEvidence":{"version":1}}""")) {
            Q16OutboxPrecioTest.Fixture().use { f ->
                f.seedReviewed(proofOverride = bad)
                f.add("apertura", 1, type = SyncIntentTypes.OPEN_TABLE)
                f.add("ronda", 2)
                f.drain()
                assertTrue(bad, f.disk.server.requestCount > 0)
                assertNull(f.row("apertura")["q15Reason"])
                assertNull(f.row("ronda")["q15Reason"])
                assertEquals("FAILED", f.disk.row("folio-cancelado")["syncStatus"])
                assertFalse(RevisionCanceladoCero.revisado(requireNotNull(f.disk.dao.findForVenue(Q16PrecioCapturadoTest.VENUE, "folio-cancelado"))))
            }
        }
    }
}
