package com.avoqado.pos.sync

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.sync.presentation.salesNoticeChange
import com.avoqado.pos.sync.presentation.salesNoticeStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 DINERO — redondeo de efectivo (Task 10): el SERVIDOR corrigió el precio (3999 → 4001, billete de $50, «hacia abajo») y el cambio
 * correcto es $9.99, no los $10.50 que se enseñaron. Si la app se cerró antes de decirlo, el aviso sale en «Avisos de ventas» de Inicio
 * desde la fila (cambio definitivo) y la captura (el enseñado), aunque el pago ya se haya registrado, y se va con «Entendido».
 */
class SalesNoticeCambioCorregidoTest {

    private fun captura(id: String, cambioEnsenado: Int) = ConciliacionDelCobro.guardarCaptura(
        CapturaDelCobro("venue-A", id, amountCents = 3_999, tipCents = 0, method = "CASH", cashTenderedCents = 5_000,
            changeCents = cambioEnsenado, daPorCobradaAlAbandonar = true),
    )

    private val registrado = """{"paymentId":"pago-1","orderId":"order-1","amountCents":4001,"tipCents":0,"method":"CASH","camposDiferentes":[],"camposNoComprobados":[]}"""

    private fun SalesNoticeSqlTest.Fixture.cobro(id: String, cambioEnsenado: Int, cambioDefinitivo: Int, estado: String, resultado: String? = registrado) =
        payment(id, changes = mapOf("q15CaptureJson" to captura(id, cambioEnsenado), "amountCents" to 4_001, "orderId" to "order-1",
            "paymentType" to "ORDER", "cashTenderedCents" to 5_000, "changeCents" to cambioDefinitivo, "syncStatus" to estado,
            "q15ResultJson" to resultado))

    @Test
    fun `el cambio corregido de un pago ya registrado sale en Inicio con el folio y se va con Entendido`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.cobro("K1", cambioEnsenado = 1_050, cambioDefinitivo = 999, estado = "SYNCED")
            f.cobro("igual", cambioEnsenado = 1_050, cambioDefinitivo = 1_050, estado = "SYNCED")

            val fila = f.dao.page("venue-A", "", null, emptySet()).rows.single()
            assertEquals("el cobro con el mismo cambio no avisa", "K1", fila.id)
            assertEquals("El cambio correcto es \$9.99: diste \$0.51 de más · folio K1", salesNoticeChange(fila))
            assertEquals("Pago registrado", salesNoticeStatus(fila))
            val resumen = f.dao.summary("venue-A", emptySet())
            assertEquals(1, resumen.unseenCount)
            assertEquals(1, resumen.alertContributions["CAMBIO"])
            assertEquals("pago ya registrado: no frena cerrar sesión", 1, resumen.appliedUnacknowledged)

            val antes = f.economic()
            assertTrue(f.write { f.dao.acknowledge(fila, "manager-A", 10, emptySet()) })
            assertEquals("Entendido no toca el dinero", antes, f.economic())
            assertTrue(f.dao.page("venue-A", "", null, emptySet()).rows.isEmpty())
            assertEquals(0, f.dao.summary("venue-A", emptySet()).unseenCount)
        }
    }

    @Test
    fun `si devuelve mas el aviso lo dice y sin red espera por sincronizar`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.cobro("K2", cambioEnsenado = 1_000, cambioDefinitivo = 1_001, estado = "PENDING", resultado = null)
            val fila = f.dao.page("venue-A", "", null, emptySet()).rows.single()
            assertEquals("Devuelve \$0.01 más de cambio · folio K2", salesNoticeChange(fila))
            assertEquals(1, f.dao.summary("venue-A", emptySet()).unseenCount)
        }
    }

    @Test
    fun `mientras el flujo que cobra sigue vivo no se repite en Inicio`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.cobro("K3", cambioEnsenado = 1_050, cambioDefinitivo = 999, estado = "EN_VUELO", resultado = null)
            assertTrue("el flujo lo enseña en pantalla", f.dao.page("venue-A", "", null, setOf("K3")).rows.isEmpty())
            // La app murió antes de enseñarlo: al reabrir, el cobro interrumpido trae el cambio correcto.
            val tras = f.dao.page("venue-A", "", null, emptySet()).rows.single()
            assertEquals("El cambio correcto es \$9.99: diste \$0.51 de más · folio K3", salesNoticeChange(tras))
        }
    }

    @Test
    fun `la orden nueva con cupon guarda el cambio ensenado en la captura y al reabrir el aviso sale en Inicio`() = runBlocking {
        // Codex POS r1 #3: la app murió tras guardar el cobro (fila con el cambio definitivo) y antes de enseñar el aviso.
        val dao = mockk<PendingPaymentDao>(relaxed = true)
        val guardada = slot<PendingPaymentEntity>()
        coEvery { dao.insert(capture(guardada), any()) } returns Unit
        val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "venue-A" }
        CashPaymentRepository(storage, dao).reservarCobro(
            CreateOrderRequest(items = emptyList(), subtotal = 4_001, tip = 0, total = 4_001, paymentMethod = "CASH"), "staff-1",
            cashTenderedCents = 5_000, changeCents = 999, rating = null, orderId = "order-1", orderExternalId = null, customerId = null,
            idempotencyKey = "K4", manualMethod = null, tenderType = null, amountCents = 4_001, tipCents = 0, venueId = "venue-A",
            cambioEnsenadoCents = 1_050,
        )
        assertEquals(999, guardada.captured.changeCents)
        SalesNoticeSqlTest.Fixture().use { f ->
            f.payment("K4", changes = mapOf("q15CaptureJson" to guardada.captured.q15CaptureJson, "amountCents" to 4_001, "orderId" to "order-1",
                "paymentType" to "ORDER", "cashTenderedCents" to 5_000, "changeCents" to 999, "syncStatus" to "PENDING"))
            val fila = f.dao.page("venue-A", "", null, emptySet()).rows.single()
            assertEquals("El cambio correcto es \$9.99: diste \$0.51 de más · folio K4", salesNoticeChange(fila))
        }
    }

    @Test
    fun `una fila sin captura de cambio no avisa`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            f.payment("viejo", changes = mapOf("changeCents" to 999, "syncStatus" to "SYNCED"))
            assertTrue(f.dao.page("venue-A", "", null, emptySet()).rows.isEmpty())
            f.payment("pendiente", changes = mapOf("changeCents" to 999, "syncStatus" to "PENDING"))
            assertNull(salesNoticeChange(f.dao.page("venue-A", "", null, emptySet()).rows.single()))
        }
    }
}
