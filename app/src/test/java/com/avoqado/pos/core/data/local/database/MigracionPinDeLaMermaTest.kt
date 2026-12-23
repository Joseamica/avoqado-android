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
 * v28 — permisos 4e-4 (hz:1c2e2347:D7): una merma guardada en v27 llega intacta, con `autorizacion` en NULL (se manda sin el campo, como
 * siempre), y la tabla queda como la espera Room en su esquema exportado (`app/schemas/…/28.json`).
 */
class MigracionPinDeLaMermaTest {

    private fun createSql(version: Int): String {
        val esquema = File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/$version.json")
        assertTrue("falta el esquema exportado por Room: ${esquema.absolutePath}", esquema.exists())
        return Json.parseToJsonElement(esquema.readText()).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == "pending_waste" }["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", "pending_waste")
    }

    private fun Connection.correr(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun columnas(c: Connection): List<List<Any?>> = c.createStatement().use { st ->
        val rs = st.executeQuery("PRAGMA table_info(pending_waste)")
        generateSequence { if (rs.next()) listOf<Any?>(rs.getString("name"), rs.getString("type"), rs.getInt("notnull"), rs.getString("dflt_value")) else null }.toList()
    }

    private fun filas(c: Connection): List<List<String?>> = c.createStatement().use { st ->
        val rs = st.executeQuery("SELECT * FROM pending_waste")
        generateSequence { if (rs.next()) (1..rs.metaData.columnCount).map { rs.getString(it) } else null }.toList()
    }

    @Test
    fun `la migracion 27 a 28 conserva la cola con la autorizacion en nulo`() {
        assertEquals(27 to 28, AvoqadoDatabaseMigrations.MIGRATION_27_28.let { it.startVersion to it.endVersion })
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v27 ->
            v27.correr(createSql(27))
            v27.correr(
                "INSERT INTO pending_waste (idempotencyKey, venueId, staffId, itemType, itemId, itemName, unit, quantity, reasonCode, note, " +
                    "clientOccurredAt, estado, intentos, ultimoCodigo, creadaEn, proximoIntentoEn) " +
                    "VALUES ('folio-1', 'venue-1', 'staff-1', 'RAW_MATERIAL', 'rm-1', 'Aguacate', 'KILOGRAM', '3.5', 'OTHER', 'se mojó', " +
                    "'2026-12-20T12:00:00-06:00', 'NEEDS_REVIEW', 2, 'UNIT_MISMATCH', 1700000000000, 1700000060000)",
            )
            val antes = filas(v27)
            val sql = mutableListOf<String>()
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { sql += firstArg<String>() }
            AvoqadoDatabaseMigrations.MIGRATION_27_28.migrate(db)
            sql.forEach { v27.correr(it) }

            DriverManager.getConnection("jdbc:sqlite::memory:").use { v28 ->
                v28.correr(createSql(28))
                assertEquals("pending_waste igual que la v28 de Room", columnas(v28), columnas(v27))
            }
            assertEquals("las columnas de la v27 no cambian y la nueva queda en NULL", antes.map { it + null }, filas(v27))
        }
    }
}
