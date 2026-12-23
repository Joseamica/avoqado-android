package com.avoqado.pos.core.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class LlavesDeCuentaTest {
    private val id = "cabcdefghijklmnopqrstuvwx"

    @Test
    fun `cancelar arma la llave exacta del servidor`() {
        assertEquals("cuenta:cancelar:$id", LlavesDeCuenta.cancelar(id))
    }

    @Test
    fun `regresarSaldo lleva el tope en centavos sin relleno`() {
        assertEquals("cuenta:regresar-saldo-y-cancelar:$id:15000", LlavesDeCuenta.regresarSaldo(id, 15000))
        assertEquals("cuenta:regresar-saldo-y-cancelar:$id:0", LlavesDeCuenta.regresarSaldo(id, 0))
    }

    @Test
    fun `regresarSaldo aguanta 10 digitos`() {
        assertEquals("cuenta:regresar-saldo-y-cancelar:$id:9999999999", LlavesDeCuenta.regresarSaldo(id, 9_999_999_999))
    }

    @Test
    fun `textoDeRegreso dice el mismo tope que la llave`() {
        assertEquals("Regresar hasta \$150.00 a las tarjetas de regalo y cancelar la cuenta", LlavesDeCuenta.textoDeRegreso(15000))
        assertEquals(
            "Regresar hasta \$99,999,999.99 a las tarjetas de regalo y cancelar la cuenta",
            LlavesDeCuenta.textoDeRegreso(9_999_999_999),
        )
    }
}
