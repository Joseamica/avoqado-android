package com.avoqado.pos.core.data.local.database

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v30 — la hora del cobro de cada venta del cajón (hz:ddb06eb6:D2): un movimiento guardado en v29 llega intacto, con `horaDelCobro` en
 * NULL (enseña su hora de siempre), y la tabla queda como la espera Room (`app/schemas/…/30.json`).
 */
class MigracionHoraDelCobroTest {

    private fun createSql(version: Int): String =
        Json.parseToJsonElement(File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/$version.json").readText())
            .jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == TABLA }["createSql"]!!.jsonPrimitive.content
            .replace("\${TABLE_NAME}", TABLA)

    private fun Connection.correr(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun Connection.leer(sql: String, columnas: List<String>? = null): List<List<String?>> = createStatement().use { st ->
        val rs = st.executeQuery(sql)
        generateSequence {
            if (!rs.next()) null else columnas?.map { rs.getString(it) } ?: (1..rs.metaData.columnCount).map { rs.getString(it) }
        }.toList()
    }

    private fun columnas(c: Connection) = c.leer("PRAGMA table_info($TABLA)", listOf("name", "type", "notnull", "dflt_value"))

    @Test
    fun `la migracion 29 a 30 conserva cada movimiento con la hora del cobro en nulo`() {
        assertEquals(29 to 30, AvoqadoDatabaseMigrations.MIGRATION_29_30.let { it.startVersion to it.endVersion })
        DriverManager.getConnection("jdbc:sqlite::memory:").use { v29 ->
            v29.correr(createSql(29))
            v29.correr(
                "INSERT INTO $TABLA (id, sessionId, venueId, type, amountCents, note, staffId, staffName, orderId, createdAt, roundingCents, " +
                    "paymentIdempotencyKey, paymentKeyKnown) " +
                    "VALUES ('ev-1', 'caja-1', 'venue-1', 'CASH_SALE', 30008, NULL, 'staff-1', 'Ana', 'orden-1', 1700000000000, 8, 'K', 1)",
            )
            val antes = v29.leer("SELECT * FROM $TABLA")
            val db = mockk<SupportSQLiteDatabase>(relaxed = true)
            every { db.execSQL(any<String>()) } answers { v29.correr(firstArg()) }

            AvoqadoDatabaseMigrations.MIGRATION_29_30.migrate(db)

            DriverManager.getConnection("jdbc:sqlite::memory:").use { v30 ->
                v30.correr(createSql(30))
                assertEquals("igual que la v30 de Room", columnas(v30), columnas(v29))
            }
            assertEquals(antes.map { it + null }, v29.leer("SELECT * FROM $TABLA"))
        }
    }

    private companion object { const val TABLA = "cash_drawer_events" }
}
