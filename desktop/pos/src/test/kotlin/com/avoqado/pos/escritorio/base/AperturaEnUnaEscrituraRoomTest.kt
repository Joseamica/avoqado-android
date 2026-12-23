package com.avoqado.pos.escritorio.base

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.di.DatabaseModule
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * D16 (hz:0c7658c1:D16), con la base REAL (Room + SQLite): abrir una mesa sin red escribe la fila `OPEN_TABLE` y la tarjeta del
 * plano en UNA transacción. Si la segunda escritura falla (aquí la tumba un disparador, como la tumbaría el proceso al morir), la
 * primera tampoco queda: la mesa sigue libre y la cola vacía. Antes eran dos escrituras y entre ellas la mesa salía libre con su
 * apertura en la cola.
 */
class AperturaEnUnaEscrituraRoomTest {
    private val carpeta = Files.createTempDirectory("fulltest-apertura-una-escritura")
    private val db = DatabaseModule.provideDatabase(ContextoDeEscritorio(carpeta))

    @AfterTest fun cerrar() { runCatching { db.close() }; carpeta.toFile().deleteRecursively() }

    private fun intent(id: String, tipo: String = "OPEN_TABLE") = SyncIntentEntity(id = id, venueId = "FULLTEST-v", seq = 0, type = tipo,
        payloadJson = """{"tableId":"m1","covers":2,"localOrderId":"l-$id"}""")
    private fun tarjeta(json: String) = CachedPayloadEntity("tables:FULLTEST-v", "FULLTEST-v", json, 1L)

    /** Por otra conexión: espera a que Room suelte el archivo, o a veces truena con «database is locked». */
    private fun sql(orden: String) = BundledSQLiteDriver().open(carpeta.resolve("databases/avoqado_db").toString()).use {
        it.execSQL("PRAGMA busy_timeout = 5000")
        it.execSQL(orden)
    }

    @Test fun lasDosEntranJuntas() = runBlocking {
        db.syncIntentDao().insertWithNextSeqYTarjeta(intent("i1"), tarjeta("""{"ocupada":"m1"}"""))
        assertEquals("OPEN_TABLE", db.syncIntentDao().findById("i1")?.type)
        assertEquals("""{"ocupada":"m1"}""", db.cachedPayloadDao().get("tables:FULLTEST-v")?.json)
    }

    /** hz:14c40593:D4: separar sin red también crea una cuenta en este aparato: su fila y su tarjeta, juntas o ninguna. */
    @Test fun unaSeparacionLlevaSuTarjetaIgualQueUnaApertura() = runBlocking {
        db.syncIntentDao().insertWithNextSeqYTarjeta(intent("s1", "SPLIT_ORDER"), tarjeta("""{"cuentas":2}"""))
        assertEquals("SPLIT_ORDER", db.syncIntentDao().findById("s1")?.type)
        assertEquals("""{"cuentas":2}""", db.cachedPayloadDao().get("tables:FULLTEST-v")?.json)
        siLaTarjetaNoEntraNoQuedaLaFila("SPLIT_ORDER")
    }

    @Test fun siLaTarjetaNoEntraTampocoQuedaLaFila() = siLaTarjetaNoEntraNoQuedaLaFila("OPEN_TABLE")

    private fun siLaTarjetaNoEntraNoQuedaLaFila(tipo: String) = runBlocking {
        db.cachedPayloadDao().upsert(tarjeta("""{"libre":"m1"}""")) // el plano guardado de antes del toque
        sql("CREATE TRIGGER muere BEFORE INSERT ON cached_payloads BEGIN SELECT RAISE(ABORT, 'muere a la mitad'); END")
        sql("CREATE TRIGGER muere2 BEFORE UPDATE ON cached_payloads BEGIN SELECT RAISE(ABORT, 'muere a la mitad'); END")
        assertFailsWith<Exception> { db.syncIntentDao().insertWithNextSeqYTarjeta(intent("i2", tipo), tarjeta("""{"ocupada":"m1"}""")) }
        assertNull(db.syncIntentDao().findById("i2"), "la fila $tipo se deshizo con la tarjeta")
        assertEquals("""{"libre":"m1"}""", db.cachedPayloadDao().get("tables:FULLTEST-v")?.json, "el plano sigue como antes del toque")
    }
}
