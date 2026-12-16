package com.avoqado.pos.printing.receiptlayout

import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import kotlin.math.abs
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import com.avoqado.pos.transactions.presentation.exchange.storeCreditLine
import com.avoqado.pos.transactions.presentation.exchange.storeCreditMismatchLast4
import com.avoqado.pos.printing.receiptlayout.ReceiptLabels as L
import com.avoqado.pos.printing.receiptlayout.ReceiptText as T

/**
 * El intérprete del ticket (spec § 6): receta + venta + ancho → líneas lógicas. PURO: sin
 * impresora, sin reloj, sin red. Puerto 1:1 de avoqado-server `interpret.ts` y de los `*.ts` dentro de `blocks/`;
 * `ReceiptLayoutGoldenTest` es la prueba de que los dos coinciden.
 */
object ReceiptLayoutInterpreter {
    private const val AVOQADO_MARK_WIDTH_PCT = 15

    fun interpret(blocks: List<ReceiptBlock>, input: ReceiptInput, width: Int): List<LogicalLine> =
        if (input.sale.kind == "EXCHANGE" || input.sale.kind == KIND_COMPROBANTE_DE_LA_MAQUINA) {
            // Required exchange evidence survives a venue recipe that hides sale blocks or digital QR. El comprobante de la máquina
            // (C7) tampoco es una venta: sólo el encabezado del negocio, su evidencia y la firma.
            blocks.filter { it is ReceiptBlock.Logo || it is ReceiptBlock.BusinessName || it is ReceiptBlock.Fiscal ||
                it is ReceiptBlock.Address || it is ReceiptBlock.Phone }.flatMap { render(it, input, width) } +
                (if (input.sale.kind == "EXCHANGE") exchangeLines(input, width) else comprobanteDeLaMaquina(input, width)) +
                blocks.filterIsInstance<ReceiptBlock.Signature>().flatMap { render(it, input, width) }
        } else preBillLines(input, width) + blocks.flatMap { render(it, input, width) }

    /** C7 (R3#11, R5#9): lo que la máquina le debe al cliente, con el MISMO folio de la venta. Reimprimible. */
    private fun comprobanteDeLaMaquina(input: ReceiptInput, width: Int): List<LogicalLine> {
        val m = requireNotNull(input.sale.cashMachine)
        fun row(label: String, value: String) = T.twoColumnLines(label, value, width).map { text(it) }
        return T.wrap(T.force(m.title ?: L.COMPROBANTE_DE_LA_MAQUINA), width).map { text(it, Align.CENTER, bold = true) } +
            row(L.FOLIO, T.force(m.referenceCC)) +
            row(L.FECHA, ReceiptFormat.dateTime(input.sale.occurredAt, input.sale.timezone)) +
            // Codex código POS r4 #10: la copia se marca como cualquier ticket: la misma deuda no se presenta dos veces como original.
            (input.sale.reprint?.let { row(L.REIMPRESION, ReceiptFormat.dateTime(it.printedAt, input.sale.timezone)) } ?: emptyList()) +
            (m.owedCents?.takeIf { it > 0L }?.let { T.wrap("Te debemos ${ReceiptFormat.money(it)}: pasa a caja a cobrarlo", width).map { l -> text(l, bold = true) } }
                ?: emptyList()) +
            revisarEnElPanel(m, width) +
            T.wrap("${L.COBRADO_EN_LA_MAQUINA} ${T.force(m.referenceCC)}", width).map { text(it) }
    }

