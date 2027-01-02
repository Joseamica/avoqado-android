package com.avoqado.pos.tables.data

import com.avoqado.pos.loyalty.data.FichaDelEscaneo
import com.avoqado.pos.pos.domain.lineaDeExtras
import com.avoqado.pos.core.util.formatMoney
import kotlinx.serialization.Serializable
import com.avoqado.pos.core.util.aCentavos
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * TABLE_SERVICE (PRO) — floor-plan tables with live status, mirror of the
 * server's TableStatusResponse (GET /mobile/venues/:venueId/tables — same
 * payload the TPV terminal consumes).
 */
@Serializable
data class DiningTable(
    val id: String,
    val number: String,
    val capacity: Int = 2,
    val positionX: Float? = null,
    val positionY: Float? = null,
    val shape: String = "SQUARE", // SQUARE | ROUND | RECTANGLE
    val rotation: Int = 0,
    val status: String = "AVAILABLE", // AVAILABLE | OCCUPIED | RESERVED | ...
    val areaId: String? = null,
    val areaName: String? = null,
    val currentOrder: TableOrder? = null,
    /** Multi-cheque: TODAS las cuentas abiertas de la mesa (resumen ligero). */
    val openOrders: List<OpenCheckSummary> = emptyList(),
    /** Plano en el POS (2026-10-09): orden y forma del área. Servidores viejos no los mandan. */
    val areaSortOrder: Int? = null,
    val areaFloorShape: String? = null,
    /** Tamaño propio (spec 2026-10-12), 0–1 de la cuadrícula de su área; null = automático. Servidores viejos no lo mandan. */
    val width: Double? = null,
    val height: Double? = null,
    /**
     * Ficha de barra (cuenta con nombre, 27-nov): una mesa real sin lugar en el plano («Barra N») donde vive una cuenta «Juan».
     * No se dibuja en el plano ni en las pestañas: sus cuentas salen en «Sin mesa». Servidores viejos no lo mandan (= mesa).
     */
    val isTabSlot: Boolean = false,
    /**
     * D26 (hz:0c7658c1:D26): el GERENTE borró la mesa en el panel (el SERVIDOR sólo la archiva) y sigue aquí porque tiene una cuenta viva.
     * Llega sin posición, así que cae en «Sin acomodar». Servidores viejos no lo mandan (= no archivada).
     */
    val archived: Boolean = false,
) {
    /**
     * ¿Hay dinero vivo en esta mesa? Se mira la CUENTA, no el campo `status`.
     *
     * 🔴 Encontrado en la D3 el 2026-07-28: M2 tenía una orden PENDING de
     * $603.50 y `Table.status = AVAILABLE`, así que el plano la pintaba LIBRE
     * mientras mostraba "$603.50" en la misma tarjeta. Un mesero sienta gente
     * nueva ahí y la cuenta anterior queda huérfana — nadie la cobra. M9 ya
     * tenía DOS órdenes abiertas por exactamente eso.
     *
     * No se encontró qué desincroniza `status` (abrir mesa marca OCCUPIED y
     * liberar rechaza si hay impagas), así que esto es defensa en profundidad:
     * pase lo que pase en la base, una mesa con cuenta abierta se ve ocupada.
     */
    val hasOpenCheck: Boolean get() = openOrders.isNotEmpty() || currentOrder != null

    /**
     * La cuenta sobre la que actúan las acciones de la mesa (abrir, cobrar,
     * anular, mover, asignar, cortesía). Prefiere el puntero denormalizado
     * `currentOrder`; si viene nulo cae a la cuenta abierta MÁS ANTIGUA.
     *
     * 🔴 El complemento obligatorio de [hasOpenCheck]. Ese arregló cómo se
     * PINTA la mesa, pero no cómo se ABRE: M9 traía dos órdenes PENDING con
     * `currentOrderId = NULL` en la base, así que el plano la pintaba ocupada
     * ("2 cuentas") y tocarla no hacía absolutamente nada — cada acción moría
     * en un `currentOrder ?: return` mudo. El mesero no tenía forma de llegar a
     * $364 de cuentas vivas ni de saber por qué.
     *
     * Regla: si la mesa se ve ocupada, TIENE que poder abrirse. Las acciones
     * leen esto, nunca `currentOrder` directo.
     */
    val primaryCheck: OpenCheckSummary?
        get() = currentOrder?.let { o ->
            // La misma orden ya viene en la lista casi siempre; se prefiere esa
            // para no duplicar la fuente de verdad de total/versión.
            openOrders.firstOrNull { it.id == o.id }
                // 🔴 El puntero apunta a una orden que YA NO ESTÁ ABIERTA.
                // Pasa al cobrar una cuenta dividida: `currentOrderId` se queda
                // en la que se acaba de pagar y el server la manda igual (no
                // filtra por estado). El mesero veía "Pagar $310.50" de algo ya
                // cobrado y NO podía llegar a los $144 que faltaban.
                // Si hay otra cuenta abierta, ESA manda. (Medido en D3, M2.)
                ?: openOrders.firstOrNull()
                // Sólo si no hay ninguna abierta se cree al puntero: backend
                // viejo que no manda `openOrders`.
                ?: OpenCheckSummary(
                id = o.id,
                orderNumber = o.orderNumber,
                covers = o.covers,
                total = o.total,
                itemCount = o.itemCount,
                version = o.version,
                waiterId = o.waiter?.id,
                waiterName = o.waiter?.name,
                createdAt = o.createdAt,
            )
        } ?: openOrders.firstOrNull()

    /** Las personas de la cuenta que se ve ([ids]). Con dos cuentas en la mesa, `currentOrder` trae las de la principal (hz:0dc01bdd:D11). */
    fun comensalesDe(ids: Set<String>): Int? {
        val cuenta = openOrders.firstOrNull { it.id in ids }
        return if (cuenta != null) cuenta.covers else currentOrder?.covers
    }

    /**
     * 🔴 La CUENTA manda, no `status` — en las DOS direcciones.
     *
     * [hasOpenCheck] ya cubría `status = AVAILABLE` con cuenta viva (M2, D3
     * 2026-07-28). Faltaba la dirección contraria y era peor: **mesa M9,
     * 2026-08-03, `status = OCCUPIED` con CERO órdenes abiertas.** El plano la
     * pintaba negra, tocarla no hacía absolutamente nada (`startOrdering` muere
     * en `primaryCheck ?: return`), "anular" no tenía qué anular y "liberar"
     * vive detrás de ese mismo tap. Una mesa del salón perdida para siempre.
     *
     * Causa raíz: liberar la mesa tras cobrar era trabajo del CLIENTE
     * (`finishTableAfterPayment` → `clearTable` por HTTP directo, NO por el
     * outbox). Sin red esa llamada se pierde en silencio (`.isSuccess`), y el
     * `PAY_CASH` que el reducer replaya después NO libera la mesa — sólo lo
     * hace `CLEAR_TABLE`. También se pierde si matan la app o si el cobro se
     * hizo desde otro dispositivo. El server ya lo arregla de raíz
     * (`releaseTableIfSettled`, libera al saldarse la última cuenta); esto es
     * la defensa en profundidad para datos viejos y servers viejos.
     *
     * Regla: sin cuenta viva, la mesa está libre. `status` sólo sigue mandando
     * para RESERVED, que es la única ocupación legítima sin cuenta.
     */
    val isAvailable: Boolean get() = !hasOpenCheck && status != "RESERVED"
    val isOccupied: Boolean get() = hasOpenCheck
    val isReserved: Boolean get() = status == "RESERVED"
    val hasPosition: Boolean get() = positionX != null && positionY != null
}

