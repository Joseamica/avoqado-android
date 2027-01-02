package com.avoqado.pos.payment.data.model

import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import kotlinx.serialization.Serializable

enum class PaymentMethod(val value: String, val displayName: String) {
    CARD("CARD", "Tarjeta"),
    CASH("CASH", "Efectivo"),
}

enum class PaymentErrorSource {
    NETWORK,
    TERMINAL,
    SERVER,
    UNKNOWN,
    /** D58: no se cobró y nadie rechazó (cancelación, terminal liberada, cajero lo confirmó): neutro, no rojo. */
    NO_SE_COBRO,

    /**
     * D14 (hz:87f4b879:D14): no es una falla del cobro. La venta necesita el PIN de un gerente y el siguiente cobro lo pide: se pinta
     * en gris, con «Volver a cobrar» (nunca «Error en el pago» en rojo).
     */
    PIDE_PIN,

    /** D14: no es una falla. Sólo la cobra alguien con el permiso, con su sesión (el PIN de gerente está apagado): nada que reintentar. */
    SOLO_GERENTE,

    /**
     * hz:f32fb920:D9: el SERVIDOR dijo «no» (403: permiso o ventas apagadas) y ya se explicó con su ventana. No es una falla ni
     * hay nada que reintentar (daría el mismo 403): gris, «No se cobró» y la salida es «Volver al carrito».
     */
    RECHAZADO,

    /**
     * D1 (hz:34b8fc6d:D1): la cajera canceló el cobro en vuelo y la terminal aceptó el cancel. La venta se conserva: gris, «No
     * se cobró», con «Reintentar tarjeta» (la misma orden) y «Volver al carrito» (borra la orden y deja los productos).
     */
    CANCELADO,
}

/** En qué cola quedó un cobro hecho sin red. Son dos: la de cobros y el outbox de mesas provisionales. */
sealed interface ColaDelCobro {
    /** `pending_payments` — el id es la llave del cobro. */
    data class Pagos(val id: String) : ColaDelCobro

    /** `pos_sync_intents` (intent `PAY_CASH` de una mesa abierta sin red). */
    data class Outbox(val intentId: String) : ColaDelCobro

    /** `cobros_en_maquina` (C5): un cobro de la máquina de efectivo; sube por su propia cola con el folio de la máquina. */
    data class Maquina(val referenceCC: String) : ColaDelCobro
}

/** Lo que la pantalla de resultado dice de un cobro encolado, en vivo. */
enum class SincronizacionDelCobro {
    /** No se encoló: el servidor lo tiene desde el principio. */
    NINGUNA,
    PENDIENTE,
    /**
     * E1 (recorrido real de la máquina, obs. 2): pendiente CON red, subiendo. Sólo lo da la cola de la máquina, que encola siempre (también
     * con red): ahí «Se sincronizará cuando haya conexión» mentía mientras el `POST` tardaba.
     */
    REGISTRANDO,
    SINCRONIZADA,

    /** El servidor lo rechazó: está en «Pendientes» y alguien tiene que verlo. */
    RECHAZADA,
    ;

    companion object {
        /** Estado de una fila de `pending_payments`. null = ya no está: la cola la subió y la limpió. */
        fun dePago(syncStatus: String?): SincronizacionDelCobro = when (syncStatus) {
            null, "SYNCED" -> SINCRONIZADA
            "FAILED" -> RECHAZADA
            else -> PENDIENTE
        }

        /** Estado de un intent del outbox. null = ya no está (sólo se limpian los ACKED). */
        fun deIntent(status: String?): SincronizacionDelCobro = when (status) {
            null, "ACKED" -> SINCRONIZADA
            "REJECTED" -> RECHAZADA
            else -> PENDIENTE
        }
    }
}

