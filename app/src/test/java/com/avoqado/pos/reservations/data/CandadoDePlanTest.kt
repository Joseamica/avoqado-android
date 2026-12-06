package com.avoqado.pos.reservations.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D3 (hz:3306cf47:D3): un 403 del candado de plan no se dice como falta de permiso. */
class CandadoDePlanTest {

    @Test
    fun `el 403 de prueba vencida es candado de plan`() {
        assertTrue(esCandadoDePlan("""{"error":"Feature trial expired","message":"Your trial…","featureCode":"RESERVATIONS","trialExpired":true}"""))
    }

    @Test
    fun `el 403 de permisos, un cuerpo vacio o HTML no lo son`() {
        assertFalse(esCandadoDePlan("""{"error":"Forbidden","message":"Insufficient permissions"}"""))
        assertFalse(esCandadoDePlan(""))
        assertFalse(esCandadoDePlan("<html>403</html>"))
    }
}
