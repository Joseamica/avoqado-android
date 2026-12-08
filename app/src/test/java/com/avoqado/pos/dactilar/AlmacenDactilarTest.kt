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

    @Test fun `vaciar borra listas y cajitas y sube la época`() {
        val p = PreferenciasFalsas()
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista")
        almacen.escribir(LlavesDactilares.pines("v1"), "pines")
        almacen.escribir(LlavesDactilares.lista("v2"), "lista 2")
        val antes = almacen.epoca()

        almacen.vaciar()

        listOf(LlavesDactilares.lista("v1"), LlavesDactilares.pines("v1"), LlavesDactilares.lista("v2"))
            .forEach { assertNull(it, almacen.leer(it)) }
        assertEquals(antes + 1, almacen.epoca())
        val reabierto = AlmacenDactilarCifrado { p.reiniciar().prefs }
        assertEquals("la época se guarda: sobrevive a cerrar la app", antes + 1, reabierto.epoca())
        assertNull(reabierto.leer(LlavesDactilares.lista("v1")))
        assertTrue("escribir después de vaciar sí funciona", almacen.escribir("lista:v1", "otra"))
    }

    @Test fun `vaciar conserva el secreto de cada sucursal y el lector`() {
        val p = PreferenciasFalsas()
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.caja("v1"), "secreto 1")
        almacen.escribir(LlavesDactilares.caja("v2"), "secreto 2")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "ruta")
        almacen.escribir(LlavesDactilares.lista("v1"), "lista")

        almacen.vaciar()   // se cerró la sesión del aparato o se cambió de sucursal: la caja sigue activada en el SERVIDOR

        assertEquals("secreto 1", almacen.leer(LlavesDactilares.caja("v1")))
        assertEquals("secreto 2", almacen.leer(LlavesDactilares.caja("v2")))
        assertEquals("el lector es de la computadora, no de la sesión", "ruta", almacen.leer(LlavesDactilares.LECTOR_RUTA))
        val reabierto = AlmacenDactilarCifrado { p.reiniciar().prefs }
        assertEquals("y sobreviven a cerrar la app", "secreto 1", reabierto.leer(LlavesDactilares.caja("v1")))
        assertEquals("secreto 2", reabierto.leer(LlavesDactilares.caja("v2")))
        assertEquals("ruta", reabierto.leer(LlavesDactilares.LECTOR_RUTA))
        assertNull(reabierto.leer(LlavesDactilares.lista("v1")))
    }

    @Test fun `vaciar sin lector elegido tampoco inventa uno`() {
        val almacen = AlmacenDactilarCifrado { PreferenciasFalsas().prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista")

        almacen.vaciar()

        assertNull(almacen.leer(LlavesDactilares.LECTOR_RUTA))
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

    // -- un vaciado que el disco no dejó hacer --

    @Test fun `un vaciar que no llego al disco en WINDOWS no deja leer lo viejo, y se termina antes de la siguiente escritura`() {
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }   // la memoria vuelve a lo anterior al fallar
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista vieja")
        almacen.escribir(LlavesDactilares.caja("v1"), "secreto viejo")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "ruta")
        val antes = almacen.epoca()
        p.commitFalla = true

        almacen.vaciar()

        assertEquals("la época sube aunque el disco no conteste", antes + 1, almacen.epoca())
        assertFalse(almacen.disponible)
        assertNull("lo viejo sigue en el disco y no se lee", almacen.leer(LlavesDactilares.lista("v1")))
        assertEquals("el secreto de la caja no se vacía: se sigue leyendo", "secreto viejo", almacen.leer(LlavesDactilares.caja("v1")))
        assertEquals("el lector no se vació y se sigue leyendo", "ruta", almacen.leer(LlavesDactilares.LECTOR_RUTA))
        assertFalse("sigue sin disco: no se escribe encima de lo viejo", almacen.escribir(LlavesDactilares.lista("v1"), "nueva"))
        assertFalse(almacen.escribirEnEpoca(almacen.epoca(), LlavesDactilares.lista("v1"), "nueva"))

        p.commitFalla = false
        assertTrue("al volver el disco, primero el vaciado y luego la escritura", almacen.escribirEnEpoca(almacen.epoca(), LlavesDactilares.lista("v1"), "nueva"))

        assertTrue(almacen.disponible)
        assertEquals("nueva", almacen.leer(LlavesDactilares.lista("v1")))
        assertEquals("el secreto se quedó al terminar el vaciado", "secreto viejo", almacen.leer(LlavesDactilares.caja("v1")))
        val reabierto = AlmacenDactilarCifrado { p.reiniciar().prefs }
        assertEquals("y sigue al reiniciar", "secreto viejo", reabierto.leer(LlavesDactilares.caja("v1")))
        assertEquals("nueva", reabierto.leer(LlavesDactilares.lista("v1")))
        assertEquals("ruta", reabierto.leer(LlavesDactilares.LECTOR_RUTA))
        assertEquals(antes + 1, reabierto.epoca())
    }

    @Test fun `un vaciar que no llego al disco en ANDROID tampoco deja leer lo viejo`() {
        val p = PreferenciasFalsas()   // la memoria queda cambiada aunque el disco no
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.pines("v1"), "pines viejos")
        p.commitFalla = true

        almacen.vaciar()

        assertFalse(almacen.disponible)
        assertNull(almacen.leer(LlavesDactilares.pines("v1")))
        p.commitFalla = false
        assertTrue(almacen.escribir(LlavesDactilares.lista("v1"), "nueva"))
        assertTrue(almacen.disponible)
        assertNull(almacen.leer(LlavesDactilares.pines("v1")))
        assertNull("lo viejo ya no está ni en el disco", p.reiniciar().prefs.getString(LlavesDactilares.pines("v1"), null))
    }

    // -- un archivo que no se pudo abrir --

    @Test fun `un archivo que no se pudo abrir se vuelve a intentar sin esperar al reinicio, con una pausa corta`() {
        val p = PreferenciasFalsas(mutableMapOf("lista:v1" to "uno", "epoca" to 5L))
        var t = 0L
        var intentos = 0
        var fallaAlAbrir = true   // un antivirus que sostiene el archivo
        val almacen = AlmacenDactilarCifrado(ahora = { t }) {
            intentos++
            if (fallaAlAbrir) error("el archivo está ocupado")
            p.prefs
        }

        assertNull(almacen.leer("lista:v1"))
        assertFalse(almacen.disponible)
        assertEquals(1, intentos)

        fallaAlAbrir = false
        t = AlmacenDactilarCifrado.PAUSA_TRAS_FALLAR_AL_ABRIR_MS - 1
        assertNull("todavía en pausa: no se golpea al disco en cada toque", almacen.leer("lista:v1"))
        assertFalse(almacen.disponible)
        assertEquals(1, intentos)

        t = AlmacenDactilarCifrado.PAUSA_TRAS_FALLAR_AL_ABRIR_MS
        assertEquals("pasada la pausa, ya lo lee", "uno", almacen.leer("lista:v1"))
        assertTrue(almacen.disponible)
        assertEquals(2, intentos)
        assertEquals("la época del disco se junta con la de esta corrida", 5L, almacen.epoca())
    }

    @Test fun `con el archivo cerrado, escribir dice false y vaciar sube la época y se termina cuando abre`() {
        val p = PreferenciasFalsas(mutableMapOf("lista:v1" to "uno", "pines:v1" to "pines", "caja:v1" to "secreto", "epoca" to 5L))
        var t = 0L
        var fallaAlAbrir = true
        val almacen = AlmacenDactilarCifrado(ahora = { t }) { if (fallaAlAbrir) error("ocupado") else p.prefs }

        assertFalse(almacen.escribir("lista:v1", "x"))
        val provisional = almacen.epoca()
        almacen.vaciar()
        assertEquals(provisional + 1, almacen.epoca())
        assertFalse(almacen.disponible)

        fallaAlAbrir = false
        t += AlmacenDactilarCifrado.PAUSA_TRAS_FALLAR_AL_ABRIR_MS
        assertTrue(almacen.escribir("lista:v1", "nueva"))

        assertTrue(almacen.disponible)
        assertEquals("nueva", almacen.leer("lista:v1"))
        assertNull("lo que había en el disco antes del vaciado ya no está", almacen.leer("pines:v1"))
        assertEquals("menos el secreto de la caja", "secreto", almacen.leer("caja:v1"))
        assertTrue("la época nunca baja de la que ya estaba en el disco", almacen.epoca() >= 5L)
    }

    // -- ola C (hz:45c542ef:D1) --

    @Test fun `terminarElVaciado termina un vaciado que no llegó al disco en cuanto el disco contesta`() {
        // Codex windows r2 #4: el sondeo y «Activar» lo llaman antes de rendirse por «vaciado sin confirmar».
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista vieja")
        almacen.escribir(LlavesDactilares.caja("v1"), "secreto")
        p.commitFalla = true
        almacen.vaciar()

        almacen.terminarElVaciado()
        assertFalse("el disco sigue sin contestar", almacen.disponible)

        p.commitFalla = false
        almacen.terminarElVaciado()

        assertTrue(almacen.disponible)
        assertNull(p.reiniciar().prefs.getString(LlavesDactilares.lista("v1"), null))
        assertEquals("secreto", p.reiniciar().prefs.getString(LlavesDactilares.caja("v1"), null))
    }

    @Test fun `soltarOtrasSucursales borra la lista y la cajita de las demás, y nada con una época vieja`() {
        // Codex windows r2 #6: al arrancar con sesión no quedan huellas de otra sucursal; el lector y los secretos sí.
        val p = PreferenciasFalsas()
        val almacen = AlmacenDactilarCifrado { p.prefs }
        almacen.escribir(LlavesDactilares.lista("v1"), "lista 1")
        almacen.escribir(LlavesDactilares.pines("v1"), "pines 1")
        almacen.escribir(LlavesDactilares.lista("v2"), "lista 2")
        almacen.escribir(LlavesDactilares.pines("v2"), "pines 2")
        almacen.escribir(LlavesDactilares.caja("v2"), "secreto 2")
        almacen.escribir(LlavesDactilares.LECTOR_RUTA, "ruta")
        val vieja = almacen.epoca()
        almacen.vaciar()
        almacen.escribir(LlavesDactilares.lista("v2"), "lista 2")

        almacen.soltarOtrasSucursales("v1", vieja)
        assertEquals("con una época que ya pasó no borra nada", "lista 2", almacen.leer(LlavesDactilares.lista("v2")))

        almacen.escribir(LlavesDactilares.lista("v1"), "lista 1")
        almacen.escribir(LlavesDactilares.pines("v2"), "pines 2")
        almacen.soltarOtrasSucursales("v1", almacen.epoca())

        val disco = p.reiniciar().prefs
        assertNull(disco.getString(LlavesDactilares.lista("v2"), null))
        assertNull(disco.getString(LlavesDactilares.pines("v2"), null))
        assertEquals("lista 1", disco.getString(LlavesDactilares.lista("v1"), null))
        assertEquals("secreto 2", disco.getString(LlavesDactilares.caja("v2"), null))
        assertEquals("ruta", disco.getString(LlavesDactilares.LECTOR_RUTA, null))
    }
}