/** Resumen de una cuenta abierta en la mesa (picker multi-cheque). */
@Serializable
data class OpenCheckSummary(
    val id: String,
    val orderNumber: String = "",
    val covers: Int? = null,
    val total: Double = 0.0,
    val itemCount: Int = 0,
    val version: Int = 1,
    val name: String? = null,
    /** Dueño de la cuenta — se compara contra el staffId propio para pintar
     *  read-only cuando enforceTableOwnership está encendido. */
    val waiterId: String? = null,
    val waiterName: String? = null,
    val createdAt: String? = null,
    /** Local floor cache only: OPEN_TABLE has not appeared in the server floor yet. */
    val isProvisional: Boolean = false,
    /**
     * Sólo el aparato la pone, al abrir la mesa sin red: la MISMA hora que viaja en el OPEN_TABLE encolado. Con ella la tarjeta
     * cuenta su tiempo antes de que el servidor mande `createdAt` (colores de mesa por tiempo).
     */
    val abiertaLocalEn: String? = null,
    /** hz:403fe421:D3: lo que falta según el SERVIDOR; tras un abono sin red, según este aparato hasta que suba (hz:14c40593:D4). null = servidor
     *  viejo, cuenta de otro sistema o abierta aquí sin red. En una [isProvisional], [total] ya es lo que falta: no se le resta. */
    val saldo: SaldoDeLaCuenta? = null,
    /** hz:14c40593:D4: sólo la pone este aparato: el [total] de una cuenta [isProvisional] es exacto (se separó aquí y nada lo ha cambiado). */
    val importeSabido: Boolean = false,
) {
    val totalDisplay: String get() = formatMoney(total)

    /** Lo que falta, sólo si ya hay algo PAGADO (el criterio de la cuenta: un pago en curso baja `restante` sin ser abono).
     *  Informativo: cobrar relee la cuenta. */
    val porPagar: Double? get() = saldo?.takeIf { it.pagado > 0 }?.restante
}

/**
 * Espejo de `openOrders[].saldo` del SERVIDOR, en pesos: los mismos números que la cuenta abierta. No se resta contra
 * [OpenCheckSummary.total]: esa columna a veces trae la propina.
 */
@Serializable
data class SaldoDeLaCuenta(val total: Double = 0.0, val pagado: Double = 0.0, val restante: Double = 0.0)

@Serializable
data class TableOrder(
    val id: String,
    val orderNumber: String,
    val covers: Int? = null,
    /** Pesos (major units) — the server serializes Decimal as Number. */
    val total: Double = 0.0,
    val itemCount: Int = 0,
    /** Order.version for optimistic concurrency on add-round. */
    val version: Int = 1,
    val items: List<TableOrderItem> = emptyList(),
    val waiter: TableWaiter? = null,
    val createdAt: String? = null,
) {
    val totalDisplay: String get() = formatMoney(total)
}

@Serializable
data class TableOrderItem(
    val id: String,
    val productName: String = "",
    val quantity: Int = 1,
    val unitPrice: Double = 0.0,
    val total: Double = 0.0,
    /** TABLE_SERVICE course/tiempo. Null = "Inmediato". */
    val course: String? = null,
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    val orderPromotionId: String? = null,
    val externalId: String? = null,
    /** Comped line ("Dar de cortesía"): stays on the check but costs 0. */
    val isCortesia: Boolean = false,
    val cortesiaReason: String? = null,
    /** hz:2d85d6fc:D3 (SERVIDOR aditivo): sus extras. Vacía con un SERVIDOR anterior. */
    val modifiers: List<OrderDetailModifier> = emptyList(),
) {
    val extras: String? get() = lineaDeExtras(modifiers.map { it.name to it.notes })
}

@Serializable
data class TableWaiter(val id: String, val name: String)

// MARK: - Request/response envelopes

@Serializable
data class TablesResponse(
    val success: Boolean = true,
    val data: List<DiningTable> = emptyList(),
    /** Propiedad de mesa (PRO) — siblings aditivos; servers viejos no los mandan. */
    val settings: TableServiceSettings? = null,
    val viewer: TableServiceViewer? = null,
    /**
     * Plano en el POS (2026-10-09): versión de mesas y del plano de esta respuesta. Sin ellas: servidor viejo, o el nuevo no
     * pudo calcularlas (sólo un 404 de /tables/version dice cuál).
     */
    val tablesVersion: String? = null,
    val floorPlanVersion: String? = null,
    /** D8: lo que este servidor entiende de la cola sin red. Servidores viejos no lo mandan. */
    val capabilities: TablesCapabilities? = null,
)

/** D8 (hz:033d44ca:D8): con `openTableNewVisit`, el SERVIDOR nunca mete una visita nueva (`OPEN_TABLE.visitaNueva`) en otra cuenta. */
@Serializable
data class TablesCapabilities(val openTableNewVisit: Boolean = false)

/** VenueSettings que afectan al módulo de mesas. */
@Serializable
data class TableServiceSettings(
    /** "Solo el propietario puede modificar sus mesas" (switch PRO del venue). */
    val enforceTableOwnership: Boolean = false,
    /** Colores de mesa por tiempo. Un servidor que no lo manda no conoce la función: sin colores. */
    val tableTimeColors: TableTimeColors? = null,
)

/** Naranja desde [orangeMinutes] y rojo desde [redMinutes] de la cuenta abierta más vieja de la mesa (ajuste de la sucursal). */
@Serializable
data class TableTimeColors(val enabled: Boolean = false, val orangeMinutes: Int = 45, val redMinutes: Int = 90)

/** Quién soy yo para el server y si puedo saltarme la regla de propiedad. */
@Serializable
data class TableServiceViewer(
    val staffId: String? = null,
    /** Permiso 'tables:manage-all' (MANAGER+ por default). */
    val canManageAllTables: Boolean = true,
)

@Serializable
data class OpenTableRequest(val covers: Int = 1)

@Serializable
data class OpenTableResponse(val success: Boolean = true, val data: OpenTableResult? = null)

@Serializable
data class OpenTableResult(val order: OpenedOrder? = null, val isNewOrder: Boolean = false)

@Serializable
data class OpenedOrder(val id: String, val orderNumber: String? = null, val version: Int = 1)