    /** C7: el pago de un cobro de la máquina: dónde se cobró, si el precio está por confirmar (sin red, R5#9) y lo que se debe. */
    private fun pagoEnLaMaquina(m: ReceiptCashMachine, width: Int): List<LogicalLine> =
        T.wrap("${L.COBRADO_EN_LA_MAQUINA} ${T.force(m.referenceCC)}", width).map { text(it) } +
            (if (m.priceToConfirm) T.wrap(L.PRECIO_POR_CONFIRMAR, width).map { text(it) } else emptyList()) +
            (m.owedCents?.takeIf { it > 0L }?.let { debe ->
                T.wrap("Te debemos ${ReceiptFormat.money(debe)} de cambio: pasa a caja a cobrarlo · Folio ${T.force(m.referenceCC)}", width)
                    .map { text(it, bold = true) }
            } ?: emptyList()) +
            revisarEnElPanel(m, width)

    /** Decisión C (Codex código POS r6): lo que dijo la máquina no cuadra; ni deuda ni cambio en papel hasta que lo decida el panel. */
    private fun revisarEnElPanel(m: ReceiptCashMachine, width: Int): List<LogicalLine> =
        if (m.revisarEnElPanel) T.wrap(L.REVISAR_EN_EL_PANEL, width).map { text(it, bold = true) } else emptyList()

    private fun exchangeLines(input: ReceiptInput, width: Int): List<LogicalLine> {
        val e = requireNotNull(input.sale.exchange)
        fun wrapped(value: String, bold: Boolean = false) = T.wrap(T.force(value), width).map { text(it, bold = bold) }
        fun row(label: String, value: String) = T.twoColumnLines(T.force(label), T.force(value), width).map { text(it) }
        fun section(label: String, items: List<ReceiptExchangeLine>) = wrapped(label, true) + items.flatMap {
            wrapped("${it.quantity} ${it.name}") + wrapped(ReceiptFormat.money(it.totalCents))
        }
        return listOf(text(TextosCambio.TICKET_TITULO, Align.CENTER, bold = true)) +
            wrapped(input.sale.orderNumber) + wrapped(TextosCambio.TICKET_DE_LA_VENTA.replace("{folio}", e.originalOrderNumber)) +
            section(TextosCambio.TICKET_REGRESA, e.returned) + section(TextosCambio.TICKET_SE_LLEVA, e.taken) +
            row(TextosCambio.DIFERENCIA, ReceiptFormat.money(e.differenceCents)) +
            (e.methodLabel?.let { row(if (e.differenceCents < 0) TextosCambio.TICKET_DEVUELTO_CON else TextosCambio.TICKET_PAGO, it) } ?: emptyList()) +
            (e.storeCredit?.let { sc ->
                (storeCreditLine(sc, ReceiptFormat::money)?.let { wrapped(it) } ?: emptyList()) +
                    (storeCreditMismatchLast4(sc)?.let { wrapped(TextosCambio.TICKET_SALDO_TELEFONO.replace("{4}", it)) } ?: emptyList())
            } ?: emptyList()) +
            (input.sale.staffName?.let { row(TextosCambio.ATENDIO, it) } ?: emptyList())
    }

    /** La identidad y el saldo de la precuenta no dependen de los bloques configurables. */
    private fun preBillLines(input: ReceiptInput, width: Int): List<LogicalLine> {
        val sale = input.sale
        if (sale.kind != "PRE_BILL") return emptyList()
        val lines = mutableListOf<LogicalLine>()
        lines += T.wrap("PRECUENTA", width).map { text(it, Align.CENTER, bold = true) }
        lines += T.wrap("NO ACREDITA PAGO", width).map { text(it, Align.CENTER, bold = true) }
        val paid = sale.paidCents
        val remaining = sale.remainingCents
        if (paid != null && paid > 0L && remaining != null) {
            lines += T.twoColumnLines("Ya pagado:", ReceiptFormat.money(paid), width).map { text(it) }
            lines += T.twoColumnLines("Por pagar:", ReceiptFormat.money(remaining), width).map { text(it, bold = true) }
        }
        lines += feed()
        return lines
    }

    private fun text(value: String, align: Align = Align.LEFT, bold: Boolean = false, double: Boolean = false) =
        LogicalLine.Text(value, align, bold, double)

