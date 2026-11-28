package com.avoqado.pos.core.data.local.database

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * v25 — redondeo de efectivo: un pago pendiente y un movimiento del cajón guardados en v24 llegan intactos, con el ajuste en 0 y el modo
 * en NULL, y las tablas quedan como las espera Room en su esquema exportado (`app/schemas/…/25.json`). La validación con Room de verdad
 * vive en escritorio (`MigracionesDeAndroidTest`).
 */
class MigracionRedondeoDeEfectivoTest {

    private fun createSql(version: Int, tabla: String): String {
        val esquema = File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/$version.json")
        assertTrue("falta el esquema exportado por Room: ${esquema.absolutePath}", esquema.exists())
        return Json.parseToJsonElement(esquema.readText()).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == tabla }["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", tabla)
    }

    private fun Connection.correr(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun columnas(c: Connection, tabla: String): List<List<Any?>> = c.createStatement().use { st ->
        val rs = st.executeQuery("PRAGMA table_info($tabla)")
        generateSequence { if (rs.next()) listOf<Any?>(rs.getString("name"), rs.getString("type"), rs.getInt("notnull"), rs.getString("dflt_value")) else null }.toList()
    }

    @Test
    fun `la migracion 24 a 25 existe y deja las tablas como Room las espera`() {
        assertEquals(24 to 25, AvoqadoDatabaseMigrations.MIGRATION_24_25.let { it.startVersion to it.endVersion })
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v24 ->
            v24.correr(createSql(24, "pending_payments"))
            v24.correr(createSql(24, "cash_drawer_events"))
            v24.correr(
                "INSERT INTO pending_payments (id, venueId, staffId, amountCents, tipCents, method, paymentType, syncStatus, retryCount, createdAt, " +
                    "cashTenderedCents, changeCents, q15CaptureJson) VALUES ('pago-1', 'venue-1', 'staff-1', 3992, 0, 'CASH', 'ORDER', 'PENDING', 2, 1700000000000, " +
                    "5000, 1008, '{\"version\":1}')",
            )
            v24.correr(
                "INSERT INTO cash_drawer_events (id, sessionId, venueId, type, amountCents, note, staffId, staffName, orderId, createdAt) " +
                    "VALUES ('ev-1', 'caja-1', 'venue-1', 'CASH_SALE', 3992, NULL, 'staff-1', 'Ana', 'orden-1', 1700000000001)",
            )
            val sql = mutableListOf<String>()
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { sql += firstArg<String>() }
            AvoqadoDatabaseMigrations.MIGRATION_24_25.migrate(db)
            sql.forEach { v24.correr(it) }

            DriverManager.getConnection("jdbc:sqlite::memory:").use { v25 ->
                v25.correr(createSql(25, "pending_payments"))
                v25.correr(createSql(25, "cash_drawer_events"))
                for (tabla in listOf("pending_payments", "cash_drawer_events")) {
                    assertEquals("$tabla igual que la v25 de Room", columnas(v25, tabla), columnas(v24, tabla))
                }
            }
            v24.createStatement().use { st ->
                val rs = st.executeQuery("SELECT amountCents, changeCents, retryCount, q15CaptureJson, cashRoundingCents, cashRoundingMode FROM pending_payments")
                assertTrue(rs.next())
                assertEquals(listOf<Any?>(3992, 1008, 2, "{\"version\":1}", 0, null),
                    listOf(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getInt(5), rs.getString(6)))
                // Codex POS r3 #2: el movimiento de la v24 queda sin llave de cobro y «no se sabe» (se parea por importe, como antes).
                val ev = st.executeQuery("SELECT amountCents, orderId, roundingCents, paymentIdempotencyKey, paymentKeyKnown FROM cash_drawer_events")
                assertTrue(ev.next())
                assertEquals(listOf<Any?>(3992, "orden-1", 0, null, 0),
                    listOf(ev.getInt(1), ev.getString(2), ev.getInt(3), ev.getString(4), ev.getInt(5)))
            }
        }
    }
}