/** One line of a round to append to an open order (mirror of the server's AddOrderItemInput). */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class AddOrderItemRequest(
    /** Catalog product — null for a custom-amount line (customName + customUnitPriceCents). */
    val productId: String? = null,
    val promotionRef: com.avoqado.pos.payment.data.model.PromotionRefRequest? = null,
    val quantity: Int,
    /** hz:a9657299:D1: los kilos de una pieza por peso (con `quantity = 1`). Null = la llave NO viaja, como en [modifierNotes]. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val weightQuantity: Double? = null,
    val notes: String? = null,
    /** Modifier ids picked with the normal product detail panel. */
    val modifierIds: List<String>? = null,
    /**
     * D40: la nota de cada parte, `{ modifierId: nota }`. Null = sin notas y la llave NO viaja (tampoco por Retrofit, que manda los
     * nulos explícitos: Codex r2 #5), así que una ronda sin notas sale byte a byte como antes. El SERVIDOR sin D40 la ignora.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val modifierNotes: Map<String, String>? = null,
    /** TABLE_SERVICE course/tiempo ("Aperitivos"...). Null = preparar de inmediato. */
    val course: String? = null,
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    /** Custom-amount line: label + unit price in cents (productId null). */
    val customName: String? = null,
    val customUnitPriceCents: Int? = null,
    /** La línea llega YA de cortesía (elegida en el detalle antes de enviar). */
    val isCortesia: Boolean? = null,
    val cortesiaReason: String? = null,
    /** Asiento/comensal de la línea (Square's seats). */
    val seat: Int? = null,
    /**
     * Llave del renglón (`sync:<roundKey>:<idx>`, etapa 3 del KDS): la MISMA en línea y en el replay, así el servidor
     * deduplica la ronda por `(orderId, externalId)` y arma UNA comanda con folio `round:<roundKey>`.
     */
    val externalId: String? = null,
    /**
     * «Se cobra el precio que vio el cliente» (hz:nube0000:na04be1d): lo que mostró la tableta en un renglón del CATÁLOGO (el producto
     * y cada extra, `{ modifierId: centavos }`) y la hora de ese catálogo. El SERVIDOR cobra el más bajo entre eso y lo de hoy. Null =
     * no viaja (importe libre, combo, renglón viejo): igual que [modifierNotes], tampoco por Retrofit.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedUnitPrice: Int? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val displayedModifierPrices: Map<String, Int>? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val catalogAt: String? = null,
    /** hz:3d4be3d8:D3: el descuento automático que vio el cliente, firmado por el SERVIDOR. Null = no viaja, como [displayedUnitPrice]. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoDiscount: com.avoqado.pos.payment.data.model.AutoDiscountRequest? = null,
    /**
     * hz:2eb4740a:D14: cuándo se agregó el producto y los automáticos que se le quitaron a mano, lleve o no descuento: con eso el SERVIDOR lo
     * decide otra vez si cambia el cliente. Salen de lo guardado en el renglón: un reintento o la cola mandan lo mismo.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val addedAt: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val removedAutoDiscounts: List<String>? = null,
)

@Serializable
data class AddItemsRequest(val items: List<AddOrderItemRequest>, val version: Int)

@Serializable
data class AddItemsResponse(val success: Boolean = true, val data: UpdatedOrder? = null)

@Serializable
data class UpdatedOrder(
    val id: String,
    val version: Int = 1,
    val total: Double? = null,
    /** Lo que el SERVIDOR cobró distinto de lo que mostró la tableta. Vacía = todo al precio mostrado (o un servidor viejo). */
    val priceChanges: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList(),
    val items: List<RenglonGuardado> = emptyList(),
)

/** Lo que dice de cocina un renglón ya guardado. Sin [sentToKitchenAt], en la cuenta de una cita: sale en la pantalla al cobrar. */
@Serializable
data class RenglonGuardado(val externalId: String? = null, val sentToKitchenAt: String? = null)

/** POST /mobile/venues/:id/orders/:orderId/pay body (existing endpoint). */
@Serializable
data class PayCashRequest(val amount: Int, val tip: Int = 0)

/** DELETE /mobile/venues/:id/orders/:orderId body — "Anular cuenta" reason. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class CancelOrderRequest(
    val reason: String,
    /** Ola 4: dónde estaba la cuenta cuando se eligió (el SERVIDOR contesta 409 `ORDER_MOVED` si cambió). Null = no viaja (como hoy). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val esperado: EsperadoDeAnular? = null,
    /** Permisos 4e-2 (hz:1c2e2347:D7): el token del PIN del gerente atado a la cuenta. Null = no viaja (como hoy). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autorizacion: String? = null,
)

/** Ola 4 (el SERVIDOR como juez): la mesa o ficha donde estaba la cuenta en la foto; `tableId = null` = cuenta sin mesa. */
@Serializable
data class EsperadoDeAnular(val tableId: String?)

/** Ola 4: dónde estaban el destino y cada origen de «Unir» en la foto. */
@Serializable
data class EsperadoDeUnir(val destino: EsperadoDeAnular, val origenes: List<OrigenEsperado>)

@Serializable
data class OrigenEsperado(val orderId: String, val tableId: String?)

/** POST .../orders/:orderId/move body — "Mover" cuenta a otra mesa. */
@Serializable
data class MoveOrderRequest(val targetTableId: String)

/** POST .../orders/:orderId/assign body — "Asignar" cuenta a otro mesero. */
@Serializable
data class AssignOrderRequest(val staffId: String)

/** POST .../orders/:orderId/details body — null = sin cambio, "" borra. */
@Serializable
data class OrderDetailsRequest(
    val name: String? = null,
    val notes: String? = null,
    val covers: Int? = null,
    val customerId: String? = null,
    /** Cumplimiento: DINE_IN | TAKEOUT | DELIVERY | PICKUP. */
    val orderType: String? = null,
)

/** POST .../orders/:orderId/merge body — fusionar otra cuenta en esta. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class MergeOrdersRequest(
    val sourceOrderId: String,
    /**
     * Cuenta con nombre (Codex r5 #1): este POS une CUENTAS, no mesas enteras. El SERVIDOR rechaza la unión sin esta marca cuando el
     * origen es una ficha con más de una cuenta viva (un POS viejo mandaba todas las de la mesa y juntaba a dos clientes). Opcional para él.
     */
    val porCuenta: Boolean,
    /** Ola 4: dónde estaban el destino y el origen cuando se eligieron (409 `ORDER_MOVED` si cambiaron). Null = no viaja. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val esperado: EsperadoDeUnir? = null,
    /** hz:b7db38c8:D1: la llave del toque, la misma con que la cola lo reenvía. Null (aparato sin UUID) = no viaja. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val httpOperation: HttpOperationToken? = null,
    /** hz:14c40593:D4: esta unión DESHACE una separación (el SERVIDOR regresa los productos, no junta dos cuentas). Null = no viaja. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val deshacerSeparacion: Boolean? = null,
)

/**
 * POST .../orders/:orderId/split body — separar artículos en cuenta nueva. hz:14c40593:D4: [newLocalOrderId] es la llave de la cuenta
 * nueva, la misma con que la cola la reenvía si se pierde la respuesta (un SERVIDOR viejo la ignora).
 */
@Serializable
data class SplitOrderRequest(val itemIds: List<String>, val newLocalOrderId: String)

/** hz:14c40593:D4: la cuenta que nació al separar, como la contesta el SERVIDOR. */
@Serializable
data class CuentaSeparada(val id: String, val orderNumber: String = "", val total: Double = 0.0, val version: Int = 0)

@Serializable
data class SplitOrderData(val created: CuentaSeparada? = null)

@Serializable
data class SplitOrderResponse(val success: Boolean = true, val data: SplitOrderData? = null)

/** hz:9520ac8a:D2: POST .../orders/:orderId/discounts/coupon — el código del cupón que dio la clienta (sólo en línea). */
@Serializable
data class ApplyOrderCouponRequest(val couponCode: String)

/** POST .../orders/:orderId/discounts body. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class ApplyOrderDiscountRequest(
    val discountId: String,
    /** f998c8: el motivo (y comentario) que eligió la caja con «Pedir motivo» prendido. Opcionales: el SERVIDOR nunca rechaza sin él. */
    val reason: String? = null,
    val reasonComment: String? = null,
    /** hz:a3cf9914:D23: la llave del toque, la misma con que la cola lo reenvía. Null (aparato sin UUID) = no viaja. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val httpOperation: HttpOperationToken? = null,
)

/**
 * Encargo 7133e3 (hz:0555ee15:D2): POST .../orders/:orderId/discounts/manual — «Descuento manual» de la cuenta de MESAS (% o fijo),
 * como el de MOSTRADOR. [llave] la crea la caja al tocar y la repiten el reintento y la cola sin red: el SERVIDOR no lo aplica dos veces.
 */
