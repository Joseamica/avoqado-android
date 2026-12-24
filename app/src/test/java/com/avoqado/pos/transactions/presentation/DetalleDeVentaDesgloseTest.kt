package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.transactions.data.model.DescuentoConNombre
import com.avoqado.pos.transactions.data.model.LineasDelTicketDto
import com.avoqado.pos.transactions.data.model.TicketTotalsDto
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:14c40593:D15: en Ventas, el detalle de una venta enseña su descuento y su cargo, y los renglones suman el Total. */
class DetalleDeVentaDesgloseTest {

    private fun comprobante(
        subtotal: Double,
        total: Double,
        discount: Double? = null,
        serviceCharge: Double = 0.0,
        addedTax: Double = 0.0,
        tip: Double = 0.0,
        discounts: List<DescuentoConNombre>? = null,
        desglosado: Boolean = true,
        parcial: Boolean? = null,
        kind: String = "COBRO",
    ) = TicketTotalsDto(kind, desglosado, subtotal, serviceCharge, addedTax, tip, total, discount, discounts, parcial)

    private fun venta(amount: Double, tip: Double = 0.0, totales: TicketTotalsDto? = null) =
        Transaction(id = "pay_1", method = "CASH", amount = amount, tipAmount = tip, ticketTotals = totales)

    /** La venta de la ficha: $120 con $12 de descuento y $10.80 de cargo. */
    private val conDescuentoYCargo = venta(
        118.80,
        totales = comprobante(
            subtotal = 120.0, total = 118.80, discount = 12.0, serviceCharge = 10.80,
            discounts = listOf(DescuentoConNombre("Cliente frecuente", 12.0)),
        ),
    )

    @Test
    fun `una venta con descuento y cargo enseña los dos y el subtotal antes del descuento`() {
        assertEquals(
            listOf("Subtotal" to "$120.00", "Cliente frecuente" to "−$12.00", "Cargo por servicio" to "$10.80"),
            conDescuentoYCargo.renglonesDelTotal(),
        )
        assertEquals("$118.80", conDescuentoYCargo.totalDisplay)
    }

    @Test
    fun `sin nombre, o con nombres que no suman, dice Descuento`() {
        val sinNombres = comprobante(subtotal = 100.0, total = 90.0, discount = 10.0)
        val noSuman = sinNombres.copy(discounts = listOf(DescuentoConNombre("Promo", 4.0)))
        for (t in listOf(sinNombres, noSuman)) {
            assertEquals(listOf("Subtotal" to "$100.00", "Descuento" to "−$10.00"), venta(90.0, totales = t).renglonesDelTotal())
        }
    }

    @Test
    fun `con IVA cobrado aparte y propina, en el orden del ticket`() {
        val v = venta(104.40, 15.0, comprobante(subtotal = 100.0, total = 119.40, discount = 10.0, addedTax = 14.40, tip = 15.0))
        assertEquals(
            listOf("Subtotal" to "$100.00", "Descuento" to "−$10.00", "IVA agregado" to "$14.40", "Propina" to "$15.00"),
            v.renglonesDelTotal(),
        )
    }

    /** Mesas guarda la cortesía en $0: el SERVIDOR la manda aparte y el papel la suma al subtotal y al descuento. */
    @Test
    fun `una cortesía de mesa sale como en el ticket y los productos suman el subtotal`() {
        val coca = TransactionItem(productName = "Coca", unitPrice = 25.0, amount = 25.0, totalEnElTicket = 25.0)
        val agua = TransactionItem(productName = "Agua", unitPrice = 20.0, amount = 0.0, totalEnElTicket = 20.0)
        val cafe = TransactionItem(productName = "Café", unitPrice = 30.0, amount = 30.0, totalEnElTicket = 30.0)
        val totales = comprobante(subtotal = 55.0, total = 49.50, discount = 5.50, discounts = listOf(DescuentoConNombre("Promo", 5.50)))
        val v = venta(49.50, totales = totales)
            .copy(items = listOf(coca, agua, cafe), cortesiaDelTicket = 20.0)
        assertEquals(
            listOf("Subtotal" to "$75.00", "Promo" to "−$5.50", "Cortesía" to "−$20.00"),
            v.renglonesDelTotal(),
        )
        assertEquals(listOf("$25.00", "$20.00", "$30.00"), v.items.map { v.precioEnElDetalle(it) })
        // Con su precio y sin marca se leía como cobrado.
        assertEquals(listOf(false, true, false), v.items.map { v.esCortesia(it) })
        // Si no se desglosa, sale en $0.00 como antes: ahí no hay precio que tachar.
        val sinDesglose = v.copy(ticketTotals = null)
        assertEquals(listOf(false, false, false), sinDesglose.items.map { sinDesglose.esCortesia(it) })
    }

