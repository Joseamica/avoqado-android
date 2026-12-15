package com.avoqado.pos.core.data.local

import com.avoqado.pos.bloqueo.VerificadorDePinTest.AlmacenDePrueba
import com.avoqado.pos.bloqueo.VerificadorDePinTest.Companion.jwt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D28 (4c): la marca «lista con secciones» dice si la lista de permisos guardada la escribió una app que ya lee las
 * casillas de las secciones del POS. Sin ella, Inventario, Ventas y Caja deciden por puesto (`SeccionesDelPosTest`).
 */
class ListaConSeccionesTest {

    private fun entrar(s: SecureStorage) =
        s.saveLogin("ana", "a@x", "Ana", null, "v1", "Local", null, "CASHIER", jwt("""{"sub":"ana","sid":"sid-1"}"""), "r1",
            venuePermissions = listOf("cash-drawer:pos-section"), permisosVigentes = true)

    @Test
    fun `entrar la prende y cerrar sesion la borra`() {
        val (s, _) = AlmacenDePrueba.nuevo()
        assertFalse("sin sesión no hay marca", s.listaConSecciones)
        entrar(s)
        assertTrue(s.listaConSecciones)
        s.clearSession()
        assertFalse(s.listaConSecciones)
    }

    @Test
    fun `cambiar a una sucursal guardada por la app de antes la apaga y a una guardada por esta la prende`() {
        val (s, _) = AlmacenDePrueba.nuevo()
        entrar(s)
        s.switchVenue(StoredVenue(id = "v2", name = "Guardada antes", permissions = listOf("payments:read"), permisosVigentes = true))
        assertFalse("la sucursal guardada antes de 4c decide por puesto", s.listaConSecciones)
        s.switchVenue(StoredVenue(id = "v3", name = "Guardada hoy", permisosVigentes = true, listaConSecciones = true))
        assertTrue(s.listaConSecciones)
    }

    @Test
    fun `cambiar de sucursal escribe sucursal, puesto, lista y marcas de una vez (Codex r2 #3)`() {
        val escrituras = mutableListOf<Map<String, String?>>()
        val (s, _) = AlmacenDePrueba.nuevo(escrituras)
        entrar(s)
        escrituras.clear()
        s.switchVenue(
            StoredVenue(id = "v2", name = "B", role = "WAITER", permissions = listOf("orders:read"), permisosVigentes = true, listaConSecciones = true),
        )
        // Un apagón puede dejar en el disco cualquiera de estas escrituras: ninguna mezcla la sucursal de una con la lista de otra.
        val antes = listOf("v1", "CASHIER", """["cash-drawer:pos-section"]""", "true")
        val despues = listOf("v2", "WAITER", """["orders:read"]""", "true")
        assertTrue("no se escribió nada", escrituras.isNotEmpty())
        for (w in escrituras) {
            val foto = listOf(w["venueId"], w["userRole"], w["venuePermissions"], w["listaConSecciones"])
            assertTrue("escritura a medias: $foto", foto == antes || foto == despues)
        }
    }

    @Test
    fun `los permisos de la sesion que manda el servidor la prenden aunque la lista sea la misma`() {
        val (s, values) = AlmacenDePrueba.nuevo()
        entrar(s)
        values.remove("listaConSecciones")   // como una lista que guardó la app de antes
        assertFalse(s.listaConSecciones)
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "v1", listOf("cash-drawer:pos-section")))
        assertTrue(s.listaConSecciones)
    }

    /**
     * Codex 4c r3 #3: refrescar los permisos escribe la lista de la sesión y la copia de la sucursal (la que instala «Cambiar de sucursal»
     * sin red) en UNA escritura. Un apagón deja las dos viejas o las dos nuevas: nunca la sesión con «Caja» y la copia sin ella.
     */
    @Test
    fun `P1 la lista de la sesion y la copia de la sucursal se guardan juntas`() {
        val escrituras = mutableListOf<Map<String, String?>>()
        val (s, _) = AlmacenDePrueba.nuevo(escrituras)
        entrar(s)
        s.venuesList = listOf(
            StoredVenue(id = "v1", name = "Local", role = "CASHIER", permissions = listOf("cash-drawer:pos-section"), permisosVigentes = true, listaConSecciones = true),
            StoredVenue(id = "v2", name = "Otra", role = "CASHIER", permissions = listOf("cash-drawer:pos-section"), permisosVigentes = true, listaConSecciones = true),
        )
        escrituras.clear()

        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "v1", listOf("payments:read")))

        assertEquals(listOf("payments:read"), s.venuePermissions)
        assertEquals(listOf("payments:read"), s.venuesList.first { it.id == "v1" }.permissions)
        assertEquals("la copia de la otra sucursal no se toca", listOf("cash-drawer:pos-section"), s.venuesList.first { it.id == "v2" }.permissions)
        assertTrue("no se escribió nada", escrituras.isNotEmpty())
        for (w in escrituras) {
            val sesionNueva = w["venuePermissions"] == """["payments:read"]"""
            val copiaNueva = w["venuesList"]?.contains("payments:read") == true
            assertEquals("escritura a medias (sesión nueva=$sesionNueva, copia nueva=$copiaNueva)", sesionNueva, copiaNueva)
        }
    }

    /** Codex 4c r3 #4: si el disco no guarda el cambio de sucursal (WINDOWS regresa la memoria), el cambio no sigue: se queda en la de antes. */
    @Test
    fun `P1 si el disco no guarda el cambio de sucursal no se da por hecho`() {
        var discoLleno = false
        val (s, _) = AlmacenDePrueba.nuevo(fallaElCommit = { discoLleno })
        entrar(s)
        val sello = s.generacion
        discoLleno = true

        assertFalse(s.switchVenue(StoredVenue(id = "v2", name = "B", role = "WAITER", permissions = listOf("orders:read"))))

        assertEquals("v1", s.venueId)
        assertEquals("CASHIER", s.userRole)
        assertEquals(listOf("cash-drawer:pos-section"), s.venuePermissions)
        assertEquals("las respuestas en vuelo de la sucursal de antes siguen valiendo", sello, s.generacion)
    }

    /** Codex 4c r3 #4: en ANDROID el `commit` que falla deja la sucursal nueva en memoria aunque el disco siga en la de antes: se regresa. */
    @Test
    fun `P1 si el disco no guarda el cambio de sucursal en ANDROID la memoria vuelve a la de antes`() {
        var discoLleno = false
        val (s, _) = AlmacenDePrueba.nuevo(fallaElCommit = { discoLleno }, comoAndroid = true)
        entrar(s)
        val sello = s.generacion
        discoLleno = true

        assertFalse(s.switchVenue(StoredVenue(id = "v2", name = "B", role = "WAITER", permissions = listOf("orders:read"))))

        assertEquals("v1", s.venueId)
        assertEquals("Local", s.venueName)
        assertEquals("CASHIER", s.userRole)
        assertEquals(listOf("cash-drawer:pos-section"), s.venuePermissions)
        assertTrue(s.listaDePermisosVigente)
        assertTrue(s.listaConSecciones)
        assertEquals(sello, s.generacion)
    }
}
