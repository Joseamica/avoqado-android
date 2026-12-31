package com.avoqado.pos.areatickets.data

import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.buildOrderItemRequests
import com.avoqado.pos.pos.data.model.preciosDeExtrasQueVioElCliente
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AreaTicketApiError(
    val code: String = "AREA_TICKET_REQUEST_FAILED",
    val message: String = "No se pudo completar la operación.",
    val retryable: Boolean = false,
)

@Serializable
data class AreaTicketEnvelope<T>(
    val success: Boolean,
    val data: T? = null,
    val error: AreaTicketApiError? = null,
)

@Serializable
data class AreaTicketSettingsData(
    val venueId: String,
    val areaTickets: AreaTicketModuleSettings,
    val terminal: AreaTicketTerminalCapabilities,
    val scaleIntegration: ScaleIntegrationSettings,
    val variableWeightBarcode: VariableWeightBarcodeSettings = VariableWeightBarcodeSettings(),
    /**
     * D3: las áreas activas para elegir el papel del aparato (máx. 200). `null` = el servidor es anterior a D3 (no hay
     * pregunta ni recuadro); lista vacía = los vales están apagados.
     */
    val areas: List<AreaOpcion>? = null,
    /** D3: cuántas áreas activas hay en total; si son más que [areas], la hoja avisa que las demás se eligen en el panel. */
    val areasTotal: Int = 0,
)

/** D3: un área entre las que el aparato puede emitir vales. */
@Serializable
data class AreaOpcion(
    val id: String,
    val name: String,
)

@Serializable
data class AreaTicketModuleSettings(
    val entitled: Boolean,
    val enabled: Boolean,
    val allowMixedCart: Boolean = true,
    val claimTtlSeconds: Int = 300,
    val checkoutSessionMaxAgeMinutes: Int = 30,
    val ticketExpiryPolicy: String = "BUSINESS_DAY_CLOSE",
    val ticketExpiryMinutes: Int? = null,
    val deliveryVerificationMode: String = "PAPER_OR_SCAN",
    val codeSymbology: String = "CODE128",
    val inventoryReservationMode: String = "NONE",
)

@Serializable
data class AreaTicketArea(
    val id: String,
    val name: String,
    val fulfillmentMode: String,
    val active: Boolean = true,
    /** Ruta VIGENTE del área ("AVOQADO" | "EXTERNAL"); sólo para el mensaje sin red. La del vale va congelada en [AreaTicket.settlementRoute]. */
    val settlementRoute: String = "AVOQADO",
    /**
     * D2 (3-nov-2026): `false` = al emitir sale sólo el vale, sin comanda ni aviso. `null` = SERVIDOR sin el interruptor:
     * manda comanda, como siempre, y «Impresoras y cajón» no lo ofrece (no se podría guardar).
     */
    val sendsComanda: Boolean? = null,
)

@Serializable
data class AreaTicketTerminalCapabilities(
    val id: String,
    val name: String,
    val fulfillmentArea: AreaTicketArea? = null,
    val canIssueAreaTickets: Boolean = false,
    val canCheckoutAreaTickets: Boolean = false,
    val canDeliverAreaTickets: Boolean = false,
    val defaultWorkspace: String = "STANDARD_POS",
    /** D3: el aparato se dio de alta solo y nunca eligió su papel en los vales: la app pregunta «¿Qué hará este aparato?». */
    val roleChoicePending: Boolean = false,
)

@Serializable
data class ScaleProfile(
    val id: String,
    val name: String,
    val location: String,
    val model: String,
    val allowedContexts: List<String> = emptyList(),
    val transport: String = "MANUAL",
    val vendorId: Int? = null,
    val productId: Int? = null,
    val baudRate: Int? = null,
    val dataBits: Int? = null,
    val parity: String? = null,
    val stopBits: Int? = null,
    val frameParser: JsonObject? = null,
    val stableIndicator: String? = null,
    val unit: String = "KILOGRAM",
    val active: Boolean = true,
)