sealed class PaymentFlowState {
    data object Loading : PaymentFlowState()
    data class SelectingPaymentMethod(
        val amount: Int,
        val ultimoPago: UltimoPagoDeMesa? = null,
        val rechazoDefinitivoUltimoPago: String? = null,
    ) : PaymentFlowState()
    data class CollectingCashAmount(val total: Int) : PaymentFlowState()
    data class CollectingTip(val amount: Int) : PaymentFlowState()
    data class Confirming(val amount: Int, val tip: Int, val rating: Int?) : PaymentFlowState()
    /**
     * @param sinLista lo que se pinta en lugar de la lista cuando no cargó, con «Reintentar»: sin red (B7b-5, sin rojo), el
     *   error del servidor (N6) o que no hay terminales conectadas (paridad con iOS). El aviso de otras ventas sigue arriba.
     */
    data class SelectingTerminal(val totalAmount: Int, val sinLista: String? = null) : PaymentFlowState()
    /**
     * @param efectivoEnVuelo 🔴 D2 v6 punto 5: es un cobro en EFECTIVO que viaja (crear la orden o el POST del pago). No se ofrece
     *   «Cancelar» ni el ViewModel lo acepta: borrar su apartado no detendría un cobro que puede llegar al servidor.
     */
    data class Processing(
        val totalAmount: Int,
        val efectivoEnVuelo: Boolean = false,
        val ultimoPagoDeMesa: UltimoPagoDeMesa? = null,
    ) : PaymentFlowState() {
        val registrandoUltimoDeMesa: Boolean get() = ultimoPagoDeMesa != null
    }
    data class SentToTerminal(
        val totalAmount: Int,
        val ultimoPagoDeMesa: UltimoPagoDeMesa? = null,
    ) : PaymentFlowState()
    data class LeyendoLaCuenta(
        val paso: Paso = Paso.LEYENDO,
        val cambioCents: Int = 0,
        val aviso: String? = null,
        // Si dos GET fallan con el mismo aviso, Compose debe recibir el estado con las acciones de la lectura nueva.
        private val identidadDeLaLectura: Any = Any(),
        val ultimoPagoDeMesa: UltimoPagoDeMesa? = null,
    ) : PaymentFlowState() {
        val esperaReciboDeMesa: Boolean get() =
            ultimoPagoDeMesa != null && (paso == Paso.LEYENDO || paso == Paso.REINTENTAR)

        enum class Paso { LEYENDO, REINTENTAR, EN_COLA, CERRADA, CONTINUAR }
    }
    data class Success(
        val totalAmount: Int,
        val method: PaymentMethod,
        val changeAmount: Int = 0,
        val isQueued: Boolean = false,  // true when payment was queued offline
        /**
         * La fila de la cola que lleva ESTE cobro encolado. La pantalla de resultado la observa para
         * cambiar «Se sincronizará…» por «Venta sincronizada» cuando la cola la confirme (30-sep-2026:
         * el aviso se quedaba pegado y el cajero creía que la venta no había subido).
         */
        val colaDelCobro: ColaDelCobro? = null,
        val paymentId: String? = null,
        val receiptAccessKey: String? = null,
        /**
         * URL del recibo ya armada por el backend (apunta al dashboard: calificación + autofactura).
         * Preferirla sobre construirla desde el accessKey — ver `resolveReceiptUrl`.
         */
        val receiptUrl: String? = null,
        /**
         * Aviso de inventario del server (Square-parity): el cobro SÍ quedó registrado,
         * pero el stock quedó en negativo o no se pudo descontar. Español, listo para
         * el toast ámbar. null = sin faltantes.
         */
        val inventoryWarningMessage: String? = null,
        /**
         * D7 (27-oct): esta parte de una venta partida se cobró con tarjeta y no se pudo confirmar con el SERVIDOR cuánto
         * queda. El cobro SÍ quedó; el aviso manda a revisar la venta en Ventas, nunca a cobrar otra vez. null = confirmado.
         */
        val avisoDeSaldo: String? = null,
        /**
         * Aviso del server sobre EL CLIENTE de esta venta (`customerLink`): el id no
         * existe en este negocio, la venta ya tenía otro, o no se pudo verificar.
         * Español, listo para el toast ámbar.
         *
         * 🔴 El cobro SÍ quedó registrado. Es aviso, no error: nunca se vuelve a
         * cobrar — el cliente se reasigna desde la misma pantalla de recibo.
         */
        val customerLinkWarning: String? = null,
        /**
         * 🔴 El cajero pidió CANCELAR esta venta y la terminal la había cobrado igual.
         *
         * No es una celebración: es dinero cobrado sobre una venta que se creía cancelada, y el
         * cajero tiene que enterarse antes de cobrarla otra vez por otro medio.
         */
        val cobroTrasCancelar: Boolean = false,
        /**
         * Redondeo de efectivo (27-nov): el ajuste de caja de este cobro (con signo). [totalAmount] es lo COBRADO (lo que entró al
         * cajón, venta + r); la venta exacta es [saleCents]. 0 = sin redondeo: las tres cifras son la misma, como hoy.
         */
        val roundingCents: Int = 0,
    ) : PaymentFlowState() {
        /** La venta exacta (con propina): lo que imprime el TOTAL del ticket. */
        val saleCents: Int get() = totalAmount - roundingCents

        /** Lo que se quedó en el cajón: lo que decide el pulso del cajón físico y el «Cobrado» de las pantallas. */
        val retainedCents: Int get() = totalAmount
    }
    /**
     * @param revisarCobroId C1 (22-oct): la terminal (o la venta) la ocupa OTRO cobro y éste es su id: la pantalla ofrece
     *   «Revisar ese cobro». `null` cuando no hay a quién preguntar (cualquier otro error, o el servidor mandó `"unknown"`).
     */
    data class Error(
        val message: String,
        val source: PaymentErrorSource,
        val revisarCobroId: String? = null,
        val volverAMetodosMixtos: Boolean = false,
        val rechazoDefinitivoUltimoPago: Boolean = false,
        /** Fase 2 (hz:ca384958:D3, v19): la venta con combo que la limpieza canceló: sólo «Volver al carrito», sin DELETE. */
        val soloVolverAlCarrito: Boolean = false,
        /** Fase 2 (fix round 1 #1): la venta no se puede cobrar con este cuerpo: no hay «Reintentar», sólo «Cancelar». */
        val sinReintentar: Boolean = false,
        /** hz:83064746:D5: el título, si no es el de su [source] (p. ej. «Esta venta ya se cobró» en vez de «No se cobró»). */
        val titulo: String? = null,
    ) : PaymentFlowState()

    /**
     * 🔴 Tercer desenlace del cobro con tarjeta: **no se sabe si se cobró**.
     *
     * Ni éxito ni fracaso. Nace de un fallo de transporte, un plazo de espera vencido o un
     * server inalcanzable en un punto donde la terminal YA pudo haber cobrado. Existe porque
     * pintarlo como Error —y ofrecer Reintentar— cobró una tarjeta dos veces (2026-08-10).
     *
     * Desde aquí NUNCA sale un cargo a ciegas: sólo volver a consultar, o cobrar de nuevo
     * tras una advertencia explícita del riesgo.
     *
     * @param checking true mientras se re-consulta el estado (deshabilita las acciones).
     * @param fromPreviousSale NO adoptado: sólo revisión. El cobro sin resolver es de OTRA venta (abierto con
     *   «Revisar» desde el aviso de la selección de terminal) o de ESTA orden pero no lo mandó este flujo (lo
     *   encontró en la lista). Confirmarlo NUNCA paga la venta actual.
     */
    data class Undetermined(
        val totalAmount: Int,
        val message: String,
        val checking: Boolean = false,
        val fromPreviousSale: Boolean = false,
        /**
         * El servidor RECHAZÓ la declaración del cajero y éste es su motivo.
         *
         * 🔴 Founder, 21-sep, tocando la D3: «le pongo *ya revisé la terminal* y no pasa nada». Sí
         * pasaba —la petición salía y el servidor contestaba 409— pero la respuesta llega en ~65 ms y
         * el mensaje nuevo se parece al anterior, así que la pantalla se veía idéntica y el botón
         * parecía muerto. Con esto el motivo se pinta en ámbar: se ve que algo contestó.
         */
        val declaracionRechazada: Boolean = false,
        /** Sólo presentación; la venta sigue pendiente hasta evidencia o declaración. */
        val terminalLibreVentaEnDuda: Boolean = false,
    ) : PaymentFlowState()

    /**
     * Se está cancelando el cobro: la petición ya está guardada en el aparato y va camino a la
     * terminal. Ni éxito ni error — el cajero espera un desenlace, no un veredicto.
     */
    data class CancelandoCobro(val totalAmount: Int) : PaymentFlowState()

