package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.receiptlayout.LogicalLine
import com.avoqado.pos.printing.receiptlayout.ReceiptBlock
import com.avoqado.pos.printing.receiptlayout.ReceiptInputMapper
import com.avoqado.pos.printing.receiptlayout.ReceiptLayoutInterpreter
import com.avoqado.pos.transactions.data.model.TicketTotalsDto
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionDetailResponse
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class TransactionReprintReceiptTest {

    private val cuando = Date(1_788_380_000_000L)

    @Test
    fun `P1 la reimpresion lleva su hora y conserva la tarjeta como marca y ultimos 4`() {
        val tx = Transaction(id = "pay_123456", method = "CARD", amount = 45.0, cardBrand = "VISA", maskedPan = "411111******4242")
        val r = tx.toReceiptData(venueName = "Testarudo", reprintedAt = cuando)
        assertEquals(cuando, r.reprintedAt)
        assertEquals("Tarjeta", r.paymentMethod)
        assertEquals("VISA", r.cardBrand)
        assertEquals("4242", r.cardLastFour)
    }

    /** D4 (mesas40): la reimpresión dice el mismo tipo de orden que el ticket del cobro, cuando el servidor lo manda. */
    @Test
    fun `D4 la reimpresion dice Mesa N o el cumplimiento, y En el local si el servidor no lo manda`() {
        fun tipo(tx: Transaction) = tx.toReceiptData(venueName = "T", reprintedAt = cuando).orderType
        assertEquals("Mesa 5", tipo(Transaction(id = "p1", method = "CASH", amount = 10.0, orderType = "DINE_IN", tableNumber = "5")))
        assertEquals("Para llevar", tipo(Transaction(id = "p2", method = "CASH", amount = 10.0, orderType = "TAKEOUT")))
        assertEquals("En el local", tipo(Transaction(id = "p3", method = "CASH", amount = 10.0)))
    }

    /** Cuenta con nombre (Codex r5 #8): la reimpresión dice el nombre de la cuenta, como el ticket del cobro. */
    @Test
    fun `r5-8 la reimpresion dice el nombre de la cuenta y sin etiqueta queda como hoy`() {
        fun tipo(tx: Transaction) = tx.toReceiptData(venueName = "T", reprintedAt = cuando).orderType
        val base = Transaction(id = "p1", method = "CASH", amount = 10.0, orderType = "DINE_IN", tableNumber = "Barra 3")
        assertEquals("Juan", tipo(base.copy(etiqueta = "Juan")))
        assertEquals("Mesa 5", tipo(base.copy(tableNumber = "5")))
        assertEquals("Mesa 5", tipo(base.copy(tableNumber = "5", etiqueta = " ")))
    }

    /** hz:eee2741e:D2: la reimpresión agrupa el combo como el ticket del cobro y dice los kilos; con un SERVIDOR viejo, como antes. */
    @Test
    fun `D2 la reimpresion dice el nombre del combo con su precio y los kilos de lo pesado`() {
        fun renglones(json: String) =
            Json { ignoreUnknownKeys = true }.decodeFromString<Transaction>(json).toReceiptData(venueName = "T", reprintedAt = cuando).items
        fun pieza(nombre: String, combo: String) =
            """{"productName":"$nombre","unitPrice":50,"total":40,"orderPromotionId":"op1"$combo}"""
        val nombrado = ""","promotionName":"Combo Desayuno""""
        val jamon = """{"productName":"Jamón","unitPrice":420,"total":147,"weightQuantity":0.35}"""
        val papel = renglones("""{"id":"p1","amount":227,"items":[${pieza("Café", nombrado)},$jamon,${pieza("Pan", nombrado)}]}""")
        assertEquals(listOf("Combo Desayuno" to 8000, "Café" to 0, "Pan" to 0, "Jamón" to 14700), papel.map { it.name to it.totalPrice })
        assertEquals(listOf(true, false, false, false), papel.map { it.isComboHeader })
        assertEquals(listOf(false, true, true, false), papel.map { it.isComboComponent })
        assertEquals("0.350 kg × \$420.00/kg", papel.last().weightSummary)
        val regalada = renglones("""{"id":"p1","amount":80,"items":[${pieza("Café", nombrado)},${pieza("Pan", "$nombrado,\"isCortesia\":true")}]}""")
        assertEquals(listOf("Combo Desayuno", "Café", "Pan (Cortesía)"), regalada.map { it.name })
        val viejo = renglones("""{"id":"p1","amount":40,"items":[${pieza("Café", "")}]}""")
        assertEquals(listOf("Café" to 4000), viejo.map { it.name to it.totalPrice })
    }

    @Test
    fun `efectivo sigue siendo Efectivo y sin datos de tarjeta`() {
        val r = Transaction(id = "pay_1", method = "CASH", amount = 10.0).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals("Efectivo", r.paymentMethod)
        assertNull(r.cardLastFour)
        assertNull(r.cardBrand)
    }

    // MARK: - Reimpresión desde el comprobante COMPLETO (IVA por producto, plan 7a, Tarea 8; r2 R2-9, r3 R3-11; ruling A7-R6)

    private fun cuadra(r: ReceiptData) =
        r.total == r.subtotal - (r.discountAmount ?: 0) + (r.serviceChargeAmount ?: 0) + r.taxAmount + (r.tipAmount ?: 0)

    private fun comprobante(kind: String = "COBRO", desglosado: Boolean = true, subtotal: Double, serviceCharge: Double = 0.0,
                            addedTax: Double = 0.0, tip: Double = 0.0) =
        TicketTotalsDto(kind, desglosado, subtotal, serviceCharge, addedTax, tip, subtotal + serviceCharge + addedTax + tip)

    /** Los renglones de dinero tal como salen en el PAPEL (intérprete real, bloque de totales). */
    private fun renglonesDelPapel(r: ReceiptData): List<String> =
        ReceiptLayoutInterpreter.interpret(
            listOf(ReceiptBlock.Totals()),
            ReceiptInputMapper.map(r, info = null, hasLogo = false, timezone = "America/Mexico_City", appVersion = null),
            PaperWidth.MM80.charsPerLine,
        ).filterIsInstance<LogicalLine.Text>().map { it.text }

    @Test
    fun `P1 r3 R3-11 - emitido por 116 mas 10 de propina, propina corregida despues a 5 - el papel dice 10 y 126`() {
        val r = Transaction(id = "pay_1", method = "CASH", amount = 116.0, tipAmount = 5.0, // el pago vivo, ya corregido
            ticketTotals = comprobante(subtotal = 100.0, addedTax = 16.0, tip = 10.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(10000, r.subtotal)
        assertEquals(1600, r.taxAmount)
        assertEquals(1000, r.tipAmount)
        assertEquals(12600, r.total)
        assertEquals(true, cuadra(r))
    }

    @Test
    fun `P1 r3 R3-11 - importe corregido despues - subtotal, IVA y total del comprobante, nunca mezclados con el importe vivo`() {
        val r = Transaction(id = "pay_1", method = "CASH", amount = 120.0, tipAmount = 0.0,
            ticketTotals = comprobante(subtotal = 100.0, addedTax = 16.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(10000, 1600, 11600), listOf(r.subtotal, r.taxAmount, r.total))
    }

    @Test
    fun `P1 cargo por servicio en su renglon al reimprimir`() {
        val r = Transaction(id = "pay_1", method = "CASH", amount = 115.0, ticketTotals = comprobante(subtotal = 100.0, serviceCharge = 15.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(10000, r.subtotal)
        assertEquals(1500, r.serviceChargeAmount)
        assertEquals(11500, r.total)
        assertEquals(true, cuadra(r))
    }

    @Test
    fun `P1 devolucion total con propina - en positivo, marcada como devolucion, sin IVA agregado`() {
        val r = Transaction(id = "ref_1", method = "CARD", amount = -116.0, tipAmount = -10.0,
            ticketTotals = comprobante(kind = "DEVOLUCION", desglosado = false, subtotal = 116.0, tip = 10.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(true, r.isRefund)
        assertEquals(11600, r.subtotal)
        assertEquals(1000, r.tipAmount)
        assertEquals(12600, r.total)
        assertEquals(0, r.taxAmount)
        assertEquals(true, cuadra(r))
    }

    @Test
    fun `P1 devolucion de SOLO propina - con el comprobante del servidor y con un servidor viejo (r2 R2-6)`() {
        for (tx in listOf(
            Transaction(id = "ref_3", method = "CARD", amount = 0.0, tipAmount = -10.0,
                ticketTotals = comprobante(kind = "DEVOLUCION", desglosado = false, subtotal = 0.0, tip = 10.0)),
            Transaction(id = "ref_3", method = "CARD", amount = 0.0, tipAmount = -10.0),
        )) {
            val r = tx.toReceiptData(venueName = "T", reprintedAt = cuando)
            assertEquals(true, r.isRefund)
            assertEquals(0, r.subtotal)
            assertEquals(1000, r.tipAmount)
            assertEquals(1000, r.total)
        }
    }

    @Test
    fun `servidor viejo - devolucion parcial sin propina por los signos`() {
        val r = Transaction(id = "ref_2", method = "CASH", amount = -50.0).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(true, r.isRefund)
        assertEquals(5000, r.subtotal)
        assertNull(r.tipAmount)
        assertEquals(5000, r.total)
    }

    @Test
    fun `servidor viejo o comprobante sin desglose - la reimpresion queda como hoy, con la leyenda`() {
        for (tx in listOf(
            Transaction(id = "pay_1", method = "CASH", amount = 290.0, tipAmount = 10.0),
            Transaction(id = "pay_1", method = "CASH", amount = 290.0, tipAmount = 10.0,
                ticketTotals = comprobante(desglosado = false, subtotal = 290.0, tip = 10.0)),
        )) {
            val r = tx.toReceiptData(venueName = "T", reprintedAt = cuando)
            assertEquals(listOf(29000, 0, 30000), listOf(r.subtotal, r.taxAmount, r.total))
            assertEquals(false, r.isRefund)
        }
    }

    @Test
    fun `el detalle del servidor trae el comprobante y un servidor viejo no rompe`() {
        val json = Json { ignoreUnknownKeys = true }
        val nuevo = json.decodeFromString<Transaction>(
            """{"id":"p","amount":116.0,"ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":16,"tip":0,"total":116}}""",
        )
        assertEquals(16.0, nuevo.ticketTotals?.addedTax)
        assertNull(json.decodeFromString<Transaction>("""{"id":"p","amount":116.0}""").ticketTotals)
    }

    @Test
    fun `P1 A7-R6 - venta de 100 con 10 de descuento cobrada en 90 - la reimpresion trae el bruto, el descuento y su renglon Venta`() {
        // La reimpresión: el detalle de venta con el comprobante TAL COMO lo manda el servidor (Tarea 4): subtotal BRUTO + discount.
        // El pago vivo dice 85 (corregido después): no se lee. Que el papel sea EL MISMO que el del cobro lo fija, con el productor
        // real del cobro (`buildReceiptSnapshot`), `OrderRequestPromotionTest` (A5 m4).
        val tx = Json { ignoreUnknownKeys = true }.decodeFromString<Transaction>(
            """{"id":"pay_1","method":"CASH","amount":85.0,"ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":100,"discount":10,"serviceCharge":0,"addedTax":0,"tip":0,"total":90}}""",
        )
        val r = tx.toReceiptData(venueName = "T", reprintedAt = cuando)

        assertEquals(listOf(10000, 1000, 0, 9000), listOf(r.subtotal, r.discountAmount, r.taxAmount, r.total))
        assertNull(r.serviceChargeAmount)
        assertNull(r.tipAmount)
        assertEquals(true, cuadra(r))
        // A5 m3: venta sin renglones ⇒ un renglón «Venta» por el SUBTOTAL del comprobante, nunca por el pago vivo ($85).
        assertEquals(listOf("Venta"), r.items.map { it.name })
        assertEquals(listOf(10000), r.items.map { it.totalPrice })
    }

    // MARK: - Lo que decide el comprobante y no el pago vivo (A5 m1, m2; espejo de I4 M1-M3 en iOS)

    @Test
    fun `P1 el kind del comprobante manda sobre los signos del pago - en los dos sentidos (A5 m1)`() {
        // Un REFUND con importe positivo: el servidor lo marca DEVOLUCION por su tipo (`ticketTotals.ts`).
        val devolucion = Transaction(id = "ref_9", method = "CASH", amount = 116.0, tipAmount = 0.0,
            ticketTotals = comprobante(kind = "DEVOLUCION", desglosado = false, subtotal = 116.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(true, devolucion.isRefund)
        assertEquals(11600, devolucion.total)
        // Y al revés: un pago con signo de devolución que el comprobante dice COBRO se reimprime como cobro.
        val cobro = Transaction(id = "pay_9", method = "CASH", amount = -116.0, tipAmount = 0.0,
            ticketTotals = comprobante(subtotal = 116.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(false, cobro.isRefund)
    }

    @Test
    fun `P1 el TOTAL se lee del comprobante, nunca se recalcula - aunque a proposito no cuadre (A5 m2)`() {
        // 100 + 16 + 10 = 126, pero el recibo emitido dice 130: el papel repite el recibo, no lo corrige.
        val r = Transaction(id = "pay_1", method = "CASH", amount = 126.0, tipAmount = 10.0,
            ticketTotals = TicketTotalsDto("COBRO", true, subtotal = 100.0, serviceCharge = 0.0, addedTax = 16.0, tip = 10.0, total = 130.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(10000, 1600, 1000, 13000), listOf(r.subtotal, r.taxAmount, r.tipAmount, r.total))
    }

    @Test
    fun `P1 una devolucion nunca imprime cargo ni IVA agregado aunque el comprobante los traiga (A5 m2)`() {
        val r = Transaction(id = "ref_1", method = "CASH", amount = -116.0,
            ticketTotals = TicketTotalsDto("DEVOLUCION", false, subtotal = 116.0, serviceCharge = 15.0, addedTax = 16.0, tip = 0.0, total = 116.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(true, r.isRefund)
        assertNull("una devolución no lleva cargo por servicio", r.serviceChargeAmount)
        assertEquals("una devolución no lleva IVA agregado", 0, r.taxAmount)
        assertEquals(listOf(11600, 11600), listOf(r.subtotal, r.total))
    }

    // MARK: - A7-R8 (A5 m5): el comprobante se lee tolerante, como iOS

    @Test
    fun `P1 A7-R8 - un comprobante incompleto o raro se ignora y el detalle de la venta no se cae`() {
        val json = Json { ignoreUnknownKeys = true } // la misma configuración que `TransactionRepository`
        for (raro in listOf(
            """{"kind":"COBRO","desglosado":true,"subtotal":100,"addedTax":16,"tip":0,"total":116}""", // sin serviceCharge
            """{"kind":"COBRO","desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":16,"tip":0}""", // sin total
            """{"kind":"COBRO","desglosado":true,"subtotal":"cien","serviceCharge":0,"addedTax":16,"tip":0,"total":116}""",
            """{"kind":"COBRO","desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":16,"tip":0,"total":null}""",
            """{"kind":"CANCELACION","desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":16,"tip":0,"total":116}""",
            """{"kind":7,"desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":16,"tip":0,"total":116}""",
            """[116]""",
            "\"116\"",
        )) {
            val tx = runCatching {
                json.decodeFromString<TransactionDetailResponse>(
                    """{"success":true,"transaction":{"id":"p","method":"CASH","amount":116.0,"tipAmount":0,"ticketTotals":$raro}}""",
                ).transaction
            }.getOrNull()
            assertNotNull("el detalle de la venta se cayó por el comprobante $raro", tx)
            assertNull(raro, tx!!.ticketTotals)
            // La reimpresión cae al respaldo de hoy: el importe del pago, sin desglose.
            val r = tx.toReceiptData(venueName = "T", reprintedAt = cuando)
            assertEquals(listOf(11600, 0, 11600), listOf(r.subtotal, r.taxAmount, r.total))
        }
    }

    @Test
    fun `control A7-R8 - el comprobante completo y el null siguen decodificando igual`() {
        val json = Json { ignoreUnknownKeys = true }
        fun detalle(tt: String) = json.decodeFromString<TransactionDetailResponse>(
            """{"success":true,"transaction":{"id":"p","method":"CASH","amount":116.0,"ticketTotals":$tt}}""",
        ).transaction!!
        assertEquals(
            TicketTotalsDto("DEVOLUCION", false, 100.0, 0.0, 16.0, 0.0, 116.0, discount = 3.0),
            detalle("""{"kind":"DEVOLUCION","desglosado":false,"subtotal":100,"discount":3,"serviceCharge":0,"addedTax":16,"tip":0,"total":116}""").ticketTotals,
        )
        assertNull(detalle("null").ticketTotals)
    }

    @Test
    fun `control - comprobante desglosado sin discount - sin renglon de descuento y con la leyenda`() {
        val r = Transaction(id = "pay_1", method = "CASH", amount = 100.0, ticketTotals = comprobante(subtotal = 100.0))
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertNull(r.discountAmount)
        val papel = renglonesDelPapel(r)
        assertFalse(papel.toString(), papel.any { it.contains("Descuento") })
        assertTrue(papel.toString(), papel.any { it.contains("IVA incluido cuando aplica") })
        assertEquals(10000, r.total)
    }

    // MARK: - D15 (28-oct): la reimpresión de UNA parte de una venta dividida dice «Pago parcial», como el papel del cobro

    private val dosProductos = listOf(
        com.avoqado.pos.transactions.data.model.TransactionItem(productName = "Agua", quantity = 1, unitPrice = 20.0, amount = 20.0),
        com.avoqado.pos.transactions.data.model.TransactionItem(productName = "Café", quantity = 1, unitPrice = 10.0, amount = 10.0),
    )

    @Test
    fun `D15 - la parte de una venta dividida se reimprime con un renglon Pago parcial y su importe`() {
        val parte = comprobante(desglosado = false, subtotal = 15.0, tip = 2.0).copy(parcial = true)
        val r = Transaction(id = "pay_p1", method = "CASH", amount = 15.0, tipAmount = 2.0, items = dosProductos, ticketTotals = parte)
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf("Pago parcial"), r.items.map { it.name })
        assertEquals(1500, r.items.single().totalPrice)
        assertEquals(1500, r.subtotal)
        assertEquals(1700, r.total)
        assertTrue(cuadra(r))
    }

    @Test
    fun `D15 - sin la marca (venta completa o recibo de antes) la reimpresion enumera sus productos como hoy`() {
        val r = Transaction(id = "pay_c", method = "CASH", amount = 30.0, items = dosProductos,
            ticketTotals = comprobante(subtotal = 30.0)).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf("Agua", "Café"), r.items.map { it.name })
    }

    @Test
    fun `D15 - el detalle del servidor trae la marca parcial y uno sin ella decodifica igual`() {
        val json = Json { ignoreUnknownKeys = true }
        val con = json.decodeFromString<TransactionDetailResponse>(
            """{"success":true,"transaction":{"id":"p","method":"CASH","amount":15,"ticketTotals":{"kind":"COBRO","desglosado":false,"subtotal":15,"serviceCharge":0,"addedTax":0,"tip":0,"total":15,"parcial":true}}}""")
        assertEquals(true, con.transaction?.ticketTotals?.parcial)
        val sin = json.decodeFromString<TransactionDetailResponse>(
            """{"success":true,"transaction":{"id":"p","method":"CASH","amount":15,"ticketTotals":{"kind":"COBRO","desglosado":false,"subtotal":15,"serviceCharge":0,"addedTax":0,"tip":0,"total":15}}}""")
        assertNull(sin.transaction?.ticketTotals?.parcial)
    }

    // MARK: - D1 (28-oct): la reimpresión de una parte con «fotocopia del ticket» pinta la copia, no la venta

    private fun copiaDeCafe(descuento: Int = 300) = com.avoqado.pos.transactions.data.model.LineasDelTicketDto(
        lineas = listOf(com.avoqado.pos.transactions.data.model.LineaDelTicketDto("Café", 1.0, 3000, 3000)),
        subtotalCents = 3000, descuentoCents = descuento,
    )

    @Test
    fun `D1 - con copia la reimpresion pinta sus renglones, su subtotal y su Descuento`() {
        // Café $30 + Agua $20 con 10 % de cuenta; la parte de Café cobró $27. El servidor la marca parcial y guardó la copia.
        val parte = comprobante(desglosado = false, subtotal = 27.0).copy(parcial = true)
        val r = Transaction(id = "pay_cafe", method = "CASH", amount = 27.0, items = dosProductos, ticketTotals = parte,
            lineasDelTicket = copiaDeCafe()).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf("Café"), r.items.map { it.name })
        assertEquals(3000, r.items.single().totalPrice)
        assertEquals(3000, r.subtotal)
        assertEquals(300, r.discountAmount)
        assertEquals(2700, r.total)
        assertTrue(cuadra(r))
        val papel = renglonesDelPapel(r)
        assertTrue(papel.toString(), papel.any { it.contains("Descuento") })
    }

    @Test
    fun `D1 - la copia manda aunque el comprobante no diga parcial, y sin cargo ni IVA aparte`() {
        val r = Transaction(id = "pay_x", method = "CASH", amount = 27.0, items = dosProductos,
            ticketTotals = comprobante(subtotal = 27.0).copy(addedTax = 4.32, serviceCharge = 1.0, total = 27.0),
            lineasDelTicket = copiaDeCafe()).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf("Café"), r.items.map { it.name })
        assertEquals(0, r.taxAmount)
        assertNull(r.serviceChargeAmount)
        assertTrue(cuadra(r))
    }

    @Test
    fun `D1 - peso, nota, area, cortesia y piezas del combo llegan a su renglon`() {
        val copia = com.avoqado.pos.transactions.data.model.LineasDelTicketDto(
            lineas = listOf(
                com.avoqado.pos.transactions.data.model.LineaDelTicketDto("Queso", 1.0, 18270, 18270, peso = "0.435 kg × \$420.00/kg",
                    nota = "Rebanado", area = "Cremería · Vale 9016719357", modificadores = listOf("Extra")),
                com.avoqado.pos.transactions.data.model.LineaDelTicketDto("Combo del día", 1.0, 10000, 10000),
                com.avoqado.pos.transactions.data.model.LineaDelTicketDto("Hamburguesa", 1.0, 0, 0, pieza = true),
                com.avoqado.pos.transactions.data.model.LineaDelTicketDto("Postre", 1.0, 5000, 0, cortesia = true),
            ),
            subtotalCents = 28270, descuentoCents = 0,
        )
        val r = Transaction(id = "pay_q", method = "CASH", amount = 282.70, ticketTotals = comprobante(subtotal = 282.70),
            lineasDelTicket = copia).toReceiptData(venueName = "T", reprintedAt = cuando)
        val queso = r.items[0]
        assertEquals("0.435 kg × \$420.00/kg", queso.weightSummary)
        assertEquals("Rebanado", queso.note)
        assertEquals("Cremería · Vale 9016719357", queso.areaSourceLabel)
        assertEquals(listOf("Extra"), queso.modifiers)
        assertTrue(r.items[1].isComboHeader)
        assertTrue(r.items[2].isComboComponent)
        assertEquals("", r.items[2].formattedPrice)
        assertTrue(r.items[3].isCortesia)
        assertEquals(28270, r.subtotal)
    }

    @Test
    fun `D1 - sin copia la parte sigue saliendo Pago parcial como hoy`() {
        val parte = comprobante(desglosado = false, subtotal = 15.0).copy(parcial = true)
        val r = Transaction(id = "pay_p", method = "CASH", amount = 15.0, items = dosProductos, ticketTotals = parte)
            .toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf("Pago parcial"), r.items.map { it.name })
    }

    @Test
    fun `D1 - el detalle trae la copia aparte, una copia rara cuenta como ausente y el detalle no se cae`() {
        val json = Json { ignoreUnknownKeys = true } // la misma configuración que `TransactionRepository`
        fun detalle(copia: String) = json.decodeFromString<TransactionDetailResponse>(
            """{"success":true,"transaction":{"id":"p","method":"CASH","amount":27,"lineasDelTicket":$copia}}""",
        ).transaction!!
        assertEquals(copiaDeCafe(),
            detalle("""{"lineas":[{"nombre":"Café","cantidad":1,"unitarioCents":3000,"totalCents":3000}],"subtotalCents":3000,"descuentoCents":300}""")
                .lineasDelTicket)
        assertNull(detalle("""{"lineas":[],"subtotalCents":0,"descuentoCents":0}""").lineasDelTicket)
        assertNull(detalle("""{"lineas":"no","subtotalCents":0}""").lineasDelTicket)
        assertNull(detalle("null").lineasDelTicket)
        assertEquals("p", detalle("""{"raro":true}""").id)
    }

    /**
     * D41 «C» (tarjeta `hz:nube0000:naec8c3f`): Coca $25 + Agua $20 de cortesía + Café $30, 10 % de cuenta, cobrado $49.50. El SERVIDOR
     * manda `ticketTotals` como lo entienden las apps publicadas ($55 · −$5.50: la Agua en $0) y, aparte, `cortesiaDelTicket` (20) y en
     * cada renglón `totalEnElTicket`. La reimpresión nueva dice $75 · −$25.50 con la Agua a $20.00, igual que Mostrador y el digital.
     */
    @Test
    fun `D41 la reimpresion de una venta con cortesia de Mesas suma la cortesia, pinta la Agua a su bruto y cuadra`() {
        val json = Json { ignoreUnknownKeys = true }
        val t = json.decodeFromString<TransactionDetailResponse>(
            """{"success":true,"transaction":{"id":"p","method":"CASH","amount":49.5,"cortesiaDelTicket":20,
                "ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":55,"discount":5.5,"serviceCharge":0,"addedTax":0,"tip":0,"total":49.5},
                "items":[{"id":"c","productName":"Coca","quantity":1,"unitPrice":25,"total":25,"totalEnElTicket":25},
                         {"id":"a","productName":"Agua","quantity":1,"unitPrice":20,"total":0,"totalEnElTicket":20},
                         {"id":"f","productName":"Café","quantity":1,"unitPrice":30,"total":30,"totalEnElTicket":30}]}}""",
        ).transaction!!
        val r = t.toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(7500, 2550, 4950), listOf(r.subtotal, r.discountAmount, r.total))
        assertEquals(listOf(2500, 2000, 3000), r.items.map { it.totalPrice })
        assertEquals(r.subtotal, r.items.sumOf { it.totalPrice })
        assertEquals(true, cuadra(r))
        // `total` sigue siendo el de la orden: lo leen las devoluciones (una cortesía no se devuelve).
        assertEquals(0.0, t.items[1].amount, 0.0)

        // Mostrador: el SERVIDOR ya guarda la Agua a precio lleno y no manda `cortesiaDelTicket`: el mismo papel.
        val mostrador = json.decodeFromString<Transaction>(
            """{"id":"m","method":"CASH","amount":49.5,
                "ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":75,"discount":25.5,"serviceCharge":0,"addedTax":0,"tip":0,"total":49.5},
                "items":[{"productName":"Coca","total":25,"totalEnElTicket":25},{"productName":"Agua","total":20,"totalEnElTicket":20},
                         {"productName":"Café","total":30,"totalEnElTicket":30}]}""",
        ).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(7500, 2550, 4950), listOf(mostrador.subtotal, mostrador.discountAmount, mostrador.total))
        assertEquals(listOf(2500, 2000, 3000), mostrador.items.map { it.totalPrice })
    }

    @Test
    fun `D41 sin cortesiaDelTicket (SERVIDOR viejo o recibo de antes) la reimpresion sale como hoy, y una devolucion o copia D1 no la suman`() {
        val json = Json { ignoreUnknownKeys = true }
        val viejo = json.decodeFromString<Transaction>(
            """{"id":"p","method":"CASH","amount":49.5,
                "ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":55,"discount":5.5,"serviceCharge":0,"addedTax":0,"tip":0,"total":49.5},
                "items":[{"productName":"Coca","total":25,"totalEnElTicket":25},{"productName":"Agua","total":0,"totalEnElTicket":20},
                         {"productName":"Café","total":30,"totalEnElTicket":30}]}""",
        ).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(5500, 550, 4950), listOf(viejo.subtotal, viejo.discountAmount, viejo.total))
        assertEquals(listOf(2500, 0, 3000), viejo.items.map { it.totalPrice })
        // Una devolución no suma la cortesía aunque llegue el campo.
        val devolucion = json.decodeFromString<Transaction>(
            """{"id":"d","method":"CASH","amount":-10,"cortesiaDelTicket":20,
                "ticketTotals":{"kind":"DEVOLUCION","desglosado":false,"subtotal":10,"serviceCharge":0,"addedTax":0,"tip":0,"total":10}}""",
        ).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(1000, 1000), listOf(devolucion.subtotal, devolucion.total))
        assertNull(devolucion.discountAmount)
    }

    /**
     * Codex r5 #2 de D41: dos renglones de $12,000,000 dados de cortesía y un artículo de $100. El papel guarda centavos en Int (~$21
     * millones): sumar la cortesía se desbordaba e imprimía un subtotal negativo. Si la suma no cabe, no se suma: sale como antes, cuadrada.
     */
    @Test
    fun `D41 r5 - una cortesia que no cabe en el papel no se suma ni desborda - sale como antes, cuadrada`() {
        val json = Json { ignoreUnknownKeys = true }
        val r = json.decodeFromString<Transaction>(
            """{"id":"p","method":"CASH","amount":100,"cortesiaDelTicket":24000000,
                "ticketTotals":{"kind":"COBRO","desglosado":true,"subtotal":100,"serviceCharge":0,"addedTax":0,"tip":0,"total":100},
                "items":[{"productName":"A","total":0,"totalEnElTicket":12000000},{"productName":"B","total":0,"totalEnElTicket":12000000},
                         {"productName":"C","total":100,"totalEnElTicket":100}]}""",
        ).toReceiptData(venueName = "T", reprintedAt = cuando)
        assertEquals(listOf(10000, 10000), listOf(r.subtotal, r.total))
        assertNull(r.discountAmount)
        assertEquals(listOf(0, 0, 10000), r.items.map { it.totalPrice })
        assertTrue(r.subtotal > 0)
        assertEquals(true, cuadra(r))
    }
}
