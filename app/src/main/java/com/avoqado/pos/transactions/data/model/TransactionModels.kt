package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.pos.domain.lineaDeExtras
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.pos.data.model.OpcionesDeVarianteTolerantes
import com.avoqado.pos.pos.data.model.VariantOption

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** hz:bdaccc8f:D2: el nombre del anticipo de una reserva, el mismo del medio de sistema del SERVIDOR. */
const val PAGADO_EN_LINEA = "Pagado en línea"

/** hz:0e9fdf20:D24: el anticipo de una cita que se dejó en la caja dice cómo («Anticipo en efectivo»); el demás, [PAGADO_EN_LINEA]. */
fun nombreDelAnticipo(etiqueta: String?): String = etiqueta?.takeIf { it.startsWith("Anticipo ") } ?: PAGADO_EN_LINEA

/**
 * Single source of truth for turning a backend `PaymentMethod` code into a
 * Spanish label. Mirrors backend enum (avoqado-server `prisma/schema.prisma`
 * `PaymentMethod`): CASH, CREDIT_CARD, DEBIT_CARD, DIGITAL_WALLET,
 * BANK_TRANSFER, CRYPTOCURRENCY, OTHER. "CARD" and legacy "TRANSFER" are kept
 * as harmless aliases (older payment rows). Matches iOS's
 * `PaymentMethodDisplay` by exact label text.
 */
object PaymentMethodDisplay {
    fun label(method: String?, cardBrand: String? = null, maskedPan: String? = null): String =
        when (method) {
            "CASH" -> "Efectivo"
            "CARD" -> {
                val brand = cardBrand ?: ""
                if (!maskedPan.isNullOrEmpty() && maskedPan.length >= 4) {
                    val last4 = maskedPan.takeLast(4)
                    "$brand ****$last4".trim()
                } else {
                    brand.ifEmpty { "Tarjeta" }
                }
            }
            "CREDIT_CARD" -> "Tarjeta de crédito"
            "DEBIT_CARD" -> "Tarjeta de débito"
            "DIGITAL_WALLET" -> "Cartera digital"
            "BANK_TRANSFER", "TRANSFER" -> "Transferencia"
            "CRYPTOCURRENCY" -> "Criptomoneda"
            "GIFT_CARD" -> "Tarjeta de regalo"
            "OTHER" -> "Otro"
            null -> "—"
            else -> method.replace("_", " ").replaceFirstChar { it.uppercase() }
        }
}

/** hz:a029cb6b:D28: un descuento del comprobante, con el nombre que guardó la venta. En pesos. */
@Serializable
data class DescuentoConNombre(val name: String, val amount: Double)

/**
 * El comprobante COMPLETO de un cobro, tal como lo vio el cliente (servidor, aditivo, plan 7a; r2 R2-9, r3 R3-11). Pesos y
 * magnitudes; `subtotal − discount + serviceCharge + addedTax + tip = total` siempre. Con recibo digital emitido, son SUS cifras.
 * `subtotal` es el BRUTO cuando desglosa y `discount` sólo llega si desglosa y es > 0 (ruling A7-R6).
 */
@Serializable
data class TicketTotalsDto(
    val kind: String, // "COBRO" | "DEVOLUCION"
    val desglosado: Boolean,
    val subtotal: Double,
    val serviceCharge: Double,
    val addedTax: Double,
    val tip: Double,
    val total: Double,
    val discount: Double? = null,
    /** hz:a029cb6b:D28 (SERVIDOR, aditivo): el nombre de cada descuento; sólo viene si suman exacto [discount]. */
    val discounts: List<DescuentoConNombre>? = null,
    /** D15 (servidor, aditivo): sólo viene, en `true`, en el comprobante de UNA parte de una venta dividida. */
    val parcial: Boolean? = null,
)

