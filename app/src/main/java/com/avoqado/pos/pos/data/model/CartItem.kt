package com.avoqado.pos.pos.data.model

import com.avoqado.pos.pos.domain.enUnRenglon
import com.avoqado.pos.pos.domain.etiquetasEnCocina
import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

@Serializable
sealed class CartItemType {
    @Serializable
    data class ProductItem(val productId: String) : CartItemType()
    @Serializable
    data object CustomAmount : CartItemType()

    /** A prepaid credit pack (membresía) sold from the grid. Behaves like a custom
     *  amount for money/order purposes; the packId is carried so the credits can be
     *  granted to the attached customer on payment success. */
    /** [saleProof]: la foto firmada de lo que vio el cliente al entrar al carrito (D4). Se entrega eso, aunque el catálogo cambie después. */
    @Serializable data class CreditPack(val packId: String, val saleProof: String? = null) : CartItemType()
}

/** Las piezas de un renglón de vale. [centavosPorPieza], con sus extras; null = sólo se quita entero (por peso o con descuento). */
@Serializable
data class PiezasDelVale(val vivas: Int, val emitidas: Int, val centavosPorPieza: Int?)

/**
 * El descuento automático que le tocó a un renglón al agregarlo (hz:3d4be3d8:D3): se decide esa vez y sólo se vuelve a decidir al elegir,
 * cambiar o quitar al cliente (hz:2eb4740a:D14, `PonAutomaticos.alCambiarDeCliente`). La [firma] es la del SERVIDOR y [agregadoEn], su hora
 * (ISO-8601) al agregar el producto. Es un [porcentaje] o un monto por pieza o por kilo ([montoCents]); con [grupoId], sólo de ese grupo.
 */
@Serializable
data class AutomaticoDelRenglon(
    val id: String,
    val nombre: String,
    val porcentaje: Double = 0.0,
    val firma: String,
    val agregadoEn: String,
    val montoCents: Int? = null,
    val grupoId: String? = null,
) {
    /** «20», «12.5»: sin decimales de sobra. */
    internal val porcentajeLeido: String get() = java.math.BigDecimal.valueOf(porcentaje).stripTrailingZeros().toPlainString()

    /** «$10», «$10.50», «$1,500»: sin centavos de sobra. Nulo si es un %. */
    internal val montoLeido: String? get() = montoCents?.let { com.avoqado.pos.core.util.formatMoneyFromCents(it).removeSuffix(".00") }
}

/**
 * Lo que le baja a un renglón que vale [baseCents] con sus extras (hz:2eb4740a:D14): el %, sobre todo el renglón; el monto, por cada pieza o,
 * si va por peso ([gramos]), por kilo. Nunca más que el renglón. Tabla `rebajaDelAutomatico.json`, la misma del SERVIDOR.
 */
fun AutomaticoDelRenglon.rebajaCents(baseCents: Int, piezas: Int, gramos: Int?): Int {
    val monto = montoCents ?: return descuentoDeLineaCents("PERCENTAGE", porcentaje, baseCents)
    // En `Long` hasta después del tope: 25 kg con $1,000 por kilo ya no caben en `Int`.
    val sinTope = if (gramos != null) (monto.toLong() * gramos + 500) / 1000 else monto.toLong() * piezas
    return sinTope.coerceIn(0L, maxOf(baseCents, 0).toLong()).toInt()
}

/** Lo que ya no vuelve solo a este renglón: lo de antes más lo que hoy está quitado (hz:2eb4740a:D14). */
val CartItem.quitadas: Set<String> get() = automaticosQuitados + listOfNotNull(automatico?.id?.takeIf { automaticoQuitado })

/** La foto de un descuento del catálogo en este renglón ([CartItem.itemDiscountType]); null = ninguno. */
internal fun CartItem.conDescuento(descuento: Discount?): CartItem = copy(
    itemDiscountId = descuento?.id,
    itemDiscountType = descuento?.type,
    itemDiscountValue = descuento?.value,
    itemDiscountName = descuento?.name,
    itemDiscountMax = descuento?.maxDiscountAmount,
    itemDiscountPideAprobacion = descuento?.pideAprobacion == true,
)

