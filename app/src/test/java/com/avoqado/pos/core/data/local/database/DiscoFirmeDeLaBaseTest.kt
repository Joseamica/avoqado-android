package com.avoqado.pos.core.data.local.database

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.avoqado.pos.core.di.DatabaseModule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemProperties

/**
 * hz:f04f51bf:D3 — Lo que la caja dice que guardó sin internet tiene que estar en el disco. En WAL, Android 9 en adelante abre con
 * `synchronous=NORMAL`: un commit confirmado se puede perder si el aparato se apaga de golpe. Abre la base con [DatabaseModule],
 * como la app; una copia de su configuración no probaría nada. WINDOWS tiene la suya, con el mismo nombre, en `desktop/`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 28, 34], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DiscoFirmeDeLaBaseTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** Robolectric la abre sin sincronizar («OFF») para ir más rápido. Se quita: aquí cuenta el valor de fábrica de cada Android. */
    @Before fun comoEnElAparato() = ShadowSystemProperties.override("debug.sqlite.wal.syncmode", null)

    @After fun limpiar() { context.deleteDatabase("avoqado_db") }

    @Test fun `la base de la app escribe firme al crearla y al volver a abrirla`() = repeat(2) {
        val room = DatabaseModule.provideDatabase(context)
        try {
            val db = room.openHelper.writableDatabase
            // En una transacción: en WAL, una lectura suelta puede ir a otra conexión, con su propio valor.
            db.beginTransaction()
            try {
                assertEquals("wal", db.leer("PRAGMA journal_mode"))
                assertEquals("2 es FULL; 1, NORMAL", "2", db.leer("PRAGMA synchronous"))
            } finally { db.endTransaction() }
        } finally { room.close() }
    }

    private fun SupportSQLiteDatabase.leer(sql: String): String = query(sql).use { it.moveToFirst(); it.getString(0) }
}
