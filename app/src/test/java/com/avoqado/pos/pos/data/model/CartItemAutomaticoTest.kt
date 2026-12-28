package com.avoqado.pos.pos.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** El descuento automático guardado en el renglón (hz:3d4be3d8:D3): cuánto baja, quién lo sustituye y qué nombre se enseña. */
class CartItemAutomaticoTest {

    private fun auto(porcentaje: Double = 15.0) = AutomaticoDelRenglon("regla-1", "Hora feliz", porcentaje, "firma-1", "2026-12-29T00:30:00Z")

    private fun renglon(precio: Int = 10_000, automatico: AutomaticoDelRenglon? = auto()) = CartItem(
        type = CartItemType.ProductItem("p1"), name = "Limonada", unitPrice = precio, automatico = automatico,
    )

    @Test
    fun `los centavos son los de calculateDiscountCents del servidor`() {
        // Salida de `calculateDiscountCents` del SERVIDOR (corrida, no calculada a mano): base, %, centavos.
        listOf(
            Triple(18_270, 15.0, 2_741), Triple(2_135, 10.0, 214), Triple(375, 9.2, 34), Triple(3_333, 33.33, 1_111),
            Triple(20_000, 12.5, 2_500), Triple(105, 50.0, 53), Triple(5, 10.0, 1), Triple(4, 10.0, 0), Triple(1_000, 0.01, 0),
        ).forEach { (base, porcentaje, centavos) ->
            val item = renglon(base, auto(porcentaje))
            assertEquals("$base x $porcentaje %", centavos, item.itemDiscountCents)
            assertEquals("$base x $porcentaje %", base - centavos, item.totalPrice)
        }
    }

    @Test
    fun `la base es el renglon entero, con sus extras y sus piezas`() {
        val item = renglon(3_500).copy(quantity = 3, selectedModifiers = listOf(SelectedModifier("g", "Leche", "m", "Avena", 1_200)))
        assertEquals(14_100, item.grossPrice)
        assertEquals(2_115, item.itemDiscountCents)
    }

    @Test
    fun `nunca rebaja mas que el renglon`() {
        assertEquals(0, renglon(10_000, auto(150.0)).totalPrice)
    }

    @Test
    fun `una rebaja de cero centavos no ensena nombre`() {
        assertEquals("Hora feliz", renglon(5, auto(10.0)).nombreDelDescuento)
        assertNull(renglon(4, auto(10.0)).nombreDelDescuento)
    }

    @Test
    fun `lo que el cajero pone a mano manda, y al quitarlo vuelve`() {
        val item = renglon()
        assertEquals(1_500, item.itemDiscountCents)
        assertEquals("Hora feliz", item.nombreDelDescuento)

        val cortesia = item.copy(isCortesia = true)
        assertEquals(0, cortesia.itemDiscountCents)
        assertEquals(0, cortesia.totalPrice)
        assertNull(cortesia.nombreDelDescuento)

        val conPrecio = item.copy(priceAdjustment = 9_000)
        assertEquals(9_000, conPrecio.totalPrice)
        assertNull(conPrecio.nombreDelDescuento)

        val conDescuento = item.copy(
            itemDiscountId = "d1", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 5.0, itemDiscountName = "Empleado",
        )
        assertEquals(500, conDescuento.itemDiscountCents)
        assertEquals("Empleado", conDescuento.nombreDelDescuento)

        assertEquals(8_500, cortesia.copy(isCortesia = false).totalPrice)
        assertEquals(8_500, conPrecio.copy(priceAdjustment = null).totalPrice)
    }

    @Test
    fun `quitado no cuenta ni ensena nombre`() {
        val item = renglon().copy(automaticoQuitado = true)
        assertNull(item.automaticoVigente)
        assertEquals(10_000, item.totalPrice)
        assertNull(item.nombreDelDescuento)
    }

    @Test
    fun `un combo y un vale nunca lo llevan`() {
        assertNull(renglon().copy(promotionInstanceId = "combo-1").automaticoVigente)
        assertNull(renglon().copy(areaTicketId = "vale-1").automaticoVigente)
        assertNull(renglon().copy(areaTicketLineId = "linea-1").automaticoVigente)
        assertNull(renglon().copy(locked = true).automaticoVigente)
    }

    @Test
    fun `no es una personalizacion del cajero`() {
        assertFalse(renglon().hasCustomizations)
    }

    @Test
    fun `el descuento de cuenta congelado deja de valer si el automatico se quita`() {
        val con = renglon()
        val congelado = DescuentoCongelado.de(500, listOf(con))
        assertEquals(true, congelado.vigentePara(listOf(con)))
        assertEquals(false, congelado.vigentePara(listOf(con.copy(automaticoQuitado = true))))
        // Sin automático, la huella es la de siempre: una venta congelada por la versión anterior sigue valiendo.
        assertEquals("1|10000|null|null|null|false", DescuentoCongelado.huella(renglon(automatico = null)))
    }

    @Test
    fun `un carrito guardado sin los campos abre igual`() {
        val json = Json { ignoreUnknownKeys = true }
        val guardado = json.decodeFromString(
            SavedCartItem.serializer(), """{"productId":"p1","name":"Limonada","unitPrice":10000,"quantity":2}""",
        )
        assertNull(guardado.automatico)
        assertFalse(guardado.automaticoQuitado)
        // Lo mismo en la foto de la venta, que guarda el renglón entero.
        val deLaFoto = json.decodeFromString(
            CartItem.serializer(),
            """{"id":"r1","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"p1"},"name":"Limonada","unitPrice":10000}""",
        )
        assertNull(deLaFoto.automaticoVigente)
        assertEquals(10_000, deLaFoto.totalPrice)
    }

    @Test
    fun `el renglon guardado vuelve con su automatico`() {
        val item = renglon()
        assertEquals(item, Json.decodeFromString(CartItem.serializer(), Json.encodeToString(CartItem.serializer(), item)))
    }
}
