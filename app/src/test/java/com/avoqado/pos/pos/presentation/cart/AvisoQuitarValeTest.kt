package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El aviso de que se va el vale COMPLETO (hz:7c75e287:D2). Desde hz:310453f8:D2 (founder, 22-dic) la caja quita un solo producto, así que
 * el aviso queda para un SERVIDOR de antes, que no manda `issuedQuantity`. Lo nuevo se prueba en `QuitarDelValeTest`.
 */
class AvisoQuitarValeTest {

    private fun vale(id: String, vararg productos: String) = AreaTicket(
        id = id, code = "V-$id", status = "ISSUED", fulfillmentArea = AreaTicketArea("area-1", "Panadería", "PICKUP"),
        subtotal = "0.00", total = "0.00", issuedAt = "2026-11-27T10:00:00Z",
        lines = productos.mapIndexed { i, nombre ->
            AreaTicketLine(id = "l-$id-$i", clientLineId = "c-$id-$i", productNameSnapshot = nombre, quantity = "1", unitPrice = "10.00", total = "10.00")
        },
    )

    private fun renglones(ticket: AreaTicket) = ticket.lines.map { renglonDelVale(ticket, it) }

    private val normal = CartItem(id = "normal", type = CartItemType.CustomAmount, name = "Café", unitPrice = 3000)
    private val siete = renglones(vale("a", "2 CROISSANT", "Concha", "Dona", "Bolillo", "Telera", "Baguette", "Pan de muerto"))
    private val carrito = siete + normal

    @Test
    fun `el aviso sale para un renglon de un vale con su codigo y cuantos productos se van`() {
        val renglon = renglonDeVale(carrito, siete[0].id)!!
        assertEquals(siete[0].id, renglon.itemId)
        assertEquals(7, renglon.productosDelVale)
        assertEquals(false, renglon.seQuitaSolo)
        assertEquals(
            "Este producto es del vale V-a. Se quitarán los 7 productos del vale; si el cliente sí se lleva alguno, agrégalo a mano.",
            avisoDeValeCompleto(renglon),
        )
    }

    @Test
    fun `el aviso no sale para un renglon normal`() {
        assertNull(renglonDeVale(carrito, normal.id))
    }

    @Test
    fun `el aviso no sale para un vale de un solo producto porque no se va nada de mas`() {
        val uno = renglones(vale("b", "Concha"))
        assertTrue(renglonDeVale(uno + normal, uno[0].id)!!.nadaQueElegir)
    }

    @Test
    fun `anular articulos avisa si se marco parte del vale y no si se marco completo o nada de vale`() {
        assertEquals(7, valeQueSeVaCompleto(carrito, setOf(siete[0].id, normal.id))?.productosDelVale)
        assertNull(valeQueSeVaCompleto(carrito, siete.map { it.id }.toSet()))
        assertNull(valeQueSeVaCompleto(carrito, setOf(normal.id)))
    }

    // Aquí no hay `createComposeRule`: el cableado de la pantalla se revisa en la fuente, como en RebajaFijaTest.
    private val checkout = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
    private val atajos = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/checkout/ShortcutsGridView.kt").readText()

    @Test
    fun `tocar y deslizar un producto de un vale abren su ventana, y quitar pasa por el camino que avisa si falla`() {
        val quitar = checkout.substringAfter("val quitarLineaDelCarrito").substringBefore("LaunchedEffect")
        assertTrue(quitar.contains("deVale != null && !deVale.nadaQueElegir -> renglonDeValeAbierto = itemId"))
        // Tableta y teléfono, por el mismo camino.
        assertEquals(2, Regex("""onItemTap = abrirRenglon""").findAll(checkout).count())
        assertEquals(3, Regex("""onRemoveItem = quitarLineaDelCarrito|quitarLineaDelCarrito\(item\.id\)""").findAll(checkout).count())
        assertEquals("«Deshacer» en tableta y teléfono", 2, Regex("""onDeshacerVales = cartViewModel::deshacerCambioDeVales""").findAll(checkout).count())
    }

    @Test
    fun `Cancelar productos quita lo marcado y solo avisa del vale completo con un servidor de antes`() {
        val inicio = atajos.indexOf("valeAQuitar?.let { vale ->")
        val dialogo = atajos.substring(inicio, atajos.indexOf("content = {},", inicio))
        assertTrue(dialogo.contains("title = \"Quitar el vale completo\""))
        assertTrue("cancelar sólo cierra", dialogo.contains("onDismiss = { valeAQuitar = null }"))
        assertTrue(atajos.contains("cartViewModel.quitarMarcados(selectedItemIds)"))
        assertTrue(atajos.contains("valeQueSeVaCompleto(cartState.items, selectedItemIds)"))
        assertTrue(atajos.contains("if (valeAQuitar == null) anular()"))
    }

    /**
     * D5 (vale o combo: la X dejaba la fila barrida) y hz:427d8cf9:D4 (lo que falta de una venta a medio cobrar no se quita): la fila
     * vuelve siempre a su lugar; si el producto salió del carrito, se va con su renglón.
     */
    @Test
    fun `al deslizar ningun renglon se da por quitado para que no quede barrido con el producto en el carrito`() {
        val panel = java.io.File("src/main/java/com/avoqado/pos/pos/presentation/cart/CartPanelView.kt").readText()
        val alDeslizar = panel.substringAfter("confirmValueChange = { value ->").substringBefore("SwipeToDismissBox(")
            .lines().map { it.trim() }.filterNot { it.isEmpty() || it.startsWith("//") }
        assertEquals(listOf("if (value == SwipeToDismissBoxValue.EndToStart) onDelete()", "false", "},", ")"), alDeslizar)
    }
}
