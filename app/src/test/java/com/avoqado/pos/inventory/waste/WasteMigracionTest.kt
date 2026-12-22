package com.avoqado.pos.inventory.waste

import androidx.sqlite.db.SupportSQLiteDatabase
import com.avoqado.pos.core.data.local.database.AvoqadoDatabaseMigrations
import com.avoqado.pos.inventory.waste.data.PendingWasteSql
import com.avoqado.pos.inventory.waste.data.WasteSql
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 🔴 LAS MIGRACIONES DE MERMA CREAN LAS TABLAS EXACTAMENTE COMO ROOM LAS ESPERA.
 *
 * Si no coinciden, la app NO arranca: al abrir la base, Room compara lo que dejó la
 * migración contra lo que declaran las entidades y revienta con «Migration didn't properly
 * handle». Ninguna prueba de JVM abre la base real, y la prueba instrumentada del repo
 * (`AvoqadoDatabaseMigrationTest`) sólo llega a la v8.
 *
 * Lo que sí existe sin aparato: el esquema que ROOM MISMO exporta al compilar
 * (`room.schemaLocation` → `app/schemas/…/N.json`). Se lee el MÁS RECIENTE, que es contra
 * el que Room valida al abrir la base, y se compara su `createSql` con la constante de cada
 * tabla. En `waste_catalog_item` esa constante es la que ejecuta su migración: cambiar una
 * columna de la entidad y no la migración cae aquí y no en la tablet de un cliente.
 *
 * 🔴 En `pending_waste` ya no (permisos 4e-4, hz:1c2e2347:D7): su 11→12 crea la tabla de la 12,
 * congelada, lo que llegó después lo agrega un `ALTER`, y la constante de la tabla de hoy no la
 * ejecuta ninguna migración. Ponerla al día basta para pasar aquí aunque falte la migración: a
 * ésa la atrapa `MigracionesDeAndroidTest` (WINDOWS), que corre la cadena sobre una base de verdad.
 */
class WasteMigracionTest {

    private val esquema: File =
        File("schemas/com.avoqado.pos.core.data.local.database.AvoqadoDatabase")
            .listFiles { f -> f.extension == "json" }
            .orEmpty()
            .maxByOrNull { it.nameWithoutExtension.toIntOrNull() ?: -1 }
            ?: File("no-hay-esquema-exportado")

    private fun entidad(tabla: String, de: File = esquema): JsonObject {
        assertTrue("falta el esquema exportado por Room: ${de.absolutePath}", de.exists())
        val raiz = Json.parseToJsonElement(de.readText()).jsonObject
        return raiz["database"]!!.jsonObject["entities"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["tableName"]!!.jsonPrimitive.content == tabla }
    }

    private fun tablaEsperada(tabla: String, de: File = esquema): String =
        entidad(tabla, de)["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", tabla)

    /**
     * Las migraciones no crean índices, así que las entidades tampoco pueden declararlos: Room
     * compara también los índices al abrir la base, y uno declarado sin su `CREATE INDEX` en la
     * migración revienta igual al arrancar.
     */
    private fun sinIndices(tabla: String) {
        val indices = entidad(tabla)["indices"] as? JsonArray
        assertTrue("$tabla declara índices que su migración no crea: $indices", indices.isNullOrEmpty())
    }

    @Test
    fun `el catalogo que crea la migracion 10 a 11 es el que Room espera`() {
        assertEquals(tablaEsperada("waste_catalog_item"), WasteSql.CREAR_TABLA_CATALOGO)
        sinIndices("waste_catalog_item")
    }

    /**
     * 🔴 Permisos 4e-4 (hz:1c2e2347:D7): en un aparato que viene de la 11 o antes, la 11→12 corre ANTES de la 27→28, que agrega
     * `autorizacion`. Si creara la tabla de hoy, la columna ya estaría ahí, la 27→28 tronaría por repetida y la app no abriría. Por eso
     * crea la de la 12, congelada; la de hoy se compara aparte con la que Room espera hoy.
     */
    @Test
    fun `la 11 a 12 crea la tabla como era en la 12`() {
        val enLa12 = tablaEsperada("pending_waste", File(esquema.parentFile, "12.json"))
        val corrio = mutableListOf<String>()
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { db.execSQL(any<String>()) } answers { corrio += firstArg<String>() }
        AvoqadoDatabaseMigrations.MIGRATION_11_12.migrate(db)

        assertEquals(listOf(enLa12), corrio)
        assertEquals(enLa12, PendingWasteSql.CREAR_TABLA_V12)
        assertEquals(tablaEsperada("pending_waste"), PendingWasteSql.CREAR_TABLA)
        sinIndices("pending_waste")
    }
}
