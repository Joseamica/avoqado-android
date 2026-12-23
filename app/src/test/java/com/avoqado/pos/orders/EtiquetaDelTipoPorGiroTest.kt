package com.avoqado.pos.orders

import com.avoqado.pos.orders.data.model.OrderType
import com.avoqado.pos.orders.data.model.etiquetaPara
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:7192648a:D2: la cuenta de una estética o de una tienda no puede decir «Para comer aquí». */
class EtiquetaDelTipoPorGiroTest {
    @Test
    fun `donde se come sigue diciendo Para comer aqui`() {
        listOf("RESTAURANT", "BAR", "CAFE", "BAKERY", "FOOD_TRUCK", "FAST_FOOD", "CATERING", "CLOUD_KITCHEN", "HOTEL_RESTAURANT", " restaurant ")
            .forEach { assertEquals(it, "Para comer aquí", OrderType.DINE_IN.etiquetaPara(it)) }
    }

    @Test
    fun `en los demas giros dice lo mismo que el carrito y el ticket`() {
        listOf("SALON", "SPA", "CLINIC", "FITNESS", "VETERINARY", "RETAIL_STORE", "CLOTHING", "CINEMA", "OTHER", "GIRO_NUEVO", "", null)
            .forEach { assertEquals("$it", "En tienda", OrderType.DINE_IN.etiquetaPara(it)) }
    }

    @Test
    fun `los otros tipos no cambian con el giro`() {
        listOf("SALON", "RESTAURANT", null).forEach {
            assertEquals("Para llevar", OrderType.TAKEOUT.etiquetaPara(it))
            assertEquals("Entrega", OrderType.DELIVERY.etiquetaPara(it))
            assertEquals("Recoger", OrderType.PICKUP.etiquetaPara(it))
        }
    }
}