/**
 * A7-R8 (A5 m5): el comprobante se lee TOLERANTE, como iOS. Si le falta un campo, trae uno raro o un `kind` desconocido, cuenta
 * como AUSENTE (`null`) y la reimpresión cae al respaldo de hoy, en vez de tumbar el detalle de la venta (sin detalle no se puede
 * reimprimir ni devolver). Nunca se rellena con ceros: el TOTAL ya trae la propina y el papel dejaría de cuadrar.
 */
internal object TicketTotalsTolerante : KSerializer<TicketTotalsDto?> {
    private val estricto = TicketTotalsDto.serializer()
    override val descriptor: SerialDescriptor = estricto.nullable.descriptor

    override fun deserialize(decoder: Decoder): TicketTotalsDto? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeSerializableValue(estricto.nullable)
        val elemento = json.decodeJsonElement()
        return try {
            json.json.decodeFromJsonElement(estricto, elemento).takeIf { it.kind == "COBRO" || it.kind == "DEVOLUCION" }
        } catch (e: IllegalArgumentException) { // SerializationException y NumberFormatException lo son
            null
        }
    }

    override fun serialize(encoder: Encoder, value: TicketTotalsDto?) = encoder.encodeSerializableValue(estricto.nullable, value)
}

/**
 * D1 «fotocopia del ticket» (servidor, aditivo, 28-oct): los renglones que imprimió el cobro de UNA parte de una venta dividida, tal
 * cual los mandó la app en `/pay` (`CopiaDelTicket`). El SERVIDOR sólo la guarda si cuadra exacto con lo que registró:
 * `subtotalCents − descuentoCents` = el importe del pago sin propina. Centavos enteros.
 */
@Serializable
data class LineasDelTicketDto(
    val lineas: List<LineaDelTicketDto>,
    val subtotalCents: Int,
    val descuentoCents: Int,
)

@Serializable
data class LineaDelTicketDto(
    val nombre: String,
    /** Número del contrato (`> 0`); las apps mandan enteros. */
    val cantidad: Double,
    val unitarioCents: Int,
    val totalCents: Int,
    val modificadores: List<String>? = null,
    val cortesia: Boolean? = null,
    /** Componente de un combo, en $0 (el combo lleva el precio). */
    val pieza: Boolean? = null,
    /** Resumen impreso de un producto pesado («0.435 kg × $420.00/kg»). */
    val peso: String? = null,
    val nota: String? = null,
    /** Etiqueta del área de un vale. */
    val area: String? = null,
)

/**
 * La copia se lee TOLERANTE, como el comprobante ([TicketTotalsTolerante]): una copia rara o sin renglones cuenta como AUSENTE y
 * la reimpresión queda como hoy, en vez de tumbar el detalle de la venta (sin detalle no se reimprime ni se devuelve).
 */
internal object LineasDelTicketTolerante : KSerializer<LineasDelTicketDto?> {
    private val estricto = LineasDelTicketDto.serializer()
    override val descriptor: SerialDescriptor = estricto.nullable.descriptor

    override fun deserialize(decoder: Decoder): LineasDelTicketDto? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeSerializableValue(estricto.nullable)
        val elemento = json.decodeJsonElement()
        return try {
            json.json.decodeFromJsonElement(estricto, elemento).takeIf { it.lineas.isNotEmpty() }
        } catch (e: IllegalArgumentException) { // SerializationException y NumberFormatException lo son
            null
        }
    }

    override fun serialize(encoder: Encoder, value: LineasDelTicketDto?) = encoder.encodeSerializableValue(estricto.nullable, value)
}

