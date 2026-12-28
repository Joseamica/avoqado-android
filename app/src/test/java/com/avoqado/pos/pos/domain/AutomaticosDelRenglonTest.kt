package com.avoqado.pos.pos.domain

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/** Con qué renglón se junta otra pieza (hz:3d4be3d8:D3). Lo comparten Cobrar y Mesas. */
class AutomaticosDelRenglonTest {

    private val horaFeliz = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
    private val entrada = ServiceCourseSnapshot("appetizers", "Aperitivos", "STANDARD")
    private val fuerte = ServiceCourseSnapshot("mains", "Principales", "STANDARD")

    private fun renglon(id: String, automatico: AutomaticoDelRenglon? = null, tiempo: ServiceCourseSnapshot? = null) = CartItem(
        id = id, type = CartItemType.ProductItem("sopa"), name = "Sopa", unitPrice = 10_000, automatico = automatico, serviceCourse = tiempo,
    )

    @Test
    fun `las piezas de mas nunca caen en un renglon de otro tiempo`() {
        val comoFuerte = renglon("fuerte", tiempo = fuerte)
        val conDescuento = renglon("entrada", horaFeliz, entrada)

        val uno = listOf(comoFuerte, conDescuento).conCantidad("entrada", 2, ahora = null)
        assertEquals(listOf(fuerte to 1, entrada to 1, entrada to 1), uno.map { it.serviceCourse to it.quantity })

        val dos = uno.conCantidad("entrada", 2, ahora = null)
        assertEquals("la siguiente se junta con la de su tiempo", listOf(1, 1, 2), dos.map { it.quantity })
    }

    @Test
    fun `agregar un producto se junta sin mirar el tiempo, como siempre`() {
        assertEquals(2, listOf(renglon("a", tiempo = fuerte)).agregarOJuntar(renglon("b", tiempo = entrada)).single().quantity)
    }

    @Test
    fun `una pieza con algo puesto a mano, por peso o de un combo nunca se junta`() {
        val limpio = renglon("a")
        val pieza = renglon("b")
        assertEquals("la limpia si", 1, listOf(limpio).agregarOJuntar(pieza).size)
        mapOf(
            "cortesia" to pieza.copy(isCortesia = true),
            "descuento elegido" to pieza.copy(itemDiscountId = "d1", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0),
            "descuento sin id" to pieza.copy(itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 10.0),
            "precio a mano" to pieza.copy(priceAdjustment = 9_000),
            "por peso" to pieza.copy(weightKg = 0.5),
            "de un combo" to pieza.copy(promotionInstanceId = "combo-1"),
        ).forEach { (caso, nueva) -> assertEquals(caso, listOf("a", "b"), listOf(limpio).agregarOJuntar(nueva).map { it.id }) }
    }

    @Test
    fun `una pieza a la que se le quito no toma el descuento del renglon`() {
        val puesto = renglon("a", horaFeliz)
        assertEquals(2, listOf(puesto).agregarOJuntar(renglon("b", horaFeliz).copy(automaticoQuitado = true)).size)
        assertEquals("al reves, sigue sin el", 1, listOf(puesto.copy(automaticoQuitado = true)).agregarOJuntar(renglon("b", horaFeliz)).size)
    }
}
