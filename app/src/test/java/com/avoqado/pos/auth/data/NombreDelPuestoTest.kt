package com.avoqado.pos.auth.data

import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.timeclock.data.model.StaffIdentifyResponse
import com.avoqado.pos.timeclock.data.model.toStaffDataOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:2d212ea6:D3: la caja dice el puesto como lo llama el negocio («Recepcionista»), no «Cajero». El SERVIDOR lo manda al entrar y la
 * app lo tiraba. Vive en la lista de sucursales guardada, así que sin internet se sigue viendo.
 */
class NombreDelPuestoTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun delServidor(id: String, rol: String, nombre: String?) = json.decodeFromString<VenueData>(
        """{"id":"$id","name":"Local $id","role":"$rol"${nombre?.let { ""","roleDisplayName":"$it"""" }.orEmpty()}}""",
    ).toStoredVenue()

    private fun entrar(sucursales: List<StoredVenue>) = VerificadorDePinTest.AlmacenDePrueba.nuevo().first.also { s ->
        assertTrue(s.guardarSucursales(sucursales, conPin = false))
        val v = sucursales.first()
        assertTrue(s.saveLogin("staff-1", "a@x.com", "Ana", null, v.id, v.name, null, v.role, "t", "r"))
    }

    @Test fun `el nombre que manda el SERVIDOR al entrar queda guardado y cambia con la sucursal`() {
        val centro = delServidor("centro", "CASHIER", "Recepcionista")
        val norte = delServidor("norte", "CASHIER", "Taquillero")
        val s = entrar(listOf(centro, norte))
        assertEquals("Recepcionista", s.nombreDelPuesto)
        assertEquals("Recepcionista", centro.displayRole)

        assertTrue(s.switchVenue(s.venuesList.first { it.id == "norte" }))
        assertEquals("Taquillero", s.nombreDelPuesto)
        assertEquals("lo que la app decide sigue saliendo de la clave", "CASHIER", s.userRole)
    }

    @Test fun `con un servidor viejo o una sesion de antes se usa la lista de siempre`() {
        val viejo = delServidor("centro", "CASHIER", null)
        assertNull(entrar(listOf(viejo)).nombreDelPuesto)
        assertEquals("Cajero", viejo.displayRole)
        assertEquals("Cajero", viejo.copy(roleDisplayName = " ").displayRole)
    }

    @Test fun `si la clave del puesto ya no es la de la lista, no se pinta el nombre de otro puesto`() {
        val s = entrar(listOf(delServidor("centro", "CASHIER", "Recepcionista")))
        assertTrue(s.saveLogin("staff-2", "b@x.com", "Beto", null, "centro", "Local centro", null, "MANAGER", "t2", "r2"))
        assertNull(s.nombreDelPuesto)
    }

    @Test fun `una caja que no cierra sesion pone al dia el nombre, sin tocar otra sesion, otra sucursal ni otro puesto`() {
        val s = entrar(listOf(delServidor("centro", "CASHIER", null), delServidor("norte", "CASHIER", "Taquillero")))
        s.guardarNombreDelPuestoSi(s.generacion - 1, "centro", "CASHIER", "De otra sesion")
        s.guardarNombreDelPuestoSi(s.generacion, "norte", "CASHIER", "De otra sucursal")
        s.guardarNombreDelPuestoSi(s.generacion, "centro", "MANAGER", "Coordinadora")
        s.guardarNombreDelPuestoSi(s.generacion, "centro", "CASHIER", " ")
        assertNull(s.nombreDelPuesto)

        s.guardarNombreDelPuestoSi(s.generacion, "centro", "CASHIER", "Recepcionista")
        assertEquals("Recepcionista", s.nombreDelPuesto)
        assertEquals("Taquillero", s.venuesList.first { it.id == "norte" }.roleDisplayName)
    }

    @Test fun `el checador recibe el nombre del puesto`() {
        fun persona(extra: String) = json.decodeFromString<StaffIdentifyResponse>(
            """{"success":true,"staff":{"id":"s","firstName":"Ana","lastName":"Ruiz","role":"CASHIER"$extra}}""",
        ).toStaffDataOrNull()
        assertEquals("Recepcionista", persona(""","roleDisplayName":"Recepcionista"""")?.roleDisplayName)
        assertNull(persona("")?.roleDisplayName)
    }
}
