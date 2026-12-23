package com.avoqado.pos.payment

import com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:52819893:D4: el aviso del cambio vive por cuenta (sucursal + orden) y sólo en memoria. */
class AvisosDeCambioDeMesaTest {
    private val primero = CambioDeMesa("p-1", 1_000, 4_000, 5_000)
    private val segundo = CambioDeMesa("p-2", 2_000, 8_000, 10_000)

    @Test fun `uno por pago, por cuenta, y Listo quita solo los entregados`() {
        val avisos = AvisosDeCambioDeMesa()
        avisos.anotar("venue-1", "orden-1", primero)
        avisos.anotar("venue-1", "orden-1", segundo)
        avisos.anotar("venue-1", "orden-1", primero.copy(cents = 1_500))
        assertEquals(listOf(primero.copy(cents = 1_500), segundo), avisos.leer("venue-1", "orden-1"))
        // La misma orden en otra sucursal es otra cuenta.
        assertTrue(avisos.leer("venue-2", "orden-1").isEmpty())

        avisos.quitar("venue-1", "orden-1", setOf("p-1"))
        assertEquals(listOf(segundo), avisos.leer("venue-1", "orden-1"))
    }

    @Test fun `cerrar sesion vacia todas las cuentas`() {
        val avisos = AvisosDeCambioDeMesa()
        avisos.anotar("venue-1", "orden-1", primero)
        avisos.anotar("venue-1", "orden-2", segundo)
        avisos.vaciar()
        assertTrue(avisos.leer("venue-1", "orden-1").isEmpty())
        assertTrue(avisos.leer("venue-1", "orden-2").isEmpty())
    }
}
