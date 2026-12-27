package com.avoqado.pos.core.data.local.database

import com.avoqado.pos.timeclock.data.ChecadasPendientesSql
import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.mockk
import io.mockk.verifySequence
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** v29 — las checadas guardadas sin internet (hz:45c542ef:D4): la tabla que crea la migración es la que Room espera (`app/schemas/…/29.json`). */
class MigracionDeLasChecadasTest {
    @Test
    fun `la migracion 28 a 29 crea la tabla y su indice como los espera Room`() {
        val esquema = File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase/29.json")
        val tabla = Json.parseToJsonElement(esquema.readText()).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }.single { it["tableName"]!!.jsonPrimitive.content == "checadas_pendientes" }
        fun sql(crudo: kotlinx.serialization.json.JsonElement?) = crudo!!.jsonPrimitive.content.replace("\${TABLE_NAME}", "checadas_pendientes")
        assertEquals(sql(tabla["createSql"]), ChecadasPendientesSql.CREAR_TABLA)
        assertEquals(sql(tabla["indices"]!!.jsonArray.single().jsonObject["createSql"]), ChecadasPendientesSql.CREAR_INDICE)

        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        assertEquals(28 to 29, AvoqadoDatabaseMigrations.MIGRATION_28_29.let { it.startVersion to it.endVersion })
        AvoqadoDatabaseMigrations.MIGRATION_28_29.migrate(db)
        verifySequence { db.execSQL(ChecadasPendientesSql.CREAR_TABLA); db.execSQL(ChecadasPendientesSql.CREAR_INDICE) }
    }
}