    /** De la pieza regalada de un combo el SERVIDOR no manda cuánto valía: sale en $0.00 y con su marca, como «(Cortesía)» en el ticket. */
    @Test
    fun `la pieza de un combo que se regaló lleva su marca`() {
        val pieza = TransactionItem(productName = "Agua", unitPrice = 20.0, amount = 0.0, totalEnElTicket = 0.0, orderPromotionId = "combo", isCortesia = true)
        val v = venta(65.15).copy(items = listOf(pieza, pieza.copy(isCortesia = null)))
        assertEquals(listOf(true, false), v.items.map { v.esCortesia(it) })
        assertEquals("$0.00", v.precioEnElDetalle(pieza))
    }

    /** En Mostrador la venta entera regalada se cobra en $0 y sus productos conservan su precio: la marca de siempre. */
    @Test
    fun `una venta de mostrador regalada completa sigue marcando sus productos`() {
        val v = venta(0.0).copy(items = listOf(TransactionItem(productName = "Coca", unitPrice = 25.0, amount = 25.0)))
        assertEquals(listOf(true), v.items.map { v.esCortesia(it) })
        assertEquals(true, v.regaladaCompleta)
        // Devolver sólo la propina también viene en $0: esos productos sí se cobraron.
        val propinaDevuelta = v.copy(tipAmount = -5.0)
        assertEquals(listOf(false), propinaDevuelta.items.map { propinaDevuelta.esCortesia(it) })
        assertEquals(false, propinaDevuelta.regaladaCompleta)
    }

    /** hz:14c40593:D21: Mostrador y la terminal guardan lo regalado a precio lleno; cuál fue lo dice el SERVIDOR (`regalado`). */
    @Test
    fun `un producto regalado en Mostrador o en la terminal sale como cortesía, y los números no cambian`() {
        val totales = comprobante(subtotal = 75.0, total = 55.0, discount = 20.0, discounts = listOf(DescuentoConNombre("Cortesía", 20.0)))
        val v = venta(55.0, totales = totales).copy(items = listOf(25.0 to false, 20.0 to true, 30.0 to false).map { (precio, regalado) ->
            TransactionItem(productName = "P$precio", unitPrice = precio, amount = precio, regalado = regalado)
        })
        assertEquals(listOf(false, true, false), v.items.map { v.esCortesia(it) })
        assertEquals(listOf("$25.00", "$20.00", "$30.00"), v.items.map { v.precioEnElDetalle(it) })
        assertEquals(listOf("Subtotal" to "$75.00", "Cortesía" to "−$20.00"), v.renglonesDelTotal())
        assertEquals(false, v.regaladaCompleta)
        // El papel no cambia: su renglón sigue con su precio y la cortesía se resta abajo.
        assertEquals(false, v.toReceiptData(venueName = "").items.any { it.isCortesia })
    }

    @Test
    fun `una venta en cero por puntos no es cortesía, y una regalada completa sí`() {
        fun enCero(vararg regalados: Boolean) = venta(0.0).copy(
            items = regalados.map { TransactionItem(productName = "Coca", unitPrice = 25.0, amount = 25.0, regalado = it) },
        )
        val conPuntos = enCero(false)
        assertEquals(false, conPuntos.regaladaCompleta)
        assertEquals(false, conPuntos.esCortesia(conPuntos.items.single()))
        assertEquals(true, enCero(true, true).regaladaCompleta)
        // Puntos y un producto regalado: la marca va en ese producto, no en toda la venta.
        assertEquals(false, enCero(true, false).regaladaCompleta)
    }

