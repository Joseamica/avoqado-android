package com.avoqado.pos.tables.presentation

import com.avoqado.pos.payment.data.model.OrderPromotionData
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:eee2741e:D2: la precuenta y el ticket de la mesa dicen el nombre del combo, como el ticket del cobro. La pantalla no cambia. */
class RenglonesDelPapelTest {
    private fun pieza(nombre: String, total: Double, combo: String?) =
        OrderDetailItem(id = nombre + combo, productName = nombre, unitPrice = 50.0, total = total, orderPromotionId = combo)

    private val cuenta = OrderDetail(
        id = "o1",
        items = listOf(pieza("Café", 40.0, "op1"), pieza("Agua", 20.0, null), pieza("Pan", 40.0, "op1"), pieza("Café", 40.0, "op2")),
        promotions = listOf(OrderPromotionData(id = "op1", name = "Combo Desayuno"), OrderPromotionData(id = "op2", name = "Combo Café")),
    )

    @Test
    fun `cada combo sale con su nombre y su precio, y la suma no cambia`() {
        val papel = renglonesDelPapel(cuenta)
        assertEquals(
            listOf("Combo Desayuno" to 8000, "Café" to 0, "Pan" to 0, "Agua" to 2000, "Combo Café" to 4000, "Café" to 0),
            papel.map { it.name to it.totalPrice },
        )
        assertEquals(renglonesDePreCuenta(cuenta.items).sumOf { it.totalPrice }, papel.sumOf { it.totalPrice })
    }

    @Test
    fun `una pieza regalada lo dice junto a su nombre`() {
        val papel = renglonesDelPapel(cuenta.copy(items = cuenta.items.map { if (it.productName == "Pan") it.copy(isCortesia = true, total = 0.0) else it }))
        assertEquals(listOf("Combo Desayuno" to 4000, "Café" to 0, "Pan (Cortesía)" to 0), papel.take(3).map { it.name to it.totalPrice })
    }

    @Test
    fun `sin los nombres del servidor queda como antes`() {
        assertEquals(renglonesDePreCuenta(cuenta.items), renglonesDelPapel(cuenta.copy(promotions = emptyList())))
    }
}