    private fun feed(lines: Int = 1) = LogicalLine.Feed(lines)

    private fun String?.present(): Boolean = !this.isNullOrEmpty()

    private fun render(block: ReceiptBlock, input: ReceiptInput, width: Int): List<LogicalLine> = when (block) {
        is ReceiptBlock.Logo ->
            if (!input.venue.hasLogo) emptyList() else listOf(LogicalLine.Image(ImageRef.LOGO, block.size.widthPct, block.align), feed())
        is ReceiptBlock.BusinessName -> titleLines(T.force(input.venue.name), width, block.align, block.emphasis)
        is ReceiptBlock.Fiscal -> fiscal(block, input, width)
        is ReceiptBlock.Address -> {
            val v = input.venue
            T.addressLine(v.address, v.city, v.state, v.zipCode)
                ?.let { a -> T.wrap(T.force(a), width).map { text(it, block.align) } }
                ?: emptyList()
        }
        is ReceiptBlock.Phone ->
            if (!input.venue.phone.present()) emptyList()
            else T.wrap("${L.TEL} ${T.force(input.venue.phone!!)}", width).map { text(it, block.align) }
        is ReceiptBlock.Text -> block.lines.flatMap { wrapWithEmphasis(T.force(it), width, block.align, block.emphasis) }
        is ReceiptBlock.Separator ->
            if (block.style == SeparatorStyle.BLANK) listOf(feed())
            else listOf(text(T.divider(width, if (block.style == SeparatorStyle.DOUBLE) '=' else '-')))
        is ReceiptBlock.OrderInfo -> orderInfo(block, input, width)
        ReceiptBlock.Staff ->
            if (!input.sale.staffName.present()) emptyList()
            else T.twoColumnLines(L.ATENDIO, T.force(input.sale.staffName!!), width).map { text(it) }
        is ReceiptBlock.Items -> items(block, input, width)
        is ReceiptBlock.Totals -> totals(block, input, width)
        is ReceiptBlock.Payment -> payment(block, input, width)
        ReceiptBlock.AmountInWords -> T.wrap(ReceiptFormat.amountInWords(input.sale.totalCents), width).map { text(it, Align.CENTER) }
        ReceiptBlock.AreaDelivery -> areaDelivery(input, width)
        is ReceiptBlock.Qr -> qr(block, input, width)
        ReceiptBlock.FiscalNotice -> T.wrap(L.FISCAL_NOTICE, width).map { text(it, Align.CENTER) }
        is ReceiptBlock.Reference -> reference(block, input, width)
        ReceiptBlock.Signature -> listOf(
            feed(),
            LogicalLine.Image(ImageRef.AVOQADO_MARK, AVOQADO_MARK_WIDTH_PCT, Align.CENTER),
            feed(),
            text(L.POWERED_BY, Align.CENTER),
            LogicalLine.Cut,
        )
    }

    /** Un valor de una línea: a doble ancho si cabe; si no, negritas completas le ganan a letra grande partida. */
    private fun titleLines(value: String, width: Int, align: Align, emphasis: Emphasis): List<LogicalLine> {
        if (emphasis == Emphasis.DOUBLE) {
            if (value.length * 2 <= width) return listOf(text(value, align, double = true))
            return T.wrap(value, width).map { text(it, align, bold = true) }
        }
        return T.wrap(value, width).map { text(it, align, bold = emphasis == Emphasis.BOLD) }
    }

    private fun wrapWithEmphasis(value: String, width: Int, align: Align, emphasis: Emphasis): List<LogicalLine> {
        val double = emphasis == Emphasis.DOUBLE
        return T.wrap(value, if (double) width / 2 else width).map { text(it, align, bold = emphasis == Emphasis.BOLD, double = double) }
    }

