package com.avoqado.pos.pos.data.model

import com.avoqado.pos.pos.presentation.cart.DESCUENTO_DEL_CLIENTE_SOURCE
import com.avoqado.pos.pos.presentation.cart.descuentoDeCuentaRestaurado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    // Codex r1 #1, r2 y r3: el DUEÑO cambia el descuento en el panel mientras un carrito guardado lo trae puesto (mismo id). Restaurar nunca
    // convierte en cortesía lo que no lo era: nadie la eligió, y a la clienta ya se le dijo ese total. En lo demás manda el de hoy (D13).

    private val fijoDe50 = Discount(id = "c", name = "Vecina", value = 50.0, type = "FIXED_AMOUNT")

    private fun alRestaurar(guardado: Discount, vivo: Discount?) =
        descuentoDeCuentaRestaurado(guardado, listOfNotNull(vivo).associateBy { it.id })!!

    @Test fun `al restaurar un carrito, el descuento que se volvio cortesia se queda como se guardo`() =
        listOf(
            "el que puso la cajera" to alRestaurar(fijoDe50, vivo = cortesia(50.0)),
            "el de la ficha del cliente" to alRestaurar(fijoDe50.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE), vivo = cortesia(50.0, tope = 200.0)),
            "hoy es cortesia de una categoria" to alRestaurar(fijoDe50, vivo = cortesia(50.0).copy(scope = "CATEGORY")),
        ).forEach { (caso, vuelve) -> assertEquals(caso, 5000, vuelve.calculateDiscount(30000)) }

    @Test fun `al restaurar un carrito, el que pedia aprobacion y hoy es cortesia ya no la pide, como el SERVIDOR`() {
        val pedia = fijoDe50.copy(requiresApproval = true)
        assertFalse(alRestaurar(pedia, vivo = cortesia(50.0).copy(requiresApproval = true)).pideAprobacion)
        assertTrue("sigue igual en el panel: la sigue pidiendo", alRestaurar(pedia, vivo = pedia).pideAprobacion)
    }

    @Test fun `al restaurar un carrito, una cortesia que dejo de serlo toma el de hoy, con su aprobacion`() {
        val vuelve = alRestaurar(cortesia(0.0, tope = 200.0), vivo = fijoDe50.copy(requiresApproval = true))
        assertEquals(5000, vuelve.calculateDiscount(30000))
        assertTrue(vuelve.pideAprobacion)
    }

    @Test fun `al restaurar un carrito, una cortesia que ya lo era toma el maximo de hoy`() =
        assertEquals(20000, alRestaurar(cortesia(0.0), vivo = cortesia(50.0, tope = 200.0)).calculateDiscount(30000))

    @Test fun `la caja no ofrece un descuento con un alcance que no conoce`() {
        assertFalse(cortesia(0.0).copy(scope = "MODIFIER").seOfreceEnCaja)
        listOf("ORDER", "ITEM", "CATEGORY").forEach { assertTrue(it, cortesia(0.0).copy(scope = it).seOfreceEnCaja) }
    }
}