@Serializable
data class Transaction(
    val id: String,
    val orderNumber: String? = null,
    val status: String = "COMPLETED",
    val method: String? = null,
    val amount: Double = 0.0,
    val tipAmount: Double = 0.0,
    val items: List<TransactionItem> = emptyList(),
    val refunds: List<TransactionRefund> = emptyList(),
    val remainingRefundable: Double = 0.0,
    /**
     * Saldo POR COMPONENTE, ya descontadas las devoluciones previas (servidor, aditivo,
     * 21-sep-2026). `null` = servidor anterior: la hoja cae a «disponible − propina».
     */
    val remainingRefundableSale: Double? = null,
    val remainingRefundableTip: Double? = null,
    /** hz:801a9cf9:D2 (SERVIDOR aditivo): ¿la cuenta tiene otros cobros? Entonces la hoja pregunta de cuáles sale. `null` = servidor anterior. */
    val hasOtherPayments: Boolean? = null,
    /** hz:801a9cf9:D2 (SERVIDOR aditivo): su cuenta. Un reembolso sin confirmar de otro de sus cobros también frena éste. */
    val orderId: String? = null,
    /** hz:801a9cf9:D2 (SERVIDOR aditivo): los reembolsos de TODA la cuenta. Se mandan al reembolsar; `null` = servidor anterior, no viajan. */
    val devolucionesDelFolio: List<String>? = null,
    /** ¿La devolución se abre en la terminal? (servidor, aditivo, 30-sep-2026). `null` = servidor anterior. */
    val refundOnTerminal: Boolean? = null,
    /** ¿El cajero puede escoger con qué devolver? (servidor, aditivo, 30-sep-2026). `null` = servidor anterior. */
    val canChooseRefundMethod: Boolean? = null,
    /**
     * Nombre de la forma de pago («Vale de despensa», «Rappi»): para la pastilla «mismo medio» y, en un `OTHER`, para la lista, el
     * detalle y la reimpresión (hz:9509ef76:D6). La lista lo trae desde el 16-dic; un SERVIDOR anterior no.
     */
    val tenderLabel: String? = null,
    val customerName: String? = null,
    val customerId: String? = null,
    val canAssignCustomer: Boolean? = null,
    val createdAt: String? = null,
    val staffName: String? = null,
    val cardBrand: String? = null,
    val maskedPan: String? = null,
    val referenceNumber: String? = null,
    /** Comprobante completo (servidor, aditivo, plan 7a). Null = servidor anterior (o comprobante raro, A7-R8): se cae a importe y propina del pago. */
    @Serializable(with = TicketTotalsTolerante::class)
    val ticketTotals: TicketTotalsDto? = null,
    /**
     * D41 «C» (SERVIDOR aditivo, 17-nov): la cortesía que Mesas guardó en $0 y que el comprobante suma a subtotal y descuento, como
     * Mostrador. [ticketTotals] sigue SIN ella (así lo leen las apps publicadas, que pintan esa cortesía en $0); la reimpresión nueva la
     * suma y pinta cada renglón con [TransactionItem.totalEnElTicket]. Null = SERVIDOR viejo, recibo de antes o sin cortesía.
     */
    val cortesiaDelTicket: Double? = null,
    /** D1: la copia del papel de esta parte, APARTE de [ticketTotals]. Null = sin copia (app vieja, tarjeta, cobro de antes). */
    @Serializable(with = LineasDelTicketTolerante::class)
    val lineasDelTicket: LineasDelTicketDto? = null,
    /**
     * D4 (mesas40), aditivos: el tipo de la orden (DINE_IN, TAKEOUT…) y el número de su mesa, para que la reimpresión diga
     * «Mesa 5» / «Para llevar» como el ticket del cobro. 🔴 El servidor todavía no los manda: sin ellos, «En el local».
     */
    val orderType: String? = null,
    val tableNumber: String? = null,
    /** Cuenta con nombre (Codex r5 #8), aditivo: cómo se llama la cuenta («Juan», «Barra 7», «Mesa 5»). Sin él, lo de hoy. */
    val etiqueta: String? = null,
    val exchangeable: Boolean? = null,
    val notExchangeableReason: String? = null,
    val tenderSystemKind: String? = null,
    val chainRefundMethod: String? = null,
    val chainRefundLabel: String? = null,
    val chainRefundBlockedCode: String? = null,
    val chainRefundBlockedReason: String? = null,
    @Serializable(with = PayoutOptionsTolerante::class)
    val payoutOptions: List<PayoutOption>? = null,
    @Serializable(with = ExchangeLinksTolerante::class)
    val exchange: ExchangeLinks? = null,
    val refundToGiftCardBalance: Boolean? = null,
    val esSaldoDeTarjeta: Boolean? = null,
    /** hz:bdaccc8f:D2 (aditivo): este pago es el anticipo de una reserva, hecho en línea. `null` = servidor anterior. */
    val esPagadoEnLinea: Boolean? = null,
    /** hz:fa9494ad:D14 (aditivo): por qué este pago NO se devuelve desde la caja (hoy, el anticipo en línea). `null` = sí se puede. */
    val refundBlockedReason: String? = null,
    /**
     * hz:801a9cf9:D5 (aditivo): quién le regresa el dinero al cliente. `DELIVERY_APP` (la app de reparto), `ONLINE_ORDERS` (el panel, en
     * Pedidos en línea) o `CASH_DRAWER` (la caja). `null` = la cajera por fuera, como siempre, o SERVIDOR anterior.
     */
    val refundReturnedBy: String? = null,
    /** Saldo a favor (aditivo): ¿puede la cajera escoger «Saldo a favor» al devolver? `null` = servidor anterior. */
    @Serializable(with = StoreCreditOptionTolerante::class)
    val storeCreditOption: StoreCreditOption? = null,
    /** Saldo a favor (aditivo): en la devolución a saldo, a quién y cuánto se abonó (reimpresión). `null` = sin saldo o servidor anterior. */
    @Serializable(with = StoreCreditAbonoTolerante::class)
    val storeCredit: StoreCreditAbono? = null,
    /**
     * Redondeo de efectivo (SERVIDOR aditivo, 27-nov; pesos con signo): lo que el cajón recibió de más o de menos en este cobro. La venta
     * ([amount] + [tipAmount]) queda exacta; la reimpresión imprime su renglón «Redondeo». 0 = sin redondeo o servidor anterior.
     */
    val cashRoundingAmount: Double = 0.0,
) {
    val paymentMethod: String? get() = method

    /** Total = amount + tip (in dollars) */
    val totalAmount: Double get() = amount + tipAmount

    val totalDisplay: String get() = formatMoney(totalAmount)

    /**
     * Ventas (founder, 5-dic): la mesa o la cuenta de la venta, con la regla del plano («Mesa 5», «Bar 1», la ficha «Juan»). Null si
     * no fue en el local (mostrador, para llevar —también la que empezó en una mesa—, SERVIDOR viejo): el título queda como antes.
     * Una mesa que el dueño quitó del plano sale con su nombre de hoy («Mesa 5 (archivada 2)»), igual que el ticket reimpreso (founder, 5-dic, «A»).
     */
    val mesaVisible: String?
        get() = if (orderType != null && orderType != "DINE_IN") null
        else etiqueta?.trim()?.takeIf { it.isNotEmpty() }
            ?: tableNumber?.trim()?.takeIf { it.isNotEmpty() }?.let { com.avoqado.pos.tables.domain.etiquetaDeMesa(it) }

    /** El renglón de la lista de Ventas: «$450.00 · Mesa 5». El importe va primero para que un nombre largo se corte y él no. */
    val tituloEnLaLista: String get() = listOfNotNull(totalDisplay, mesaVisible).joinToString(" · ")

    /**
     * Los productos por tiempo, en el orden del negocio (lo manda el SERVIDOR en [TransactionItem.courseOrder]); dentro de cada tiempo,
     * como vienen. Null si la venta no trae tiempos (mostrador, SERVIDOR viejo): el detalle los pinta como antes.
     */
    val productosPorTiempo: List<Pair<String, List<TransactionItem>>>?
        get() = items.takeIf { lista -> lista.any { it.courseLabel != null } }
            // Un grupo por tiempo: el SERVIDOR le da a cada tiempo un lugar único en la venta y un solo nombre (Codex r1 #3/#4).
            ?.groupBy { (it.courseOrder ?: Int.MAX_VALUE) to (it.courseLabel ?: com.avoqado.pos.kds.domain.TextosDeCocina.INMEDIATO) }
            ?.entries
            ?.sortedBy { it.key.first }
            ?.map { (llave, suyos) -> llave.second to suyos }

    /** La cabecera del detalle: «Venta de $450.00 · Mesa 5». */
    val tituloDelDetalle: String get() = listOfNotNull("Venta de $totalDisplay", mesaVisible).joinToString(" · ")
    val remainingRefundableDisplay: String get() = formatMoney(remainingRefundable)
    val formattedAmount: String get() = formatMoney(amount)
    val formattedTip: String get() = formatMoney(tipAmount)

    /**
     * Redondeo de efectivo en el detalle de la venta, debajo del total exacto: («Redondeo», «−$0.42») y («Cobrado en efectivo»,
     * «$39.50»). Vacío sin redondeo o en una devolución (el detalle queda como hoy).
     */
    val renglonesDeRedondeo: List<Pair<String, String>>
        get() {
            val r = kotlin.math.round(cashRoundingAmount * 100).toInt()
            if (r == 0 || totalAmount <= 0) return emptyList()
            val efectivo = kotlin.math.round(totalAmount * 100).toInt() + r
            return listOf(
                "Redondeo" to com.avoqado.pos.payment.domain.importeDeRedondeo(r),
                "Cobrado en efectivo" to com.avoqado.pos.core.util.formatMoneyFromCents(efectivo),
            )
        }

    /** Por qué «Emitir reembolso» y «Cambio» salen apagados. Nulo en el reverso (importe negativo): ahí no hay nada que devolver. */
    val motivoSinReembolso: String? get() = refundBlockedReason?.takeIf { it.isNotBlank() && totalAmount > 0 }

    /** Por qué sale apagado sólo «Emitir reembolso»: la tarjeta de un pedido en línea se reembolsa desde el panel, pero sí admite «Cambio». Ya reembolsada, nada.
     * Dice «Historial de ventas» y no «Pedidos en línea»: ahí la Bandeja sólo guarda 24 horas. */
    val motivoDelReembolsoApagado: String?
        get() = motivoSinReembolso ?: "Se pagó con tarjeta en línea: se reembolsa desde el panel, en Historial de ventas."
            .takeIf { refundReturnedBy == "ONLINE_ORDERS" && totalAmount > 0 && remainingRefundable > 0.001 }

    /**
     * Smart description: "Visa ****1234", "Efectivo", "Tarjeta", etc. Una devolución a saldo a favor (W-3, A5) se llama así, no «Otro»;
     * lo pagado con Rappi, Uber o una forma del negocio dice su nombre, como en Cuentas (hz:9509ef76:D6).
     */
    val methodDescription: String
        get() = when {
            esSaldoDeTarjeta == true -> "Tarjeta de regalo"
            esPagadoEnLinea == true -> nombreDelAnticipo(tenderLabel)
            storeCredit != null -> com.avoqado.pos.transactions.presentation.exchange.TextosCambio.SALDO_A_FAVOR
            else -> tenderLabel?.trim()?.takeIf { method == "OTHER" && it.isNotEmpty() } ?: PaymentMethodDisplay.label(method, cardBrand, maskedPan)
        }

    /** W-3 (A5): la clienta que se ve. En una devolución a saldo a favor, a quién se abonó (la destinataria), no «Sin cliente». */
    val clienteVisible: String? get() = storeCredit?.customerName?.takeIf { it.isNotBlank() } ?: customerName

    val statusDisplay: String
        get() = when (status) {
            "COMPLETED" -> "Completada"
            "CANCELLED" -> "Cancelada"
            "PENDING" -> "Pendiente"
            "REFUNDED" -> "Reembolsada"
            else -> status
        }

    // MARK: - Date parsing (UTC -> venue timezone)

    /** Parsed [createdAt] as a [ZonedDateTime] in the active venue's timezone. */
    val parsedDateTime: ZonedDateTime?
        get() = VenueDateTimeFormatter.parseIso(createdAt)?.let { VenueTimeZone.at(it) }

    val dateGroup: String
        get() {
            val date = parsedDateTime?.toLocalDate() ?: return "Sin fecha"
            val today = VenueTimeZone.now().toLocalDate()
            return when {
                date == today -> "Hoy"
                date == today.minusDays(1) -> "Ayer"
                date.year != today.year -> date.format(
                    DateTimeFormatter.ofPattern("d 'de' MMMM, yyyy", Locale("es")),
                )
                else -> date.format(
                    DateTimeFormatter.ofPattern("d 'de' MMMM", Locale("es")),
                )
            }
        }

    val timeDisplay: String?
        get() = parsedDateTime?.format(DateTimeFormatter.ofPattern("HH:mm"))

    /** Short formatted date for detail view: "27/01/26, 11:20" */
    val dateShortDisplay: String?
        get() = parsedDateTime?.format(DateTimeFormatter.ofPattern("dd/MM/yy, HH:mm"))
}

