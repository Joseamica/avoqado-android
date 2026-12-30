package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.StoredVenue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:15ec4b14:D12: tras «Cambiar usuario», «Sucursal» se apagaba sin decir por qué: con PIN sólo se abre la sucursal de la caja. */
class SucursalConPinTest {
    private val s = VerificadorDePinTest.AlmacenDePrueba.nuevo().first

    @Test fun `sabe si quien esta entro con PIN o con correo, venga quien venga antes`() {
        val centro = listOf(StoredVenue(id = "centro", name = "Centro"))
        assertFalse("una sesión de antes de esta versión no explica nada", s.entroConPin)
        assertTrue(s.guardarSucursales(centro, conPin = true))
        assertTrue(s.entroConPin)
        assertTrue(s.guardarSucursales(centro, conPin = false))
        assertFalse("con correo, aunque sólo tenga una sucursal", s.entroConPin)
        assertTrue(s.guardarSucursales(centro, conPin = true))
        assertTrue(s.entroConPin)
    }
}