@Serializable
data class ScaleIntegrationSettings(
    val entitled: Boolean,
    val enabled: Boolean,
    val profile: ScaleProfile? = null,
    val manualFallbackAllowed: Boolean = true,
)

@Serializable
data class VariableWeightBarcodeSettings(
    val entitled: Boolean = false,
    val enabled: Boolean = false,
    val format: String = "EAN13_PLU5_WEIGHT5",
    val prefix: String = "20",
)

@Serializable
data class AreaTicketModifierSnapshot(
    val modifierId: String? = null,
    val name: String,
    val quantity: Int = 1,
    val price: String = "0.00",
    /** SKU del extra en la OTRA caja (caja externa), congelado al emitir. Null en vales viejos o extras sin código. */
    val sku: String? = null,
)

@Serializable
data class AreaTicketLine(
    val id: String,
    val clientLineId: String,
    val productId: String? = null,
    val productNameSnapshot: String,
    val skuSnapshot: String? = null,
    val categoryNameSnapshot: String? = null,
    val quantity: String,
    val weightKg: String? = null,
    val unitPrice: String,
    val discountAmount: String = "0.00",
    val taxAmount: String = "0.00",
    val total: String,
    val notes: String? = null,
    val modifiersSnapshot: List<AreaTicketModifierSnapshot> = emptyList(),
    /** hz:310453f8:D2: lo que traía al emitirse. Que venga dice que este SERVIDOR sabe quitar un solo renglón; uno viejo no lo manda. */
    val issuedQuantity: String? = null,
    /** Lo que vale UNA pieza con sus extras. Null = sólo se quita entero (por peso o con descuento). */
    val pieceTotal: String? = null,
)

@Serializable
data class AreaTicket(
    val id: String,
    val code: String,
    val status: String,
    val fulfillmentArea: AreaTicketArea,
    val currency: String = "MXN",
    val subtotal: String,
    val discountAmount: String = "0.00",
    val taxAmount: String = "0.00",
    val total: String,
    val printStatus: String = "NOT_PRINTED",
    val version: Int = 1,
    val issuedAt: String,
    val paidAt: String? = null,
    val orderId: String? = null,
    val checkoutSessionId: String? = null,
    val lines: List<AreaTicketLine> = emptyList(),
    /** Ruta CONGELADA al emitir ("AVOQADO" | "EXTERNAL"). Un vale viejo no la trae: se lee como AVOQADO. */
    val settlementRoute: String = "AVOQADO",
    /** D5: vencimiento (ISO); nulo si el negocio no usa duración fija. Un vale ISSUED con la fecha pasada ya no sirve. */
    val expiresAt: String? = null,
    /** Sólo en la ruta EXTERNAL: ahí el vale sigue ISSUED aunque la otra caja ya lo haya cobrado (`CONFIRMED`; `DISCREPANCY` = por otro importe). */
    val externalSettlement: AreaTicketExternalSettlement? = null,
)

@Serializable
data class AreaTicketExternalSettlement(val status: String? = null)

@Serializable
data class AreaTicketCheckoutOrder(
    val id: String,
    val orderNumber: String,
    val paymentStatus: String,
    val status: String,
    val paidAmount: String = "0.00",
    val remainingBalance: String = "0.00",
    val total: String,
    val areaDeliveryCode: String? = null,
)

@Serializable
data class AreaTicketCheckoutTotals(
    val subtotal: String,
    val discountAmount: String,
    val total: String,
)

@Serializable
data class AreaTicketCheckout(
    val id: String,
    val status: String,
    val order: AreaTicketCheckoutOrder? = null,
    val activePaymentAttemptId: String? = null,
    val version: Int,
    val lastHeartbeatAt: String? = null,
    val expiresAt: String,
    val createdAt: String,
    val tickets: List<AreaTicket> = emptyList(),
    val totals: AreaTicketCheckoutTotals,
)

@Serializable
data class AreaTicketScanData(
    val type: String,
    val code: String,
    val ticket: AreaTicket? = null,
    val candidates: List<String> = emptyList(),
)

