package com.avoqado.pos.tables

import com.avoqado.pos.orders.data.model.OrderType
import com.avoqado.pos.tables.presentation.FULFILLMENT_OPTIONS
import com.avoqado.pos.tables.presentation.etiquetaConTipo
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import com.avoqado.pos.tables.presentation.giroSinComida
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

    /** hz:0dc01bdd:D1: la cocina tiene que saber que se empaca; lo de siempre (en la mesa) no lo dice, como en Square. */
    @Test
    fun `D1 la comanda de una mesa dice el tipo solo si no es En el local`() {
        assertEquals("Mesa 5 · Para llevar", etiquetaConTipo("Mesa 5", "TAKEOUT"))
        assertEquals("Juan · Recoger", etiquetaConTipo("Juan", "PICKUP"))
        assertEquals("Bar 1 · Entrega", etiquetaConTipo("Bar 1", "DELIVERY"))
        listOf("DINE_IN", null, "", "TIPO_NUEVO").forEach { assertEquals("$it", "Mesa 5", etiquetaConTipo("Mesa 5", it)) }
    }

    /** hz:0dc01bdd:D3: el giro sólo quita ruido donde seguro no se come: con la duda («OTHER», sin giro, uno nuevo, un súper con café) se ofrece. */
    @Test
    fun `D3 el giro solo esconde el tipo donde seguro no hay comida`() {
        listOf("SALON", "SPA", "CLINIC", "VETERINARY", "FITNESS_STUDIO", "CLOTHING", "JEWELRY", "PHARMACY", "AUTO_SERVICE", " salon ")
            .forEach { assertTrue(it, giroSinComida(it)) }
        listOf("CAFE", "RESTAURANT", "BAKERY", "FOOD_TRUCK", "CINEMA", "CONVENIENCE_STORE", "SUPERMARKET", "OTHER", "GIRO_NUEVO", "", null)
            .forEach { assertEquals("$it", false, giroSinComida(it)) }
    }
}
