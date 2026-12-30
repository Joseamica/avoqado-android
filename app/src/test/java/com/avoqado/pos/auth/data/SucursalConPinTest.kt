package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.StoredVenue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:15ec4b14:D12: tras «Cambiar usuario», «Sucursal» se apagaba sin decir por qué: con PIN sólo se abre la sucursal de la caja. */
class SucursalConPinTest {
    private val centro = StoredVenue(id = "centro", name = "Centro")
    private val norte = StoredVenue(id = "norte", name = "Norte")
    private val s = VerificadorDePinTest.AlmacenDePrueba.nuevo().first

    /** El orden de la app: primero las sucursales, al final las llaves ([AuthRepository]). */
    private fun entrar(vararg sucursales: StoredVenue, conPin: Boolean = false) {
        assertTrue(s.guardarSucursales(sucursales.toList(), conPin))
        assertTrue(s.saveLogin("staff-1", "a@x.com", "Ana", null, sucursales[0].id, sucursales[0].name, null, "OWNER", "t", "r"))
    }

    @Test fun `si el negocio tiene varias y alguien entra con PIN, se explica hasta que alguien entre con correo`() {
        entrar(centro, norte)
        assertFalse("con correo se cambia tocando", s.pinDejoUnaSucursal)
        entrar(centro, conPin = true)
        assertTrue(s.pinDejoUnaSucursal)
        entrar(centro, conPin = true) // otra persona, también con PIN
        assertTrue(s.pinDejoUnaSucursal)

        s.clearSession()
        entrar(centro) // con su correo, quien sólo trabaja aquí
        assertFalse(s.pinDejoUnaSucursal)
        entrar(centro, conPin = true) // y encima de esa sesión la dueña, con su PIN (Codex r1 #5)
        assertTrue(s.pinDejoUnaSucursal)
    }

    @Test fun `una caja que se actualiza con la sesion abierta tambien lo sabe`() {
        s.venuesList = listOf(centro, norte)
        entrar(centro, conPin = true)
        assertTrue(s.pinDejoUnaSucursal)
    }

    @Test fun `en un negocio de una sola sucursal no se dice nada`() {
        entrar(centro)
        entrar(centro, conPin = true)
        assertFalse(s.pinDejoUnaSucursal)
    }

    @Test fun `tampoco si la caja viene de otro negocio que si tenia varias`() {
        entrar(centro, norte)
        s.clearSession()
        val sola = StoredVenue(id = "sola", name = "Sola")
        entrar(sola)
        entrar(sola, conPin = true)
        assertFalse(s.pinDejoUnaSucursal)
    }
}
