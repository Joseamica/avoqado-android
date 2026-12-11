package com.avoqado.pos.dactilar

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk

/**
 * Unas preferencias de prueba que separan la memoria del disco. Como AOSP (ANDROID): `commit()` cambia la memoria ANTES de escribir,
 * así que un `commit()` que da false deja la memoria cambiada y el disco no. Con [restauraAlFallar] como en WINDOWS
 * (`PreferenciasEnArchivo`): si el disco no lo guarda, la memoria vuelve a lo que había. `reiniciar()` es lo que ve la app al volver
 * a abrir. El código de la caja tiene que valer con las dos.
 */
internal class PreferenciasFalsas(val disco: MutableMap<String, Any> = mutableMapOf()) {
    var commitFalla = false
    var restauraAlFallar = false
    private val memoria = disco.toMutableMap()

    fun reiniciar() = PreferenciasFalsas(disco.toMutableMap())

    val prefs: SharedPreferences = mockk<SharedPreferences>().also { p ->
        every { p.getString(any(), any()) } answers { memoria[firstArg()] as String? ?: secondArg() }
        every { p.getLong(any(), any()) } answers { memoria[firstArg()] as Long? ?: secondArg() }
        every { p.all } answers { memoria.toMap() }
        every { p.edit() } answers {
            val cambios = mutableMapOf<String, Any?>() // null = borrar
            var limpiar = false
            mockk<SharedPreferences.Editor>().also { e ->
                every { e.putString(any(), any()) } answers { cambios[firstArg()] = secondArg<String?>(); e }
                every { e.putLong(any(), any()) } answers { cambios[firstArg()] = secondArg<Long>(); e }
                every { e.remove(any()) } answers { cambios[firstArg()] = null; e }
                every { e.clear() } answers { limpiar = true; e }
                fun aplicar(m: MutableMap<String, Any>) {
                    if (limpiar) m.clear() // como Android: clear() va antes que los put del mismo editor
                    cambios.forEach { (k, v) -> if (v == null) m.remove(k) else m[k] = v }
                }
                every { e.commit() } answers {
                    val anterior = memoria.toMap()
                    aplicar(memoria)
                    if (commitFalla) {
                        if (restauraAlFallar) { memoria.clear(); memoria.putAll(anterior) }
                        false
                    } else {
                        aplicar(disco)
                        true
                    }
                }
            }
        }
    }
}

/** Dos archivos de preferencias con nombre, como el [android.content.Context] de la app: lo que una abre no es lo de la otra. */
internal class DiscoFalso {
    val abiertos = mutableListOf<String>()
    val porNombre = mutableMapOf<String, PreferenciasFalsas>()

    fun abrir(nombre: String): android.content.SharedPreferences {
        abiertos += nombre
        return porNombre.getOrPut(nombre) { PreferenciasFalsas() }.prefs
    }
}
