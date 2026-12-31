package com.avoqado.pos.printing.data.model

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.receiptlayout.ReceiptDiscount
import com.avoqado.pos.tables.presentation.tresConDiezMenos
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:3d4be3d8:D3: el ticket del cobro dice el descuento que puso la caja con el nombre que guarda el SERVIDOR, sin el porcentaje. */
class DescuentosDelTicketAutomaticoTest {

    private fun producto(id: String, precio: Int, descuento: String? = "Hora feliz") = CartItem(
        id = id, type = CartItemType.ProductItem("p-$id"), name = id, unitPrice = precio,
        automatico = descuento?.let { AutomaticoDelRenglon("regla-$it", it, 20.0, "firma", "2026-12-29T00:30:00Z") },
    )

    private fun delTicket(vararg items: CartItem): List<ReceiptDiscount> {
        val venta = CartState(items = items.toList())
        return descuentosDelTicket(venta, premioCents = 0)
            .also { assertEquals("si no suman exacto, el papel dice «Descuento:» sin nombre", venta.discountCents.toLong(), it.sumOf { d -> d.cents }) }
    }

    @Test
    fun `dos productos con el mismo descuento salen en un renglon con su suma`() {
        assertEquals(listOf(ReceiptDiscount("Hora feliz", 3_000)), delTicket(producto("a", 5_000), producto("b", 10_000), producto("c", 2_000, null)))
    }

    /** hz:2eb4740a:D14 · «$10 menos»: 3 cafés son $30 y medio kilo de grano, $5. */
    @Test
    fun `P1 un monto en 3 piezas y por kilo sale con su nombre y su suma`() {
        val grano = tresConDiezMenos.copy(id = "grano", name = "Café en grano", unitPrice = 36_000, quantity = 1, weightKg = 0.5)
        assertEquals(listOf(ReceiptDiscount("Promo de la tarde", 3_000)), delTicket(tresConDiezMenos))
        assertEquals(listOf(ReceiptDiscount("Promo de la tarde", 3_500)), delTicket(tresConDiezMenos, grano))
    }

    @Test
    fun `el de la caja y el elegido a mano salen cada uno con su nombre`() {
        val aMano = producto("b", 10_000).copy(itemDiscountId = "d", itemDiscountType = "PERCENTAGE", itemDiscountValue = 50.0, itemDiscountName = "Cliente frecuente")
        assertEquals(listOf(ReceiptDiscount("Hora feliz", 1_000), ReceiptDiscount("Cliente frecuente", 5_000)), delTicket(producto("a", 5_000), aMano))
    }

    @Test
    fun `quitado, con cortesia o si no llega a un centavo no sale`() {
        assertEquals(
            emptyList<ReceiptDiscount>(),
            delTicket(producto("a", 5_000).copy(automaticoQuitado = true), producto("b", 5_000).copy(isCortesia = true), producto("c", 1)),
        )
    }
}
