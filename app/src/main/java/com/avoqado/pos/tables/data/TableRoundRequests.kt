package com.avoqado.pos.tables.data

import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.aplicarCambiosDePrecio
import com.avoqado.pos.pos.data.model.automaticoQueViaja
import com.avoqado.pos.pos.data.model.preciosDeExtrasQueVioElCliente
import com.avoqado.pos.pos.data.model.promotionRefDe
import com.avoqado.pos.pos.data.model.quitadas
import com.avoqado.pos.pos.domain.etiquetasEnCocina
import com.avoqado.pos.pos.domain.notasPorExtra

/** One package reference, with independent choices per group. Never also send its products. */
fun buildTableRoundRequests(
    items: List<CartItem>,
    legacyCourses: Map<String, String?> = emptyMap(),
    seats: Map<String, Int?> = emptyMap(),
): List<AddOrderItemRequest> {
    val emitted = mutableSetOf<String>()
    return items.mapNotNull { item ->
        item.promotionInstanceId?.let { instance ->
            if (!emitted.add(instance)) return@mapNotNull null
            val siblings = items.filter { it.promotionInstanceId == instance }
            require(siblings.all { !it.promotionId.isNullOrBlank() && !it.promotionGroupId.isNullOrBlank() && !it.promotionOptionId.isNullOrBlank() } &&
                siblings.map { it.promotionId }.distinct().size == 1) { "El combo está incompleto. Vuelve a elegirlo antes de enviar." }
            val ref = requireNotNull(promotionRefDe(siblings, instance))
            return@mapNotNull AddOrderItemRequest(quantity = 1, promotionRef = ref)
        }
        // «Se cobra el precio que vio el cliente»: un producto dice qué precio mostró. Sin la hora de su catálogo («Repetir» algo que ya no
        // está en esta tableta) no se puede respetar: el SERVIDOR cobra lo de hoy y contesta qué cambió, para decirlo.
        val esProducto = item.type is CartItemType.ProductItem
        val delCatalogo = esProducto && item.catalogAt != null
        AddOrderItemRequest(
            productId = (item.type as? CartItemType.ProductItem)?.productId,
            quantity = item.quantity,
            weightQuantity = item.weightKg,
            notes = item.itemNote,
            modifierIds = item.selectedModifiers.map { it.modifierId }.ifEmpty { null },
            modifierNotes = item.selectedModifiers.notasPorExtra().ifEmpty { null },
            course = item.serviceCourse?.legacyCourse ?: legacyCourses[item.id].takeIf { item.serviceCourse == null },
            serviceCourse = item.serviceCourse,
            customName = item.name.takeUnless { item.type is CartItemType.ProductItem },
            customUnitPriceCents = item.effectiveUnitPrice.takeUnless { item.type is CartItemType.ProductItem },
            isCortesia = item.isCortesia.takeIf { it },
            cortesiaReason = item.cortesiaReason?.takeIf { item.isCortesia },
            seat = seats[item.id],
            displayedUnitPrice = item.unitPrice.takeIf { esProducto },
            displayedModifierPrices = item.preciosDeExtrasQueVioElCliente().takeIf { delCatalogo && it.isNotEmpty() },
            catalogAt = item.catalogAt.takeIf { delCatalogo },
            autoDiscount = item.automaticoQueViaja(),
            // hz:2eb4740a:D14: con esto el SERVIDOR decide otra vez lo enviado si cambia el cliente. Tal cual se guardó, nunca «ahora».
            addedAt = item.agregadoEn,
            removedAutoDiscounts = item.quitadas.toList().ifEmpty { null },
        )
    }
}

/** Exact identities used by the reducer, including a stable group key inside each package. */
fun stampTableRoundLines(lines: List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine>, roundKey: String): List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine> {
    var wrapperIndex = 0
    val packageIndexes = mutableMapOf<String, Int>()
    return lines.map { line ->
        val instance = line.item.promotionInstanceId
        val index = if (instance == null) wrapperIndex++ else packageIndexes.getOrPut(instance) { wrapperIndex++ }
        val key = RondaConLlave.llave(roundKey, index) + (line.item.promotionGroupId?.takeIf { instance != null }?.let { ":g:$it" } ?: "")
        line.copy(externalId = key)
    }
}

