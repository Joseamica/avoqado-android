package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.SavedCartItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:3f9045b4:D2: un carrito guardado no recupera sin código un descuento al que el dueño le puso cupón después. */
class CarritoGuardadoConCuponTest {
    private val conCupon = Discount(id = "cmxd2cup000001wa5k0e16cr", name = "20 %", value = 20.0, soloConCupon = true)
    private val sinCupon = Discount(id = "cmxd2sin000001wa5k0e16cr", name = "5 %", value = 5.0)
    private val catalogo = listOf(conCupon, sinCupon).associateBy { it.id }

    @Test
    fun `P1 el descuento de cuenta que ya es de cupon no vuelve`() {
        assertNull(descuentoDeCuentaRestaurado(conCupon.copy(soloConCupon = false), catalogo))
    }

    @Test
    fun `el del cliente vuelve aunque tenga cupon - es suyo`() {
        val delCliente = conCupon.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE)
        assertEquals(conCupon.id, descuentoDeCuentaRestaurado(delCliente, catalogo)?.id)
    }

    @Test
    fun `uno sin cupon y uno puesto con su codigo vuelven como siempre`() {
        assertEquals(sinCupon.id, descuentoDeCuentaRestaurado(sinCupon, catalogo)?.id)
        val delCupon = Discount(id = "coupon_cup1", name = "20 % (D2QA)", value = 20.0, couponCode = "D2QA")
        assertEquals("D2QA", descuentoDeCuentaRestaurado(delCupon, catalogo)?.couponCode)
    }

    @Test
    fun `P1 el renglon pierde el descuento que ya es de cupon y conserva los demas`() {
        val renglon = SavedCartItem(productId = "p1", name = "Café", unitPrice = 3000, quantity = 1, itemDiscountId = conCupon.id,
            itemDiscountType = "PERCENTAGE", itemDiscountValue = 20.0, itemDiscountName = "20 %")
        val limpio = renglon.sinDescuentoQueYaEsDeCupon(catalogo)
        assertNull(limpio.itemDiscountId)
        assertNull(limpio.itemDiscountValue)
        val otro = renglon.copy(itemDiscountId = sinCupon.id)
        assertEquals(otro, otro.sinDescuentoQueYaEsDeCupon(catalogo))
    }
}