    /**
     * 🔴 La cancelación quedó PENDIENTE: la terminal todavía no confirma que el cobro se detuvo.
     *
     * Ámbar, nunca rojo: no falló nada: falta que conste. La venta se cancela sola en cuanto el
     * desenlace llegue, y el cajero puede salir — la intención vive en disco y sigue reproduciéndose.
     *
     * @param sinRed el último intento murió sin respuesta del servidor.
     * @param avisoDeDeclaracion C2 (22-oct): lo que contestó «Ya revisé la terminal: no se cobró» cuando NO liberó el
     *   cobro —el motivo del servidor, el texto sin red o la sesión renovada—. Se pinta en ámbar debajo del cuerpo, para
     *   que se vea que algo contestó (el «botón muerto» del 21-sep). `null` ⇒ la pantalla de siempre. Se queda hasta que
     *   el cajero consulte o declare otra vez; una corrida de fondo del coordinador no lo borra.
     * @param declarando C2 (fix 1): la declaración va en vuelo. Es PROPIO de la declaración y distinto de [checking], que
     *   también mueve el coordinador cuando consulta solo: sólo esto apaga el botón de declarar.
     * @param terminalLibre D6: el servidor ya soltó la terminal y la venta sigue en duda. Sólo cambia las palabras.
     */
    data class CancelacionPendiente(
        val totalAmount: Int,
        val sinRed: Boolean = false,
        val checking: Boolean = false,
        val avisoDeDeclaracion: String? = null,
        val declarando: Boolean = false,
        val terminalLibre: Boolean = false,
    ) : PaymentFlowState()
}

data class PaymentContext(
    val subtotalCents: Int,
    val discountCents: Int = 0,
    val taxCents: Int = 0,
    val tipCents: Int = 0,
    val totalCents: Int = subtotalCents,
    val rating: Int? = null,
    val tipPercentage: Int? = null,
    val items: List<PaymentItem> = emptyList(),
    val splitType: String = "FULLPAYMENT",
)

data class PaymentItem(
    val name: String,
    val quantity: Int,
    val unitPrice: Int,
    val lineTotal: Int,
    val modifiers: List<String> = emptyList(),
    val note: String? = null,
    val isCortesia: Boolean = false,
    /** hz:a9657299:D1: «0.850 kg × $420.00/kg» en lo vendido por peso; null en lo demás. */
    val weightSummary: String? = null,
    /** hz:2d85d6fc:D17: el combo al que pertenece en una cuenta que ya existe; la pantalla del cliente lo agrupa como el ticket. */
    val combo: com.avoqado.pos.printing.data.model.ComboPrintLines.Tag? = null,
) {
    /** Lo que va debajo del nombre, igual para la cajera y para el cliente; null = nada que decir. */
    val detalle: String?
        get() = listOfNotNull(
            weightSummary,
            modifiers.joinToString(", "),
            "Cortesía".takeIf { isCortesia },
            note?.takeIf { it.isNotBlank() }?.let { "Nota: $it" },
        ).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { null }
}

/** hz:2d85d6fc:D21: un renglón para enseñar: un producto suelto, o un combo con su nombre, su precio y sus [piezas], que van sin precio. */
data class RenglonConCombo(val item: PaymentItem, val piezas: List<PaymentItem> = emptyList())

/**
 * Cada combo en un renglón, en el lugar de su primera pieza, como en el ticket: el precio de cada pieza es un reparto interno («Papas $41.29»)
 * que no coincide con nada de lo que se vendió. PURA.
 */
fun List<PaymentItem>.conSusCombos(): List<RenglonConCombo> =
    withIndex().groupBy { (i, item) -> item.combo?.key ?: i }.values.map { grupo ->
        val piezas = grupo.map { it.value }
        val combo = piezas.first().combo ?: return@map RenglonConCombo(piezas.single())
        val precio = piezas.sumOf { it.lineTotal }
        RenglonConCombo(PaymentItem(name = combo.name, quantity = 1, unitPrice = precio, lineTotal = precio), piezas)
    }

