package com.avoqado.pos.payment

import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.presentation.reciboFinalDeLaCuenta
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.PreBillBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:d97109a2:D2 (Codex r1): el ticket final de una cuenta de Más › Cuentas sale de la lectura del SERVIDOR de DESPUÉS del cobro. */
class ReciboFinalDeLaCuentaTest {
    /** El ticket de este cobro: $80 en efectivo, recibió $100, cambio $20. */
    private val base = ReceiptData(orderNumber = "ORD", orderType = "En tienda", items = emptyList(), subtotal = 8000, taxAmount = 0,
        total = 8000, paymentMethod = "Efectivo", venueName = "Negocio", cashTendered = 10000, changeAmount = 2000)
    private val pagoDe20 = OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH")

    private fun cuenta(pagos: List<OrderDetailPayment>, total: Int = 10000, propina: Int = 0, status: String = "PAID") = OrderDetail("o",
        orderNumber = "ORD-7", paymentStatus = status, esDeMesa = false, subtotal = 100.0, total = total / 100.0,
        preBillBalance = PreBillBalance(total, pagos.filter { it.amount > 0 }.sumOf { (it.amount + it.tipAmount) * 100 }.toInt(),
            if (status == "PAID") 0 else 1000, propina),
        payments = pagos,
        items = listOf(OrderDetailItem(id = "i1", productId = "p", productName = "Café", quantity = 1, unitPrice = 100.0, total = 100.0)))

    @Test fun traeLosProductosYCadaPagoTambienElDeOtraCaja() {
        // Al abrir: $20 en efectivo. Mientras, otra caja abonó $30 con tarjeta. Este cobro: $50 en efectivo, recibió $100, cambio $50.
        val t = reciboFinalDeLaCuenta(base.copy(total = 5000, subtotal = 5000, changeAmount = 5000), cuenta(listOf(
            OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH"),
            OrderDetailPayment("p1", 30.0, 0.0, "COMPLETED", "CREDIT_CARD"),
            OrderDetailPayment("p2", 50.0, 0.0, "COMPLETED", "CASH"))), "p2")!!
        assertEquals(listOf("Café"), t.items.map { it.name })
        assertEquals("el folio de la cuenta", "ORD-7", t.orderNumber)
        assertEquals(listOf("Efectivo", "Tarjeta", "Efectivo"), t.pagos?.map { it.etiqueta })
        assertEquals("la suma de los pagos es el total", listOf(2000, 3000, 5000), t.pagos?.map { it.montoCents })
        assertEquals(10000, t.total)
        assertEquals("recibido y cambio, sólo de este pago", listOf(null, null, 10000), t.pagos?.map { it.recibidoCents })
        assertEquals(listOf(null, null, 5000), t.pagos?.map { it.cambioCents })
    }

    @Test fun laPropinaDeEsteCobroEntraEnElTotalDelServidor() {
        // Cuenta de $100 con $20 abonados; al liquidar los $80 el cliente deja $10 de propina: el SERVIDOR dice total $110.
        val t = reciboFinalDeLaCuenta(base.copy(total = 9000, tipAmount = 1000, changeAmount = 1000), cuenta(listOf(
            OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH"),
            OrderDetailPayment("p2", 80.0, 10.0, "COMPLETED", "CASH")), total = 11000, propina = 1000), "p2")!!
        assertEquals(listOf(2000, 9000), t.pagos?.map { it.montoCents })
        assertEquals(1000, t.tipAmount)
        assertEquals(11000, t.total)
        assertEquals("los pagos suman el total", t.total, t.pagos!!.sumOf { it.montoCents })
    }

