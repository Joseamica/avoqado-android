package com.avoqado.pos.core.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * hz:f04f51bf:D6: `commit()` manda al disco el archivo, pero no el cambio de la carpeta: si el aparato se apaga de golpe en los segundos
 * siguientes, Android encuentra todavía el `.bak` y regresa lo de antes. Con esto, `commit()` espera también a la carpeta. Es para lo que mueve
 * dinero o no se debe repetir; `apply()` sigue sin esperar. Si el disco no deja, queda como antes. En WINDOWS lo hace `PreferenciasEnArchivo`.
 */
fun SharedPreferences.firmes(context: Context): SharedPreferences = PreferenciasFirmes(this) {
    runCatching { carpetaAlDisco(File(context.dataDir, "shared_prefs")) }
        .onFailure { Log.w("PreferenciasFirmes", "Lo guardado no se pudo mandar al disco", it) }
}

internal fun carpetaAlDisco(carpeta: File) = FileChannel.open(carpeta.toPath(), StandardOpenOption.READ).use { it.force(true) }

private class PreferenciasFirmes(private val prefs: SharedPreferences, private val alDisco: () -> Unit) : SharedPreferences by prefs {
    override fun edit(): SharedPreferences.Editor = Editor(prefs.edit())

    /** Cada `put` regresa ESTE editor: el de adentro haría un `commit()` sin esperar. */
    private inner class Editor(private val e: SharedPreferences.Editor) : SharedPreferences.Editor by e {
        override fun putString(key: String?, value: String?) = also { e.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = also { e.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int) = also { e.putInt(key, value) }
        override fun putLong(key: String?, value: Long) = also { e.putLong(key, value) }
        override fun putFloat(key: String?, value: Float) = also { e.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = also { e.putBoolean(key, value) }
        override fun remove(key: String?) = also { e.remove(key) }
        override fun clear() = also { e.clear() }
        override fun commit(): Boolean = e.commit().also { if (it) alDisco() }
    }
}
