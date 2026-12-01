package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.database.DESCARTAR_RESERVA_RECHAZADA_SQL
import com.avoqado.pos.core.data.local.database.EN_VUELO_A_PENDIENTE_SQL
import com.avoqado.pos.core.data.local.database.RETENER_OTRA_FORMA_POR_CUENTA_PAGADA_SQL
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import org.junit.After
import org.junit.Assert.assertEquals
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
                "q15ReviewedAt INTEGER, q15ReviewedBy TEXT, q15ReviewRole TEXT, lastError TEXT)")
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

    @Test fun `no toca lo que ya salio de vuelo ni pisa otro motivo`() {
        fila("k-cola", "CASH", "vale", estado = "PENDING")
        fila("k-dudosa", "CASH", "vale", motivo = ConciliacionDelCobro.RESULTADO_NO_COMPROBADO)
        descartarPorCuentaYaPagada("k-cola")
        descartarPorCuentaYaPagada("k-dudosa")

        assertEquals("", motivo("k-cola"))
        assertEquals("PENDING", estado("k-cola"))
        assertEquals(ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, motivo("k-dudosa"))
    }

    // hz:52819893:D9: la cola recibió del SERVIDOR el rechazo que recuerda por llave. La fila queda FAILED y retenida con su motivo, y lo
    // que ya no está en la cola (sincronizada, en vuelo) no se toca.
    @Test fun `D9 el rechazo recordado deja la fila de la cola fallida y retenida`() {
        fila("k-cola", "CASH", null, estado = "SYNCING")
        fila("k-espera", "CASH", null, estado = "PENDING", motivo = ConciliacionDelCobro.PRICE_PROOF_PENDING)
        fila("k-subida", "CASH", null, estado = "SYNCED")
        fila("k-vuelo", "CASH", null, estado = "EN_VUELO")
        fun retener(id: String) = ejecutar(com.avoqado.pos.core.data.local.database.RETENER_RECHAZO_DEL_SERVIDOR_SQL,
            "id" to id, "error" to "Error 409: {}", "motivo" to ConciliacionDelCobro.CUENTA_CAMBIO, "ahora" to 1_000L)

        assertEquals(1, retener("k-cola"))
        assertEquals(1, retener("k-espera"))
        assertEquals(0, retener("k-subida"))
        assertEquals(0, retener("k-vuelo"))
        assertEquals("FAILED", estado("k-cola"))
        assertEquals(ConciliacionDelCobro.CUENTA_CAMBIO, motivo("k-cola"))
        assertEquals(ConciliacionDelCobro.CUENTA_CAMBIO, motivo("k-espera"))
        assertEquals("SYNCED", estado("k-subida"))
        assertEquals("", motivo("k-vuelo"))
    }
}
