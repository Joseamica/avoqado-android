package com.avoqado.pos.tables.presentation

import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:39c8d06e:D1 (D3, 9-dic): la TPV le puso un descuento a la cuenta abierta y la tablet seguía en «Pagar $109.50». La cuenta abierta
 * se relee sola sólo cuando el SERVIDOR la tiene distinta de la que se ve; igual, no se relee (no parpadea).
 */
class CuentaCambiadaEnOtroAparatoTest {

    private val vista = OrderDetail(id = "o1", total = 109.50, discountAmount = 109.50,
        discounts = listOf(AppliedOrderDiscount(id = "d1", name = "50 % de la cuenta", amount = 109.50)))

    @Test
    fun `D1 un descuento puesto desde otra caja hace releer la cuenta`() {
        val conOtroDescuento = vista.copy(total = 33.90, discountAmount = 185.10,
            discounts = vista.discounts + AppliedOrderDiscount(id = "d2", name = "80 % pizza", amount = 75.60))
        assertTrue(cuentaCambioEnOtroAparato(vista, conOtroDescuento))
    }

    @Test
    fun `D1 la misma cuenta sin cambios no se relee`() {
        assertFalse(cuentaCambioEnOtroAparato(vista, vista.copy()))
    }

    @Test
    fun `D1 sin respuesta, sin cuenta en pantalla u otra cuenta no se relee`() {
        assertFalse(cuentaCambioEnOtroAparato(vista, null))
        assertFalse(cuentaCambioEnOtroAparato(null, vista))
        assertFalse(cuentaCambioEnOtroAparato(vista, vista.copy(id = "o2", total = 1.0)))
    }
}