    /** hz:14c40593:D19: el cobro sí lo incluye (la app lo devuelve aparte), así que conserva su importe. */
    @Test
    fun `el producto que la app retiró lo dice en el papel y conserva su importe`() {
        val v = venta(200.0).copy(
            items = listOf(
                TransactionItem(productName = "Platillo", unitPrice = 150.0, amount = 150.0),
                TransactionItem(productName = "Bebida", unitPrice = 50.0, amount = 50.0, retirado = true),
            ),
        )
        val papel = v.toReceiptData(venueName = "").items
        assertEquals(listOf("Platillo", "Bebida (Retirado por la app)"), papel.map { it.name })
        assertEquals(listOf(15_000, 5_000), papel.map { it.totalPrice })
    }

    @Test
    fun `las marcas llegan del SERVIDOR, y uno viejo no las manda`() {
        val items = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString<List<TransactionItem>>(
            """[{"productName":"A","regalado":true},{"productName":"B","regalado":false,"retirado":true},{"productName":"C"}]""",
        )
        assertEquals(listOf(true, false, null), items.map { it.regalado })
        assertEquals(listOf(null, true, null), items.map { it.retirado })
    }

    /** «Por producto» con todo marcado guarda la copia de su papel, que sólo dice «Descuento»: aquí es la venta entera y su nombre sí llegó. */
    @Test
    fun `un cobro por producto que pagó toda la venta dice el nombre del descuento`() {
        val copia = LineasDelTicketDto(lineas = emptyList(), subtotalCents = 12_000, descuentoCents = 1_200)
        val v = venta(
            108.0,
            totales = comprobante(subtotal = 120.0, total = 108.0, discount = 12.0, discounts = listOf(DescuentoConNombre("Promo", 12.0))),
        ).copy(lineasDelTicket = copia)
        assertEquals(listOf("Subtotal" to "$120.00", "Promo" to "−$12.00"), v.renglonesDelTotal())
    }

    @Test
    fun `un cobro en partes queda como antes, sin los números de la venta entera`() {
        val parte = venta(54.02, 15.0, comprobante(subtotal = 54.02, total = 69.02, tip = 15.0, desglosado = false, parcial = true))
        assertEquals(listOf("Subtotal" to "$54.02", "Propina" to "$15.00"), parte.renglonesDelTotal())
        // Aunque un SERVIDOR mandara el desglose junto con la marca de parte.
        val rara = venta(54.0, totales = comprobante(subtotal = 60.0, total = 54.0, discount = 6.0, parcial = true))
        assertEquals(listOf("Subtotal" to "$54.00"), rara.renglonesDelTotal())
    }

    @Test
    fun `una devolución queda como antes`() {
        val d = venta(-36.0, totales = comprobante(subtotal = 36.0, total = 36.0, desglosado = false, kind = "DEVOLUCION"))
        assertEquals(listOf("Subtotal" to "-$36.00"), d.renglonesDelTotal())
    }

    @Test
    fun `sin descuento ni cargo, y con un SERVIDOR que no manda el desglose, todo queda como antes`() {
        val nada = venta(100.0, 10.0, comprobante(subtotal = 100.0, total = 110.0, tip = 10.0))
        val viejo = venta(100.0, 10.0)
        for (v in listOf(nada, viejo)) {
            assertEquals(listOf("Subtotal" to "$100.00", "Propina" to "$10.00"), v.renglonesDelTotal())
        }
    }

    /** El recibo emitido se congela: si el cobro se corrigió después, sus cifras ya no suman el Total de la pantalla. */
    @Test
    fun `si el desglose no suma el Total que se enseña, queda lo de antes`() {
        val corregida = conDescuentoYCargo.copy(amount = 100.0)
        assertEquals(listOf("Subtotal" to "$100.00"), corregida.renglonesDelTotal())
        val noCuadra = venta(90.0, totales = comprobante(subtotal = 100.0, total = 90.0))
        assertEquals(listOf("Subtotal" to "$90.00"), noCuadra.renglonesDelTotal())
    }

    @Test
    fun `el redondeo de efectivo sigue aparte, debajo del total`() {
        val v = conDescuentoYCargo.copy(cashRoundingAmount = 0.20)
        assertEquals(3, v.renglonesDelTotal().size)
        assertEquals(listOf("Redondeo" to "+$0.20", "Cobrado en efectivo" to "$119.00"), v.renglonesDeRedondeo)
    }
}
