package com.avoqado.pos.dactilar

import android.content.Context
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** El almacén del aparato (hz:45c542ef:D1): su propio archivo, con commit(), y una época que sólo sube al vaciar. */
class AlmacenDactilarTest {

    @Test fun `escribe, lee y borra con commit`() {
        val p = PreferenciasFalsas()
        val almacen = AlmacenDactilarCifrado { p.prefs }

        assertTrue(almacen.escribir("lista:v1", "uno"))
        assertEquals("uno", almacen.leer("lista:v1"))
        assertEquals("uno", p.reiniciar().prefs.getString("lista:v1", null))   // quedó en el disco, no sólo en la memoria

        assertTrue(almacen.escribir("lista:v1", null))
        assertNull(almacen.leer("lista:v1"))
        assertNull(p.reiniciar().prefs.getString("lista:v1", null))
    }

    @Test fun `un commit que da false dice false`() {
        val p = PreferenciasFalsas().apply { commitFalla = true }

        assertFalse(AlmacenDactilarCifrado { p.prefs }.escribir("lista:v1", "uno"))
        assertNull(p.reiniciar().prefs.getString("lista:v1", null))
    }

    @Test fun `vaciar borra todo, también el secreto de la caja y la ruta del lector, y sube la época`() {
        val p = PreferenciasFalsas()
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista")
        almacen.escribir(LlavesDactilares.pines("v1"), "pines")
        almacen.escribir(LlavesDactilares.caja("v1"), "secreto")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "ruta")
        val antes = almacen.epoca()

        almacen.vaciar()

        listOf(LlavesDactilares.lista("v1"), LlavesDactilares.pines("v1"), LlavesDactilares.caja("v1"), LlavesDactilares.LECTOR_RUTA)
            .forEach { assertNull(it, almacen.leer(it)) }
        assertEquals(antes + 1, almacen.epoca())
        assertEquals("la época se guarda: sobrevive a cerrar la app", antes + 1, AlmacenDactilarCifrado { p.reiniciar().prefs }.epoca())
        assertTrue("escribir después de vaciar sí funciona", almacen.escribir("lista:v1", "otra"))
    }

    @Test fun `la época sólo sube al vaciar`() {
        val almacen = AlmacenDactilarCifrado { PreferenciasFalsas().prefs }
        val e = almacen.epoca()

        almacen.escribir("lista:v1", "uno")
        almacen.escribir("lista:v1", null)
        assertEquals(e, almacen.epoca())

        almacen.vaciar()
        almacen.vaciar()
        assertEquals(e + 2, almacen.epoca())
    }

    @Test fun `escribirEnEpoca no escribe con una época que ya pasó`() {
        val almacen = AlmacenDactilarCifrado { PreferenciasFalsas().prefs }
        val e = almacen.epoca()
        assertTrue(almacen.escribirEnEpoca(e, "lista:v1", "uno"))

        almacen.vaciar()

        assertFalse("una escritura que empezó antes del vaciado no revive nada", almacen.escribirEnEpoca(e, "lista:v1", "viejo"))
        assertNull(almacen.leer("lista:v1"))
        assertTrue(almacen.escribirEnEpoca(almacen.epoca(), "lista:v1", "nuevo"))
        assertEquals("nuevo", almacen.leer("lista:v1"))
    }

    @Test fun `si el archivo no se puede abrir no lanza hacia los teclados, y vaciar sube la época igual`() {
        val almacen = AlmacenDactilarCifrado { error("DPAPI no puede leer") }

        assertNull(almacen.leer("lista:v1"))
        assertFalse(almacen.escribir("lista:v1", "uno"))
        val e = almacen.epoca()
        almacen.vaciar()
        assertEquals(e + 1, almacen.epoca())
    }

    @Test fun `usa su propio archivo avoqado_dactilar y no el de la sesión`() {
        val disco = DiscoFalso()
        val almacen = AlmacenDactilarCifrado.deContexto(mockk<Context>(relaxed = true)) { _, nombre -> disco.abrir(nombre) }

        almacen.escribir(LlavesDactilares.lista("v1"), "lista")

        assertEquals(listOf("avoqado_dactilar"), disco.abiertos)
        assertEquals("avoqado_dactilar", AlmacenDactilarCifrado.ARCHIVO)
        assertNotEquals("avoqado_secure_prefs", AlmacenDactilarCifrado.ARCHIVO)
    }

    @Test fun `lo que le pase al archivo de la sesión (guardar un login, cambiar de usuario, cerrar sesión) no toca el almacén`() {
        val disco = DiscoFalso()
        val almacen = AlmacenDactilarCifrado.deContexto(mockk<Context>(relaxed = true)) { _, nombre -> disco.abrir(nombre) }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista")
        almacen.escribir(LlavesDactilares.pines("v1"), "pines")
        val sesion = disco.abrir("avoqado_secure_prefs")
        sesion.edit().putString("accessToken", "token-de-quien-entró").commit()

        // `clearSession` y `clearAll` de la app limpian SU archivo; `saveLogin` lo reescribe. Ninguno abre el del aparato.
        sesion.edit().clear().commit()
        sesion.edit().putString("accessToken", "token-del-siguiente").commit()

        assertEquals("lista", almacen.leer(LlavesDactilares.lista("v1")))
        assertEquals("pines", almacen.leer(LlavesDactilares.pines("v1")))
    }
}
