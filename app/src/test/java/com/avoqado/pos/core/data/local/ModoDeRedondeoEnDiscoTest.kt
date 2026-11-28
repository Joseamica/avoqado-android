package com.avoqado.pos.core.data.local

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R-D del modo de redondeo: si el disco no confirma la escritura, la app se detiene. Las preferencias de la prueba separan el disco de
 * la memoria del proceso, como AOSP: la memoria cambia ANTES de escribir (como `LlaveDeEmisionDeValesTest`).
 */
class ModoDeRedondeoEnDiscoTest {
    private class Prefs {
        val disco = mutableMapOf<String, String>()
        val memoria = mutableMapOf<String, String>()
        var commitFalla = false
        var commitLanza = false
        var commits = 0
        val prefs: SharedPreferences = mockk<SharedPreferences>().also { p ->
            every { p.getString(any(), any()) } answers { memoria[firstArg()] ?: secondArg() }
            every { p.edit() } answers {
                val cambios = mutableMapOf<String, String?>() // null = borrar
                mockk<SharedPreferences.Editor>().also { e ->
                    every { e.putString(any(), any()) } answers { cambios[firstArg()] = secondArg<String?>(); e }
                    every { e.remove(any()) } answers { cambios[firstArg()] = null; e }
                    fun aplicar(m: MutableMap<String, String>) = cambios.forEach { (k, v) -> if (v == null) m.remove(k) else m[k] = v }
                    every { e.commit() } answers {
                        commits++
                        if (commitLanza) error("disco")
                        aplicar(memoria); if (commitFalla) false else { aplicar(disco); true }
                    }
                }
            }
        }
    }

    private class Detenida(val motivo: String) : Error(motivo)
    private val detener: (String) -> Nothing = { throw Detenida(it) }
    private fun detuvo(bloque: () -> Unit): Detenida? = runCatching(bloque).exceptionOrNull() as? Detenida

    @Test fun `guardado confirmado - queda en la llave de la sucursal y no detiene`() {
        val p = Prefs()
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener)
        assertEquals("UP", p.disco["cash_rounding_mode_venue-a"])
        assertEquals("UP", ModoDeRedondeoEnDisco.leer(p.prefs, "venue-a"))
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", null, detener)
        assertEquals("null se guarda como «no redondea»", "", p.disco["cash_rounding_mode_venue-a"])
    }

    @Test fun `commit en false detiene la app, aunque la memoria del proceso ya diga el valor nuevo`() {
        val p = Prefs()
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener)
        p.commitFalla = true
        val d = detuvo { ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "OFF", detener) }
        assertTrue(d?.motivo.orEmpty(), d?.motivo?.contains("venue-a") == true)
        assertEquals("el disco sigue con UP", "UP", p.disco["cash_rounding_mode_venue-a"])
        assertEquals("la memoria ya cambió: por eso no se sigue", "OFF", p.memoria["cash_rounding_mode_venue-a"])
    }

    @Test fun `commit que lanza tambien detiene la app`() {
        val p = Prefs().apply { commitLanza = true }
        assertTrue(detuvo { ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener) } != null)
    }

    @Test fun `olvidar que no llega al disco detiene la app`() {
        val p = Prefs()
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener)
        p.commitFalla = true
        assertTrue(detuvo { ModoDeRedondeoEnDisco.olvidar(p.prefs, "venue-a", detener) } != null)
        assertEquals("UP", p.disco["cash_rounding_mode_venue-a"])
    }

    @Test fun `escribir lo que ya esta no toca el disco ni detiene, aun sin espacio`() {
        val p = Prefs()
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener)
        val antes = p.commits
        p.commitFalla = true
        ModoDeRedondeoEnDisco.guardar(p.prefs, "venue-a", "UP", detener)
        ModoDeRedondeoEnDisco.olvidar(p.prefs, "venue-b", detener)
        assertEquals(antes, p.commits)
        assertNull(ModoDeRedondeoEnDisco.leer(p.prefs, "venue-b"))
    }
}
