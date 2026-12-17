package com.avoqado.pos.printing.receiptlayout

import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.descuentosDelTicket
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.toReceiptData
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Date

/**
 * hz:a029cb6b:D28: el ticket dice el NOMBRE de cada descuento o premio, y nunca uno que no cuadre con el descuento del papel. Los textos
 * del intérprete son los mismos que en `footer.test.ts` (SERVIDOR).
 */
class NombreDelDescuentoTest {

    private val generico = listOf("Descuento:" + " ".repeat(14) + "-$115.00")

    /** Los renglones entre «Subtotal:» y la leyenda del IVA. */
    private fun renglones(r: ReceiptData): List<String> =
        ReceiptLayoutInterpreter.interpret(CanonicalLayout.BLOCKS, ReceiptInputMapper.map(r, null, false, "America/Mexico_City", null), 32)
            .filterIsInstance<LogicalLine.Text>().map { it.text }
            .dropWhile { !it.startsWith("Subtotal:") }.drop(1).takeWhile { !it.startsWith("IVA") }

    private fun ticket(discounts: List<ReceiptDiscount>?) = ReceiptData(
        orderNumber = "1042", orderType = "En tienda",
        items = listOf(ReceiptItem(name = "Comida", quantity = 1, unitPrice = 20_000, totalPrice = 20_000)),
        subtotal = 20_000, taxAmount = 0, discountAmount = 11_500, total = 8_500, discounts = discounts,
        paymentMethod = "Efectivo", venueName = "Un negocio", date = Date(0),
    )

    @Test
    fun `suman exacto - un renglon por descuento, en su orden`() {
        assertEquals(
            listOf("Buen Fin" + " ".repeat(17) + "-$20.00", "Premio: Bebida + Flan" + " ".repeat(4) + "-$95.00"),
            renglones(ticket(listOf(ReceiptDiscount("Buen Fin", 2_000), ReceiptDiscount("Premio: Bebida + Flan", 9_500)))),
        )
    }

    @Test
    fun `un nombre largo se envuelve y el importe queda a la derecha`() {
        assertEquals(
            listOf("Premio: Bebida caliente grande +", "Flan napolitano", " ".repeat(24) + "-$115.00"),
            renglones(ticket(listOf(ReceiptDiscount("Premio: Bebida caliente grande + Flan napolitano", 11_500)))),
        )
    }

    @Test
    fun `P1 sin nombres o si no cuadran sale Descuento como siempre`() {
        listOf(
            null,
            emptyList(),
            listOf(ReceiptDiscount("Buen Fin", 11_499)),
            listOf(ReceiptDiscount("  ", 11_500)),
            listOf(ReceiptDiscount("🎉🎉", 11_500)),
            listOf(ReceiptDiscount("A", 12_000), ReceiptDiscount("B", -500)),
        ).forEach { assertEquals("$it", generico, renglones(ticket(it))) }
    }

    private fun producto(nombre: String, precio: Int) = CartItem(id = nombre, type = CartItemType.ProductItem("p-$nombre"), name = nombre, unitPrice = precio, quantity = 1)
    private fun conDescuento(nombre: String, precio: Int) =
        producto(nombre, precio).copy(itemDiscountId = "d1", itemDiscountName = "Martes", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0)

    @Test
    fun `el cobro nombra producto, cuenta y premio, y junta el mismo descuento de dos productos`() {
        val cart = CartState(
            items = listOf(conDescuento("Latte", 5_000), conDescuento("Flan", 3_000)),
            orderDiscount = Discount(id = "cmabcdefghijklmnopqrstuvw", name = "Buen Fin", value = 10.0, type = "FIXED"),
            pendingStampReward = PremioPorAplicar(id = "r1", etiqueta = "Bebida + Flan", tipo = "FIXED_AMOUNT", valor = 20.0),
        )
        assertEquals(
            listOf(ReceiptDiscount("Martes", 800), ReceiptDiscount("Buen Fin", 1_000), ReceiptDiscount("Premio: Bebida + Flan", 2_000)),
            descuentosDelTicket(cart, premioCents = 2_000),
        )
        // Si el DUEÑO ya escribió «premio» en la etiqueta, no se repite (igual que el SERVIDOR).
        val yaDicePremio = CartState(items = listOf(producto("Latte", 5_000)), pendingStampReward = cart.pendingStampReward?.copy(etiqueta = "$30 de premio"))
        assertEquals(listOf(ReceiptDiscount("$30 de premio", 3_000)), descuentosDelTicket(yaDicePremio, premioCents = 3_000))
    }