@Serializable
data class ScanRequest(val code: String, val context: String)

@Serializable
data class IdempotentRequest(val idempotencyKey: String)

@Serializable
data class AddTicketRequest(val code: String, val idempotencyKey: String)

@Serializable
data class CheckoutData(val checkout: AreaTicketCheckout)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class NormalCheckoutItem(
    /** null = importe libre: viaja con [name] y [unitPrice] (centavos), como en una venta normal. */
    val productId: String?,
    val quantity: Int,
    val notes: String? = null,
    val modifierIds: List<String> = emptyList(),
    /** D40 (Codex r1 #4): la nota de cada parte del producto suelto cobrado con vales; el SERVIDOR la guarda como en Mostrador. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val modifierNotes: Map<String, String>? = null,
    val discountId: String? = null,
    val weightQuantity: Double? = null,
    val name: String? = null,
    val unitPrice: Int? = null,
    /** D4 (18-nov): el motivo del descuento de la línea y su comentario, como en Mostrador ([motivoQueViaja]). */
    val discountReason: String? = null,
    val discountReasonComment: String? = null,
    /** hz:3d4be3d8:D3: el descuento automático del producto suelto, como en Mostrador. El vale nunca lo lleva. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoDiscount: com.avoqado.pos.payment.data.model.AutoDiscountRequest? = null,
    /** hz:2eb4740a:D14: cuándo se agregó y los automáticos que se le quitaron a mano, como en Mostrador. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val addedAt: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val removedAutoDiscounts: List<String>? = null,
    /** hz:afea9bc6:D2: un combo viaja SOLO con su referencia, como en Cobrar: el SERVIDOR pone su precio y sus productos. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val promotionRef: com.avoqado.pos.payment.data.model.PromotionRefRequest? = null,
    /** El precio rebajado a mano, en centavos por unidad y sin extras. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val adjustedUnitPrice: Int? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val isCortesia: Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val cortesiaReason: String? = null,
    /** El precio de catálogo que vio el cliente, el de cada extra y la hora de ese catálogo: sólo juntos. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedUnitPrice: Int? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedModifierPrices: Map<String, Int>? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val catalogAt: String? = null,
)

/** hz:310453f8:D2: cuántas piezas QUEDAN en el renglón (0 = quitarlo). Es la cantidad final: repetirla deja lo mismo. */
@Serializable
data class PiezasDelRenglonRequest(val quantity: Int)

/** Un renglón de vale como lo tiene la caja en pantalla, en centavos: bruto y su descuento. */
@Serializable
data class RenglonEnPantalla(val lineId: String, val totalCents: Int, val discountCents: Int)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class MaterializeCheckoutRequest(
    val idempotencyKey: String,
    val normalItems: List<NormalCheckoutItem>,
    val source: String = "AVOQADO_ANDROID",
    val customerName: String? = null,
    val note: String? = null,
    /** 🔴 hz:310453f8:D2: si no son los renglones vivos de la sesión, el SERVIDOR no arma la venta (`CHECKOUT_TICKETS_CHANGED`). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expectedAreaTicketLines: List<RenglonEnPantalla>? = null,
)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class IssueAreaTicketLineRequest(
    val clientLineId: String,
    val productId: String,
    val quantity: String,
    val weightKg: String? = null,
    val notes: String? = null,
    val modifierIds: List<String> = emptyList(),
    /**
     * D40 (Codex r1 #3): la nota de cada parte. El vale del SERVIDOR no la guarda (la comanda del vale sale de este aparato con
     * ella); va aquí para que «Recuperar» ([IntentoDeVale.mismaMercanciaQue]) no tome por igual un carrito que sólo cambió la nota.
     * Sin notas la llave no viaja.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val modifierNotes: Map<String, String>? = null,
    val discountId: String? = null,
    /** D4 (18-nov): el SERVIDOR los congela en el renglón del vale y la fila espejo los copia al cobrar («Descuentos»). */
    val discountReason: String? = null,
    val discountReasonComment: String? = null,
    /**
     * 🔴 hz:2790c379:D8: el precio de catálogo que enseñaba la tablet (centavos), el de sus extras y la hora de esa lista, como en
     * Mostrador y Mesas: el papel sale con lo que vio el cliente aunque el dueño lo haya subido. Sin la hora no viaja ninguno.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedUnitPrice: Int? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedModifierPrices: Map<String, Int>? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val catalogAt: String? = null,
)

@Serializable
data class IssueAreaTicketRequest(
    val idempotencyKey: String,
    val lines: List<IssueAreaTicketLineRequest>,
)

/** D5 (vales-ciclo): un renglón de la comanda de un vale, con su `categoryId` para rutearlo igual que el carrito vivo. */
@Serializable
data class RenglonDeComandaDeVale(
    val id: String,
    val productId: String? = null,
    val categoryId: String? = null,
    val nombre: String,
    val cantidad: Int,
    val modificadores: List<String> = emptyList(),
    val notas: String? = null,
)

/**
 * 🔴 D5 (vales-ciclo): lo que se mandó al pedir un vale, TAL CUAL (las líneas del POST), para pedirlo otra vez igual si la
 * app se cierra antes de saber si salió. [carritoGuardadoId]: la copia guardada (D1) de la que vino ESTE intento.
 */
@Serializable
data class IntentoDeVale(
    val lineas: List<IssueAreaTicketLineRequest>,
    val comanda: List<RenglonDeComandaDeVale> = emptyList(),
    val carritoGuardadoId: String? = null,
    val hora: Long = 0,
) {
    /** El mismo pedido (la hora no cuenta): no se guarda dos veces. */
    fun mismoQue(otro: IntentoDeVale): Boolean = lineas == otro.lineas && carritoGuardadoId == otro.carritoGuardadoId

    /**
     * D5 (Codex r6): la MISMA mercancía que [otras] —productos, cantidades, peso, extras, notas y descuentos—, sin importar los ids
     * de renglón ni el orden (un carrito armado otra vez trae ids nuevos). Igual en iOS (`mismaMercancia`).
     */
    fun mismaMercanciaQue(otras: List<IssueAreaTicketLineRequest>): Boolean = mercancia(lineas) == mercancia(otras)
}

private fun mercancia(lineas: List<IssueAreaTicketLineRequest>) =
    // D4: el motivo no cambia la mercancía (la copia guardada del carrito no lo trae).
    // D40 (Codex r3 #2): el mapa de notas se ordena, como los ids: el orden en que se eligieron los extras no cambia la mercancía.
    lineas.map {
        it.copy(
            clientLineId = "", modifierIds = it.modifierIds.sorted(), modifierNotes = it.modifierNotes?.toSortedMap(),
            discountReason = null, discountReasonComment = null,
            // hz:2790c379:D8: el mismo carrito armado otra vez trae la lista de ahora: es la misma mercancía, no un segundo vale.
            displayedUnitPrice = null, displayedModifierPrices = null, catalogAt = null,
        )
    }
        // D40 (Codex r4 #2): se ordena por su JSON, que escapa el texto: una nota que contenga «, b=…» ya no empata con otra línea.
        .sortedBy { kotlinx.serialization.json.Json.encodeToString(IssueAreaTicketLineRequest.serializer(), it) }

/** D4 (18-nov): el motivo del descuento que viaja con la línea, con la regla de Mostrador (`OrderRepository`): nunca en cortesía ni en blanco. */
internal fun CartItem.motivoQueViaja(): String? = discountReason?.takeIf { !isCortesia && it.isNotBlank() }

/** D4: su comentario, sólo si viaja el motivo. */
internal fun CartItem.comentarioQueViaja(): String? = discountReasonComment?.takeIf { motivoQueViaja() != null && it.isNotBlank() }

/**
 * 🔴 DINERO (hz:afea9bc6:D2): lo que la caja agrega a una venta de vales, con el ÚNICO mapeo de Cobrar ([buildOrderItemRequests]). Con una
 * copia aparte se quedaban fuera los combos, el precio rebajado, la cortesía y el precio que vio el cliente: la caja cobraba una cosa y
 * la cuenta valía otra. Fuera a propósito: los tiempos de servicio, que una venta de vales nunca mandó.
 */
internal fun sueltosDeLosVales(items: List<CartItem>): List<NormalCheckoutItem> =
    buildOrderItemRequests(items.filter { !it.locked && it.areaTicketLineId == null }).map { item ->
        item.promotionRef?.let { ref ->
            val sinTiempos = ref.copy(selections = ref.selections.map { it.copy(serviceCourse = null) })
            return@map NormalCheckoutItem(productId = null, quantity = 1, promotionRef = sinTiempos)
        }
        val conPrecioVisto = item.displayedUnitPrice != null && item.catalogAt != null
        NormalCheckoutItem(
            productId = item.productId,
            // Un producto nunca lleva precio: lo pone el SERVIDOR. Un importe libre sí, con su nombre.
            name = item.name.takeIf { item.productId == null },
            unitPrice = item.unitPrice.takeIf { item.productId == null },
            quantity = item.quantity,
            notes = item.note,
            modifierIds = item.modifiers.map { it.modifierId },
            modifierNotes = item.modifierNotes,
            discountId = item.discountId,
            weightQuantity = item.weightQuantity,
            discountReason = item.discountReason,
            discountReasonComment = item.discountReasonComment,
            autoDiscount = item.autoDiscount,
            addedAt = item.addedAt,
            removedAutoDiscounts = item.removedAutoDiscounts,
            adjustedUnitPrice = item.adjustedUnitPrice,
            isCortesia = item.isCortesia,
            cortesiaReason = item.cortesiaReason,
            displayedUnitPrice = item.displayedUnitPrice.takeIf { conPrecioVisto },
            displayedModifierPrices = item.preciosDeExtrasQueVioElCliente().takeIf { conPrecioVisto && it.isNotEmpty() },
            catalogAt = item.catalogAt.takeIf { conPrecioVisto },
        )
    }

/** 🔴 D5: un vale pedido en una vez anterior de la app cuya respuesta nunca llegó. Se queda su llave: «Recuperar» la reusa. */
@Serializable
data class ValeSinConfirmar(
    val llave: String,
    val intentos: List<IntentoDeVale>,
)

@Serializable
data class IssuedTicketData(val ticket: AreaTicket)

/** D12: la salida (papel o PDF) YA ocurrió; sólo falta que Avoqado lo sepa. Llave estable para no duplicar. */
@Serializable
data class PendingAreaTicketPrintRecord(
    val venueId: String,
    val ticketId: String,
    val code: String,
    val reprint: Boolean,
    val idempotencyKey: String,
    val reason: String? = null,
)

@Serializable
data class PrintAttemptRequest(
    val idempotencyKey: String,
    val status: String,
    val kind: String,
    val reason: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class FulfillAreaTicketRequest(
    val idempotencyKey: String,
    val method: String,
)

@Serializable
data class AreaTicketFulfillmentResult(
    val alreadyFulfilled: Boolean,
)

@Serializable
data class PendingFulfillmentData(
    val fulfillmentArea: AreaTicketArea? = null,
    val tickets: List<AreaTicket> = emptyList(),
    val nextCursor: String? = null,
)

@Serializable
data class DeliveryOrderSummary(
    val id: String,
    val orderNumber: String,
    val areaDeliveryCode: String? = null,
    val paymentStatus: String,
)

@Serializable
data class DeliveryResolutionData(
    val order: DeliveryOrderSummary,
    val fulfillmentArea: AreaTicketArea,
    val tickets: List<AreaTicket> = emptyList(),
)

fun String.moneyToCents(): Int = runCatching {
    java.math.BigDecimal(this).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).intValueExact()
}.getOrDefault(0)

/** Centavos → el texto en pesos con dos decimales que manda el servidor ("12.50"). */
fun centsToMoney(cents: Int): String = java.math.BigDecimal(cents).movePointLeft(2).setScale(2).toPlainString()
