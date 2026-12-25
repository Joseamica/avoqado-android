package com.avoqado.pos.escritorio.base

import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.di.DatabaseModule
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:f04f51bf:D3 — Lo que la caja dice que guardó sin internet tiene que estar en el disco. En WAL, Room abre cada conexión con
 * `synchronous=NORMAL`: un commit confirmado se puede perder si se va la luz. Se lee en la conexión que ESCRIBE: es por conexión.
 */
class DiscoFirmeDeLaBaseTest {
    /** Así arranca la app (`Arranque.abrir`): lo primero es una lectura, y la conexión que escribe se abre después. */
    @Test fun `escribe firme aunque lo primero sea una lectura`() = conLaBase { db ->
        db.useReaderConnection { it.usePrepared("SELECT 1") { s -> s.step() } }
        assertEquals(listOf("wal", "2"), db.modoDeLaQueEscribe())
    }

    @Test fun `escribe firme desde la primera escritura`() = conLaBase { db -> assertEquals(listOf("wal", "2"), db.modoDeLaQueEscribe()) }

    /** `synchronous`: 2 es FULL; 1, NORMAL. */
    private suspend fun AvoqadoDatabase.modoDeLaQueEscribe(): List<String> = useWriterConnection { c ->
        listOf("PRAGMA journal_mode", "PRAGMA synchronous").map { c.usePrepared(it) { s -> s.step(); s.getText(0) } }
    }

    /** Dos veces sobre la misma carpeta: al crearla y al volver a abrirla. */
    private fun conLaBase(bloque: suspend (AvoqadoDatabase) -> Unit) = runBlocking {
        val carpeta = Files.createTempDirectory("disco-firme")
        try {
            repeat(2) {
                val db = DatabaseModule.provideDatabase(ContextoDeEscritorio(carpeta))
                try { bloque(db) } finally { db.close() }
            }
        } finally { carpeta.toFile().deleteRecursively() }
        Unit
    }
}