@Serializable
data class TransactionItem(
    val id: String? = null,
    val productName: String = "",
    val quantity: Int = 1,
    val unitPrice: Double = 0.0,
    @SerialName("total")
    val amount: Double = 0.0,
    /**
     * Lo que COBRÓ el renglón completo (sin su descuento propio ni su parte del de la cuenta;
     * cortesía = 0). Servidor aditivo (IVA C2, 9-oct-2026): ausente o `null` en servidores
     * anteriores y cuando no puede repartir los descuentos ⇒ se usa `amount`, el bruto.
     */
    val chargedTotal: Double? = null,
    /** Cuánto de [chargedTotal] es su parte de los cobros por servicio en % (SERVIDOR aditivo, hz:28d26371:D3). Ausente: no pagó servicio. */
    val chargedServiceCharge: Double? = null,
    /**
     * D41 «C» (SERVIDOR aditivo, 17-nov): lo que pinta este renglón en la reimpresión cuando se suma [Transaction.cortesiaDelTicket].
     * Difiere de [amount] sólo en la cortesía que Mesas guardó en $0: ahí es su bruto, como en Mostrador. Sólo es para el papel: las
     * devoluciones siguen con [chargedTotal]/[amount]. Ausente (SERVIDOR viejo) ⇒ [amount], como hoy.
     */
    val totalEnElTicket: Double? = null,
    val productImageUrl: String? = null,
    val trackInventory: Boolean = false,
    /** Quantity already refunded across prior REFUND payments on this payment. */
    val refundedQty: Int = 0,
    /** Total amount already refunded for this orderItem (decimal). */
    val refundedAmount: Double = 0.0,
    /** Quantity still available to refund = quantity − refundedQty. */
    val remainingQty: Int = 0,
    val modifiers: List<TransactionItemModifier> = emptyList(),
    val productId: String? = null,
    val chargedTotalCents: Long? = null,
    val returnedQtyOrder: Int? = null,
    val returnedCentsOrder: Long? = null,
    val remainingQtyOrder: Int? = null,
    val productGroupId: String? = null,
    @Serializable(with = OpcionesDeVarianteTolerantes::class)
    val variantOptions: List<VariantOption>? = null,
    val productType: String? = null,
    val isPromotionLine: Boolean? = null,
    val orderPromotionId: String? = null,
    /** hz:eee2741e:D2 (SERVIDOR aditivo): el combo de esta pieza, para el papel. Ausente con uno viejo: salen sueltas, como antes. */
    val promotionName: String? = null,
    /** La pieza del combo se regaló (SERVIDOR aditivo): sin importe, el papel sólo lo dice con «(Cortesía)». */
    val isCortesia: Boolean? = null,
    /** Kilos de lo vendido por peso (SERVIDOR aditivo). */
    val weightQuantity: Double? = null,
    /** hz:14c40593:D21 (SERVIDOR aditivo): ¿se regaló? Sólo para la pantalla. Ausente = SERVIDOR viejo: se deduce como antes. */
    val regalado: Boolean? = null,
    /** hz:14c40593:D19 (SERVIDOR aditivo): la app de reparto lo retiró de un pedido ya pagado. Ausente en lo demás. */
    val retirado: Boolean? = null,
    val notExchangeableReason: String? = null,
    val restockable: Boolean? = null,
    val currentListPriceCents: Long? = null,
    /** «Ventas» (SERVIDOR aditivo, 5-dic): el tiempo del producto («Aperitivos»; «Inmediato» sin tiempo). Ausente si la venta no trae tiempos. */
    val courseLabel: String? = null,
    /** Su lugar en el orden del negocio (0 = Inmediato). Ausente si la venta no trae tiempos. */
    val courseOrder: Int? = null,
) {
    val name: String get() = productName
    /** hz:2d85d6fc:D3 */
    val extras: String? get() = lineaDeExtras(modifiers.map { it.name to null })
    val formattedTotal: String get() = formatMoney(amount)
    /** Base de la devolución por artículos: lo cobrado, o el bruto si el servidor no lo manda (espejo de iOS). */
    val chargedLineTotal: Double get() = chargedTotal ?: amount
    /** True when every unit on this line has been refunded. */
    val fullyRefunded: Boolean get() = refundedQty >= quantity && quantity > 0
    /** True when some — but not all — units have been refunded. */
    val partiallyRefunded: Boolean get() = refundedQty in 1 until quantity
    /** Piezas que aún se pueden devolver (espejo de `refundableQty` en iOS). Un server viejo sin
     *  `refundedQty` manda 0 ⇒ la línea completa. */
    val refundableQty: Int get() = (quantity - refundedQty).coerceAtLeast(0)
}

