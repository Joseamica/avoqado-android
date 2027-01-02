package com.avoqado.pos.payment

import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.data.model.OrderPromotionData
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.data.model.conSusCombos
import com.avoqado.pos.printing.data.model.ComboPrintLines
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:2d85d6fc:D21: «Ver productos» enseñaba un paquete de $160 como «Papas $41.29» y «Hamburguesa $118.71», sin su nombre. */
class RenglonesConSusCombosTest {
    private val paquete = ComboPrintLines.Tag("i1", "Paquete")
    private fun item(nombre: String, cents: Int, combo: ComboPrintLines.Tag? = null) = PaymentItem(nombre, 1, cents, cents, combo = combo)

    @Test
    fun `el paquete sale con su nombre, su precio y sus piezas, en el lugar de la primera`() {
        val lista = listOf(item("Agua", 2_000), item("Papas", 4_129, paquete), item("Café", 5_000), item("Hamburguesa", 11_871, paquete)).conSusCombos()

        assertEquals(listOf("Agua" to 2_000, "Paquete" to 16_000, "Café" to 5_000), lista.map { it.item.name to it.item.lineTotal })
        assertEquals(listOf(emptyList(), listOf("Papas", "Hamburguesa"), emptyList()), lista.map { r -> r.piezas.map { it.name } })
    }

    @Test
    fun `dos paquetes iguales son dos renglones, y dos productos iguales no se juntan`() {
        val otro = ComboPrintLines.Tag("i2", "Paquete")
        val lista = listOf(item("Papas", 4_000, paquete), item("Papas", 4_000, otro), item("Agua", 2_000), item("Agua", 2_000)).conSusCombos()

        assertEquals(listOf("Paquete", "Paquete", "Agua", "Agua"), lista.map { it.item.name })
    }

    /** La columna del cobro de una mesa lee sus renglones del GET del saldo, que perdía el paquete. */
    @Test
    fun `la cuenta de una mesa dice a que paquete pertenece cada pieza`() {
        val cuenta = requireNotNull(OrderDetail(
            id = "o1", status = "PENDING", paymentStatus = "PENDING", total = 160.0,
            items = listOf(
                OrderDetailItem(id = "a", productName = "Papas", quantity = 1, unitPrice = 49.0, total = 41.29, orderPromotionId = "promo-1"),
                OrderDetailItem(id = "b", productName = "Hamburguesa", quantity = 1, unitPrice = 129.0, total = 118.71, orderPromotionId = "promo-1"),
            ),
            promotions = listOf(OrderPromotionData(id = "promo-1", name = "Paquete")),
            preBillBalance = PreBillBalance(16_000, 0, 16_000, 0),
        ).comoEstadoDeLaCuenta())

        assertEquals(listOf("Paquete" to 16_000), cuenta.renglones.conSusCombos().map { it.item.name to it.item.lineTotal })
    }
}
