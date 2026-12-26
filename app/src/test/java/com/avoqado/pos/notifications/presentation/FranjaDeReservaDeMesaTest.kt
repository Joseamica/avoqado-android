package com.avoqado.pos.notifications.presentation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:9a208117:D1 · la franja no recorre la pantalla a media venta ni sale en un cobro. */
class FranjaDeReservaDeMesaTest {
    @Test
    fun `aparece solo con la caja libre`() {
        assertTrue(seVeLaFranja(seVeia = false, hayAviso = true, libre = true, cobrando = false))
        assertFalse(seVeLaFranja(seVeia = false, hayAviso = true, libre = false, cobrando = false))
        assertFalse(seVeLaFranja(seVeia = false, hayAviso = false, libre = true, cobrando = false))
    }

    @Test
    fun `ya puesta no brinca al empezar una venta, y un cobro la esconde`() {
        assertTrue(seVeLaFranja(seVeia = true, hayAviso = true, libre = false, cobrando = false))
        assertFalse(seVeLaFranja(seVeia = true, hayAviso = true, libre = true, cobrando = true))
    }
}