@Serializable
data class ApplyManualOrderDiscountRequest(
    /** `PERCENTAGE` o `FIXED_AMOUNT` (nombres EXACTOS del SERVIDOR). */
    val type: String,
    val value: Double,
    val name: String? = null,
    val llave: String,
    val reason: String? = null,
    val reasonComment: String? = null,
)

/** El descuento manual de la mesa que se manda: lo mismo viaja en el POST y, sin red, en el `manual` del intent `APPLY_DISCOUNT`. */
data class DescuentoManualDeMesa(val type: String, val value: Double, val name: String, val llave: String)

/** 7133e3: qué pasó con el descuento manual. [GUARDADO_SIN_RED] = quedó en la cola y se aplica al volver la conexión. */
enum class DesenlaceDelManual { APLICADO, GUARDADO_SIN_RED }

/** POST .../orders/:orderId/items/:itemId/comp y .../orders/:orderId/comp body — "Dar de cortesía" y "Cortesía en la cuenta". */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class CompItemRequest(
    val reason: String,
    /** Permisos 4e-5 (hz:1c2e2347:D7), sólo en la cuenta: el token del PIN del gerente. Null = no viaja, igual que los de abajo. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autorizacion: String? = null,
    /** La versión de la cuenta que vio el gerente y lo más que autorizó regalar: con otra versión o más dinero, el SERVIDOR rechaza. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val version: Int? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val hastaCentavos: Int? = null,
)

/** POST .../tab-slots/ensure body, sólo con el PIN del gerente (permisos 4e-5, hz:1c2e2347:D7), atado a la cuenta que se va a abrir. */
@Serializable
data class EnsureTabSlotsRequest(val autorizacion: String, val localOrderId: String)

/** POST .../orders/:orderId/items/:itemId/void — «Anular producto» (Flautas, 20-nov). La respuesta trae la versión nueva. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class VoidItemRequest(
    val reason: String,
    /** hz:97e5caff:D4: la cuenta de una cita sólo lo acepta si sigue en la versión que vio la CAJERA. Null = no viaja (Mesas, como hoy). */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expectedVersion: Int? = null,
)

@Serializable
data class VoidItemResponse(val success: Boolean = true, val data: UpdatedOrder? = null)

/** Minimal `{ success }` envelope for mutations whose payload we don't consume
 *  (pay-cash, clear-table). Retrofit + kotlinx can't deserialize `Any`. */
@Serializable
data class SimpleSuccessResponse(val success: Boolean = true, val message: String? = null)

/** Permisos 4e-2 (Codex código r2 #1): la respuesta de «Cancelar cuenta». Sólo `success: true` la confirma (sin el campo, no se sabe). */
@Serializable
data class CancelacionDeCuenta(val success: Boolean = false, val message: String? = null)

/**
 * POST .../orders/:orderId/details. hz:d8f737a3:D3: al cambiar o quitar la clienta, el SERVIDOR (D1, hz:1b1ff063:D1) quita lo que
 * sólo era de la anterior y dice QUÉ quitó en `data.removedDiscounts` (campo opcional: un SERVIDOR viejo no lo manda ⇒ lista vacía).
 */
@Serializable
data class OrderDetailsResponse(val success: Boolean = true, val data: OrderDetailsResult? = null)

@Serializable
data class OrderDetailsResult(
    val removedDiscounts: List<RemovedDiscount> = emptyList(),
    /** hz:2eb4740a:D14, aditivo: por qué lo ya enviado se quedó con su precio (`PAYMENT` o `TERMINAL_CHARGE`). null = no se quedó nada, o uno viejo. */
    val sentItemsKept: String? = null,
)

@Serializable
data class RemovedDiscount(val name: String = "")

// MARK: - Full order detail (check panel)

/**
 * hz:d8f737a3:D6 (visto en la SAMSUNG): lo que el panel «Cliente» y el cobro enseñan como la clienta de la cuenta. Manda
 * `customerId`: sin él, null («Sin cliente asignado»), aunque la etiqueta siga diciendo «Ana». Con él, su nombre; si la ficha no
 * tiene nombre (sólo teléfono o correo, que no viajan), «Cliente sin nombre», para que «Quitar» siga a la vista.
 */
fun OrderDetail.clientaLigada(): String? =
    if (customerId.isNullOrBlank()) null else customerDisplayName?.trim()?.takeIf { it.isNotEmpty() } ?: "Cliente sin nombre"

/**
 * Lo que enseña el cobro arriba a la derecha (y el recibo): la clienta ligada; sin clienta, la etiqueta de la cuenta, como antes.
 * Codex r4: con `null` el cobro pinta «Agregar cliente», y ligar ahí a alguien reescribe la etiqueta que el mesero escribió a mano.
 */
fun OrderDetail.nombreParaElCobro(): String? = clientaLigada() ?: customerName

/** GET /mobile/venues/:id/orders/:orderId — note the envelope key is `order`, not `data`. */
@Serializable
data class OrderDetailResponse(val success: Boolean = true, val order: OrderDetail? = null)

/**
 * The table's full check for the Square-style panel: sent items grouped by
 * ROUND — (course, sentToKitchenAt) — mirroring Square, where every send gets
 * its own repeatable course header with its own hour.
 */
