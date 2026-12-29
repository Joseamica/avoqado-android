package com.avoqado.pos.core.data.local.database

import androidx.sqlite.db.SupportSQLiteDatabase
import com.avoqado.pos.cashdrawer.sinventa.AperturasSinVentaSql
import io.mockk.mockk
import io.mockk.verifySequence
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** v31 — el cajón abierto sin una venta (hz:e255fb63:D1): la tabla que crea la migración es la que Room espera (`app/schemas/…/31.json`). */
class MigracionDelCajonSinVentaTest {
    @Test
    fun `la migracion 30 a 31 crea la tabla como la espera Room`() {
        val esquema = File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/31.json")
        val tabla = Json.parseToJsonElement(esquema.readText()).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == "aperturas_sin_venta" }
        assertEquals(
            tabla["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "aperturas_sin_venta"),
            AperturasSinVentaSql.CREAR_TABLA,
        )
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        assertEquals(30 to 31, AvoqadoDatabaseMigrations.MIGRATION_30_31.let { it.startVersion to it.endVersion })
        AvoqadoDatabaseMigrations.MIGRATION_30_31.migrate(db)
        verifySequence { db.execSQL(AperturasSinVentaSql.CREAR_TABLA) }
    }
}
