package com.avoqado.pos.tpvsettings.data

import com.avoqado.pos.bloqueo.AjusteDelBloqueo
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b): lo que trae la respuesta de ajustes del aparato. Los campos son opcionales; la versión del
 * PIN es texto pero un número no tumba los ajustes; y un componente «failed» que esta versión no conoce deja la huella sin aplicar.
 */
class BloqueoEnLaHuellaTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private fun datos(cuerpo: String) = json.decodeFromString<VenueSettingsResponse>(cuerpo).data!!

    @Test fun `P1 el ajuste del aparato llega en deviceTerminal o al lado`() {
        val enLaTerminal = datos("""{"data":{"deviceTerminal":{"id":"t1","screenLockEnabled":true,"screenLockMinutes":5}}}""")
        assertEquals(AjusteDelBloqueo(prendido = true, minutos = 5, soportado = true), enLaTerminal.bloqueoDelAparato())
        val alLado = datos("""{"data":{"screenLockEnabled":false,"screenLockMinutes":10}}""")
        assertEquals(AjusteDelBloqueo(prendido = false, minutos = 10, soportado = true), alLado.bloqueoDelAparato())
    }

    @Test fun `P1 un servidor viejo no lo manda y unos minutos raros caen a los de fabrica`() {
        assertNull(datos("""{"data":{}}""").bloqueoDelAparato())
        assertEquals(2, datos("""{"data":{"screenLockEnabled":true,"screenLockMinutes":7}}""").bloqueoDelAparato()?.minutos)
    }

    @Test fun `P1 la version del PIN se lee como texto aunque venga como numero`() {
        assertEquals("sv-1:3", datos("""{"data":{"sessionPinVersion":"sv-1:3","sessionHasPin":true}}""").sessionPinVersion?.content)
        assertEquals("3", datos("""{"data":{"sessionPinVersion":3}}""").sessionPinVersion?.content)
        assertNull(datos("""{"data":{"sessionPinVersion":null}}""").sessionPinVersion)
    }

    @Test fun `P1 un componente fallido que esta version no conoce deja la huella sin aplicar`() {
        assertTrue(algunComponenteFallo("""{"data":{"componentsStatus":{"receipt":"ok","sessionPin":"failed"}}}"""))
        assertFalse(algunComponenteFallo("""{"data":{"componentsStatus":{"receipt":"ok","plan":"not_applicable"}}}"""))
        assertFalse(algunComponenteFallo("""{"data":{}}"""))
        assertFalse(algunComponenteFallo("no es json"))
    }
}