    private fun fiscal(block: ReceiptBlock.Fiscal, input: ReceiptInput, width: Int): List<LogicalLine> {
        val emisor = FiscalEmisorResolver.resolve(input.venue, input.sale.tender?.merchantAccountId) ?: return emptyList()
        val valores = listOfNotNull(
            emisor.legalName?.takeIf { it.isNotEmpty() },
            emisor.rfc?.takeIf { it.isNotEmpty() }?.let { "${L.RFC} $it" },
            // hz:41d22374:D3 (CFF 29-A fr. I): debajo del RFC; sin dato no sale «Régimen:» vacío.
            emisor.regimenFiscal?.takeIf { it.isNotEmpty() }?.let { "${L.REGIMEN} $it" },
            emisor.lugarExpedicion?.takeIf { it.isNotEmpty() }?.let { "${L.LUGAR_EXPEDICION} $it" },
        )
        return valores.flatMap { v -> T.wrap(T.force(v), width).map { text(it, block.align) } }
    }

    private fun orderInfo(block: ReceiptBlock.OrderInfo, input: ReceiptInput, width: Int): List<LogicalLine> {
        val sale = input.sale
        val refund = sale.kind == "REFUND"
        fun row(label: String, value: String) = T.twoColumnLines(label, value, width).map { text(it) }
        val lines = mutableListOf<LogicalLine>()
        if (refund) lines += text(L.DEVOLUCION_TITULO, Align.CENTER, bold = true)
        lines += row(if (refund) L.DEVOLUCION else L.ORDEN, T.force(sale.orderNumber))
        lines += row(L.FECHA, ReceiptFormat.dateTime(sale.occurredAt, sale.timezone))
        if (block.showOrderType) lines += row(L.TIPO, T.force(sale.orderType))
        sale.reprint?.let { lines += row(L.REIMPRESION, ReceiptFormat.dateTime(it.printedAt, sale.timezone)) }
        return lines
    }

    private fun items(block: ReceiptBlock.Items, input: ReceiptInput, width: Int): List<LogicalLine> {
        val lines = mutableListOf<LogicalLine>()
        lines += T.itemLines(L.CANT, L.ARTICULO, L.PRECIO, width).map { text(it, bold = true) }
        lines += text(T.divider(width))
        fun aux(value: String) = T.indentedLines(value, width).map { text(it) }
        for (item in input.sale.items) {
            val component = item.isComboComponent == true
            val name = T.force(if (component) "${item.quantity}x ${item.name}" else item.name)
            val price = when {
                component -> ""
                item.isCortesia == true -> L.CORTESIA
                else -> ReceiptFormat.money(item.totalPriceCents)
            }
            lines += T.itemLines(if (component) "" else item.quantity.toString(), name, price, width, if (component) 2 else 0)
                .map { text(it, bold = item.isComboHeader == true) }
            if (item.weightSummary.present()) lines += aux(T.force(item.weightSummary!!))
            if (item.areaSourceLabel.present()) lines += aux(T.force(item.areaSourceLabel!!))
            if (block.showModifiers) juntarExtrasRepetidos(item.modifiers.orEmpty()).forEach { lines += aux("+ ${T.force(it)}") }
            if (block.showNotes && item.note.present()) lines += aux("${L.NOTA} ${T.force(item.note!!)}")
        }
        return lines
    }

    /**
     * hz:a029cb6b:D28: un renglón por descuento, con su nombre. `null` = sale el «Descuento:» de siempre: faltan nombres, alguno queda
     * ilegible al sanearlo (sólo emojis) o no suman EXACTO el descuento del ticket. Espejo de `renglonesDeDescuento` (SERVIDOR).
     */
    private fun renglonesDeDescuento(descuentos: List<ReceiptDiscount>?, total: Long): List<ReceiptDiscount>? =
        descuentos.orEmpty().map { it.copy(name = T.force(it.name).trim()) }
            .takeIf { r -> r.isNotEmpty() && r.all { d -> d.name.any { it.isLetterOrDigit() } && d.cents > 0L } && r.sumOf { it.cents } == total }