@Serializable
data class OrderDetail(
    val id: String,
    val esCuentaDeTarjetas: Boolean = false,
    /** hz:d97109a2:D2: el anticipo de una reserva pagado en línea (centavos). El SERVIDOR lo manda aparte de `payments`; null en uno viejo. */
    val pagadoEnLineaCents: Int? = null,
    /** hz:0e9fdf20:D24: cómo se llama ese pago ([com.avoqado.pos.transactions.data.model.nombreDelAnticipo]). */
    val pagadoEnLineaEtiqueta: String? = null,
    val esDeMesa: Boolean? = null,
    /** El nombre de su ficha de barra; en una mesa del plano, null. */
    val etiqueta: String? = null,
    /** hz:0dc01bdd:D14, aditivo: el número de su mesa; null = sin mesa, o un SERVIDOR que no lo dice. */
    val tableNumber: String? = null,
    /** hz:0dc01bdd:D14, aditivo: trae vales de área. null = un SERVIDOR que no lo dice. */
    val esDeVales: Boolean? = null,
    val cobrosConSaldo: Int? = null,
    /** hz:b7db38c8:D2: las cuentas que se juntaron en ésta («Fusionar cuentas»). Null = no se sabe (SERVIDOR o foto de antes). */
    val cuentasUnidas: List<String>? = null,
    val orderNumber: String = "",
    val status: String = "",
    val paymentStatus: String = "",
    /** Pesos (major units). */
    val subtotal: Double = 0.0,
    val total: Double = 0.0,
    /** Check metadata editable desde el panel (Detalles). */
    val customerName: String? = null,
    /** Cliente adjunto — necesario para leer su saldo de puntos (Recompensas). */
    val customerId: String? = null,
    /** Aditivo (hz:d8f737a3:D6): el nombre de la clienta LIGADA; `customerName` es la etiqueta y no la sigue al cambiarla. */
    val customerDisplayName: String? = null,
    /**
     * hz:2eb4740a:D14, aditivo: el grupo de esa clienta, que decide qué descuento automático le toca a cada producto. `null` = no tiene. Si no
     * viene (SERVIDOR anterior), [FichaDelEscaneo.SIN_LEER]: no se sabe.
     */
    val customerGroup: com.avoqado.pos.customers.data.model.GrupoDelCliente? = FichaDelEscaneo.SIN_LEER,
    val specialRequests: String? = null,
    val covers: Int? = null,
    /** Cumplimiento actual del cheque. */
    val orderType: String? = null,
    val discountAmount: Double = 0.0,
    /** Descuentos de orden aplicados (pestaña Acciones → Descuentos). */
    val discounts: List<AppliedOrderDiscount> = emptyList(),
    /** Cobros por servicio aplicados — SUMAN al total (ingreso gravable). */
    val serviceChargeAmount: Double = 0.0,
    val serviceCharges: List<AppliedServiceCharge> = emptyList(),
    /** Pagos ya hechos (splits parciales): Pagar debe cobrar SOLO lo restante. */
    val payments: List<OrderDetailPayment> = emptyList(),
    /** Optimistic concurrency del add-round: refresca la sesión y evita el 409 fantasma. */
    val version: Int? = null,
    /** Dueño del cheque — read-only de propiedad de mesa (aditivo del server). */
    val waiter: TableWaiter? = null,
    val items: List<OrderDetailItem> = emptyList(),
    /** hz:eee2741e:D2: los combos de la cuenta con el nombre con que se vendieron; el papel agrupa sus piezas (`orderPromotionId`). */
    val promotions: List<com.avoqado.pos.payment.data.model.OrderPromotionData> = emptyList(),
    /** IVA cobrado aparte, en pesos; ausencia en servidores antiguos conserva 0. */
    val addedTaxAmount: Double = 0.0,
    /** Saldo autoritativo opcional; importes en centavos, propina ausente conserva cero. */
    val preBillBalance: PreBillBalance? = null,
    /** D39: «Pagar después» elegido a propósito (`Order.payLater`, aditivo del SERVIDOR); null = no se sabe (servidor viejo). */
    val payLater: Boolean? = null,
    val source: String? = null,
    /** hz:nube0000:na59c6c6, aditivo: ¿el POS le puede agregar productos? Sólo la cuenta abierta que nació al llegar una cita, sin mesa. Lo decide
     *  el SERVIDOR; null = uno viejo: no se ofrece. */
    val aceptaProductos: Boolean? = null,
    /** hz:15ec4b14:D22, aditivo: la cita que su paquete ya pagó, según el SERVIDOR: no se cobra ni se cierra. */
    val pagadaConPaquete: Boolean? = null,
    /** hz:a5bfa5e4:D6: el `externalId` de la cuenta (`giftpay:<llave>` si nació de un cobro con saldo); es la base del folio de su
     *  comanda. Aditivo: un SERVIDOR viejo no lo manda (null). */
    val externalId: String? = null,
    /** Permisos 4e-2 (hz:1c2e2347:D7), aditivo: lo cobrado con tarjetas de regalo vivas (importe + propina, centavos). Es el tope del PIN de
     *  «Regresar el saldo y cancelar». null = SERVIDOR viejo: sin tope no se ofrece con el PIN. */
    val saldoConTarjetasCents: Long? = null,
    /** hz:14c40593:D4, aditivo: la cuenta de la que se separó ésta. null = de ninguna, o un SERVIDOR que no lo dice. */
    val separadaDe: CuentaDeOrigen? = null,
    /** hz:14c40593:D4, aditivo: la cuenta con la que se juntó ésta, ya cancelada. null = con ninguna, o un SERVIDOR que no lo dice. */
    val juntadaCon: CuentaDeOrigen? = null,
    /** hz:14c40593:D4, aditivo: por qué el SERVIDOR no la separa (premio, puntos, vales, abono…), con su texto. null = se puede, o uno viejo. */
    val noSePuedeSeparar: String? = null,
    /** hz:14c40593:D4, sólo de este aparato: de la cuenta se fueron productos y falta la parte de alguno: su importe no se enseña. */
    val importePorConfirmar: Boolean = false,
    /** hz:14c40593:D4, sólo de este aparato: las partes de sus renglones ya traen su descuento, su servicio y su IVA (`soloEstos`). */
    val conAjustes: Boolean = false,
) {
    /**
     * Las otras llaves con que la cola de un aparato puede nombrar esta cuenta: las de las que se juntaron en ella (hz:b7db38c8:D2) y la
     * que nació con ella si se separó de otra (hz:14c40593:D4).
     */
    val otrasLlaves: List<String> get() = cuentasUnidas.orEmpty() + listOfNotNull(separadaDe?.newLocalOrderId)

    /** hz:2eb4740a:D14: el id de [customerGroup]; `null` = sin grupo, o un SERVIDOR que no lo dice. */
    val grupoId: String? get() = customerGroup?.id?.ifEmpty { null }
}

/**
 * [newLocalOrderId]: la llave con la que nació la cuenta separada (null = el SERVIDOR no la sabe). [noSePuedeDeshacer]: por qué ya no se puede
 * regresar a ésta, en palabras del SERVIDOR (p. ej. ya se cobró); null = se puede, o el SERVIDOR no lo dice.
 */
@Serializable
data class CuentaDeOrigen(val orderId: String, val orderNumber: String = "", val newLocalOrderId: String? = null,
    val noSePuedeDeshacer: String? = null)

@Serializable
data class PreBillBalance(
    val orderTotalCents: Int,
    val totalPaidCents: Int,
    val remainingBalanceCents: Int,
    val tipAmountCents: Int = 0,
)

/**
 * D12 (Codex r3 H1): lo que el detalle que se consulta para cobrar sabe de la cuenta, para poner al día la copia de «Pedidos». Espejo de
 * `orders.data.model.OrderDetail.comoEvidencia` (este modelo no trae `refundState`: un reembolso implica un pago, que ya cuenta).
 */
fun OrderDetail.comoEvidencia(): com.avoqado.pos.orders.data.EvidenciaDelDetalle.Vigente =
    com.avoqado.pos.orders.data.EvidenciaDelDetalle.Vigente(
        abierta = com.avoqado.pos.orders.data.model.estaAbierta(status, paymentStatus, null) && pagadaConPaquete != true,
        saldoCents = preBillBalance?.remainingBalanceCents?.takeIf { it >= 0 }, // negativo = raro ⇒ «sin saldo», como la lista
        pagosCompletados = payments.count { it.status == "COMPLETED" },
        cobrosConSaldo = cobrosConSaldo ?: 0,
        esCuentaDeTarjetas = esCuentaDeTarjetas,
        total = total,
    )

fun restanteCents(detalle: OrderDetail): Int? {
    detalle.preBillBalance?.let { return it.remainingBalanceCents }
    if (detalle.payments.any { it.status == "COMPLETED" }) return null
    return detalle.total.aCentavos()
}