@Serializable
data class CartItem(
    val id: String = UUID.randomUUID().toString(),
    val type: CartItemType,
    val name: String,
    val subtitle: String? = null,
    val unitPrice: Int, // in cents
    var quantity: Int = 1,
    val imageUrl: String? = null,
    val colorHex: String? = null,
    val categoryId: String? = null,
    /** Snapshot line from an area ticket. These rows are server-priced and immutable in caja. */
    val areaTicketId: String? = null,
    val areaTicketLineId: String? = null,
    /** Código impreso del vale: se dice en su ventana y «Deshacer» lo vuelve a pedir con él. */
    val areaTicketCode: String? = null,
    /** hz:310453f8:D2: cuántas piezas quedan del vale. null = el SERVIDOR no sabe quitar un solo renglón (sólo el vale completo). */
    val piezasDelVale: PiezasDelVale? = null,
    val locked: Boolean = false,

    // Promociones (combos, paquetes, 2x1) — mismo patrón que areaTicketId:
    // varias líneas PLANAS atadas por un id común, no modificadores dentro de
    // una sola línea.
    /** Instancia de promoción a la que pertenece esta línea. null = línea normal.
     *  Varias líneas comparten el mismo valor: es lo que las agrupa y lo que
     *  hace que se quiten juntas. Es también la llave de idempotencia que el
     *  server usa (`@@unique(orderId, instanceId)`). */
    val promotionInstanceId: String? = null,
    /** Para etiquetar "Combo del día" en el carrito sin volver al catálogo. */
    val promotionName: String? = null,
    /** Qué promoción del catálogo es. La Task 8 lo manda como
     *  `promotionRef.promotionId`: sin él la línea no se puede cobrar como
     *  promoción y el server la trataría como venta normal a precio de lista. */
    val promotionId: String? = null,
    /** Grupo y opción que representa ESTA línea. Agrupadas por
     *  [promotionInstanceId] reconstruyen el `selections: [{groupId, optionId}]`
     *  que el server necesita para volver a resolver el combo. Sin ellos las
     *  líneas se pueden agrupar pero no se pueden mandar. */
    val promotionGroupId: String? = null,
    val promotionOptionId: String? = null,
    /** hz:afea9bc6:D8: cuándo entró el combo a la venta (ISO, reloj del aparato). Con ella el SERVIDOR le respeta el precio aunque termine o
     *  lo cambien antes de cobrar. La misma en todas sus líneas; null = línea normal o guardada antes. */
    val promotionAddedAt: String? = null,
    /** Lo que cobra este renglón de combo por TODAS sus piezas, sin extras: «3 por $100» son $100.00, no 3 × $33.33 (hz:2790c379:D4).
     *  Manda sobre `unitPrice × quantity`; la cantidad y el precio de un combo no se editan. null = línea normal o guardada antes. */
    val importeDelCombo: Int? = null,
    /** Esta pieza del combo manda su lista de extras (`modifierIds`, aunque vacía) y el SERVIDOR la revisa. false = como antes, sin la llave. */
    val comboConExtras: Boolean = false,
    val serviceCourse: ServiceCourseSnapshot? = null,

    // Customizations
    var selectedModifiers: List<SelectedModifier> = emptyList(),
    var itemNote: String? = null,
    var priceAdjustment: Int? = null, // cents — overrides unitPrice if set
    var isCortesia: Boolean = false,
    var cortesiaReason: String? = null,
    var itemDiscountId: String? = null,
    /**
     * Descuento de ESTA línea, congelado al momento de aplicarlo
     * (`PERCENTAGE | FIXED_AMOUNT | COMP` + su valor + su nombre para pintarlo).
     *
     * 🔴 Se guarda EN la línea, no se busca en un repositorio, por dos razones:
     * [totalPrice] tiene que seguir siendo puro (lo leen los totales del carrito
     * en cada recomposición y el cobro sin red), y un carrito guardado debe
     * cobrar lo mismo mañana aunque el dueño edite el descuento hoy. Es el mismo
     * patrón que ya usan `promotionName` y `SelectedModifier.priceInCents`.
     *
     * D13: al RESTAURAR un carrito guardado, la foto se refresca contra el descuento vivo del catálogo si está cargado (el
     * SERVIDOR cobra con el vivo; un carrito de antes de D13 ni siquiera traía el tope).
     *
     * Sin el snapshot sólo queda el id, y con un id NO se puede calcular nada:
     * la línea se cobra completa. Eso es exactamente lo que pasaba antes de
     * 2026-08-17 —el POS cobraba precio de lista y el server registraba la orden
     * rebajada— y por eso el id solo nunca vuelve a ser suficiente.
     */
    var itemDiscountType: String? = null,
    var itemDiscountValue: Double? = null,
    var itemDiscountName: String? = null,
    /** D13: el descuento máximo del catálogo (pesos) congelado junto al resto de la foto. `null` = sin tope (carritos viejos). */
    var itemDiscountMax: Double? = null,
    /** D4: ese descuento pide la aprobación de un gerente ([com.avoqado.pos.pos.data.model.Discount.pideAprobacion]). */
    var itemDiscountPideAprobacion: Boolean = false,
    /**
     * Encargo f998c8: el motivo que eligió la caja para el descuento de esta línea (el de catálogo y/o su «Ajuste de precio») y su
     * comentario. Sólo se pide con «Pedir motivo» prendido; viaja como `discountReason`/`discountReasonComment` y se copia como texto
     * a la fila del descuento en el SERVIDOR. Null en carritos viejos y cuando no se pide.
     */
    var discountReason: String? = null,
    var discountReasonComment: String? = null,
    /** f998c8: el descuento de la línea lo puso una sugerencia (upsell con descuento del negocio), no una persona: no pide motivo. */
    var descuentoSugerido: Boolean = false,
    /**
     * Venta por peso (báscula): kg con 3 decimales. Cuando está presente, [unitPrice] es el precio
     * POR KG en centavos, [quantity] queda fija en 1 y el total de línea = round(weightKg × unitPrice)
     * (half-up, igual que el server). Una línea con peso JAMÁS se fusiona con otra (D9).
     */
    val weightKg: Double? = null,
    /**
     * El `catalogAt` del catálogo con que se agregó ESTA línea (sólo las altas desde un `Product`). Con él la
     * línea manda su precio de catálogo mostrado; sin él (promoción, importe libre, vale, carrito viejo) viaja
     * como siempre. Dos líneas se fusionan sólo con el mismo precio de catálogo; la fusionada se queda la hora
     * más nueva (ajuste del controlador, 17-oct).
     */
    val catalogAt: String? = null,
    /**
     * hz:fb02e3e1:D6: cuántas de estas piezas ya se mandaron a cocina con una parte anterior de la venta («Por producto»: el primer cobro
     * manda la comanda completa). Vive en el renglón y no en la venta: así no puede callar la comanda de la siguiente.
     */
    val piezasEnCocina: Int = 0,
    /** Con qué nota se mandaron: si ahora es otra (una alergia), la cocina las recibe otra vez; si la devuelven a como estaba, no. */
    val notaEnCocina: String? = null,
    /** hz:3d4be3d8:D3: lo puso la caja, no una persona: aparte de `itemDiscount*`, que piden motivo, permiso o PIN y se refrescan. */
    val automatico: AutomaticoDelRenglon? = null,
    /** La cajera lo quitó en este renglón: no vuelve solo, aunque después ponga y quite una cortesía o cambie al cliente. */
    val automaticoQuitado: Boolean = false,
    /** hz:2eb4740a:D14: la hora del SERVIDOR al agregarlo (ISO-8601), traiga o no descuento. null = lo guardó una versión anterior. */
    val agregadoEn: String? = null,
    /** Los que se le quitaron a mano y ya no trae, porque cambió el cliente. Con el de ahora, [quitadas]. */
    val automaticosQuitados: Set<String> = emptySet(),
) {
    /** Nada puesto a mano (cortesía, precio, descuento), ni de un combo, ni de un vale: ésos mandan sobre el automático. */
    internal val admiteAutomatico: Boolean
        get() = !isCortesia && priceAdjustment == null && itemDiscountId == null && itemDiscountType == null &&
            !traeSuPrecio

    /** De un combo o de un vale: su precio ya venía puesto y ninguna rebaja de la caja lo toca. */
    internal val traeSuPrecio: Boolean
        get() = promotionInstanceId != null || locked || areaTicketId != null || areaTicketLineId != null

    /** Lo que rebajaría [cual] en este renglón, con sus extras y sus piezas. */
    internal fun rebajaDe(cual: AutomaticoDelRenglon): Int =
        cual.rebajaCents(lineBeforeDiscountCents, quantity, weightKg?.let { (it * 1000).roundToInt() })

    /** hz:3d4be3d8:D3: el automático que de verdad rebaja este renglón. Vuelve solo al deshacer lo puesto a mano, salvo que se quitara. */
    val automaticoVigente: AutomaticoDelRenglon?
        get() = automatico.takeIf { admiteAutomatico && !automaticoQuitado }

    /** El automático que se nombra: el vigente, si rebaja al menos un centavo (el SERVIDOR no guarda uno de $0). */
    internal val automaticoALaVista: AutomaticoDelRenglon?
        get() = automaticoVigente?.takeIf { itemDiscountCents > 0 }

    /** El nombre que se enseña junto a la rebaja: el del automático o el elegido a mano. */
    val nombreDelDescuento: String?
        get() = automaticoALaVista?.nombre ?: itemDiscountName

    /** hz:fb02e3e1:D6: las piezas que la cocina todavía no tiene, con la nota de ahora. */
    val piezasPorMandar: Int
        get() = if (itemNote.orEmpty().trim() == notaEnCocina.orEmpty().trim()) (quantity - piezasEnCocina).coerceAtLeast(0) else quantity

    val modifiersPrice: Int
        get() = selectedModifiers.sumOf { it.priceInCents } * quantity

    /**
     * D12: en un PRODUCTO el ajuste manual sólo BAJA el precio —un ajuste mayor que el precio vigente (catálogo que
     * bajó, carrito viejo) no cuenta, igual que en el servidor—. "Otro importe", paquetes y créditos siguen con
     * `priceAdjustment ?: unitPrice`: ahí el precio es el que se escribió.
     */
    val effectiveUnitPrice: Int
        get() {
            val ajuste = priceAdjustment ?: return unitPrice
            return if (type is CartItemType.ProductItem) minOf(ajuste, unitPrice) else ajuste
        }

    /**
     * Lo que vale la línea ANTES del descuento: producto + modificadores, ya por
     * cantidad. Es el `itemTotal` del server (`order.mobile.service.ts`) y la base
     * sobre la que pega el descuento.
     */
    val lineBeforeDiscountCents: Int
        get() = when {
            // Peso: round HALF-UP al centavo (roundToInt = Math.round, ties hacia arriba) — misma
            // aritmética que el server (price × kg a 2 dec). quantity queda en 1 en líneas pesadas.
            weightKg != null ->
                weightTotalCents(weightKg, effectiveUnitPrice) + selectedModifiers.sumOf { it.priceInCents }
            else -> (importeDelCombo ?: (effectiveUnitPrice * quantity)) + modifiersPrice
        }

    /** hz:f240839f:D14: lo mismo que [grossPrice], en 64 bits: si pasa de `Int.MAX_VALUE`, la caja enseña otro número, mucho más chico. */
    val brutoSinTope: Long
        get() {
            if (isCortesia) return 0
            val extras = selectedModifiers.sumOf { it.priceInCents.toLong() }
            return weightKg?.let { (it * effectiveUnitPrice).roundToLong() + extras }
                ?: ((importeDelCombo?.toLong() ?: (effectiveUnitPrice.toLong() * quantity)) + extras * quantity)
        }

    /**
     * Lo que aporta la línea al SUBTOTAL del ticket: su precio de lista, sin
     * rebajar. El descuento se muestra aparte ([itemDiscountCents]) para que el
     * cliente lo VEA — decisión del founder, 2026-08-17 — y para que el desglose
     * cuadre contra la orden del server, que guarda `subtotal` bruto y
     * `discountAmount` por separado.
     *
     * Una cortesía aporta 0: ya es gratis, y sumarla al bruto haría que el
     * desglose dijera que se regaló dos veces lo mismo.
     */
    val grossPrice: Int
        get() = if (isCortesia) 0 else lineBeforeDiscountCents

    /**
     * 🔴 El descuento de la línea, calculado con la MISMA función que usa la
     * tarjeta de upsell ([descuentoDeLineaCents]) y con la misma aritmética que el
     * server. Pega sobre producto **+ modificadores**: un -20% sobre $35 de agua
     * con $15 de tamaño son $10, no $7.
     *
     * Cortesía: 0 por la misma razón que [grossPrice].
     *
     * Uno por renglón: sin nada puesto a mano, el automático vigente (hz:3d4be3d8:D3), con su propia cuenta ([rebajaCents]).
     */
    val itemDiscountCents: Int
        get() = automaticoVigente?.let { rebajaDe(it) }
            ?: if (isCortesia) 0 else descuentoDeLineaCents(itemDiscountType, itemDiscountValue, lineBeforeDiscountCents, itemDiscountMax)

    /**
     * D15 (hz:87f4b879:D15): esta línea REGALA el producto: es cortesía, o lleva un descuento de catálogo tipo cortesía (`COMP`). El
     * SERVIDOR pide `orders:comp` al crear una venta así (`cortesiaPidePermiso.middleware.ts`: `isCortesia` o `discountId` COMP).
     */
    val regalaElProducto: Boolean
        get() = isCortesia || (itemDiscountType.equals("COMP", ignoreCase = true) && !itemDiscountId.isNullOrBlank())

    /** Lo que de verdad se cobra por esta línea: bruto menos su descuento. */
    val totalPrice: Int
        get() = grossPrice - itemDiscountCents

    val modifiersSummary: String?
        get() {
            // «2x Flautas Cochinita» si se eligió dos veces (grupo que deja repetir, encargo a508f4).
            val names = juntarExtrasRepetidos(selectedModifiers.map { it.modifierName })
            return if (names.isEmpty()) null else names.joinToString(", ")
        }

    /**
     * D40: lo mismo para la CAJA, con la nota de cada parte («Consomé (Nota: sin cebolla), 2x Flautas Cochinita»). El cliente
     * (pantalla del cliente, ticket) sigue viendo [modifiersSummary], sin notas.
     */
    val modifiersSummaryEnCaja: String?
        get() {
            val names = juntarExtrasRepetidos(selectedModifiers.etiquetasEnCocina()).map(::enUnRenglon)
            return if (names.isEmpty()) null else names.joinToString(", ")
        }

    /** "0.435 kg × $420.00/kg" — subtítulo de la línea pesada en carrito/recibo. Null si no hay peso. */
    val weightSummary: String?
        get() = weightKg?.let {
            "${formatWeightKg(it)} kg × ${com.avoqado.pos.core.util.formatMoneyFromCents(effectiveUnitPrice)}/kg"
        }

    /**
     * Nombre del renglón en la comanda (papel y pantalla): «Arrachera (0.750 kg)». Codex 3.6 (S6): la línea pesada va con
     * `quantity = 1` y la cocina leía «×1» sin saber cuánto servir. Mismo texto que `nombreEnCocina` del servidor.
     */
    val nombreEnCocina: String
        get() = nombreConPeso(name, weightKg)

    /** Línea nacida de una promoción: no se edita suelta y se quita con sus hermanas. */
    val isPromotionLine: Boolean
        get() = promotionInstanceId != null

    val hasCustomizations: Boolean
        get() = selectedModifiers.isNotEmpty() ||
            itemNote != null ||
            priceAdjustment != null ||
            isCortesia ||
            itemDiscountId != null
}
