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
 * v26 — hz:7790b122:D2: un pago pendiente de la v25 con 10 intentos (pudieron ser 429 del camino) llega con sus 10 en el total y
 * 0 fallos del servidor: el primer 503 tras actualizar no lo manda a revisión. La tabla queda como la espera Room (`26.json`).
 */
class MigracionFallosDelServidorTest {

    private fun createSql(version: Int): String {
        val esquema = File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/$version.json")
        assertTrue("falta el esquema exportado por Room: ${esquema.absolutePath}", esquema.exists())
        return Json.parseToJsonElement(esquema.readText()).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == "pending_payments" }["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", "pending_payments")
    }

    private fun Connection.correr(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun columnas(c: Connection): List<List<Any?>> = c.createStatement().use { st ->
        val rs = st.executeQuery("PRAGMA table_info(pending_payments)")
        generateSequence { if (rs.next()) listOf<Any?>(rs.getString("name"), rs.getString("type"), rs.getInt("notnull"), rs.getString("dflt_value")) else null }.toList()
    }

    @Test
    fun `la migracion 25 a 26 conserva el total y arranca los fallos del servidor en cero`() {
        assertEquals(25 to 26, AvoqadoDatabaseMigrations.MIGRATION_25_26.let { it.startVersion to it.endVersion })
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v25 ->
            v25.correr(createSql(25))
            v25.correr(
                "INSERT INTO pending_payments (id, venueId, staffId, amountCents, tipCents, method, paymentType, syncStatus, retryCount, createdAt, lastError) " +
                    "VALUES ('pago-1', 'venue-1', 'staff-1', 3992, 0, 'CASH', 'ORDER', 'PENDING', 10, 1700000000000, 'Respuesta 429 de la red, no del servidor de Avoqado')",
            )
            val sql = mutableListOf<String>()
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { sql += firstArg<String>() }
            AvoqadoDatabaseMigrations.MIGRATION_25_26.migrate(db)
            sql.forEach { v25.correr(it) }

            DriverManager.getConnection("jdbc:sqlite::memory:").use { v26 ->
                v26.correr(createSql(26))
                assertEquals("pending_payments igual que la v26 de Room", columnas(v26), columnas(v25))
            }
            v25.createStatement().use { st ->
                val rs = st.executeQuery("SELECT retryCount, fallosDelServidor, syncStatus FROM pending_payments")
                assertTrue(rs.next())
                assertEquals(listOf<Any?>(10, 0, "PENDING"), listOf(rs.getInt(1), rs.getInt(2), rs.getString(3)))
            }
        }
    }
}
