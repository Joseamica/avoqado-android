package com.avoqado.pos.core.data.local

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:211a4ce9:D3: la cola y las dos marcas de la caja usan el resultado de `commit()`. Las preferencias falsas se portan como las de
 * ANDROID: el cambio entra a la memoria aunque el disco diga que no (`commit()` = `false`).
 */
class MarcasDelCajonEnDiscoTest {

    private class Preferencias {
        /** Lo que contestan los `commit()` en orden; al acabarse, `true`. */
        var ilegible = false
        val respuestas = ArrayDeque<Boolean>()
        val values = mutableMapOf<String, String?>()
        var commits = 0

        fun almacen(): SecureStorage {
            val prefs = mockk<SharedPreferences>()
            every { prefs.getString(any(), any()) } answers {
                if (ilegible) throw SecurityException("no se pudo descifrar") // como EncryptedSharedPreferences con un valor dañado
                values[firstArg()] ?: secondArg()
            }
            every { prefs.edit() } answers {
                val changes = mutableMapOf<String, String?>()
                val editor = mockk<SharedPreferences.Editor>(relaxed = true)
                every { editor.putString(any(), any()) } answers { changes[firstArg()] = secondArg(); editor }
                every { editor.remove(any()) } answers { changes[firstArg()] = null; editor }
                every { editor.commit() } answers { commits++; values.putAll(changes); respuestas.removeFirstOrNull() ?: true }
                editor
            }
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val s = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SecureStorage::class.java) as SecureStorage
            fun field(name: String, value: Any) { SecureStorage::class.java.getDeclaredField(name).apply { isAccessible = true }.set(s, value) }
            field("prefs", prefs); field("plainPrefs", mockk<SharedPreferences>(relaxed = true))
            return s
        }
    }

    private val escritores: List<Pair<String, (SecureStorage, String?) -> Unit>> = listOf(
        "pendingDrawerOps.v1" to { s, v -> s.setPendingDrawerOpsJson("v1", v) },
        "drawerClosedElsewhere.v1" to { s, v -> s.setDrawerClosedElsewhereJson("v1", v) },
        "drawerCortesPorVerificar.v1" to { s, v -> s.setDrawerCortesPorVerificarJson("v1", v) },
    )

    @Test
    fun `P1 si el disco falla dos veces lanza y la memoria vuelve a lo que habia`() {
        for ((llave, escribir) in escritores) {
            val p = Preferencias().apply { values[llave] = "viejo"; respuestas += listOf(false, false) }
            val s = p.almacen()

            val error = runCatching { escribir(s, "nuevo") }.exceptionOrNull()

            assertTrue("$llave: avisa que no se guardó ($error)", error is SecureStorage.NoSeGuardoEnDisco)
            assertEquals("$llave: lo que se relee es lo del disco", "viejo", p.values[llave])
        }
    }

    @Test
    fun `P2 si el disco falla una vez el segundo intento lo guarda`() {
        for ((llave, escribir) in escritores) {
            val p = Preferencias().apply { respuestas += false }
            val s = p.almacen()

            escribir(s, "nuevo")

            assertEquals(llave, "nuevo", p.values[llave])
            assertEquals("$llave: un reintento", 2, p.commits)
        }
    }

    @Test
    fun `P2 con el disco bien se guarda al primer intento`() {
        for ((llave, escribir) in escritores) {
            val p = Preferencias()
            escribir(p.almacen(), "nuevo")
            assertEquals(llave, "nuevo", p.values[llave])
            assertEquals(1, p.commits)
        }
    }

    /** Codex r1 #6: un valor anterior que no se puede descifrar no impide escribir el nuevo. */
    @Test
    fun `P1 un valor anterior ilegible no frena la escritura`() {
        for ((llave, escribir) in escritores) {
            val p = Preferencias().apply { values[llave] = "dañado"; ilegible = true }
            escribir(p.almacen(), "nuevo")
            assertEquals(llave, "nuevo", p.values[llave])
        }
    }
}