@Serializable
data class TransactionRefund(
    val id: String,
    val amount: Double = 0.0,
    /** Reparto del reembolso (servidor, aditivo, 21-sep-2026); `null` en servidores anteriores. */
    val saleAmount: Double? = null,
    val tipAmount: Double? = null,
    val reason: String? = null,
    val createdAt: String? = null,
    val status: String = "COMPLETED",
) {
    val formattedAmount: String get() = "-${formatMoney(amount)}"

    /** "01/10/26, 10:54" en la zona del negocio (el servidor manda UTC). */
    val dateShortDisplay: String?
        get() = VenueDateTimeFormatter.parseIso(createdAt)?.let { VenueTimeZone.at(it) }
            ?.format(DateTimeFormatter.ofPattern("dd/MM/yy, HH:mm"))

    val reasonDisplay: String
        get() = when (reason) {
            "RETURNED_GOODS" -> "Productos devueltos"
            "ACCIDENTAL_CHARGE" -> "Cargo accidental"
            "CANCELLED_ORDER" -> "Pedido cancelado"
            "FRAUDULENT_CHARGE" -> "Cargo fraudulento"
            "OTHER" -> "Otro"
            null -> "Reembolso"
            else -> reason.replace("_", " ").lowercase()
                .replaceFirstChar { it.titlecase() }
        }
}

