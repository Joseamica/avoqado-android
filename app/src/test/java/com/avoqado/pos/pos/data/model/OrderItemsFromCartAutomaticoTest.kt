package com.avoqado.pos.pos.data.model

import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.payment.data.model.OrderItemRequest
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.descuentoPideMotivo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Qué renglones llevan el descuento automático en el pedido (hz:3d4be3d8:D3): sólo donde la caja lo está cobrando. */
class OrderItemsFromCartAutomaticoTest {

    private val auto = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
    private val limonada = CartItem(
        id = "l1", type = CartItemType.ProductItem("p1"), name = "Limonada", unitPrice = 10_000, automatico = auto,
        catalogAt = "2026-12-29T00:00:00.000Z",
    )

    private fun pedido(vararg items: CartItem): List<OrderItemRequest> = buildOrderItemRequests(items.toList())

    @Test
    fun `P1 viaja la firma y la hora guardadas, no la de ahora`() {
        assertEquals(AutoDiscountRequest("firma-1", "2026-12-29T00:30:00Z"), pedido(limonada).single().autoDiscount)
    }

    @Test
    fun `lo que vio el cliente del renglon ya viene rebajado`() {
        assertEquals(8_500, pedido(limonada).single().lineaQueVioElCliente)
    }

    @Test
    fun `P1 una rebaja de cero centavos no viaja, y de un centavo si`() {
        assertNull("nadie la ve ni la puede quitar", pedido(limonada.copy(unitPrice = 1)).single().autoDiscount)
        assertEquals("firma-1", pedido(limonada.copy(unitPrice = 7)).single().autoDiscount?.firma)
    }

    /** hz:2eb4740a:D14: el importe no viaja; lo calcula el SERVIDOR con su regla. Lo que vio el cliente sí, ya rebajado. */
    @Test
    fun `P1 un monto viaja igual, con su firma y su hora, y si no rebaja nada no viaja`() {
        val menos = auto.copy(porcentaje = 0.0, montoCents = 1_000)
        val cafes = pedido(limonada.copy(unitPrice = 5_000, quantity = 3, automatico = menos)).single()
        assertEquals(AutoDiscountRequest("firma-1", "2026-12-29T00:30:00Z"), cafes.autoDiscount)
        assertEquals(12_000, cafes.lineaQueVioElCliente)

        val unGramo = limonada.copy(unitPrice = 18_000, weightKg = 0.001, automatico = menos.copy(montoCents = 100))
        assertNull("un gramo con $1/kg", pedido(unGramo).single().autoDiscount)
        assertNull("no cuesta nada", pedido(limonada.copy(unitPrice = 0, automatico = menos)).single().autoDiscount)
    }

    @Test
    fun `P1 nunca junto a cortesia, a otro descuento ni a un precio a mano`() {
        val conCortesia = pedido(limonada.copy(isCortesia = true, cortesiaReason = "Cumpleaños")).single()
        val conDescuento = pedido(
            limonada.copy(itemDiscountId = "d1", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0, itemDiscountName = "Empleado"),
        ).single()
        val conPrecio = pedido(limonada.copy(priceAdjustment = 9_000)).single()

        assertNull(conCortesia.autoDiscount)
        assertEquals("d1" to null, conDescuento.discountId to conDescuento.autoDiscount)
        assertEquals(9_000 to null, conPrecio.adjustedUnitPrice to conPrecio.autoDiscount)
    }

    /** hz:2eb4740a:D14: como se guardaron en el renglón; uno de la versión anterior no los trae y su pedido se escribe como antes. */
    @Test
    fun `P1 cuando se agrego y los que se le quitaron viajan tal cual, y sin ellos el renglon se escribe como antes`() {
        val suyo = limonada.copy(agregadoEn = "2026-12-29T00:20:00Z")
        assertEquals("2026-12-29T00:20:00Z" to null, pedido(suyo).single().let { it.addedAt to it.removedAutoDiscounts })
        val quitado = pedido(suyo.copy(automaticoQuitado = true, automaticosQuitados = setOf("regla-9"))).single()
        assertEquals("2026-12-29T00:20:00Z" to listOf("regla-9", "regla-1"), quitado.addedAt to quitado.removedAutoDiscounts)

        val importeLibre = CartItem(id = "i1", type = CartItemType.CustomAmount, name = "Envío", unitPrice = 1_000)
        val cuerpo = Json { encodeDefaults = true }.encodeToString(pedido(limonada, importeLibre))
        assertFalse(cuerpo, "removedAutoDiscounts" in cuerpo)
        assertEquals("sólo el de su descuento", 1, cuerpo.split("\"addedAt\"").size - 1)
    }

    @Test
    fun `quitado no viaja, y un renglon que nunca lo tuvo tampoco`() {
        assertNull(pedido(limonada.copy(automaticoQuitado = true)).single().autoDiscount)
        assertNull(pedido(limonada.copy(automatico = null)).single().autoDiscount)
    }

    @Test
    fun `cada renglon lleva el suyo`() {
        val pan = CartItem(id = "l2", type = CartItemType.ProductItem("p2"), name = "Pan", unitPrice = 2_000)
        assertEquals(listOf("firma-1", null), pedido(limonada, pan).map { it.autoDiscount?.firma })
    }

    @Test
    fun `no pide motivo, permiso ni PIN`() {
        val venta = CartState(items = listOf(limonada))
        assertFalse(limonada.descuentoPideMotivo)
        assertFalse(venta.pideAprobacionDeGerente)
        assertFalse(venta.regalaUnProducto)
        assertFalse(venta.descuentoDeCuentaRegala)
        assertNull(pedido(limonada).single().discountReason)
        // Ni con un 100 %: el renglón queda en $0 sin que nadie lo regale a mano.
        assertFalse(CartState(items = listOf(limonada.copy(automatico = auto.copy(porcentaje = 100.0)))).regalaUnProducto)
        val enCero = CartState(items = listOf(limonada.copy(unitPrice = 800, automatico = auto.copy(porcentaje = 0.0, montoCents = 1_000))))
        assertEquals(0, enCero.totalCents)
        assertFalse(enCero.regalaUnProducto || enCero.descuentoDeCuentaRegala || enCero.pideAprobacionDeGerente)
    }
}