/**
 * Los renglones ya sellados ([stampTableRoundLines]) con lo que el SERVIDOR cobró, mientras llega la cuenta completa.
 * Cobrar busca por `CartItem.id`; aquí la llave del SERVIDOR es la de la ronda.
 */
fun conPreciosCobrados(
    lines: List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine>, cambios: List<CambioDePrecio>,
): List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine> = lines.map { line ->
    val suyos = cambios.filter { it.externalId != null && it.externalId == line.externalId }.map { it.copy(externalId = line.item.id) }
    line.copy(item = aplicarCambiosDePrecio(listOf(line.item), suyos).single())
}

/** La categoría de un producto del catálogo: a veces llega sólo anidada (`category.id`). Decide su impresora (hz:a029cb6b:D24). */
fun categoriaDelCatalogo(product: com.avoqado.pos.pos.data.model.Product): String? = product.categoryId ?: product.category?.id

/**
 * Preserve ordinary history; never repeat package components as separately priced products.
 * La línea de la cuenta no trae categoría: se toma del catálogo ([delCatalogo]), o la comanda repetida saldría en la estación por
 * default en vez de la de su categoría (hz:a029cb6b:D24).
 * Repetir es pedir otra vez: va al precio de HOY del catálogo, el producto y cada extra (hz:nube0000:na04be1d; Square también, visto el
 * 21-dic). Lo que ya no está en el catálogo de la tableta se queda con el precio de la cuenta.
 */
fun buildRepeatedTableLines(items: List<OrderDetailItem>, delCatalogo: (productId: String) -> com.avoqado.pos.pos.data.model.Product? = { null }): List<CartItem> {
    require(items.none { it.orderPromotionId != null }) { "Este tiempo incluye un combo. Elige el paquete completo desde Combos para conservar su precio." }
    return items.mapNotNull { item ->
        val productId = item.productId ?: return@mapNotNull null
        val product = delCatalogo(productId)
        val extras = product?.modifierGroups.orEmpty().flatMap { it.group?.modifiers.orEmpty() }.associate { it.id to it.priceInCents }
        CartItem(type = CartItemType.ProductItem(productId), name = item.productName ?: "Producto",
            unitPrice = product?.priceInCents ?: kotlin.math.round(item.unitPrice * 100).toInt(), quantity = item.quantity,
            selectedModifiers = item.modifiers.map {
                com.avoqado.pos.pos.data.model.SelectedModifier("", "", it.id, it.name,
                    extras[it.id] ?: kotlin.math.round(it.price * 100).toInt(), note = it.notes)
            },
            itemNote = item.notes, serviceCourse = item.serviceCourse, categoryId = product?.let(::categoriaDelCatalogo),
            catalogAt = product?.catalogAt)
    }
}

/** Un renglón que sigue en la cola, como si ya estuviera en la cuenta, para «Repetir» y para separarla: sin su cortesía ni sus rebajas. */
fun comoRenglonDeLaCuenta(line: com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine) = OrderDetailItem(
    id = line.item.id, productId = (line.item.type as? CartItemType.ProductItem)?.productId, productName = line.item.name,
    quantity = line.item.quantity, unitPrice = line.item.unitPrice / 100.0, weightQuantity = line.item.weightKg, notes = line.item.itemNote,
    modifiers = line.item.selectedModifiers.map { OrderDetailModifier(it.modifierId, it.modifierName, it.priceInCents / 100.0, it.note) },
    serviceCourse = line.item.serviceCourse, orderPromotionId = line.item.promotionInstanceId,
)

fun kitchenCourseLabel(snapshot: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot?, legacy: String?): String? =
    if (snapshot?.kind == "IMMEDIATE" && snapshot.label == "Inmediato") null else snapshot?.label ?: legacy