@Serializable
data class AppliedOrderDiscount(
    val id: String,
    val name: String = "",
    val amount: Double = 0.0,
    /** hz:eee2741e:D3: el nombre para el papel del cliente ([name] puede ser una razón interna vieja). Un SERVIDOR viejo no lo manda. */
    val ticketName: String? = null,
    /**
     * D15 (18-nov): la rebaja quedó FIJA al cobrar los vales (la del vale y la del suelto de esa venta): el SERVIDOR no la deja
     * quitar. El diálogo «Descuentos» enseña su «Quitar» en gris con la razón. Un SERVIDOR viejo no lo manda: queda `false`, como hoy.
     */
    val congeladoPorVales: Boolean = false,
    /** hz:39c8d06e:D2: el del catálogo (null en el manual, o con un SERVIDOR viejo). Con él «Disponibles» quita lo ya puesto. */
    val discountId: String? = null,
    /** hz:3d4be3d8:D3: el único renglón que rebaja. Null = no se sabe (cortesía de un producto, SERVIDOR viejo) o es de toda la cuenta. */
    val itemId: String? = null,
    /** hz:2eb4740a:D15: lo puso sola la caja (o el SERVIDOR, en la cuenta de una cita). Un SERVIDOR viejo no lo manda. */
    val isAutomatic: Boolean = false,
) {
    /** Lo que lee el CLIENTE (papel y su pantalla): nunca la razón interna que un descuento viejo guardó como nombre. */
    val nombreParaElCliente: String get() = ticketName ?: name
}

@Serializable
data class OrderDetailItem(
    val id: String,
    /** Null for custom-amount lines. Needed to re-route comanda reprints. */
    val productId: String? = null,
    val productName: String? = null,
    val quantity: Int = 1,
    val unitPrice: Double = 0.0,
    val total: Double = 0.0,
    /** hz:a5bfa5e4:D6: kilos de una línea vendida por peso (null en las demás). La comanda de una cuenta guardada la nombra con ellos. */
    val weightQuantity: Double? = null,
    /** hz:a5bfa5e4:D6: la categoría vigente del producto según el SERVIDOR (null con un SERVIDOR viejo o en un importe libre). */
    val categoryId: String? = null,
    val notes: String? = null,
    val modifiers: List<OrderDetailModifier> = emptyList(),
    /** Course/tiempo the line was fired under. Null = "Inmediato". */
    val course: String? = null,
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    val orderPromotionId: String? = null,
    val externalId: String? = null,
    /** Asiento/comensal de la línea. */
    val seat: Int? = null,
    /** ISO timestamp de creación de la fila (fallback de agrupación para filas viejas). */
    val createdAt: String? = null,
    /**
     * ISO timestamp de la RONDA (compartido por todas las filas de un mismo
     * Enviar). Modelo Square: el panel agrupa por (course, sentToKitchenAt) y
     * repite el encabezado del tiempo con la hora de CADA envío. Null en filas
     * anteriores al cambio → caer a createdAt.
     */
    val sentToKitchenAt: String? = null,
    val isCortesia: Boolean = false,
    val cortesiaReason: String? = null,
    /**
     * hz:14c40593:D4: lo que paga esta línea si se va a otra cuenta, con su parte del descuento, el cargo por servicio y el IVA aparte. Lo
     * calcula el SERVIDOR: null (SERVIDOR viejo, o una cuenta que no se puede repartir) = no se sabe, nunca se estima aquí.
     */
    val parteCents: Int? = null,
) {
    /** hz:2d85d6fc:D3 */
    val extras: String? get() = lineaDeExtras(modifiers.map { it.name to it.notes })
}

@Serializable
data class OrderDetailModifier(
    val id: String = "",
    val name: String = "",
    val price: Double = 0.0,
    /** D40: la nota de esta parte; el SERVIDOR sólo la manda si la tiene. */
    val notes: String? = null,
)

// MARK: - Recompensas (lealtad, LOYALTY_PROGRAM / PRO)

/** GET .../customers/:customerId/loyalty?orderId= — saldo + reglas del programa. */
@Serializable
data class CustomerLoyalty(
    val customerId: String = "",
    val customerName: String? = null,
    val active: Boolean = false,
    val balance: Int = 0,
    val pointsPerDollar: Double = 0.0,
    val redemptionRate: Double = 0.0,
    val minPointsRedeem: Int = 0,
    val balanceValue: Double = 0.0,
    val maxRedeemablePoints: Int = 0,
    val maxRedeemableValue: Double = 0.0,
    val canRedeem: Boolean = false,
) {
    /**
     * Lo que el canje descuenta por [points], redondeado como el SERVIDOR (`Math.round(x * 100) / 100` sobre el binario). Pintar
     * `points × redemptionRate` con `%.2f` redondea distinto en los empates de medio centavo (0.005 × 29 → «$0.15», y se descuentan
     * $0.14).
     */
    fun valorDelCanje(points: Int): Double = Math.round(points * redemptionRate * 100) / 100.0

    /**
     * «Canjear» sólo con un número que el canje acepta: entero positivo, desde el mínimo, hasta el máximo y con descuento > $0, y
     * con red: el canje es sólo en línea, y el diálogo ya abierto al perderla no ofrece lo que se va a rechazar (Codex android r2 #4).
     */
    fun puedeCanjear(points: Int, enLinea: Boolean = true): Boolean =
        // Con el programa apagado o si el SERVIDOR dice que no se puede, aunque el rango sea bueno (Codex android r6 #3).
        enLinea && active && canRedeem &&
            points >= maxOf(minPointsRedeem, 1) && points <= maxRedeemablePoints && valorDelCanje(points) > 0
}

/**
 * Una lectura del saldo de puntos —el saldo, o por qué falló— y la cuenta para la que se hizo (orden, clienta y versión de la cuenta).
 * La GET calcula el máximo contra ESA cuenta (subtotal − descuentos, abono, pagada), así que sólo vale para ella: si la cuenta que se
 * ve cambió —otra cuenta de la mesa, otra clienta, otra versión—, ni el saldo ni el fallo se muestran (Codex android r4 #1, r6 #4).
 */
data class LealtadLeida(
    val orderId: String,
    val customerId: String,
    val version: Int?,
    val lealtad: CustomerLoyalty?,
    val fallo: com.avoqado.pos.core.data.network.FalloDeLectura? = null,
)

/** La lectura, sólo si es de la cuenta que se ve; si no, null («Leyendo los puntos del cliente…»). */
fun LealtadLeida?.paraLaCuenta(cuenta: OrderDetail?): LealtadLeida? =
    this?.takeIf { cuenta != null && it.orderId == cuenta.id && it.customerId == cuenta.customerId && it.version == cuenta.version }

/**
 * La GET dijo «máximo $0» pero la cuenta, recién leída, dice que no hay abono, ni está pagada o anulada, y queda algo por descontar;
 * y la clienta tiene puntos que sí valen dinero y llegan al mínimo. Pasa si otra caja cambió la clienta entre la lectura de la cuenta y
 * la del saldo (el SERVIDOR ya no deja canjear a una clienta que no es la de la cuenta, D650): se vuelve a leer la cuenta una vez
 * antes de decir «tiene un pago registrado» (Codex android r6 #7). La regla de la cuenta es la del SERVIDOR (`getCustomerLoyalty`).
 */
fun maximoCeroContradiceLaCuenta(lealtad: CustomerLoyalty, cuenta: OrderDetail): Boolean =
    lealtad.maxRedeemableValue <= 0 && lealtad.active && lealtad.balance > 0 && lealtad.balance >= lealtad.minPointsRedeem &&
        // Lo que dice si hubo abono es `paymentStatus`, como en el SERVIDOR: un intento de pago fallido en `payments` no lo es (Codex
        // android r10 #2).
        lealtad.balanceValue > 0 && cuenta.paymentStatus != "PAID" && cuenta.paymentStatus != "PARTIAL" &&
        cuenta.status != "CANCELLED" && cuenta.status != "DELETED" && cuenta.subtotal - cuenta.discountAmount > 0