/**
 * 🔴 `name` es ANULABLE, y el default `""` no bastaba.
 *
 * En kotlinx.serialization un valor por defecto sólo cubre que la llave FALTE; un `null`
 * explícito en un campo no anulable lanza y tumba la decodificación de la venta ENTERA.
 * Medido en la Sunmi el 2026-09-11: el servidor mandó `"modifiers":[{"name":null}]`, la
 * app no pudo abrir el detalle, y el cajero se quedó en «Selecciona una transacción» sin
 * poder llegar siquiera al botón de reembolsar. Producción está limpia hoy (0 de 4 006
 * modificadores con nombre nulo), pero el decodificador no puede ser más estricto que el
 * contrato: un modificador sin nombre no puede costar la venta completa.
 */
@Serializable
data class TransactionItemModifier(
    val id: String? = null,
    val name: String? = null,
    val price: Double = 0.0,
)

@Serializable
data class TransactionsResponse(
    val success: Boolean = true,
    val data: List<Transaction> = emptyList(),
    val meta: PaginationMeta? = null,
)

@Serializable
data class TransactionDetailResponse(
    val success: Boolean = true,
    val transaction: Transaction? = null,
)

@Serializable
data class PaginationMeta(
    val total: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 20,
    val pageCount: Int = 1,
    /** hz:db9d6bcf:D3: el SERVIDOR siguió desde `despuesDe`; `total` es lo que queda desde ese renglón. */
    val porCursor: Boolean = false,
)

