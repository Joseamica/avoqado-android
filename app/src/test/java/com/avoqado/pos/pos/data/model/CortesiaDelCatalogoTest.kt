package com.avoqado.pos.pos.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:a3cf9914:D14: una cortesía del catálogo (`COMP`) regala lo que queda de la cuenta, como en el SERVIDOR
 * (`calculateDiscountPesos`: `COMP` = 100 % de la base, luego el tope). Su `value` guardado no son pesos: el DASHBOARD la crea con
 * 100 y al editarla puede quedar con 0 o con el importe de un fijo anterior.
 */
class CortesiaDelCatalogoTest {
    private fun cortesia(valor: Double, tope: Double? = null) =
        Discount(id = "c", name = "Cortesía de la casa", value = valor, type = "COMP", maxDiscountAmount = tope)

    @Test fun `en Disponibles una cortesia dice toda la cuenta, no su valor guardado`() {
        assertEquals("Cortesía · toda la cuenta", cortesia(100.0).valorEnDisponibles)
        assertEquals("Cortesía · toda la cuenta", cortesia(0.0).valorEnDisponibles)
        assertEquals("Cortesía · toda la cuenta", cortesia(150.0).valorEnDisponibles)
    }

    @Test fun `en Disponibles una cortesia con tope dice hasta cuanto regala`() =
        assertEquals("Cortesía · hasta $200.00", cortesia(100.0, tope = 200.0).valorEnDisponibles)

    @Test fun `en Disponibles un porcentaje y un fijo siguen igual`() {
        assertEquals("10%", Discount(id = "p", name = "p", value = 10.0, type = "PERCENTAGE").valorEnDisponibles)
        assertEquals("$100.00", Discount(id = "f", name = "f", value = 100.0, type = "FIXED_AMOUNT").valorEnDisponibles)
    }

    @Test fun `en Mostrador una cortesia guardada con 0 regala la cuenta entera`() =
        assertEquals(50000, cortesia(0.0).calculateDiscount(50000))

    @Test fun `en Mostrador una cortesia guardada con 100 pesos regala la cuenta entera`() =
        assertEquals(50000, cortesia(100.0).calculateDiscount(50000))

    @Test fun `una cortesia respeta el tope del catalogo, como el SERVIDOR`() =
        assertEquals(20000, cortesia(0.0, tope = 200.0).calculateDiscount(50000))

    @Test fun `el valor que se ve de una cortesia es 100 por ciento aunque se haya guardado 0`() =
        assertEquals("100%", cortesia(0.0).displayValue)
}
