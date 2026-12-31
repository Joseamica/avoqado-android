package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.AppliedServiceCharge
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.presentation.tresConDiezMenos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:3d4be3d8:D3 · Un descuento de un solo producto ya va en lo que paga ese producto: no impide separar ni cobrar sin internet. */
class SepararCuentaAutomaticoTest {
    private val limonada = OrderDetailItem("i1", "p1", "Limonada", 1, 100.0, 100.0, parteCents = 8000)
    private val agua = OrderDetailItem("i2", "p2", "Agua", 1, 30.0, 30.0, parteCents = 3000)
    /** «Por sincronizar»: su importe ya es el rebajado ($50 − $10). */
    private val cafe = OrderDetailItem("sync:ronda:0", "p3", "Café", 1, 50.0, 40.0)
    private val horaFeliz = AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1")
    private val deLaCuenta = AppliedOrderDiscount("d2", "10 %", 11.0)
    private fun cuenta(vararg descuentos: AppliedOrderDiscount, rebajado: Double = descuentos.sumOf { it.amount }) = OrderDetail(id = "o1",
        subtotal = 130.0, total = 130.0 - rebajado, discountAmount = rebajado, discounts = descuentos.toList(), items = listOf(limonada, agua))

    @Test fun `solo cuentan los que dicen su renglon y suman lo rebajado`() {
        assertTrue(cuenta().soloDescuentosDeRenglon())
        assertTrue(cuenta(horaFeliz).soloDescuentosDeRenglon())
        assertTrue("al centavo", cuenta(horaFeliz.copy(amount = 0.1), horaFeliz.copy(id = "d3", amount = 0.2, itemId = "i2")).soloDescuentosDeRenglon())
        assertFalse("uno de toda la cuenta", cuenta(horaFeliz, deLaCuenta).soloDescuentosDeRenglon())
        assertFalse("un SERVIDOR anterior no dice el renglón", cuenta(horaFeliz.copy(itemId = null)).soloDescuentosDeRenglon())
        assertFalse("falta uno por nombrar", cuenta(horaFeliz, rebajado = 25.0).soloDescuentosDeRenglon())
        assertFalse("rebajado sin decir por qué", cuenta(rebajado = 20.0).soloDescuentosDeRenglon())
    }

    @Test fun `con ellos la cuenta no tiene ajustes y una ronda por sincronizar vale lo que se ve`() {
        assertTrue(cuenta(horaFeliz).sinAjustes())
        assertEquals(4000, cuenta(horaFeliz).parteDe(cafe))
        assertFalse(cuenta(horaFeliz, deLaCuenta).sinAjustes())
        assertNull("como hoy: nunca se estima", cuenta(horaFeliz, deLaCuenta).parteDe(cafe))
        assertFalse("un cargo sigue siendo un ajuste", cuenta(horaFeliz).copy(serviceChargeAmount = 11.0,
            serviceCharges = listOf(AppliedServiceCharge("s1", name = "Servicio", amount = 11.0))).sinAjustes())
    }

    @Test fun `cada cuenta se queda con el descuento de sus productos y con los de toda la cuenta, en ceros`() {
        val conLimonada = soloEstos(cuenta(horaFeliz), listOf(limonada))
        assertEquals(listOf("d1" to 0.0), conLimonada.discounts.map { it.id to it.amount })
        assertEquals(80.0, conLimonada.total, 0.0)
        assertFalse(conLimonada.importePorConfirmar)

        val sinElla = soloEstos(cuenta(horaFeliz), listOf(agua, cafe))
        assertTrue("el de la limonada no es suyo", sinElla.discounts.isEmpty())
        assertEquals(70.0, sinElla.total, 0.0)

        assertEquals(listOf("d2"), soloEstos(cuenta(horaFeliz, deLaCuenta), listOf(agua)).discounts.map { it.id })
    }

    /** hz:2eb4740a:D14 · Los mismos 3 cafés con «$10 menos», ya en el SERVIDOR y todavía por sincronizar: $120 en las dos. */
    @Test fun `P1 un monto en 3 piezas se separa en 120, enviado o por sincronizar`() {
        val rebajado = tresConDiezMenos.totalPrice
        val enviados = OrderDetailItem("i3", "cafe", "Café", 3, 50.0, 150.0, parteCents = rebajado)
        val porSincronizar = OrderDetailItem("sync:ronda:1", "cafe", "Café", 3, 50.0, rebajado / 100.0)
        val original = cuenta(horaFeliz, AppliedOrderDiscount("d3", "Promo de la tarde", tresConDiezMenos.itemDiscountCents / 100.0, itemId = "i3"))
            .let { it.copy(subtotal = 280.0, total = 230.0, items = it.items + enviados) }
        assertTrue(original.sinAjustes())
        assertEquals(listOf(12000, 12000), listOf(enviados, porSincronizar).map(original::parteDe))

        val nueva = soloEstos(original, listOf(enviados))
        assertEquals(120.0, nueva.total, 0.0)
        assertEquals("la Hora feliz se queda con la limonada", listOf("d3"), nueva.discounts.map { it.id })
        assertEquals("$80 de limonada y $30 de agua", 110.0, soloEstos(original, listOf(limonada, agua)).total, 0.0)
    }

    @Test fun `lo que se separa otra vez sigue sin ajustes`() {
        val primera = soloEstos(cuenta(horaFeliz), listOf(limonada, agua))
        assertTrue(primera.sinAjustes())
        assertEquals(4000, primera.parteDe(cafe))
        assertFalse("la que traía uno de cuenta sigue con ajustes", soloEstos(cuenta(horaFeliz, deLaCuenta), listOf(agua)).sinAjustes())
    }
}
