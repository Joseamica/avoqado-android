package com.avoqado.pos.payment

import com.avoqado.pos.payment.presentation.montoEditable
import com.avoqado.pos.payment.presentation.montoValidoParaCobrar
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PagoMixtoPantallaTest {
    @Test fun `editar requiere pago mixto disponible y un saldo positivo`() {
        assertFalse(montoEditable(disponible = false, montoCents = 60_000, porPagarCents = 60_000))
        assertFalse(montoEditable(disponible = true, montoCents = 0, porPagarCents = 0))
        assertTrue(montoEditable(disponible = true, montoCents = 60_000, porPagarCents = 60_000))
    }

    @Test fun `borrar el monto o exceder el saldo permite corregirlo sin habilitar el pago`() {
        for (monto in listOf(0, 60_001)) {
            assertTrue(montoEditable(disponible = true, montoCents = monto, porPagarCents = 60_000))
            assertFalse(montoValidoParaCobrar(monto, porPagarCents = 60_000))
        }
        assertTrue(montoValidoParaCobrar(1, porPagarCents = 60_000))
        assertTrue(montoValidoParaCobrar(60_000, porPagarCents = 60_000))
    }
}