/** El texto de «Recompensas» sin red: el del botón gris y el del diálogo abierto. */
const val RECOMPENSAS_SIN_RED = "Sin conexión: canjear puntos necesita internet. Se puede en cuanto vuelva la red."

/**
 * Por qué «Recompensas» está gris, siempre con la causa verdadera; null = se puede canjear. Antes había UN texto para todo
 * («Agrega el cliente…»), que mentía sin red y en una cuenta con abono, donde la clienta sí está (nube, 12-nov; el SERVIDOR
 * apaga `canRedeem` en cuentas con abono, pagadas o anuladas desde el PR #391).
 *
 * [tieneCliente] null = la cuenta todavía no llega del servidor: no se sabe si tiene cliente (Codex android r3 #2).
 * [fallo] es por qué no se pudo leer el saldo (null = no falló: todavía se está leyendo, o se leyó bien).
 *
 * Con el programa prendido y el saldo en el mínimo, el SERVIDOR (`getCustomerLoyalty`) apaga `canRedeem` sólo si no cabe ni un punto
 * (`maxRedeemablePoints == 0`). Cada causa de eso tiene su texto (pasada completa, Codex android r3 #1): sin puntos, puntos que valen
 * $0.00, lo que queda por descontar no alcanza un punto, o la cuenta no admite canje (abono, pagada, anulada o ya sin nada).
 */
fun motivoSinRecompensas(
    tieneCliente: Boolean?,
    lealtad: CustomerLoyalty?,
    fallo: com.avoqado.pos.core.data.network.FalloDeLectura?,
    enLinea: Boolean = true,
    actualizandoCuenta: Boolean = false,
    cuentaCancelada: Boolean = false,
    cuentaCambioAlLeer: Boolean = false,
): String? = when {
    // Primero la red: sin internet la cuenta no llega completa (no se sabe si tiene cliente) y el canje es sólo en línea. Va antes
    // que `canRedeem`: un saldo leído con red no prende el botón ya sin red (Codex android r1 #3).
    !enLinea || (lealtad == null && fallo == com.avoqado.pos.core.data.network.FalloDeLectura.SIN_RED) -> RECOMPENSAS_SIN_RED
    // Una mutación propia (asignar la clienta, una ronda…) espera su relectura: el detalle que se ve es viejo (Codex android r7 #4).
    actualizandoCuenta -> "Actualizando la cuenta…"
    // La cuenta va antes que `canRedeem`: un saldo sólo se ofrece sobre una cuenta con cliente (Codex android r4 #1).
    tieneCliente == null -> "La cuenta todavía no llega del servidor, así que no se sabe si tiene cliente. Intenta en un momento."
    // Anulada: el canje la rechaza; no es «tiene un pago registrado» (Codex android r7 #5).
    cuentaCancelada -> "La cuenta está cancelada: no se pueden canjear puntos."
    !tieneCliente -> "Esta cuenta no tiene puntos para canjear. Agrega el cliente en la pestaña «Cliente»."
    lealtad?.canRedeem == true -> null
    lealtad == null && fallo != null -> "No se pudo leer el saldo de puntos del cliente. Vuelve a abrir la cuenta para intentarlo."
    lealtad == null -> "Leyendo los puntos del cliente…"
    !lealtad.active -> "El programa de lealtad está apagado en esta sucursal. Se prende desde el panel web."
    lealtad.balance < lealtad.minPointsRedeem ->
        "${lealtad.customerName ?: "El cliente"} tiene ${lealtad.balance} puntos; se necesitan al menos ${lealtad.minPointsRedeem} para canjear."
    // Mínimo 0 y saldo 0 (Codex android r3 #1).
    lealtad.balance <= 0 -> "${lealtad.customerName ?: "El cliente"} no tiene puntos para canjear."
    // El saldo vale $0.00 al redondear (40 puntos a $0.0001), o el valor por punto es 0 (Codex android r3 #1).
    lealtad.balanceValue <= 0 ->
        "Los ${lealtad.balance} puntos ${lealtad.customerName?.let { "de $it" } ?: "del cliente"} valen $0.00: no alcanzan para descontar nada."
    // Queda algo por descontar, pero ningún número de puntos cabe sin prometer más de lo que el canje descuenta (cuenta de $100 con
    // $99.99 de descuento y $0.10 por punto) (Codex android r2 #1).
    lealtad.maxRedeemablePoints == 0 && lealtad.maxRedeemableValue > 0 ->
        "Lo que queda por descontar en esta cuenta (${com.avoqado.pos.core.util.formatMoney(lealtad.maxRedeemableValue)}) no alcanza para canjear puntos."
    // La GET dijo «máximo $0» pero la cuenta recién leída no tiene abono y sí tiene algo que descontar: algo cambió entre las dos
    // lecturas (otra caja cambió la clienta…). No es «tiene un pago registrado» (Codex android r8 #2); tocar el botón vuelve a leer.
    cuentaCambioAlLeer -> "La cuenta cambió mientras se leían los puntos. Toca «Recompensas» para volver a leerlos."
    // Con puntos que sí valen dinero, `maxRedeemableValue` sale en $0 sólo si la cuenta no admite canje (el SERVIDOR pone la base en 0
    // con abono, pagada o anulada) o ya no queda nada que descontar.
    lealtad.maxRedeemableValue <= 0 ->
        "En esta cuenta ya no se pueden canjear puntos: tiene un pago registrado o no queda nada que descontar."
    // El SERVIDOR de hoy no llega aquí (con puntos que caben, el mínimo de la cuenta nunca pasa de ellos); un texto que no inventa causa.
    else -> "${lealtad.customerName ?: "El cliente"} tiene ${lealtad.balance} puntos, pero en esta cuenta no se pueden canjear."
}

@Serializable
data class CustomerLoyaltyResponse(val success: Boolean = true, val data: CustomerLoyalty? = null)

/** POST .../orders/:orderId/loyalty/redeem body. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class RedeemPointsRequest(
    val customerId: String,
    val points: Int,
    val expectedDiscountAmount: Double? = null,
    /** D39: la versión de la cuenta que enseñó el diálogo; el SERVIDOR sólo canjea sobre esa misma versión (null = no la compara). */
    val expectedVersion: Int? = null,
    /**
     * D39 r10 (founder, «Sí, de raíz»): la llave del canje, una por intento y la misma en cada reenvío. El SERVIDOR guarda su recibo: un
     * reenvío espera al primero y recibe SU desenlace, nunca un rechazo que no dice si entró. Sin llave (Mesas) la llave NO viaja: el
     * SERVIDOR rechaza un `httpOperation: null` (`parseHttpOperation`).
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val httpOperation: HttpOperationToken? = null,
)

/** La llave de una operación del POS (`httpOperation` del SERVIDOR: `version` 1, `id` y `deviceId`, los dos UUID). */
@Serializable
data class HttpOperationToken(val version: Int = 1, val id: String, val deviceId: String)

private val UUID_DEL_SERVIDOR = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/** PURA: la llave del canje [operationId] desde este aparato, o null si no hay intento o la identidad del aparato no es un UUID (el
 * SERVIDOR contestaría 400 sin recibo, siempre: el canje quedaría en duda para siempre). */
