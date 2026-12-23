package com.avoqado.pos.escritorio.base

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.nio.file.Path

/**
 * Escribe en la base de la app por OTRA conexión, con la app abierta. Espera su turno: tras cada escritura Room vuelve a escribir en segundo
 * plano (su registro de cambios), y sin la espera SQLite contesta «database is locked» al instante y la prueba falla a veces (hz:d4a69b04:D4).
 */
internal fun porFuera(carpeta: Path, orden: String) =
    BundledSQLiteDriver().open(carpeta.resolve("databases/avoqado_db").toString()).use {
        it.execSQL("PRAGMA busy_timeout = 5000")
        it.execSQL(orden)
    }