/** The same frozen routing and external identities as the comanda, before its server acknowledgement. */
fun compactRoundPreparationConfig(lines: List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine>,
    config: com.avoqado.pos.printing.routing.PrintConfig): com.avoqado.pos.printing.routing.PrintConfig {
    val products = lines.mapNotNull { (it.item.type as? CartItemType.ProductItem)?.productId }.toSet()
    val categories = lines.mapNotNull { it.item.categoryId }.toSet()
    val overrides = config.productOverrides.filter { it.productId in products }
    val routes = config.categoryRouting.filter { it.categoryId in categories }
    val ids = (overrides.map { it.printStationId } + routes.map { it.printStationId } + listOfNotNull(config.defaultStationId, config.packingStationId)).toSet()
    val usadas = config.stations.filter { it.id in ids }
    // hz:d97109a2:D3: la copia no puede decir «este negocio no tiene estaciones de cocina» si sí tiene: lo sin ruta saldría en todas las
    // impresoras de la caja. Va una de testigo aunque esta ronda no la use, sin su impresora: nadie le imprime ni hay que buscarla.
    val testigo = config.stations.firstOrNull { it.active && it.sendsComanda }?.takeIf { usadas.none { u -> u.active && u.sendsComanda } }
    val stations = usadas + listOfNotNull(testigo?.copy(printerId = null))
    val printers = stations.mapNotNull { it.printerId }.toSet()
    return config.copy(stations = stations, printers = config.printers.filter { it.id in printers }, categoryRouting = routes, productOverrides = overrides)
}

fun seedTableRoundPreparation(
    lines: List<com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine>, roundKey: String,
    orderId: String, orderNumber: String, config: com.avoqado.pos.printing.routing.PrintConfig,
    provisional: Boolean = false,
): List<com.avoqado.pos.kds.domain.PreparationLine> {
    require(lines.size <= 100 && lines.map { it.item.id }.distinct().size == lines.size &&
        lines.all { it.item.id.isNotBlank() && it.item.quantity > 0 }) { "La ronda guardada necesita revisarse. No se borró." }
    val stamped = stampTableRoundLines(lines, roundKey)
    require(stamped.map { it.externalId }.distinct().size == stamped.size) { "La ronda guardada tiene identificadores repetidos. No se borró." }
    val source = stamped.associateBy { it.item.id }
    val inputs = stamped.mapNotNull { line ->
        val product = line.item.type as? CartItemType.ProductItem ?: return@mapNotNull null
        com.avoqado.pos.printing.routing.RoutableItem(line.item.id, product.productId, line.item.categoryId,
            line.item.nombreEnCocina, line.item.quantity, line.item.selectedModifiers.etiquetasEnCocina(), line.item.itemNote,
            line.item.promotionName, line.item.serviceCourse, line.externalId, line.item.promotionInstanceId)
    }
    // «No lleva comanda»: lo de estaciones sin comanda nunca se siembra (ni en «Servicio y entregas» ni en papel).
    return com.avoqado.pos.printing.routing.PrintRoutingMapper.rutear(inputs, config, omitirSinComanda = true).plans.flatMap { plan ->
        if (plan.lines.none { it.serviceCourse?.preparationVersion == 1 }) emptyList() else
            plan.lines.flatMap { it.orderItemIds }.map { id ->
                val line = source.getValue(id)
                com.avoqado.pos.kds.domain.PreparationLine(
                    id = "local:$roundKey:$id:${plan.stationId.orEmpty()}", orderId = orderId,
                    localOrderId = orderId.takeIf { provisional }, externalId = line.externalId,
                    sourceKey = com.avoqado.pos.printing.routing.KitchenDeliveryPolicy.folio("round:$roundKey", plan.stationId),
                    stationId = plan.stationId, orderNumber = orderNumber, productName = line.item.nombreEnCocina,
                    quantity = line.item.quantity, serviceCourse = line.item.serviceCourse,
                    orderPromotionId = line.item.promotionInstanceId,
                    modifiers = line.item.selectedModifiers.etiquetasEnCocina(), notes = line.item.itemNote,
                    preparation = com.avoqado.pos.kds.domain.PreparationCounts.initial(line.item.quantity,
                        line.item.serviceCourse?.kind == "STANDARD"),
                )
            }
    }
}
