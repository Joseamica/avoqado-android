package com.avoqado.pos.tables.presentation

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableSession
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:3d4be3d8:D3 · Lo que el cobro de la mesa enseña e imprime cuando el descuento va en rondas por subir. El papel entero: `H2H3TenderCaptureTest`. */
class PapelSinRedAutomaticoTest {
    private fun hora(porcentaje: Double) = AutomaticoDelRenglon("regla-1", "Hora feliz", porcentaje, "firma-hora", "2026-12-29T00:30:00Z")
    private fun limonada(porcentaje: Double = 20.0) =
        CartItem(id = "l", type = CartItemType.ProductItem("limonada"), name = "Limonada", unitPrice = 10000, automatico = hora(porcentaje))
    private val agua = CartItem(id = "a", type = CartItemType.ProductItem("agua"), name = "Agua", unitPrice = 3000)
    private val sinRed = TableSession.Active("t1", "5", null, "local-1", "86-004", 0, 8000, TableSession.Mode.PAYING, isProvisional = true)
    private val enviada = OrderDetail(id = "o1", total = 80.0, discountAmount = 20.0, items = listOf(OrderDetailItem("i1", "limonada", "Limonada", 1, 100.0, 100.0)),
        discounts = listOf(AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1")))

    private fun rebaja(viva: TableSession.Active?, cuenta: OrderDetail?, enCola: List<CartItem>, cobrableCents: Int) =
        rebajaDeLaMesa(viva, cuenta, enCola, cobrableCents).let { it.cents to it.nombres.map { d -> d.name to d.cents.toInt() } }

    @Test fun `abierta sin internet, el papel trae el producto y su Hora feliz de 20 pesos`() {
        val enCola = listOf(limonada())
        assertEquals(2000 to listOf("Hora feliz" to 2000), rebaja(sinRed, null, enCola, 8000))
        assertEquals(enCola, renglonesDelPapelSinRed(sinRed, enCola, subtotalCents = 8000 + 2000))
    }

    /** hz:2eb4740a:D14 */
    @Test fun `P1 un monto en 3 piezas sale en el papel como 30 pesos y los 3 cafes a su precio`() {
        val enCola = listOf(tresConDiezMenos)
        assertEquals(3000 to listOf("Promo de la tarde" to 3000), rebaja(sinRed, null, enCola, 12000))
        assertEquals(enCola, renglonesDelPapelSinRed(sinRed, enCola, subtotalCents = 12000 + 3000))
    }

    @Test fun `lo que ya tiene el SERVIDOR y lo que falta subir se suman, y el mismo nombre sale una vez`() {
        val enCola = listOf(limonada().copy(quantity = 2), agua)
        assertEquals(6000 to listOf("Hora feliz" to 6000), rebaja(null, enviada, enCola, 8000 + 16000 + 3000))
    }

    @Test fun `el quitado no se nombra y una cuenta sin descuentos queda como hoy`() {
        assertEquals(0 to emptyList<Pair<String, Int>>(), rebaja(sinRed, null, listOf(limonada().copy(automaticoQuitado = true), agua), 13000))
        assertEquals("sólo lo que rebaja", 2000 to listOf("Hora feliz" to 2000), rebaja(sinRed, null, listOf(limonada(), agua), 11000))
    }

    /** Lo pintado que no está en lo que se cobra no baja nada: diría un descuento que la cuenta no tiene. */
    @Test fun `con un abono, una ronda rechazada o una que la cuenta ya trae, sus descuentos no se inventan`() {
        val sinDescuento = OrderDetail(id = "o1", total = 500.0, items = listOf(OrderDetailItem("i9", "cena", "Cena", 1, 500.0, 500.0)))
        assertEquals("rechazada", 0 to emptyList<Pair<String, Int>>(), rebaja(null, sinDescuento, listOf(limonada()), 50000))
        assertEquals("ya está en la cuenta", 2000 to listOf("Hora feliz" to 2000), rebaja(null, enviada, listOf(limonada()), 8000))
        assertEquals("el resto tras un abono sin internet", 0 to emptyList<Pair<String, Int>>(), rebaja(sinRed, null, listOf(limonada()), 3000))
    }

    /** A la mitad de precio, lo rebajado ya no es menor que lo cobrado: sin esto el papel volvía a «Cuenta Mesa N». */
    @Test fun `a la mitad o menos tambien se desglosa si se cobra la cuenta entera`() {
        val enCola = listOf(limonada(70.0))
        assertEquals(7000, rebaja(sinRed, null, enCola, 3000).first)
        assertEquals("con su cobro por servicio", 7000, rebaja(sinRed.copy(serviceChargeCents = 300), null, enCola, 3300).first)
        val del70 = enviada.copy(total = 30.0, discountAmount = 70.0, discounts = listOf(enviada.discounts.single().copy(amount = 70.0)))
        assertEquals("también la del SERVIDOR", 7000, rebaja(null, del70, emptyList(), 3000).first)
        assertEquals("un pago parcial no: diría un total que no es", 0, rebaja(null, del70, emptyList(), 1500).first)
    }

    /** El cobro lleva una sola línea de descuento, y la lee el CLIENTE: con dos distintos, el nombre del primero mentiría por el otro. */
    @Test fun `la linea del cobro lleva su nombre, y con varios distintos dice Descuentos`() {
        fun nombre(vararg descuentos: AppliedOrderDiscount) =
            rebajaDeLaMesa(null, enviada.copy(discounts = descuentos.toList()), emptyList(), 8000).nombre
        val hora = enviada.discounts.single()
        assertEquals("Hora feliz", nombre(hora))
        assertEquals("el mismo en dos productos sigue siendo uno", "Hora feliz", nombre(hora.copy(amount = 12.0), hora.copy(id = "d2", amount = 8.0)))
        assertEquals("Descuentos", nombre(hora.copy(amount = 12.0), AppliedOrderDiscount("d2", "Cliente frecuente", 8.0)))
        assertEquals("un SERVIDOR que no dice cuáles", "Descuento", nombre())
    }
}