@Serializable
data class CreateOrderRequest(
    val items: List<OrderItemRequest>,
    val subtotal: Int,
    val discount: Int = 0,
    val tip: Int = 0,
    val total: Int,
    val paymentMethod: String,
    /**
     * D7 B (hz:ca384958:D7): el total que vio el cliente, en centavos y sin propina. Viaja SÓLO con el premio y nunca en la cola: el
     * SERVIDOR canjea dentro de la creación y, si calcula otro total, no crea nada y contesta 409 `ORDER_TOTAL_CHANGED`.
     */
    val stampRewardExpectedTotal: Int? = null,
    /**
     * D7 (r13 #1): la venta de mostrador con premio cobrada en la caja (no «Ya pagó de otra forma» ni un tipo sin cajón) manda el
     * precio de cada extra que vio el cliente (`displayedModifierPrices`), con o sin el total. No viaja ni se guarda: sólo lo lee
     * `createOrder` al armar el cuerpo. Cobrado por fuera, el dinero ya entró: un extra corregido cambiaría lo que se registra.
     * Sin premio no se mira: los extras viajan siempre, junto al precio del producto (hz:nube0000:nba5c5af).
     */
    @kotlinx.serialization.Transient val preciosDeExtras: Boolean = false,
    val rating: Int? = null,
    val note: String? = null,
    val splitType: String? = null,
    /** Links the resulting sale to a class/appointment reservation (walk-in flow).
     *  Null for ordinary sales. */
    val reservationId: String? = null,
    /** hz:539f3754:D1: con cuántas personas se armó el carrito de esa reserva. Null en ventas sin cita y pedidos viejos de la cola. */
    val personasDeLaCita: Int? = null,
    /**
     * Epoch ms del aparato al CAPTURAR la venta, una sola vez (`processCashPayment`). Viaja con el pedido de la
     * reserva a la cola —también si la reserva ya se soltó— y sólo sale por el cable con `isOfflineReplay`.
     */
    val createdAtLocal: Long? = null,
    /**
     * D16: el tipo de la venta en el carrito (DINE_IN, TAKEOUT…). Viaja con el pedido capturado para que la fila sin red
     * suba igual que en línea. Nulo = pedido de una versión anterior: la fila usa el default de siempre.
     */
    val orderType: String? = null,
    /** D5: el cupón validado ([com.avoqado.pos.pos.data.model.Discount.couponCode]). El SERVIDOR lo revalida y calcula el monto. */
    val couponCode: String? = null,
    /**
     * hz:f0195707:D2: el código de quien recomendó a la clienta. El SERVIDOR lo registra al crear la venta y nunca la rechaza por él.
     * Null = sin referido, o una venta guardada por una versión anterior: el cuerpo no cambia. Vacío = esta misma venta ya se intentó y
     * ahora va sin referido: el SERVIDOR anula el que hubiera guardado (Codex r1 #3).
     */
    val referralCode: String? = null,
    /**
     * D2: el `discountId` del descuento que el negocio le asignó al cliente, cuando ESE es el descuento de cuenta ([discount] > 0).
     * Viaja como etiqueta `descuentoDelCliente {discountId, montoCents = discount}` y hace que la venta lleve ORDEN aunque sean puros
     * importes ([com.avoqado.pos.payment.data.OrderRepository.aceptaCrearOrden]). Null = sin descuento del cliente: el cuerpo no cambia.
     */
    val descuentoDelClienteId: String? = null,
    /** D2: el token del PIN de gerente atado al monto. Viaja en el CUERPO, nunca en `X-Permission-Override` ni en la llave. */
    val autorizacionDelDescuento: String? = null,
    /** D21: el carrito que pidió el PIN del descuento de cuenta ([autorizacionDelDescuento]); viaja sólo con él. Null = el cuerpo no cambia. */
    val ventaDelDescuento: String? = null,
    /**
     * D4: el id del descuento de cuenta del catálogo ([com.avoqado.pos.pos.presentation.cart.CartState.descuentoDeCatalogoQueViaja]).
     * Etiqueta junto a [discount], que no cambia: el SERVIDOR revisa si pide aprobación. Null = el cuerpo no cambia.
     */
    val descuentoDeCatalogoId: String? = null,
    /** D4, sólo en el aparato (no viaja): ese descuento pide aprobación, así que la venta lleva ORDEN aunque sean puros importes. */
    val descuentoDeCatalogoPideAprobacion: Boolean = false,
    /**
     * D6 (hz:1d10e3f9:D6), sólo en el aparato (no viaja): la venta trae un descuento de cuenta con el PIN de un gerente o con motivo
     * (f998c8) y quien cobra puede crear órdenes, así que lleva ORDEN aunque sean puros importes: `/fast` no lleva el descuento y el
     * SERVIDOR no lo juzgaba ni lo registraba.
     */
    val descuentoDeCuentaCreaOrden: Boolean = false,
    /**
     * f998c8: el motivo (y comentario) del descuento de la CUENTA. Se OMITE cuando es null. Con motivo, la venta lleva ORDEN aunque
     * sean puros importes ([descuentoDeCuentaCreaOrden]): `/fast` no lleva descuento ni motivo.
     */
    val orderDiscountReason: String? = null,
    val orderDiscountReasonComment: String? = null,
)

/** Una elección de la persona dentro de la promoción: qué grupo y qué opción. */
@Serializable
data class PromotionSelectionRequest(
    val groupId: String,
    val optionId: String,
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    /** Extras de ESA pieza (un id repetido = más unidades). null = la llave no viaja y el SERVIDOR no revisa nada; `[]` sí viaja. */
    val modifierIds: List<String>? = null,
)

/**
 * QUÉ promoción tocó el cajero y QUÉ eligió la persona. **Nunca precios**: el
 * server resuelve el combo contra su propio catálogo y arma sus líneas.
 *
 * @param promotionInstanceId una instancia = UN combo. Es la llave de
 *   idempotencia del server (`@@unique(orderId, instanceId)`), así que 3 combos
 *   son 3 líneas con 3 instancias distintas — nunca `quantity: 3`, que el server
 *   rechaza con 400.
 */