    @Test fun laEtiquetaDeEstePagoEsLaQueEligioLaCajera() {
        val t = reciboFinalDeLaCuenta(base.copy(paymentMethod = "Tarjeta (otra terminal)", cashTendered = null, changeAmount = null),
            cuenta(listOf(OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH"), OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "OTHER"))),
            "p2")!!
        assertEquals(listOf("Efectivo", "Tarjeta (otra terminal)"), t.pagos?.map { it.etiqueta })
        // Codex r4 #3: «Ya pagó de otra forma › Tarjeta de débito»: el SERVIDOR lo guarda como DEBIT_CARD («Tarjeta»); manda lo elegido.
        val debito = reciboFinalDeLaCuenta(base.copy(paymentMethod = "Tarjeta de débito", cashTendered = null, changeAmount = null),
            cuenta(listOf(OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH"), OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "DEBIT_CARD"))),
            "p2")!!
        assertEquals(listOf("Efectivo", "Tarjeta de débito"), debito.pagos?.map { it.etiqueta })
    }

    @Test fun elAnticipoPagadoEnLineaVaComoUnPagoMas() {
        // Codex r4 #4: reserva de $100 con $20 de anticipo en línea (aparte de `payments`); la caja cobra $80.
        val t = reciboFinalDeLaCuenta(base, cuenta(listOf(OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH"))).copy(
            pagadoEnLineaCents = 2000), "p2")!!
        assertEquals(listOf("Pagado en línea", "Efectivo"), t.pagos?.map { it.etiqueta })
        assertEquals(listOf(2000, 8000), t.pagos?.map { it.montoCents })
    }

    @Test fun unaCuentaDePlataformaConservaSuTicket() {
        // Codex r4 #2: Rappi guarda aparte lo que cobra por su cuenta; el papel contaría mal el efectivo.
        assertNull(reciboFinalDeLaCuenta(base, cuenta(listOf(pagoDe20, OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH")))
            .copy(source = "RAPPI"), "p2"))
    }

    @Test fun conUnReembolsoSaleElTicketDeSiempre() {
        assertNull(reciboFinalDeLaCuenta(base, cuenta(listOf(
            OrderDetailPayment("p0", 50.0, 0.0, "COMPLETED", "CASH"),
            OrderDetailPayment("r0", -50.0, 0.0, "COMPLETED", "CASH"),
            OrderDetailPayment("p2", 100.0, 0.0, "COMPLETED", "CASH"))), "p2"))
    }

    @Test fun siLaLecturaNoDicePagadaONoTraeEstePagoSaleElDeSiempre() {
        val pagos = listOf(OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "CASH"), OrderDetailPayment("p2", 70.0, 0.0, "COMPLETED", "CASH"))
        assertNull("sigue debiendo", reciboFinalDeLaCuenta(base, cuenta(pagos, status = "PARTIAL"), "p2"))
        assertNull("la lectura todavía no trae este pago", reciboFinalDeLaCuenta(base, cuenta(pagos), "p9"))
        assertNull("sin id del pago", reciboFinalDeLaCuenta(base, cuenta(pagos), null))
    }

    /** hz:ea7cb746:D2: de un solo pago el papel decía «Saldo pendiente» y los últimos 4 del id; ahora dice la cuenta, con el formato de siempre. */
    @Test fun unaCuentaQueSePagaDeUnaVezTraeSusProductosYSuFolioConElFormatoDeSiempre() {
        val deEsteCobro = base.copy(orderNumber = "y2nn", total = 10000, subtotal = 10000, cashTendered = 20000, changeAmount = 10000,
            transactionId = "p2", items = listOf(com.avoqado.pos.printing.data.model.ReceiptItem("Saldo pendiente", 1, 10000, 10000)))
        val t = reciboFinalDeLaCuenta(deEsteCobro, cuenta(listOf(OrderDetailPayment("p2", 100.0, 0.0, "COMPLETED", "CASH"))), "p2")!!
        assertEquals(listOf("Café"), t.items.map { it.name })
        assertEquals("ORD-7", t.orderNumber)
        assertEquals(10000, t.total)
        assertNull("sin la lista de pagos: una sola forma de pago va en su renglón de siempre", t.pagos)
        assertEquals(listOf("Efectivo", 20000, 10000, "p2"), listOf(t.paymentMethod, t.cashTendered, t.changeAmount, t.transactionId))
    }

    /** Codex r1 #1: con un solo pago el total impreso va junto a «Recibido» y «Cambio»: si difiere aunque sea un centavo, el de este cobro. */
    @Test fun deUnSoloPagoElTotalEsExactamenteLoCobrado() {
        assertNull(reciboFinalDeLaCuenta(base.copy(total = 10000),
            cuenta(listOf(OrderDetailPayment("p2", 100.0, 0.0, "COMPLETED", "CASH")), total = 10001), "p2"))
    }

    /** Codex r1 #3: «Cerrar cuenta ($0.00)» (un premio o una cortesía cubrió todo) también dice qué se llevó el cliente. */
    @Test fun laCuentaQueSeCierraEnCeroTraeSusProductosYSuDescuento() {
        val enCero = cuenta(listOf(OrderDetailPayment("p2", 0.0, 0.0, "COMPLETED", "CASH")), total = 0).copy(discountAmount = 100.0)
        val t = reciboFinalDeLaCuenta(base.copy(total = 0, subtotal = 0, cashTendered = null, changeAmount = null), enCero, "p2")!!
        assertEquals(listOf("Café"), t.items.map { it.name })
        assertEquals(listOf(10000, 10000, 0), listOf(t.subtotal, t.discountAmount, t.total))
        assertEquals("Efectivo", t.paymentMethod)
        assertNull(t.pagos)
        assertNull("si ese pago no está en la lectura, no se afirma nada", reciboFinalDeLaCuenta(base, enCero, "otro"))
    }

    /** Codex r1 #2: lo vendido por peso dice sus kilos, como en el ticket del mostrador. */
    @Test fun loVendidoPorPesoDiceSusKilos() {
        val c = cuenta(listOf(OrderDetailPayment("p2", 315.0, 0.0, "COMPLETED", "CASH")), total = 31500).copy(subtotal = 315.0,
            items = listOf(OrderDetailItem(id = "i1", productName = "Arrachera", quantity = 1, unitPrice = 420.0, total = 315.0, weightQuantity = 0.75)))
        assertEquals("0.750 kg × $420.00/kg", reciboFinalDeLaCuenta(base.copy(total = 31500), c, "p2")!!.items.single().weightSummary)
    }

    @Test fun deUnSoloPagoConTarjetaPropinaYDescuentoElPapelCuadra() {
        // $100 de productos − $10 de descuento + $9 de propina = $99, con tarjeta.
        val t = reciboFinalDeLaCuenta(
            base.copy(total = 9900, subtotal = 9000, tipAmount = 900, paymentMethod = "Tarjeta", cardLastFour = "4242", cardBrand = "VISA",
                cashTendered = null, changeAmount = null),
            cuenta(listOf(OrderDetailPayment("p2", 90.0, 9.0, "COMPLETED", "CREDIT_CARD")), total = 9900, propina = 900).copy(discountAmount = 10.0),
            "p2")!!
        assertEquals(listOf(10000, 1000, 900, 9900), listOf(t.subtotal, t.discountAmount, t.tipAmount, t.total))
        assertEquals(listOf("Tarjeta", "4242", "VISA"), listOf(t.paymentMethod, t.cardLastFour, t.cardBrand))
    }

    @Test fun deUnSoloPagoConservaElRedondeoYNombraLaTarjetaDeRegalo() {
        val efectivo = reciboFinalDeLaCuenta(base.copy(total = 10000, cashRoundingCents = -42),
            cuenta(listOf(OrderDetailPayment("p2", 100.0, 0.0, "COMPLETED", "CASH"))), "p2")!!
        assertEquals(-42, efectivo.cashRoundingCents)
        val saldo = reciboFinalDeLaCuenta(base.copy(total = 10000, paymentMethod = "Tarjeta", cashTendered = null, changeAmount = null),
            cuenta(listOf(OrderDetailPayment("p2", 100.0, 0.0, "COMPLETED", "OTHER", esSaldoDeTarjeta = true))), "p2")!!
        assertEquals("Tarjeta de regalo", saldo.paymentMethod)
    }

    @Test fun cadaAbonoDeAntesSaleConSuNombreYElEfectivoSigueSiendoEfectivo() {
        // hz:89bb2e77:D1: antes «Vales» y «Tarjeta (otra terminal)» salían «Otra forma de pago». Una máquina de efectivo sigue
        // «Efectivo».
        val t = reciboFinalDeLaCuenta(base.copy(total = 2000), cuenta(listOf(
            OrderDetailPayment("p0", 30.0, 0.0, "COMPLETED", "OTHER", tenderLabel = "Vales"),
            OrderDetailPayment("p1", 20.0, 0.0, "COMPLETED", "OTHER", tenderLabel = "Tarjeta (otra terminal)"),
            OrderDetailPayment("p3", 30.0, 0.0, "COMPLETED", "CASH", tenderLabel = "Efectivo · máquina"),
            OrderDetailPayment("p2", 20.0, 0.0, "COMPLETED", "CASH"))), "p2")!!
        assertEquals(listOf("Vales", "Tarjeta (otra terminal)", "Efectivo", "Efectivo"), t.pagos?.map { it.etiqueta })
    }

    @Test fun unaFormaDePagoLlamadaEfectivoNoEsEfectivo() {
        // Codex r6 #1: la mesa decide con esto si SU efectivo entró; con la etiqueta, un pago externo llamado «Efectivo» la dejaba trabada.
        val pagos = cuenta(listOf(OrderDetailPayment("p0", 20.0, 0.0, "COMPLETED", "OTHER", tenderLabel = "Efectivo"),
            OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH"))).comoEstadoDeLaCuenta()!!.pagos
        assertEquals(listOf("Efectivo" to false, "Efectivo" to true), pagos.map { it.etiqueta to it.esEfectivo })
    }

    @Test fun conUnaPropinaDevueltaSaleElDeSiempre() {
        // Codex r2 #4: el SERVIDOR guarda la devolución de sólo la propina con amount=0 y tipAmount negativo.
        assertNull(reciboFinalDeLaCuenta(base, cuenta(listOf(
            OrderDetailPayment("p0", 20.0, 10.0, "COMPLETED", "CASH"),
            OrderDetailPayment("r0", 0.0, -10.0, "COMPLETED", "CASH"),
            OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH"))), "p2"))
    }

    @Test fun unaPropinaCobradaSolaVaComoUnPagoMas() {
        // Codex r7 #3: la integración de caja registra la propina aparte ($0 + $10); la venta cuadra en $110.
        val t = reciboFinalDeLaCuenta(base, cuenta(listOf(pagoDe20, OrderDetailPayment("pr", 0.0, 10.0, "COMPLETED", "CREDIT_CARD"),
            OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH")), total = 11000, propina = 1000), "p2")!!
        assertEquals(listOf("Efectivo" to 2000, "Efectivo" to 8000, "Tarjeta" to 1000), t.pagos?.map { it.etiqueta to it.montoCents })
        assertEquals(11000, t.total)
    }

    @Test fun enUnaMesaAtendioSuMeseroSegunElServidor() {
        // Codex r7 #4: reasignaron la mesa a Luis mientras Ana cobraba: el ticket y su copia salen de la misma lectura.
        val pagos = cuenta(listOf(pagoDe20, OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH")))
        val luis = com.avoqado.pos.tables.data.TableWaiter("w", "Luis")
        fun atendio(deMesa: Boolean?, mesero: com.avoqado.pos.tables.data.TableWaiter?) =
            reciboFinalDeLaCuenta(base.copy(cashierName = "Ana"), pagos.copy(esDeMesa = deMesa, waiter = mesero), "p2")!!.cashierName
        assertEquals("Luis", atendio(true, luis))
        assertEquals("sin mesero asignado", "Ana", atendio(true, null))
        assertEquals("mostrador", "Ana", atendio(false, luis))
        assertEquals("SERVIDOR viejo", "Ana", atendio(null, luis))
    }

    @Test fun siLosPagosNoSumanElTotalSaleElDeSiempre() {
        // Codex r2 #5: una tarjeta tardía cobró otros $80 sobre una cuenta ya pagada (sobrepago real).
        assertNull(reciboFinalDeLaCuenta(base, cuenta(listOf(pagoDe20,
            OrderDetailPayment("p2", 80.0, 0.0, "COMPLETED", "CASH"),
            OrderDetailPayment("p3", 80.0, 0.0, "COMPLETED", "CREDIT_CARD"))), "p2"))
    }

    @Test fun unCentavoDeDiferenciaQueElServidorDaPorPagadoSiArmaElTicket() {
        // Codex r3 #1: con saldo se cobraron $79.99 de $80; el SERVIDOR da la cuenta por pagada con un centavo de tolerancia.
        val t = reciboFinalDeLaCuenta(base, cuenta(listOf(pagoDe20, OrderDetailPayment("p2", 79.99, 0.0, "COMPLETED", "OTHER"))), "p2")
        assertEquals(listOf(2000, 7999), t?.pagos?.map { it.montoCents })
    }
}
