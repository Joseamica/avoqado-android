package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.database.DESCARTAR_RESERVA_RECHAZADA_SQL
import com.avoqado.pos.core.data.local.database.EN_VUELO_A_PENDIENTE_SQL
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.Q15_PAYMENT_REVIEW_SQL
import com.avoqado.pos.core.data.local.database.RETENER_OTRA_FORMA_POR_CUENTA_PAGADA_SQL
import com.avoqado.pos.core.data.local.database.RevisionCanceladoCero
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.sql.DriverManager

/**
 * hz:52819893:D6 #3: la SQL de producción, sobre SQLite, en el orden de `PendingPaymentDao.descartarPorCuentaYaPagada` (una transacción):
 * retener lo que no es efectivo puro y luego borrar el efectivo puro. Después, «Sí se cobró» ya no mueve la fila retenida a la cola.
 */
class CuentaYaPagadaSqlTest {
    private val db = DriverManager.getConnection("jdbc:sqlite::memory:").apply {
        createStatement().use {
            it.executeUpdate("CREATE TABLE pending_payments(id TEXT PRIMARY KEY, syncStatus TEXT NOT NULL, method TEXT NOT NULL, " +
                "tenderTypeId TEXT, q15CaptureJson TEXT, q15Reason TEXT, q15DetectedAt INTEGER, venueId TEXT NOT NULL DEFAULT 'venue-1', " +
                "q15ReviewedAt INTEGER, q15ReviewedBy TEXT, q15ReviewRole TEXT)")
        }
    }

    @After fun cerrar() = db.close()

    private fun fila(id: String, method: String, tender: String?, estado: String = "EN_VUELO", motivo: String? = null) =
        db.prepareStatement("INSERT INTO pending_payments(id,syncStatus,method,tenderTypeId,q15CaptureJson,q15Reason) VALUES(?,?,?,?,'{}',?)").use { s ->
            listOf(id, estado, method, tender, motivo).forEachIndexed { i, v -> s.setObject(i + 1, v) }
            s.executeUpdate()
        }

    private fun ejecutar(sql: String, vararg args: Pair<String, Any?>): Int {
        val valores = mutableListOf<Any?>()
        val enlazada = Regex(":([a-zA-Z]+)").replace(sql) { m -> valores += args.toMap()[m.groupValues[1]]; "?" }
        return db.prepareStatement(enlazada).use { s -> valores.forEachIndexed { i, v -> s.setObject(i + 1, v) }; s.executeUpdate() }
    }

    private fun descartarPorCuentaYaPagada(id: String) {
        ejecutar(RETENER_OTRA_FORMA_POR_CUENTA_PAGADA_SQL, "id" to id, "motivo" to ConciliacionDelCobro.CUENTA_YA_PAGADA, "ahora" to 1_000L)
        ejecutar(DESCARTAR_RESERVA_RECHAZADA_SQL, "id" to id)
    }

    private fun motivo(id: String): String? =
        db.prepareStatement("SELECT q15Reason FROM pending_payments WHERE id=?").use { s ->
            s.setString(1, id); s.executeQuery().use { r -> if (r.next()) r.getString(1) ?: "" else null }
        }

    private fun estado(id: String): String? =
        db.prepareStatement("SELECT syncStatus FROM pending_payments WHERE id=?").use { s ->
            s.setString(1, id); s.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
        }

    @Test fun `el efectivo puro se borra como al cancelar`() {
        fila("k-efectivo", "CASH", null)
        descartarPorCuentaYaPagada("k-efectivo")
        assertNull(estado("k-efectivo"))
    }

    @Test fun `un metodo del negocio se retiene con su motivo y Si se cobro ya no lo manda`() {
        fila("k-vale", "CASH", "vale")
        fila("k-transferencia", "BANK_TRANSFER", null)
        descartarPorCuentaYaPagada("k-vale")
        descartarPorCuentaYaPagada("k-transferencia")

        assertEquals(ConciliacionDelCobro.CUENTA_YA_PAGADA, motivo("k-vale"))
        assertEquals(ConciliacionDelCobro.CUENTA_YA_PAGADA, motivo("k-transferencia"))
        assertEquals(0, ejecutar(EN_VUELO_A_PENDIENTE_SQL, "id" to "k-vale"))
        assertEquals(0, ejecutar(EN_VUELO_A_PENDIENTE_SQL, "id" to "k-transferencia"))
        assertEquals("EN_VUELO", estado("k-vale"))
    }

    // Codex r1 #2: el gerente cierra la revisión («Marcar revisado») sin registrar nada; lo que espera otro resultado, no.
    @Test fun `el gerente cierra lo retenido por ya esta pagada y no vuelve a Cobros interrumpidos`() {
        fila("k-vale", "CASH", "vale")
        fila("k-dudosa", "CASH", "vale", motivo = ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)
        descartarPorCuentaYaPagada("k-vale")
        fun revisar(id: String) = ejecutar(Q15_PAYMENT_REVIEW_SQL, "venueId" to "venue-1", "id" to id, "actor" to "gerente-1",
            "rol" to "MANAGER", "ahora" to 2_000L)

        assertEquals(1, revisar("k-vale"))
        assertEquals(0, revisar("k-dudosa"))
        assertEquals("EN_VUELO", estado("k-vale"))
        assertEquals(0, ejecutar(EN_VUELO_A_PENDIENTE_SQL, "id" to "k-vale"))

        val revisada = PendingPaymentEntity(id = "k-vale", venueId = "venue-1", staffId = "staff-1", amountCents = 100_000, tipCents = 0,
            method = "CASH", paymentType = "ORDER", orderId = "orden-1", syncStatus = "EN_VUELO", tenderTypeId = "vale",
            q15Reason = ConciliacionDelCobro.CUENTA_YA_PAGADA, q15ReviewedAt = 2_000L, q15ReviewedBy = "gerente-1", q15ReviewRole = "MANAGER")
        assertFalse(RevisionCanceladoCero.mostrarFallido(revisada))
        assertFalse(RevisionCanceladoCero.mostrarFallido(revisada.copy(q15ReviewedAt = null, q15ReviewedBy = null, q15ReviewRole = null)))
    }

    @Test fun `no toca lo que ya salio de vuelo ni pisa otro motivo`() {
        fila("k-cola", "CASH", "vale", estado = "PENDING")
        fila("k-dudosa", "CASH", "vale", motivo = ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)
        descartarPorCuentaYaPagada("k-cola")
        descartarPorCuentaYaPagada("k-dudosa")

        assertEquals("", motivo("k-cola"))
        assertEquals("PENDING", estado("k-cola"))
        assertEquals(ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, motivo("k-dudosa"))
    }
}