@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class PromotionRefRequest(
    val promotionId: String,
    val promotionInstanceId: String,
    val selections: List<PromotionSelectionRequest> = emptyList(),
    /** hz:afea9bc6:D8: cuándo entró a la venta (`CartItem.promotionAddedAt`). Null = la llave no viaja y decide la hora en que llega. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val addedAt: String? = null,
)

/** El descuento automático que vio el cliente en su renglón (hz:3d4be3d8:D3): la firma del SERVIDOR y su hora al agregarlo (ISO-8601). */
@Serializable
data class AutoDiscountRequest(val firma: String, val addedAt: String)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class OrderItemRequest(
    val productId: String? = null,
    val name: String,
    val quantity: Int,
    val unitPrice: Int,
    val modifiers: List<OrderModifierRequest> = emptyList(),
    /**
     * D40: la nota de cada parte, `{ modifierId: nota }` (todas las veces de una opción llevan la misma). Null = sin notas: la llave
     * no viaja y el cuerpo queda como antes. Un SERVIDOR sin D40 la ignora (no valida llaves de más en el renglón).
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val modifierNotes: Map<String, String>? = null,
    val note: String? = null,
    val isCortesia: Boolean = false,
    /** ITEM/CATEGORY-scoped discount selected from the product panel — mirrors
     * iOS's `PaymentItem.discountId` (PaymentModels.swift), sent as-is on the
     * `/mobile/venues/:venueId/orders` payload. */
    val discountId: String? = null,
    /**
     * Venta por peso: kg con 3 decimales (ej. 0.435), SIEMPRE con productId real y quantity = 1.
     * El server recalcula total = Product.price × weightQuantity (half-up a 2 dec) — el cliente
     * nunca manda precio para líneas con productId. Se OMITE del payload cuando es null (líneas
     * normales idénticas a antes). Rechaza 400: producto por peso sin weightQuantity, peso en
     * producto normal, quantity≠1 en pesado, o fuera de 0.001–99.999 kg.
     */
    val weightQuantity: Double? = null,
    /**
     * Línea de PROMOCIÓN. Cuando viene, esta línea es la promoción entera y
     * viaja SOLA: `OrderRepository.buildCreateOrderPayload` emite únicamente
     * `promotionRef` y omite `productId`, `name` y `unitPrice` — el server
     * rechaza con 400 un item que traiga las dos cosas, y `unitPrice: 0` cuenta
     * como precio (`typeof 0 === 'number'`).
     *
     * Por eso [name] y [unitPrice] quedan en `""` / `0` en una línea de
     * promoción: son relleno del modelo local que NUNCA sale por el cable.
     * Constrúyela con [promocion], no a mano.
     */
    val promotionRef: PromotionRefRequest? = null,
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    val externalId: String? = null,
    /** Centavos: el `unitPrice` de CATÁLOGO con que se agregó la línea (sin extras; por kg en peso; nunca el manual). */
    val displayedUnitPrice: Int? = null,
    /** El `catalogAt` del catálogo con que se agregó ESTA línea. Viaja sólo junto con [displayedUnitPrice]. */
    val catalogAt: String? = null,
    val cortesiaReason: String? = null,
    /**
     * D12: el «Ajuste de precio» del cajero, en centavos por unidad (por kg en venta por peso), SIN extras. El servidor
     * lo vuelve un descuento ("Ajuste de precio"). Sólo en líneas con productId, nunca en cortesía, y sólo si BAJA el
     * precio; se OMITE del payload cuando es null (apps viejas y líneas sin ajuste, idénticas a antes).
     */
    val adjustedUnitPrice: Int? = null,
    /**
     * f998c8: el motivo (y comentario) del descuento o del ajuste de esta línea. Se OMITE del payload cuando es null (lo de hoy). El
     * SERVIDOR lo copia como texto a la fila del descuento y nunca rechaza una venta por él.
     */
    val discountReason: String? = null,
    val discountReasonComment: String? = null,
    /** hz:3d4be3d8:D3: el automático vigente del renglón. Null = no viaja y el cuerpo queda como antes; nunca junto a otro descuento. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoDiscount: AutoDiscountRequest? = null,
    /**
     * hz:2eb4740a:D14: cuándo se agregó y los automáticos que se le quitaron a mano, lleve o no descuento: con eso el SERVIDOR lo decide
     * otra vez si cambia el cliente. Salen de lo guardado en el renglón: un reintento manda lo mismo.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val addedAt: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val removedAutoDiscounts: List<String>? = null,
    /**
     * 🔴 D7 v16 (hz:ca384958:D7): lo que el cliente vio que cuesta este renglón ya con su descuento (centavos; null en cortesía). Sólo
     * viaja como `displayedLineTotal` junto con el total que se revisa ([OrderRepository.buildCreateOrderPayload]); nunca se serializa.
     */
    @kotlinx.serialization.Transient
    val lineaQueVioElCliente: Int? = null,
) {
    /** Línea de promoción: el ref y nada más. Ver [promotionRef]. */
    companion object {
        fun promocion(ref: PromotionRefRequest): OrderItemRequest = OrderItemRequest(
            productId = null,
            name = "",
            quantity = 1,
            unitPrice = 0,
            promotionRef = ref,
        )
    }
}

@Serializable
data class OrderModifierRequest(
    val modifierId: String,
    val name: String,
    val price: Int,
)

@Serializable
data class CreateOrderResponse(
    val success: Boolean = true,
    val data: OrderData? = null,
    val message: String? = null,
)

/**
 * 🔴 DINERO — cuánto se cobra cuando el server ACABA de crear la orden.
 *
 * Con una promoción el POS sólo **estima** el precio del combo: reproduce la
 * aritmética del server, pero una línea del carrito sólo sabe expresar
 * `precio × cantidad` y el neto que le toca rara vez es múltiplo de su cantidad.
 * La desviación está acotada (`Σ floor(cantidad_i / 2)` centavos) pero existe, y
 * el server tolera sólo **1 centavo** al decidir si una cuenta quedó PAGADA
 * (`remainingAfterPayment <= 0.01`): cobrar el estimado deja la orden PARTIAL
 * para siempre por unos centavos, o pagada de más.
 *
 * Cuando la orden se crea ANTES de tomar el dinero —que es como funciona el
 * cobro— la respuesta ya trae el total real. Ése es el que se cobra.
 *
 * Se adopta SÓLO si se cumplen las cuatro:
 *  - la venta lleva promoción (es el único origen conocido de la desviación, y
 *    así una venta normal se comporta byte por byte como antes);
 *  - es pago COMPLETO — el total del server es de la ORDEN entera, así que en un
 *    pago dividido cobraría de más al primero que pasa;
 *  - el server mandó total (uno viejo no lo manda);
 *  - no es negativo.
 */
fun totalACobrarCents(
    estimadoLocalCents: Int,
    orden: OrderData?,
    esPagoCompleto: Boolean,
    laVentaLlevaPromocion: Boolean,
): Int {
    if (!laVentaLlevaPromocion || !esPagoCompleto) return estimadoLocalCents
    val delServer = orden?.totalCents ?: return estimadoLocalCents
    if (delServer < 0) return estimadoLocalCents
    return delServer
}

/**
 * 🔴 El canje de lealtad es online A PROPÓSITO (regla offline §5, como Square): una venta con premio
 * no se encola sin red — se dice, y el cajero reintenta o quita el premio. Mismo texto en iOS.
 */
const val MENSAJE_PREMIO_SIN_RED =
    "Sin conexión: el premio necesita internet. Reintenta cuando vuelva la conexión, o quita el premio para cobrar sin él."

/** 🔴 El cupón también es online a propósito: necesita validarse. Sin red no se encola: se dice, y se reintenta o se quita. */
const val MENSAJE_CUPON_SIN_RED =
    "Sin conexión: el cupón necesita internet. Reintenta cuando vuelva la conexión, o quita el cupón para cobrar sin él."

/**
 * hz:e0b12f00:D2: un «Descuento de la cuenta» que deja los productos en $0 es una cortesía. Sin permiso, la autoriza un gerente con su PIN,
 * que necesita internet: sin red NO se guarda para mandar después (como la TPV).
 */
const val CORTESIA_DE_CUENTA_SIN_RED =
    "Sin conexión: el PIN del gerente necesita internet. Quita el descuento o cobra cuando vuelva la red."

/** hz:e0b12f00:D2: el negocio tiene apagado el PIN de gerente; la cortesía sólo la da alguien con permiso, con su propia sesión. */
const val CORTESIA_DE_CUENTA_LA_DA_UN_GERENTE =
    "Este descuento deja la cuenta en \$0: es una cortesía. Esta cortesía la da un gerente con su sesión."

/**
 * hz:e0b12f00:D2 (Codex r1 #1): el SERVIDOR dijo que el descuento deja la cuenta en $0 aunque la app no lo esperaba (sus importes difieren
 * por centavos, o los permisos guardados ya no son los de hoy). No se creó nada; el siguiente toque pide el PIN.
 */
const val CORTESIA_DE_CUENTA_PIDE_PIN =
    "Este descuento deja la cuenta en \$0: es una cortesía. Vuelve a cobrar para pedir el PIN de un gerente, o quita el descuento."

/**
 * D4 (hz:f34960c5:D4): un % o fijo con «Requiere aprobación» necesita al SERVIDOR (lo aprueba un gerente con su PIN o con su
 * permiso). Sin red no entra para nadie: la cola lo subiría sin aprobar. Se quita o se cobra al volver la red.
 */
const val DESCUENTO_CON_APROBACION_SIN_RED =
    "Sin conexión: este descuento o ajuste de precio necesita internet para que lo apruebe un gerente. Quítalo o cobra cuando vuelva la red."

/** D4: el negocio tiene apagado el PIN de gerente; ese descuento sólo lo aplica alguien con el permiso, con su propia sesión. */
const val DESCUENTO_CON_APROBACION_LO_APLICA_UN_GERENTE =
    "Este descuento o ajuste de precio necesita la aprobación de un gerente. Pide a alguien con el permiso «Aplicar descuentos en TPV» que cobre con su sesión, o quítalo."

/**
 * D15 (hz:87f4b879:D15): la venta regala un PRODUCTO (cortesía del renglón o descuento de catálogo tipo cortesía) y el negocio tiene
 * apagado el PIN de gerente: sólo la da alguien con el permiso, con su sesión.
 */
const val CORTESIA_DE_PRODUCTO_LA_DA_UN_GERENTE =
    "Esta venta regala un producto (cortesía). La da un gerente con su sesión, o quita la cortesía."

/** D15: el PIN del gerente necesita internet; sin red la cortesía de producto de alguien sin permiso no se cobra (como D2). */
const val CORTESIA_DE_PRODUCTO_SIN_RED =
    "Sin conexión: el PIN del gerente necesita internet. Quita la cortesía o cobra cuando vuelva la red."

/**
 * D15 (Codex r1 #2): el cobro con saldo de tarjeta de regalo crea la venta por otra puerta que no lleva el PIN de un gerente. Una venta
 * que lo necesita (cortesía o descuento con aprobación, sin el permiso) no sale por ahí.
 */
const val SALDO_NO_LLEVA_PIN_DE_GERENTE =
    "Esta venta necesita el PIN de un gerente (cortesía o descuento con aprobación) y el cobro con saldo no lo puede pedir. Cóbrala en efectivo o con tarjeta, o quita la cortesía o el descuento."

/** D15: el SERVIDOR pidió `orders:comp` por una cortesía de producto (permisos guardados viejos). No se creó nada. */
const val CORTESIA_DE_PRODUCTO_PIDE_PIN =
    "Esta venta regala un producto (cortesía). Vuelve a cobrar para pedir el PIN de un gerente, o quita la cortesía."

/** D4: el SERVIDOR pidió la aprobación aunque la app no lo esperaba (catálogo o permisos de otro momento). No se creó nada. */
const val DESCUENTO_CON_APROBACION_PIDE_PIN =
    "Este descuento o ajuste de precio necesita la aprobación de un gerente. Vuelve a cobrar para pedir su PIN, o quítalo."

/** El SERVIDOR calculó otro total que el de la pantalla (el cupón cambió de valor mientras tanto) y el efectivo ya no alcanza. */
fun avisoDeEfectivoCortoPorCupon(totalRealCents: Int, recibidoCents: Int): String {
    val falta = (totalRealCents - recibidoCents).coerceAtLeast(0)
    return "El cupón cambió de valor. El total es ${com.avoqado.pos.core.util.formatMoney(totalRealCents / 100.0)}: " +
        "faltan ${com.avoqado.pos.core.util.formatMoney(falta / 100.0)}."
}

/** hz:afea9bc6:D2: la cuenta de los vales salió por más que el carrito (un combo retirado, un precio nuevo) y el efectivo no alcanza. */
fun avisoDeEfectivoCortoPorLaCuenta(totalRealCents: Int, recibidoCents: Int): String =
    "Un precio de la cuenta cambió. El total es ${com.avoqado.pos.core.util.formatMoney(totalRealCents / 100.0)}: " +
        "faltan ${com.avoqado.pos.core.util.formatMoney((totalRealCents - recibidoCents).coerceAtLeast(0) / 100.0)}."

/** Lo mismo con tarjeta: todavía no se cobró nada y la cajera se lo dice al cliente antes de volver a elegir. */
fun avisoDeTotalNuevoDeLaCuenta(totalRealCents: Int): String =
    "Un precio de la cuenta cambió. El total es ${com.avoqado.pos.core.util.formatMoney(totalRealCents / 100.0)}. No se cobró nada."

/** El renglón que explica por qué se cobra otro total que el de los productos del carrito. No es un producto: en pantalla va con cantidad 0. */
const val CAMBIO_DE_PRECIO = "Cambio de precio"

/**
 * hz:afea9bc6:D2: el cliente ya pagó por fuera (transferencia, otra terminal) y la cuenta salió por otro total. null = nada que decir: es el
 * mismo (el SERVIDOR da por pagado un centavo) o es una parte ([pagoCompleto] false) y todavía falta, como se esperaba.
 */
fun avisoDePagoPorFueraConOtroTotal(totalRealCents: Int, pagadoCents: Int, pagoCompleto: Boolean): String? {
    fun pesos(cents: Int) = com.avoqado.pos.core.util.formatMoney(cents / 100.0)
    if (kotlin.math.abs(totalRealCents - pagadoCents) <= 1 || (!pagoCompleto && pagadoCents < totalRealCents)) return null
    val diferencia = if (totalRealCents > pagadoCents) "faltan ${pesos(totalRealCents - pagadoCents)}" else "son ${pesos(pagadoCents - totalRealCents)} de más"
    return "Un precio de la cuenta cambió. El total es ${pesos(totalRealCents)} y el cliente ya pagó ${pesos(pagadoCents)}: $diferencia."
}

/** Lo que se cobra en una venta con premio de cartilla, y qué hay que decirle al cajero. */
data class CobroConPremio(val totalCents: Int, val aviso: String?)

/**
 * 🔴 DINERO — cuánto se cobra cuando la venta llevaba un premio de cartilla.
 *
 * Estándar de Square y Toast: el premio es un descuento de la cuenta ANTES de cobrar y su monto
 * lo decide quien lleva la lealtad (el servidor). El carrito ya restó un ESTIMADO
 * ([premioEstimadoCents]); aquí se cambia por lo que el servidor CONFIRMÓ al crear la venta.
 *
 * NO se usa el `total` del servidor: tras el canje hoy pierde el descuento de cuenta y la propina
 * (arreglo pendiente en el servidor). El monto del premio es lo único que hace falta, y ése sí
 * es exacto.
 *
 * - aplicado ⇒ estimado + premio estimado − premio confirmado;
 * - no aplicado (o el servidor no dijo nada) ⇒ el precio completo, y se AVISA: el premio no se
 *   quemó y el total ya no es el que anunció el carrito.
 */
fun cobroConPremio(estimadoLocalCents: Int, premioEstimadoCents: Int, resultado: StampRewardOnOrder?): CobroConPremio {
    val confirmado = resultado?.discountCents ?: 0
    val total = (estimadoLocalCents + premioEstimadoCents - confirmado).coerceAtLeast(0)
    val aviso = when {
        resultado?.applied != true -> "${queSePasoConElPremio(resultado)} Se cobra el precio completo."
        premioEstimadoCents == 0 ->
            "Premio aplicado: −${com.avoqado.pos.core.util.formatMoney(confirmado / 100.0)}."
        confirmado != premioEstimadoCents ->
            "El premio se aplicó por ${com.avoqado.pos.core.util.formatMoney(confirmado / 100.0)}, " +
                "no por ${com.avoqado.pos.core.util.formatMoney(premioEstimadoCents / 100.0)}."
        else -> null
    }
    return CobroConPremio(total, aviso)
}

/**
 * En EFECTIVO el dinero se recibe ANTES de crear la venta: si el premio no se aplicó (o por menos)
 * y lo recibido no cubre el total real, NO se registra nada — se vuelve a pedir, con esto a la vista.
 */
fun avisoDeEfectivoCortoPorPremio(resultado: StampRewardOnOrder?, totalRealCents: Int, recibidoCents: Int): String {
    val queSePaso = queSePasoConElPremio(resultado)
    val falta = (totalRealCents - recibidoCents).coerceAtLeast(0)
    return "$queSePaso El total es ${com.avoqado.pos.core.util.formatMoney(totalRealCents / 100.0)}: " +
        "faltan ${com.avoqado.pos.core.util.formatMoney(falta / 100.0)}."
}

/** Lo que le pasó al premio, en una frase para la cajera: aplicado por X, recalculado por el servidor, o por qué no se aplicó. */
private fun queSePasoConElPremio(resultado: StampRewardOnOrder?): String = when {
    resultado?.applied == true ->
        "El premio se aplicó por ${com.avoqado.pos.core.util.formatMoney(resultado.discountCents / 100.0)}."
    // Tarjeta de sellos fase 1: el monto cambió entre lo que enseñó la pantalla y lo que calculó el servidor. No es un rechazo del
    // premio (sigue sin gastar para la próxima venta): se dice cuánto descuenta ahora.
    resultado?.code == "STAMP_REWARD_AMOUNT_CHANGED" && resultado.discount != null ->
        "El premio ahora descuenta ${com.avoqado.pos.core.util.formatMoney(resultado.discount)}. No se aplicó a esta venta."
    // Tarjeta de sellos fase 2 (hz:ca384958:D3): los rechazos del combo, con su texto fijo (no el `reason` del servidor).
    else -> textoDelRechazoDelCombo[resultado?.code] ?: "No se aplicó el premio: ${motivoDelPremio(resultado)}"
}

/** Fase 2 (hz:ca384958:D3): el texto fijo de un rechazo del premio por su `code`; null = se dice el `reason` del SERVIDOR. */
internal fun textoFijoDelRechazoDelPremio(code: String?): String? = textoDelRechazoDelCombo[code]

private val textoDelRechazoDelCombo = mapOf(
    "STAMP_REWARD_UPDATE_APP" to "Actualiza la app para canjear este premio.",
    "STAMP_REWARD_CHANGED" to "El premio cambió: vuelve a leer la tarjeta.",
    "STAMP_REWARD_SKIP_INVALID" to "Este premio no se puede usar sin una parte.",
    "STAMP_REWARD_NEEDS_NETWORK" to "El premio necesita internet: quítalo o cóbralo con red.",
    "STAMP_REWARD_ONLY_AT_CHECKOUT" to "El premio combo se usa al cobrar: cóbralo ahora o guárdalo para otra visita.",
)

private fun motivoDelPremio(resultado: StampRewardOnOrder?): String =
    resultado?.reason?.trim()?.takeIf { it.isNotEmpty() } ?: "el servidor no lo confirmó."

@Serializable
data class OrderData(
    val id: String,
    // Folio real que asigna el backend (p.ej. "ORD-123"). Antes se imprimía
    // takeLast(4) del id interno — que no es un folio y salía "---".
    val orderNumber: String? = null,
    val totalAmount: Int? = null,
    /**
     * 🔴 DINERO. Total de la orden **en pesos con decimales** (`114.0`), que es
     * como lo devuelve el server (`toCreatedOrderResponse` → `Number(order.total)`).
     * Ya trae la promoción resuelta, el descuento y la propina.
     *
     * Es el único campo de total que el backend manda de verdad: `totalAmount`
     * (centavos) no existe en esa respuesta y por eso siempre llegaba null.
     */
    val total: Double? = null,
    val status: String? = null,
    /** Promociones que el server resolvió en esta orden. Vacío = venta normal. */
    val promotions: List<OrderPromotionData> = emptyList(),
    /**
     * 🔴 DINERO. Qué pasó con el premio de cartilla que viajó en la creación. Ausente cuando
     * no viajaba ninguno (o el servidor es anterior al 26-ago).
     */
    val stampReward: StampRewardOnOrder? = null,
    /**
     * 🔴 DINERO. Las líneas que el servidor cobró a un precio distinto del que mostró la caja («se cobra el precio que vio el
     * cliente», 17-oct): la caja las corrige y lo dice. Ausente = cada línea se cobró como se mostró (o servidor anterior).
     */
    val priceChanges: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList(),
    val items: List<CreatedOrderItemData> = emptyList(),
    /** hz:f240839f:D14: sólo si la venta ya existía y la debe OTRO cliente que el mandado ahora (lo compara el SERVIDOR). */
    val otherCustomer: DeOtroCliente? = null,
) {
    /**
     * El total de la orden en CENTAVOS, que es la unidad en la que cobra el POS.
     * null si el server no lo mandó (versión vieja) — y entonces no hay nada que
     * adoptar: se cobra el estimado local.
     */
    val totalCents: Int?
        get() = total?.let { kotlin.math.round(it * 100).toInt() } ?: totalAmount
}

@Serializable
data class DeOtroCliente(val name: String? = null, val orderNumber: String? = null)

@Serializable
data class CreatedOrderItemData(
    val externalId: String? = null,
    /** A qué promoción de la cuenta pertenece ([OrderPromotionData.id]); null = producto suelto. */
    val orderPromotionId: String? = null,
    /** Lo que cobró el renglón, en PESOS, con sus extras y la rebaja de su combo. */
    val total: Double? = null,
    val isCortesia: Boolean? = null,
    val cortesiaReason: String? = null,
) {
    val totalCents: Int? get() = total?.let { kotlin.math.round(it * 100).toInt() }
}

/**
 * El premio de cartilla, según el servidor (`StampRewardOnOrderResult`). `discountAmount` va en
 * PESOS con decimales, como todo el dinero de esa respuesta.
 */
@Serializable
data class StampRewardOnOrder(
    val applied: Boolean = false,
    val discountAmount: Double? = null,
    val rewardLabel: String? = null,
    /** Por qué no se aplicó. El cajero tiene que poder verlo. */
    val reason: String? = null,
    /**
     * Tarjeta de sellos fase 1 (aditivo; sólo con `stampRewardPartsAware`): `STAMP_REWARD_AMOUNT_CHANGED` = el servidor recalculó OTRO
     * monto que el que la caja descontó. La venta se creó sin el premio (no hay 409) y [discount] dice cuánto descuenta AHORA.
     */
    val code: String? = null,
    /** Con [code]: lo que el premio descuenta ahora, en PESOS (como todo el dinero de esta respuesta). */
    val discount: Double? = null,
    /**
     * D7 (aditivo; hz:ca384958:D7): true sólo del SERVIDOR que revisó el total que vio el cliente (`stampRewardExpectedTotal`) y creó la
     * venta por ése. Sin él (un SERVIDOR anterior, o el reintento con la misma llave), el cobro sale como hoy.
     */
    val totalRevisado: Boolean? = null,
    /** Fase 2 (hz:ca384958:D3, S5; aditivo): true sólo cuando esta venta CANJEÓ un combo. Nunca con un rechazo. */
    val combo: Boolean? = null,
    /**
     * Fase 2 (S5): false = el reintento encontró la venta pagada o cancelada, o el cuerpo ya no es el de la venta: la caja no manda dinero
     * y relee la orden. null o true = se cobra.
     */
    val cobrable: Boolean? = null,
    /** Fase 2 (S5): lo que se cobra (centavos enteros, sin propina), también en «Reintentar». Con un combo rechazado, sin el premio. */
    val amountDueCents: Int? = null,
) {
    /** Lo que el servidor descontó, en centavos. 0 si no se aplicó. */
    val discountCents: Int
        get() = if (applied) kotlin.math.round((discountAmount ?: 0.0) * 100).toInt().coerceAtLeast(0) else 0
}

/** Una promoción tal como quedó registrada en la orden. */
@Serializable
data class OrderPromotionData(
    val id: String? = null,
    val instanceId: String? = null,
    val name: String? = null,
    val netCents: Int? = null,
    val discountCents: Int? = null,
    val needsReview: Boolean = false,
)

/**
 * Lo que el cajero va a declarar: la identidad del cobro pendiente, su venue y su importe, todo
 * congelado ANTES de enseñar el diálogo. `montoCentavos` es `null` cuando no consta — y entonces
 * el diálogo NO inventa uno.
 */
data class ObjetivoDeLaDeclaracion(
    val requestId: String,
    val venueId: String?,
    val montoCentavos: Int?,
)

/**
 * C2 (22-oct): desde qué pantalla se declara «Ya revisé la terminal: no se cobró». La declaración es UNA sola (mismo
 * servicio, misma regla online-only y, desde C4, el mismo PIN de gerente); el origen sólo decide qué pantalla espera la
 * respuesta y qué sigue cuando el servidor libera el cobro.
 */
enum class OrigenDeLaDeclaracion {
    /** «Cobro sin confirmar»: al liberar, el cajero decide si vuelve a cobrar. */
    COBRO_SIN_CONFIRMAR,

    /** «Cancelación pendiente»: al liberar, el coordinador consulta, ve NOT_CHARGED y cancela la orden. */
    CANCELACION_PENDIENTE,
}

/**
 * C4 (22-oct, P4): el SERVIDOR pidió el PIN de un gerente para declarar «no se cobró» (`SUPERVISOR_AUTHORIZATION_REQUIRED`:
 * quien opera la tablet —el mesero— no tiene `payments:reconcile-uncharged`). Mientras exista, la pantalla de [origen]
 * muestra el teclado.
 *
 * 🔴 No lleva el PIN ni nada de la declaración: el PIN sólo vive en la llamada que lo manda, en el cuerpo.
 *
 * @param id llave del teclado: un teclado nuevo nace vacío (nunca con el PIN de otro).
 */
data class PeticionDePinDeGerente(
    val id: Long,
    val origen: OrigenDeLaDeclaracion,
)