fun llaveDelCanje(operationId: String?, deviceId: String): HttpOperationToken? =
    operationId?.let { id -> deviceId.takeIf { UUID_DEL_SERVIDOR.matches(it) }?.let { HttpOperationToken(id = id, deviceId = it) } }

/** Lo que el SERVIDOR aplicó de verdad: el «aplicada» dice esto, nunca lo pedido. */
@Serializable
data class RedeemPointsData(val pointsRedeemed: Int = 0, val discountAmount: Double = 0.0, val newBalance: Int? = null)

@Serializable
data class RedeemPointsResponse(val success: Boolean = true, val data: RedeemPointsData? = null)

/** 409 del candado de la oferta: la cuenta ya no da lo que enseñó el diálogo; el SERVIDOR no canjeó nada. */
const val LOYALTY_OFFER_CHANGED = "LOYALTY_OFFER_CHANGED"

/** El rechazo del canje (4xx) con su código y el mensaje del SERVIDOR, leídos una sola vez del cuerpo. */
/**
 * [definitivo]: el canje NO entró ni puede entrar con ese intento. Sin llave, todo 4xx lo es (como siempre). Con llave (D39 r10), sólo
 * el que trae el recibo del SERVIDOR (`httpOperation.outcome = REJECTED`): un 4xx de la puerta (permiso, plan) antes de la llave no dice
 * nada del primer envío, que pudo entrar.
 */
class CanjeRechazado(val code: String?, override val message: String, val definitivo: Boolean = true, val conLlave: Boolean = false,
    /** Lo contestó un intermediario (408, 429, su HTML), no nuestra API: no se sabe si se hizo (Mesas, hz:4df35876:D1). */
    val transitorio: Boolean = false) : Exception(message) {
    val ofertaCambio: Boolean get() = code == LOYALTY_OFFER_CHANGED
}

private val jsonDelRechazo = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

/** PURA: el cuerpo de un rechazo del canje → su código y mensaje (vacíos si no se puede leer). */
fun canjeRechazadoDe(cuerpo: String?, conLlave: Boolean = false, transitorio: Boolean = false): CanjeRechazado {
    val raiz = runCatching { cuerpo?.let { jsonDelRechazo.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject } }.getOrNull()
    fun texto(o: kotlinx.serialization.json.JsonObject?, llave: String) =
        (o?.get(llave) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    val recibo = texto(raiz?.get("httpOperation") as? kotlinx.serialization.json.JsonObject, "outcome") == "REJECTED"
    return CanjeRechazado(texto(raiz, "code"), texto(raiz, "message").orEmpty(), definitivo = !conLlave || recibo, conLlave = conLlave, transitorio = transitorio)
}

// MARK: - Cobros por servicio (propina automática por grupo, descorche…)

/** Un cobro del catálogo del venue. */
@Serializable
data class ServiceChargeOption(
    val id: String,
    val name: String = "",
    val type: String = "FIXED_AMOUNT", // PERCENTAGE | FIXED_AMOUNT
    val value: Double = 0.0,
    val taxable: Boolean = true,
    val autoApplyMinCovers: Int? = null,
) {
    val valueDisplay: String get() = valorExacto

    /** Lo que se cobra, con los decimales que tenga: «10 %», «12.5 %» (salía «12%»), «$150.00». Es lo que lee el gerente. */
    val valorExacto: String
        get() = if (type == "PERCENTAGE") "${BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()} %"
        else formatMoney(value)

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): los centavos que pondría este cobro en [cuenta], con la cuenta del SERVIDOR (`serviceCharges.ts`:
     * `baseDeCargos` e `importeDeCargo`). En `BigDecimal`: con `Double`, el 10 % de 100 − 89.95 da 100 y el SERVIDOR cobra 101.
     */
    fun importeSobre(cuenta: OrderDetail): Int =
        importeSobre((enCentavos(cuenta.subtotal) - enCentavos(cuenta.discountAmount)).max(BigDecimal.ZERO)).toInt()

    /** Lo mismo sobre [baseCents] ya sumados (hz:28d26371:D2, una mesa abierta sin internet). Truena si no cabe. */
    fun importeSobre(baseCents: Int): Int = importeSobre(BigDecimal.valueOf(baseCents.toLong())).intValueExact()

    private fun importeSobre(base: BigDecimal): BigDecimal = if (type != "PERCENTAGE") enCentavos(value)
        else (base * BigDecimal.valueOf(value)).movePointLeft(2).setScale(0, RoundingMode.HALF_UP)

    private fun enCentavos(pesos: Double) = BigDecimal.valueOf(pesos).movePointRight(2).setScale(0, RoundingMode.HALF_UP)
}

@Serializable
data class ServiceChargesResponse(val success: Boolean = true, val data: List<ServiceChargeOption> = emptyList())

/** Un cobro YA aplicado a la cuenta. */
@Serializable
data class OrderDetailPayment(
    val id: String = "",
    val amount: Double = 0.0,
    /** La propina viaja aparte pero el server la mete al total: se resta también. */
    val tipAmount: Double = 0.0,
    val status: String = "",
    val method: String? = null,
    /** El SERVIDOR lo manda desde la 1b de tarjetas de regalo: este pago se hizo con saldo de una tarjeta de regalo. */
    val esSaldoDeTarjeta: Boolean = false,
    /** hz:89bb2e77:D1: el nombre de la forma de pago del negocio («Vales»). Un SERVIDOR viejo no lo manda. */
    val tenderLabel: String? = null,
)

@Serializable
data class AppliedServiceCharge(
    val id: String,
    /** Id del catálogo — el filtro de "Disponibles" compara por ESTO, no por nombre. */
    val serviceChargeId: String? = null,
    val name: String = "",
    val amount: Double = 0.0,
    val isAutomatic: Boolean = false,
)

/** POST .../orders/:orderId/service-charges body. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class ApplyServiceChargeRequest(
    val serviceChargeId: String,
    /**
     * hz:6d7988af:D4, la misma llave: la llave del toque. El SERVIDOR guarda su recibo y, si este POST entró y se perdió la respuesta,
     * el reenvío de la cola (encolado con ESTE id) no vuelve a poner el cargo. Sin llave no viaja: el SERVIDOR rechaza un `null`.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val httpOperation: HttpOperationToken? = null,
    /** Permisos 4e-5 (hz:1c2e2347:D7): el token del PIN del gerente y lo más que autorizó cobrar. Con ellos no viaja [httpOperation]. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autorizacion: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val hastaCentavos: Int? = null,
)

// MARK: - Menús por horario (Square: "Menús")

@Serializable
data class VenueMenu(
    val id: String,
    val name: String = "",
    val description: String? = null,
    val isDefault: Boolean = false,
    val availableFrom: String? = null,
    val availableUntil: String? = null,
    val availableDays: List<String> = emptyList(),
    val categoryIds: List<String> = emptyList(),
    val appliesNow: Boolean = false,
) {
    /** "07:00–12:00" o null si no tiene horario (aplica todo el día). */
    val scheduleDisplay: String?
        get() = if (availableFrom != null && availableUntil != null) "$availableFrom–$availableUntil" else null
}

@Serializable
data class MenusPayload(
    val menus: List<VenueMenu> = emptyList(),
    val activeMenuId: String? = null,
)

@Serializable
data class MenusResponse(val success: Boolean = true, val data: MenusPayload? = null)
