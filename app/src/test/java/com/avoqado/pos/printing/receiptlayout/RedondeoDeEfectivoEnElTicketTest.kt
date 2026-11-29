package com.avoqado.pos.printing.receiptlayout

import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.TotalesDelTicket
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.toReceiptData
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

/**
 * 🔴 DINERO — el ticket de un cobro en efectivo redondeado (Task 10; Codex r3 #6): el TOTAL es la venta exacta ($39.92), el bloque de pago
 * dice «Redondeo: +$0.08», lo recibido y el cambio, y NUNCA sale un descuento (antes el papel deducía uno de lo cobrado).
 */
class RedondeoDeEfectivoEnElTicketTest {

    private fun ticket(venta: Int, redondeo: Int, recibido: Int): ReceiptData {
        // Lo que arma el cobro: el papel desde la VENTA exacta (`buildReceiptSnapshot`), el redondeo aparte.
        val papel = TotalesDelTicket.desdeLoCobrado(cobrado = venta, propina = 0, subtotalBruto = venta, cargo = 0, impuestoAgregado = 0)
        return ReceiptData(
            orderNumber = "1042", orderType = "En tienda",
            items = listOf(ReceiptItem(name = "Café", quantity = 1, unitPrice = venta, totalPrice = venta)),
            subtotal = papel.subtotal, taxAmount = papel.impuesto, discountAmount = papel.descuento.takeIf { it > 0 }, total = papel.total,
            paymentMethod = "Efectivo", venueName = "Un negocio", date = Date(0),
            cashTendered = recibido, changeAmount = recibido - venta - redondeo, cashRoundingCents = redondeo,
        )
    }

    private fun texto(r: ReceiptData) =
        ReceiptLayoutInterpreter.interpret(CanonicalLayout.BLOCKS, ReceiptInputMapper.map(r, null, false, "America/Mexico_City", null), 32)
            .filterIsInstance<LogicalLine.Text>().joinToString("\n") { it.text }

    @Test
    fun `hacia arriba - TOTAL exacto, renglon Redondeo, recibido y cambio, sin descuento`() {
        val t = texto(ticket(venta = 3_992, redondeo = 8, recibido = 5_000))
        assertTrue(t, Regex("TOTAL:\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo:\\s+\\+\\$0\\.08").containsMatchIn(t))
        assertTrue(t, Regex("Recibido:\\s+\\$50\\.00").containsMatchIn(t))
        assertTrue(t, Regex("Cambio:\\s+\\$10\\.00").containsMatchIn(t))
        assertFalse(t, t.contains("Descuento"))
    }

    @Test
    fun `hacia abajo - el redondeo negativo tampoco es un descuento`() {
        val t = texto(ticket(venta = 3_992, redondeo = -42, recibido = 4_000))
        assertTrue(t, Regex("TOTAL:\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo:\\s+-\\$0\\.42").containsMatchIn(t))
        assertTrue(t, Regex("Cambio:\\s+\\$0\\.50").containsMatchIn(t))
        assertFalse(t, t.contains("Descuento"))
    }

    @Test
    fun `sin redondeo el ticket queda como hoy`() {
        assertFalse(texto(ticket(venta = 3_992, redondeo = 0, recibido = 5_000)).contains("Redondeo"))
    }

    @Test
    fun `la reimpresion desde el detalle movil real imprime su renglon Redondeo`() {
        val json = Json { ignoreUnknownKeys = true }
        val tx = json.decodeFromString<Transaction>(
            """{"id":"pago-1","orderNumber":"1042","method":"CASH","amount":39.92,"tipAmount":0,"cashRoundingAmount":0.08,"createdAt":"2026-11-27T18:00:00.000Z"}""",
        )
        assertEquals(0.08, tx.cashRoundingAmount, 0.0)

        val t = texto(tx.toReceiptData(venueName = "Un negocio"))

        assertTrue(t, Regex("TOTAL:\\s+\\$39\\.92").containsMatchIn(t))
        assertTrue(t, Regex("Redondeo:\\s+\\+\\$0\\.08").containsMatchIn(t))
        assertFalse(t, t.contains("Descuento"))
    }

    @Test
    fun `un detalle de un servidor de antes sin el campo reimprime sin redondeo`() {
        val tx = Json { ignoreUnknownKeys = true }.decodeFromString<Transaction>("""{"id":"pago-1","method":"CASH","amount":39.92}""")
        assertEquals(0.0, tx.cashRoundingAmount, 0.0)
        assertFalse(texto(tx.toReceiptData(venueName = "Un negocio")).contains("Redondeo"))
    }
}