    @Test
    fun `el descuento manual lleva el nombre con que lo guarda el SERVIDOR, y lo que rebaja cero no sale`() {
        val cart = CartState(
            items = listOf(producto("Latte", 5_000)),
            orderDiscount = Discount(id = "custom-1", name = "Descuento 10%", value = 10.0),
        )
        assertEquals(listOf(ReceiptDiscount("Descuento de la cuenta", 500)), descuentosDelTicket(cart, premioCents = 0))
        assertEquals(emptyList<ReceiptDiscount>(), descuentosDelTicket(CartState(items = listOf(producto("Latte", 5_000))), premioCents = 0))
    }

    @Test
    fun `la mesa usa las filas de su cuenta`() {
        val detalle = OrderDetail(id = "o1", discounts = listOf(AppliedOrderDiscount("a", "Cumpleaños", 12.5), AppliedOrderDiscount("b", "Se quejó", 7.5, ticketName = "Cumpleaños")))
        assertEquals(listOf(ReceiptDiscount("Cumpleaños", 2_000)), descuentosDelTicket(detalle))
    }

    @Test
    fun `P1 el cobro de una mesa con dos descuentos no se los atribuye todos al primero`() {
        val cart = CartState(
            items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Cuenta Mesa 5", unitPrice = 20_000)),
            orderDiscount = Discount(id = "order-discount", name = "Buen Fin", value = 30.0, type = "FIXED"),
            descuentosDelPapel = listOf(ReceiptDiscount("Buen Fin", 2_000), ReceiptDiscount("Cliente frecuente", 1_000)),
        )
        assertEquals(listOf(ReceiptDiscount("Buen Fin", 2_000), ReceiptDiscount("Cliente frecuente", 1_000)), descuentosDelTicket(cart, 0))
    }

    private fun reimpresion(discounts: String, cortesia: String = "") = renglones(
        Json { ignoreUnknownKeys = true }.decodeFromString<Transaction>(
            """{"id":"pago-1","orderNumber":"1042","method":"CASH","amount":85,"tipAmount":0,"createdAt":"2026-12-15T18:00:00.000Z"$cortesia,
            "ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":200,"discount":115,"serviceCharge":0,"addedTax":0,"tip":0,"total":85$discounts}}""",
        ).toReceiptData(venueName = "Un negocio"),
    )

    @Test
    fun `la reimpresion dice los mismos nombres que el cobro, y un SERVIDOR viejo sigue con Descuento`() {
        assertEquals(
            listOf("Buen Fin" + " ".repeat(17) + "-$20.00", "Premio: Bebida + Flan" + " ".repeat(4) + "-$95.00"),
            reimpresion(""","discounts":[{"name":"Buen Fin","amount":20},{"name":"Premio: Bebida + Flan","amount":95}]"""),
        )
        assertEquals(generico, reimpresion(""))
    }

    @Test
    fun `la cortesia de Mesas que la reimpresion suma al descuento sale con su nombre`() {
        assertEquals(
            listOf("Buen Fin" + " ".repeat(16) + "-$115.00", "Cortesía" + " ".repeat(17) + "-$30.00"),
            reimpresion(""","discounts":[{"name":"Buen Fin","amount":115}]""", ""","cortesiaDelTicket":30"""),
        )
    }
}
