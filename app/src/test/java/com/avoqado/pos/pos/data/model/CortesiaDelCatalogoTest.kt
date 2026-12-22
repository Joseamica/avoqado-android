package com.avoqado.pos.pos.data.model

import com.avoqado.pos.pos.presentation.cart.DESCUENTO_DEL_CLIENTE_SOURCE
import com.avoqado.pos.pos.presentation.cart.descuentoDeCuentaRestaurado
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

    // Codex r1 #1: el DUEÑO convierte el descuento en cortesía mientras un carrito guardado lo trae puesto (mismo id, tipo nuevo).

    private val fijoDe50 = Discount(id = "c", name = "Vecina", value = 50.0, type = "FIXED_AMOUNT")

    private fun rebajaAlRestaurar(guardado: Discount, vivo: Discount) =
        descuentoDeCuentaRestaurado(guardado, mapOf("c" to vivo))?.calculateDiscount(30000)

    @Test fun `al restaurar un carrito, el descuento de la ficha del cliente no se vuelve una cortesia`() =
        assertEquals(5000, rebajaAlRestaurar(fijoDe50.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE), vivo = cortesia(50.0, tope = 200.0)))

    @Test fun `al restaurar un carrito, una cortesia de una sola categoria no regala toda la cuenta`() =
        assertEquals(5000, rebajaAlRestaurar(fijoDe50, vivo = cortesia(50.0).copy(scope = "CATEGORY")))

    @Test fun `al restaurar un carrito, el del catalogo que ya es cortesia de toda la cuenta si la toma (D13)`() =
        assertEquals(30000, rebajaAlRestaurar(fijoDe50, vivo = cortesia(50.0)))
}