    private fun totals(block: ReceiptBlock.Totals, input: ReceiptInput, width: Int): List<LogicalLine> {
        val sale = input.sale
        fun money(label: String, cents: Long) = T.twoColumnLines(label, ReceiptFormat.money(cents), width).map { text(it) }
        val lines = mutableListOf<LogicalLine>()
        if (block.showSubtotal) lines += money(L.SUBTOTAL, sale.subtotalCents)
        // D3 (plan 7 de IVA), espejo de `renderTotals` del servidor: el descuento, el cargo, el IVA cobrado APARTE y la propina
        // son parte de la suma del ticket y salen siempre que sean ≠ 0 (A7-R7: ni Square ni Toast dejan ocultar la propina
        // cobrada); `showDiscount`/`showTip` sólo evitarían un renglón en $0, que no sale; `showTax` sólo apaga la leyenda.
        val descuento = abs(sale.discountCents ?: 0L)
        if (descuento != 0L) {
            (renglonesDeDescuento(sale.discounts, descuento) ?: listOf(ReceiptDiscount(L.DESCUENTO, descuento)))
                .forEach { lines += money(it.name, -it.cents) }
        }
        val cargo = sale.serviceChargeCents ?: 0L
        if (cargo > 0L) lines += money(L.CARGO_POR_SERVICIO, cargo)
        if (sale.taxCents > 0L) lines += money(L.IVA_AGREGADO, sale.taxCents)
        else if (block.showTax) lines += text(L.IVA_INCLUIDO_CUANDO_APLICA)
        if ((sale.tipCents ?: 0L) != 0L) lines += money(L.PROPINA, sale.tipCents!!)
        lines += text(T.divider(width))
        val total = ReceiptFormat.money(sale.totalCents)
        val half = width / 2
        lines += if (L.TOTAL.length + 1 + total.length <= half) {
            T.twoColumnLines(L.TOTAL, total, half).map { text(it, bold = true, double = true) }
        } else {
            T.twoColumnLines(L.TOTAL, total, width).map { text(it, bold = true) }
        }
        return lines
    }

    private fun payment(block: ReceiptBlock.Payment, input: ReceiptInput, width: Int): List<LogicalLine> {
        if (input.sale.pagos != null) return pagosDeMesa(block, input.sale, width)
        val t = input.sale.tender ?: return emptyList()
        fun row(label: String, value: String, bold: Boolean = false) = T.twoColumnLines(label, value, width).map { text(it, bold = bold) }
        val lines = mutableListOf<LogicalLine>(feed())
        lines += row(t.rowLabel ?: L.PAGO, T.force(t.label))
        if (t.kind == "CARD") {
            if (block.showCardLastFour && t.cardLastFour.present()) {
                lines += row(L.TARJETA, if (t.cardBrand.present()) "${T.force(t.cardBrand!!)} **** ${t.cardLastFour}" else "**** ${t.cardLastFour}")
            }
            if (t.authCode.present()) lines += row(L.AUTORIZACION, T.force(t.authCode!!))
            if (t.referenceNumber.present()) lines += row(L.REFERENCIA, T.force(t.referenceNumber!!))
        }
        if (t.kind == "CASH") {
            // Redondeo de efectivo: con su signo y en ASCII («+$0.08» / «-$0.42»), como los demás importes del papel.
            t.roundingCents?.takeIf { it != 0L }?.let { lines += row(L.REDONDEO, (if (it > 0) "+" else "") + ReceiptFormat.money(it)) }
            t.tenderedCents?.let { lines += row(L.RECIBIDO, ReceiptFormat.money(it)) }
            if (block.showChange && (t.changeCents ?: 0L) > 0L) lines += row(L.CAMBIO, ReceiptFormat.money(t.changeCents!!), bold = true)
            input.sale.cashMachine?.let { lines += pagoEnLaMaquina(it, width) }
        }
        return lines
    }

