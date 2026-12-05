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
 * v26 — varias cajas por sucursal (hz:de3ca3e4:D1): las sesiones del cajón guardadas en v25 llegan intactas, con `cajaId` en NULL (la
 * «Caja principal», lo único que existía), y la tabla queda como la espera Room en su esquema exportado (`app/schemas/…/26.json`).
 */
class MigracionCajaDeLaSesionTest {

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

    /** Task 15: la fila de un cobro encolado en v25 sigue en la cola, con `cajaDelCobro` en NULL (se manda sin el campo). */
    @Test
    fun `la migracion 25 a 26 agrega cajaDelCobro nula a los cobros encolados`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v25 ->
            v25.correr(createSql(25, "cash_drawer_sessions"))
            v25.correr(createSql(25, "pending_payments"))
            val obligatorias = columnas(v25, "pending_payments").filter { it[2] == 1 && it[3] == null }
            val valores = obligatorias.joinToString(", ") { if (it[1].toString().uppercase() == "TEXT") "'x'" else "1" }
            v25.correr("INSERT INTO pending_payments (${obligatorias.joinToString(", ") { it[0].toString() }}) VALUES ($valores)")
            val sql = mutableListOf<String>()
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { sql += firstArg<String>() }
            AvoqadoDatabaseMigrations.MIGRATION_25_26.migrate(db)
            sql.forEach { v25.correr(it) }
            v25.createStatement().use { st ->
                val rs = st.executeQuery("SELECT COUNT(*), MAX(cajaDelCobro) FROM pending_payments")
                rs.next()
                assertEquals(1, rs.getInt(1))
                assertEquals(null, rs.getString(2))
            }
        }
    }

    @Test
    fun `la migracion 25 a 26 conserva las sesiones con la caja en nulo`() {
        assertEquals(25 to 26, AvoqadoDatabaseMigrations.MIGRATION_25_26.let { it.startVersion to it.endVersion })
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v25 ->
            v25.correr(createSql(25, "cash_drawer_sessions"))
            v25.correr(createSql(25, "pending_payments"))
            v25.correr(
                "INSERT INTO cash_drawer_sessions (id, venueId, deviceName, openedByStaffId, openedByName, openedAt, startingAmountCents, status) " +
                    "VALUES ('caja-1', 'venue-1', 'D3', 'staff-1', 'Ana', 1700000000000, 50000, 'OPEN')",
            )
            v25.correr(
                "INSERT INTO cash_drawer_sessions (id, venueId, deviceName, openedByStaffId, openedByName, openedAt, startingAmountCents, " +
                    "closedByStaffId, closedByName, closedAt, actualAmountCents, overShortCents, closingNote, status) " +
                    "VALUES ('caja-0', 'venue-1', 'D3', 'staff-1', 'Ana', 1690000000000, 50000, 'staff-1', 'Ana', 1690000100000, 60000, -500, 'nota', 'CLOSED')",
            )
            val antes = v25.createStatement().use { st ->
                val rs = st.executeQuery("SELECT * FROM cash_drawer_sessions ORDER BY id")
                generateSequence { if (rs.next()) (1..14).map { rs.getString(it) } else null }.toList()
            }
            val sql = mutableListOf<String>()
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { sql += firstArg<String>() }
            AvoqadoDatabaseMigrations.MIGRATION_25_26.migrate(db)
            sql.forEach { v25.correr(it) }

            DriverManager.getConnection("jdbc:sqlite::memory:").use { v26 ->
                v26.correr(createSql(26, "cash_drawer_sessions"))
                assertEquals("cash_drawer_sessions igual que la v26 de Room", columnas(v26, "cash_drawer_sessions"), columnas(v25, "cash_drawer_sessions"))
                v26.correr(createSql(26, "pending_payments"))
                assertEquals("pending_payments igual que la v26 de Room", columnas(v26, "pending_payments"), columnas(v25, "pending_payments"))
            }
            v25.createStatement().use { st ->
                val rs = st.executeQuery("SELECT * FROM cash_drawer_sessions ORDER BY id")
                val despues = generateSequence { if (rs.next()) (1..15).map { rs.getString(it) } else null }.toList()
                assertEquals("las columnas de la v25 no cambian", antes, despues.map { it.dropLast(1) })
                assertEquals("toda sesión vieja es de la principal", listOf(null, null), despues.map { it.last() })
            }
        }
    }
}
