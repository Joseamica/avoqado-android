package com.avoqado.pos.areatickets.data

import com.avoqado.pos.areatickets.presentation.intentoDeVale
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 DINERO (hz:2790c379:D8): el vale manda el precio que enseñaba la tablet (producto y extras) y la hora de esa lista, como Mostrador y
 * Mesas. Si el dueño lo subió mientras se armaba, el papel sale con lo que vio el cliente.
 */
class PrecioVistoEnValeTest {
    private fun queso(id: String = "a", precio: Int = 5000, hora: String? = "2026-12-29T18:00:00.000Z", extra: Int = 500) = CartItem(
        id = id,
        type = CartItemType.ProductItem("p-queso"),
        name = "Queso",
        unitPrice = precio,
        quantity = 1,
        selectedModifiers = listOf(SelectedModifier("g-extras", "Extras", "m-rebanado", "Rebanado", extra)),
        catalogAt = hora,
    )

    private fun renglon(item: CartItem) = intentoDeVale(CartState(items = listOf(item)), ahora = 1).lineas.single()

    @Test
    fun `el vale manda el precio, el de sus extras y la hora de la lista`() {
        val linea = renglon(queso())
        assertEquals(5000, linea.displayedUnitPrice)
        assertEquals(mapOf("m-rebanado" to 500), linea.displayedModifierPrices)
        assertEquals("2026-12-29T18:00:00.000Z", linea.catalogAt)
    }

    @Test
    fun `sin la hora de la lista no viaja nada - el cuerpo queda como el de antes`() {
        val linea = renglon(queso(hora = null))
        assertNull(linea.displayedUnitPrice)
        val texto = Json { encodeDefaults = true }.encodeToString(linea)
        listOf("displayedUnitPrice", "displayedModifierPrices", "catalogAt").forEach { assertFalse(texto, texto.contains(it)) }
    }

    @Test
    fun `el mismo carrito armado otra vez con la lista nueva es la MISMA mercancia - no sale un segundo vale`() {
        val conListaVieja = IntentoDeVale(lineas = listOf(renglon(queso())))
        val conListaNueva = listOf(renglon(queso(id = "b", precio = 6000, hora = "2026-12-29T18:05:00.000Z", extra = 900)))
        assertTrue(conListaVieja.mismaMercanciaQue(conListaNueva))
    }
}