    private fun pagosDeMesa(block: ReceiptBlock.Payment, sale: ReceiptSale, width: Int): List<LogicalLine> {
        val pagos = requireNotNull(sale.pagos)
        fun row(label: String, cents: Long) =
            T.twoColumnLines(label, ReceiptFormat.money(cents), width).map { text(it) }
        fun aux(label: String) = T.indentedLines(label, width).map { text(it) }

        return buildList {
            add(feed())
            for (pago in pagos) {
                addAll(row(T.force(pago.etiqueta), pago.montoCents.toLong()))
                if (block.showCardLastFour) {
                    pago.ultimos4?.takeIf { it.length == 4 && it.all { digito -> digito in '0'..'9' } }
                        ?.let { addAll(aux("**** $it")) }
                }
                if (pago.redondeoCents != 0) {
                    val signo = if (pago.redondeoCents > 0) "+" else ""
                    addAll(aux("Redondeo $signo${ReceiptFormat.money(pago.redondeoCents.toLong())}"))
                }
                pago.recibidoCents?.let { addAll(aux("Recibió ${ReceiptFormat.money(it.toLong())}")) }
                if (block.showChange) {
                    pago.cambioCents?.takeIf { it > 0 }
                        ?.let { addAll(aux("Cambio ${ReceiptFormat.money(it.toLong())}")) }
                }
            }
            val ajuste = sale.totalCents - pagos.sumOf { it.montoCents.toLong() }
            if (ajuste != 0L) addAll(row(L.AJUSTES, ajuste))
        }
    }

    private fun areaDelivery(input: ReceiptInput, width: Int): List<LogicalLine> {
        val code = input.sale.areaDeliveryCode?.let(T::jsTrim)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf(feed(), text(T.divider(width, '=')), text(L.ENTREGA_POR_AREA, Align.CENTER, bold = true)) +
            T.wrap(L.PRESENTA_COMPROBANTE, width).map { text(it, Align.CENTER) } +
            listOf(feed(), LogicalLine.Barcode(code), feed(), text(code, Align.CENTER, bold = true, double = code.length * 2 <= width))
    }

    private fun qr(block: ReceiptBlock.Qr, input: ReceiptInput, width: Int): List<LogicalLine> {
        val url = input.sale.receiptUrl?.let(T::jsTrim)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        // La leyenda POR DEFECTO no promete factura donde el negocio no la tiene; una propia se respeta.
        val caption = when {
            block.caption != L.QR_DEFAULT_CAPTION && block.caption != L.QR_DEFAULT_CAPTION_ANTERIOR -> block.caption
            input.sale.pagos != null && input.sale.autofacturaAvailable == true -> L.QR_ULTIMO_PAGO_Y_FACTURA
            input.sale.pagos != null -> L.QR_ULTIMO_PAGO
            input.sale.autofacturaAvailable == false -> L.QR_SIN_FACTURA
            else -> L.QR_DEFAULT_CAPTION
        }
        return listOf(feed(), text(T.divider(width))) +
            T.wrap(T.force(caption), width).map { text(it, Align.CENTER) } +
            listOf(feed(), LogicalLine.Qr(url), feed())
    }

    private fun reference(block: ReceiptBlock.Reference, input: ReceiptInput, width: Int): List<LogicalLine> {
        val lines = mutableListOf<LogicalLine>()
        if (block.showTransactionId && input.sale.transactionId.present()) {
            lines += T.wrap("${L.ID} ${T.force(input.sale.transactionId!!)}", width).map { text(it, Align.CENTER) }
        }
        if (block.showAppVersion && input.sale.appVersion.present()) {
            lines += T.wrap("${L.VERSION}${T.force(input.sale.appVersion!!)}", width).map { text(it, Align.CENTER) }
        }
        return lines
    }
}