// MARK: - Filter Models

enum class TransactionActiveFilter {
    METHOD, STAFF, SUBTOTAL, TIP, TOTAL,
}

enum class AmountOperator(val label: String, val symbol: String) {
    GREATER_THAN("Mayor que", ">"),
    LESS_THAN("Menor que", "<"),
    EQUAL_TO("Igual a", "="),
    BETWEEN("Entre", "entre");

    fun matches(value: Double, v1: Double, v2: Double?): Boolean = when (this) {
        GREATER_THAN -> value > v1
        LESS_THAN -> value < v1
        EQUAL_TO -> kotlin.math.abs(value - v1) < 0.01
        BETWEEN -> {
            val low = v2?.let { minOf(v1, it) } ?: v1
            val high = v2?.let { maxOf(v1, it) } ?: v1
            value in low..high
        }
    }

    fun summary(v1: Double, v2: Double?): String = when (this) {
        GREATER_THAN -> "> ${formatMoney(v1)}"
        LESS_THAN -> "< ${formatMoney(v1)}"
        EQUAL_TO -> "= ${formatMoney(v1)}"
        BETWEEN -> "${formatMoney(v1)} – ${v2?.let(::formatMoney) ?: "$?"}"
    }
}

data class TransactionFilters(
    val methods: Set<String> = emptySet(),
    val staffNames: Set<String> = emptySet(),
    val subtotalOperator: AmountOperator? = null,
    val subtotalValue1: Double? = null,
    val subtotalValue2: Double? = null,
    val tipOperator: AmountOperator? = null,
    val tipValue1: Double? = null,
    val tipValue2: Double? = null,
    val totalOperator: AmountOperator? = null,
    val totalValue1: Double? = null,
    val totalValue2: Double? = null,
) {
    val hasActiveFilters: Boolean
        get() = methods.isNotEmpty() || staffNames.isNotEmpty() ||
            subtotalOperator != null || tipOperator != null || totalOperator != null

    fun clearAll() = TransactionFilters()

    fun apply(transactions: List<Transaction>): List<Transaction> = transactions.filter { tx ->
        if (methods.isNotEmpty() && tx.method !in methods) return@filter false
        if (staffNames.isNotEmpty()) {
            val name = tx.staffName
            if (name.isNullOrEmpty() || name !in staffNames) return@filter false
        }
        if (subtotalOperator != null && subtotalValue1 != null) {
            if (!subtotalOperator.matches(tx.amount, subtotalValue1, subtotalValue2)) return@filter false
        }
        if (tipOperator != null && tipValue1 != null) {
            if (!tipOperator.matches(tx.tipAmount, tipValue1, tipValue2)) return@filter false
        }
        if (totalOperator != null && totalValue1 != null) {
            if (!totalOperator.matches(tx.totalAmount, totalValue1, totalValue2)) return@filter false
        }
        true
    }
}

/** Confirmación pendiente: se recupera sólo al abrir SU venta con la misma identidad, nunca por el outbox. */
@Serializable
data class PendingCustomerAssignment(
    val actorId: String,
    val venueId: String,
    val paymentId: String,
    val customerId: String,
    val customerName: String,
)
