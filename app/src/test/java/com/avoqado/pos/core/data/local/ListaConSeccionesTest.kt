package com.avoqado.pos.core.data.local

import com.avoqado.pos.bloqueo.VerificadorDePinTest.AlmacenDePrueba
import com.avoqado.pos.bloqueo.VerificadorDePinTest.Companion.jwt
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
}
