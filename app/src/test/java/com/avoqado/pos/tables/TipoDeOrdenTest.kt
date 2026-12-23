package com.avoqado.pos.tables

import com.avoqado.pos.orders.data.model.OrderType
import com.avoqado.pos.tables.presentation.FULFILLMENT_OPTIONS
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:7192648a:D2 y D3: una sola palabra para la venta que se entrega ahí mismo, que le quede a los 30+ giros. */
class TipoDeOrdenTest {
    @Test
    fun `Cuentas, el carrito y el ticket dicen lo mismo de cada tipo`() {
        OrderType.entries.forEach { assertEquals(it.name, etiquetaDelTipoDeOrden(null, it.name), it.label) }
        assertEquals(OrderType.entries.map { it.name to it.label }, FULFILLMENT_OPTIONS)
    }

    @Test
    fun `lo que se entrega ahi mismo dice En el local, tambien sin tipo o con uno desconocido`() {
        listOf("DINE_IN", null, "", "TIPO_NUEVO").forEach { assertEquals("$it", "En el local", etiquetaDelTipoDeOrden(null, it)) }
    }

    @Test
    fun `una mesa sigue diciendo cual, y ninguna etiqueta es de un solo giro`() {
        assertEquals("Mesa 5", etiquetaDelTipoDeOrden("5", "DINE_IN"))
        assertTrue(FULFILLMENT_OPTIONS.none { (_, texto) -> listOf("tienda", "comer", "pickup").any { texto.contains(it, ignoreCase = true) } })
    }
}
