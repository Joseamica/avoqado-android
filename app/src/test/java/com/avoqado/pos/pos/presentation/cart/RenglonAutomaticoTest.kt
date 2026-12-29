package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.domain.conCantidad
import com.avoqado.pos.pos.domain.deMasQue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:3d4be3d8:D3: las palabras del descuento automático en la caja. */
class RenglonAutomaticoTest {

    private fun automatico(nombre: String = "Hora feliz", porcentaje: Double = 20.0) =
        AutomaticoDelRenglon("regla-$nombre", nombre, porcentaje, "firma", "2026-12-29T00:30:00Z")

    private fun renglon(id: String, cantidad: Int = 1, automatico: AutomaticoDelRenglon? = automatico()) =
        CartItem(id = id, type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 5_000, quantity = cantidad, automatico = automatico)

    @Test
    fun `el nombre lleva su porcentaje sin decimales de sobra y sin repetirlo`() {
        listOf(
            automatico() to "Hora feliz (20 %)",
            automatico(porcentaje = 12.5) to "Hora feliz (12.5 %)",
            automatico(porcentaje = 100.0) to "Hora feliz (100 %)",
            automatico("20% café") to "20% café",
            automatico("Café al 20 %") to "Café al 20 %",
            automatico("12,5% café", 12.5) to "12,5% café",
            // Otro número no es su porcentaje: hay que decirlo.
            automatico("120% café") to "120% café (20 %)",
            automatico("2.20% café") to "2.20% café (20 %)",
            automatico("Combo 20") to "Combo 20 (20 %)",
        ).forEach { (regla, leido) -> assertEquals(leido, regla.etiqueta) }
    }

    private fun alSubir(items: List<CartItem>, id: String, cantidad: Int, ahora: AutomaticoDelRenglon?): String? {
        val despues = items.conCantidad(id, cantidad, ahora)
        return avisoDePiezasAparte(despues, id, despues.deMasQue(items))
    }

    @Test
    fun `dice cuantas piezas van aparte y con que`() {
        val dos = listOf(renglon("a", cantidad = 2))
        val cortesia = dos.map { it.copy(isCortesia = true, cortesiaReason = "Demora") }
        listOf(
            alSubir(dos, "a", 3, ahora = null) to "1 más va aparte, a precio completo: «Hora feliz» ya no aplica.",
            alSubir(dos, "a", 13, ahora = null) to "11 más van aparte, a precio completo: «Hora feliz» ya no aplica.",
            alSubir(dos, "a", 3, ahora = automatico("Tarde", 15.0)) to "1 más va aparte, con «Tarde (15 %)».",
            alSubir(listOf(renglon("a", automatico = null)), "a", 12, ahora = automatico()) to "11 más van aparte, con «Hora feliz (20 %)».",
            // Con algo encima ninguna está «a precio completo», y nada dejó de aplicar.
            alSubir(cortesia, "a", 3, ahora = null) to "1 más va aparte, al mismo precio.",
            alSubir(cortesia, "a", 4, ahora = automatico("Tarde", 15.0)) to "2 más van aparte, al mismo precio.",
            alSubir(dos.map { it.copy(automaticoQuitado = true) }, "a", 3, ahora = null) to "1 más va aparte, al mismo precio.",
        ).forEach { (aviso, leido) -> assertEquals(leido, aviso) }
    }

    /** El aviso sigue ahí si después se le pone algo sólo al renglón: ya no valen lo mismo y no lo puede decir. */
    @Test
    fun `una cortesia puesta despues, solo en el renglon, no dice que valen lo mismo`() {
        val venta = listOf(renglon("a", cantidad = 2).copy(isCortesia = true), renglon("b", automatico = null))
        assertEquals("1 más va aparte.", avisoDePiezasAparte(venta, "a", mapOf("b" to 1)))
    }

    @Test
    fun `si todas se quedan en el renglon no dice nada`() {
        val venta = listOf(renglon("a", cantidad = 3), renglon("b", automatico = null))
        assertNull("sigue la hora", alSubir(venta, "a", 5, ahora = automatico()))
        assertNull("bajar nunca separa", alSubir(venta, "a", 1, ahora = null))
    }

    @Test
    fun `si la regla cambia a la mitad dice las dos cosas, y las que cayeron en uno que ya estaba cuentan solas`() {
        val antes = listOf(renglon("a", cantidad = 2), renglon("b", cantidad = 4, automatico = null))
        val despues = antes.conCantidad("a", 3, ahora = null).conCantidad("a", 4, automatico("Tarde", 15.0))
        assertEquals(listOf(2, 5, 2), despues.map { it.quantity })
        assertEquals(
            "1 más va aparte, a precio completo: «Hora feliz» ya no aplica. 2 más van aparte, con «Tarde (15 %)».",
            avisoDePiezasAparte(despues, "a", despues.deMasQue(antes)),
        )
    }
}
