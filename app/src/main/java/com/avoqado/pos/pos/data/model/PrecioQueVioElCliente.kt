package com.avoqado.pos.pos.data.model

import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.payment.data.model.OrderItemRequest
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.Serializable

/*
 * «Se cobra el precio que vio el cliente» (17-oct-2026). El servidor decide el precio de cada línea —el MÁS BAJO entre el que
 * mostró la tablet (si fue real en las últimas 72 h) y el vigente— y lo dice en `order.priceChanges` (201) o, en línea, con un
 * 409 `ORDER_PRICE_CHANGED` (`details.priceChanges`). Aquí vive lo que la caja hace con eso: corregir sus líneas, decirlo en
 * palabras y no recalcular el descuento de cuenta que ya viajó. Espejo de `PrecioQueVioElCliente.swift` (avoqado-ios): mismos
 * nombres, misma semántica y textos idénticos.
 */

/**
 * Una línea que el servidor cobró a un precio distinto del que mostró la caja. Precios en CENTAVOS (el resto de la respuesta va
 * en pesos: el sufijo marca la excepción). La caja corrige la línea cuyo `CartItem.id == externalId`.
 */
@Serializable
data class CambioDePrecio(
    val externalId: String? = null,
    val productId: String,
    val productName: String = "",
    val catalogAt: String? = null,
    val displayedUnitPriceCents: Int,
    val unitPriceCents: Int,
    /** D7 (hz:ca384958:D7): con valor, el cambio es de ESE extra del renglón (sus precios son los del extra), no del producto. */
    val modifierId: String? = null,
)

const val TITULO_AVISO_DE_PRECIO = "Revisa el precio"

/**
 * D2 v7: la venta se cobró por otro camino y el borrado del apartado de un intento anterior no se pudo escribir en el aparato. Se
 * reintenta antes del siguiente cobro; mientras no quede escrito, no se cobra.
 */
const val MENSAJE_RESERVA_SIN_RETIRAR = "No se pudo guardar en el aparato que el cobro anterior no se hizo. Vuelve a intentar."

/**
 * Corrige SÓLO la línea de producto que el servidor nombró (`id == externalId`); todo lo demás queda intacto. Sin `modifierId`, su
 * `unitPrice`; con él (D7, hz:ca384958:D7), el precio de ESE extra de la línea, nunca el del producto.
 * 🔴 Por identidad de línea, nunca por `productId`: el mismo producto puede ir en dos líneas con precios mostrados distintos.
 */
fun aplicarCambiosDePrecio(items: List<CartItem>, cambios: List<CambioDePrecio>): List<CartItem> = items.map { item ->
    if (item.type !is CartItemType.ProductItem) return@map item
    val deLaLinea = cambios.filter { it.externalId == item.id }.ifEmpty { return@map item }
    val extras = deLaLinea.filter { it.modifierId != null }.associate { it.modifierId to it.unitPriceCents }
    item.copy(
        unitPrice = deLaLinea.firstOrNull { it.modifierId == null }?.unitPriceCents ?: item.unitPrice,
        selectedModifiers = item.selectedModifiers.map { m -> extras[m.modifierId]?.let { m.copy(priceInCents = it) } ?: m },
    )
}

/**
 * El aviso al cajero: un renglón por producto y precio distintos, luego el cambio y el total nuevo si aplican. El cambio va en los dos
 * sentidos (redondeo de efectivo, r10 #3): [cambioDeMasCents] > 0 «Devuelve $X más de cambio»; < 0, con [cambioCorrectoCents], «El
 * cambio correcto es $Y: diste $X de más».
 */
fun avisoDeCambioDePrecio(cambios: List<CambioDePrecio>, totalNuevoCents: Int? = null, cambioDeMasCents: Int = 0, cambioCorrectoCents: Int? = null): String {
    val renglones = cambios.distinctBy { Triple(it.productId, it.modifierId, it.unitPriceCents) }.map { c ->
        val verbo = if (c.unitPriceCents < c.displayedUnitPriceCents) "bajó" else "cambió"
        // El SERVIDOR no manda el nombre del extra: se nombra por su producto.
        val quien = if (c.modifierId != null) "Un extra de ${c.productName}" else c.productName
        "$quien $verbo de precio: ahora cuesta ${formatMoneyFromCents(c.unitPriceCents)}."
    }.toMutableList()
    if (cambioDeMasCents > 0) renglones += "Devuelve ${formatMoneyFromCents(cambioDeMasCents)} más de cambio."
    if (cambioDeMasCents < 0 && cambioCorrectoCents != null) {
        renglones += "El cambio correcto es ${formatMoneyFromCents(cambioCorrectoCents)}: diste ${formatMoneyFromCents(-cambioDeMasCents)} de más."
    }
    totalNuevoCents?.let { renglones += "Total nuevo: ${formatMoneyFromCents(it)}." }
    return renglones.joinToString("\n")
}

/**
 * El precio que mostró la caja de cada extra del renglón, por unidad: uno por extra aunque se elija varias veces. Si sus veces traen
 * precios distintos (el catálogo se refrescó con la ficha abierta) ese extra no se manda: el SERVIDOR sólo sabe un precio por extra.
 */
fun CartItem.preciosDeExtrasQueVioElCliente(): Map<String, Int> = preciosPorExtra(selectedModifiers.map { it.modifierId to it.priceInCents })

/** Lo mismo, del renglón ya armado para crear la venta de Cobrar. */
fun OrderItemRequest.preciosDeExtrasQueVioElCliente(): Map<String, Int> = preciosPorExtra(modifiers.map { it.modifierId to it.price })

private fun preciosPorExtra(veces: List<Pair<String, Int>>): Map<String, Int> =
    veces.filter { it.first.isNotBlank() }.groupBy({ it.first }, { it.second })
        .mapNotNull { (id, precios) -> precios.distinct().singleOrNull()?.let { id to it } }.toMap()

/**
 * Fusión de dos `catalogAt` (ISO 8601; `a` = la que YA tenía la línea). Una válida le gana a nula o ilegible; entre dos
 * válidas, la más nueva (como `Instant`); si ninguna es válida se queda la que había (`a`), nunca la nueva. Espejo de iOS.
 */
fun catalogAtMasNueva(a: String?, b: String?): String? {
    val ia = a?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
    val ib = b?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
    return when {
        ia == null && ib == null -> a
        ia == null -> b
        ib == null -> a
        ib.isAfter(ia) -> b
        else -> a
    }
}

/**
 * Junta las correcciones de UNA venta (p. ej. un 409 y luego el 201 del reintento): una entrada por `externalId` y extra, con el ÚLTIMO
 * precio cobrado y el PRIMER precio mostrado —el que vio el cajero; el intermedio nunca lo vio—. Los cambios sin `externalId`
 * no se correlacionan y se suman tal cual. Igual que `acumular` de iOS.
 */
fun acumularCambiosDePrecio(acumulados: List<CambioDePrecio>, nuevos: List<CambioDePrecio>): List<CambioDePrecio> =
    nuevos.fold(acumulados) { lista, c ->
        val i = c.externalId?.let { id -> lista.indexOfFirst { it.externalId == id && it.modifierId == c.modifierId } } ?: -1
        if (i < 0) lista + c else lista.toMutableList().also { it[i] = c.copy(displayedUnitPriceCents = lista[i].displayedUnitPriceCents) }
    }

/**
 * El aviso de precio de una venta, tras acumular sus correcciones. Sin los cambios que se deshicieron solos (su precio final es
 * el que vio el cajero). «Total nuevo» sólo si hubo un 409 ([totalAntesCents] = el total que vio el cajero al empezar; null = no
 * hubo) y, si no queda ningún renglón, sólo si el total sí cambió. null = nada que decir. La corrección del carrito no depende
 * de esto. Misma semántica que `avisoDePrecioDeLaCreacion` de iOS.
 */
fun avisoDePrecioDeLaCreacion(
    cambios: List<CambioDePrecio>,
    totalNuevoCents: Int?,
    totalAntesCents: Int?,
    cambioDeMasCents: Int = 0,
    cambioCorrectoCents: Int? = null,
): String? {
    val visibles = cambios.filter { it.displayedUnitPriceCents != it.unitPriceCents }
    val total = totalNuevoCents?.takeIf { totalAntesCents != null }?.takeUnless { visibles.isEmpty() && it == totalAntesCents }
    val dioDeMas = cambioDeMasCents < 0 && cambioCorrectoCents != null
    if (visibles.isEmpty() && total == null && cambioDeMasCents <= 0 && !dioDeMas) return null
    return avisoDeCambioDePrecio(visibles, total, cambioDeMasCents, cambioCorrectoCents)
}

/**
 * 🔴 DINERO. El descuento de CUENTA que viajó como `discount` es un monto FIJO: el servidor lo conserva al corregir precios, y la
 * caja también, para cobrar lo mismo que la orden. Sólo nace de un 201 con cambios (la orden YA existe con ese monto; un 409 no
 * creó nada y no congela). Vale mientras el carrito siga siendo esa venta —sus mismas líneas, o un subconjunto tras un pago
 * parcial, con las mismas cantidades y precios—; cualquier edición lo deja sin efecto y vuelve el cálculo de siempre.
 * Espejo de `DescuentoCongelado` de iOS (misma huella).
 */
@Serializable
data class DescuentoCongelado(val cents: Int, val huellas: Map<String, String>) {
    fun vigentePara(items: List<CartItem>): Boolean = items.all { huellas[it.id] == huella(it) }

    companion object {
        /** El automático sólo se suma si lo hay: sin él, la huella es la misma de las ventas congeladas por versiones anteriores. */
        fun huella(item: CartItem): String =
            with(item) { "$quantity|$unitPrice|$priceAdjustment|$itemDiscountId|$weightKg|$isCortesia" } +
                item.automaticoVigente?.let { "|${it.id}|${it.montoCents ?: it.porcentaje}" }.orEmpty()

        fun de(cents: Int, items: List<CartItem>) = DescuentoCongelado(cents, items.associate { it.id to huella(it) })
    }
}

/** D7 B (hz:ca384958:D7): la definición vigente de un descuento de catálogo, como la manda el 409 `ORDER_TOTAL_CHANGED` (pesos). */
data class DescuentoVigente(val id: String, val name: String?, val type: String, val value: Double, val maxDiscountAmount: Double?)

/**
 * 🔴 DINERO. D7 B: el 409 `ORDER_TOTAL_CHANGED` al crear una venta con premio. El SERVIDOR calculó otro total que el que vio el cliente
 * y NO creó nada (ni gastó el premio). Centavos donde dice `Cents`. [premioCents] sólo si el premio se aplicó; [motivoDelPremio] sólo si no.
 */
data class TotalCambiado(
    val premioAplicado: Boolean,
    val premioCents: Int?,
    val motivoDelPremio: String?,
    val descuentos: List<DescuentoVigente>,
    val cambiosDePrecio: List<CambioDePrecio>,
    /** Fase 2 (hz:ca384958:D3): el `code` del premio rechazado (p. ej. `STAMP_REWARD_CHANGED`), para su texto fijo. */
    val codigoDelPremio: String? = null,
)

/**
 * D7 B: pone en cada renglón la definición vigente de SU descuento de catálogo (por `itemDiscountId`) y dice qué productos cambiaron de
 * importe. Los renglones sin descuento, o con uno que el SERVIDOR no nombró, quedan igual.
 */
fun conDescuentosVigentes(items: List<CartItem>, vigentes: List<DescuentoVigente>): Pair<List<CartItem>, List<String>> {
    val cambiados = mutableListOf<String>()
    val nuevos = items.map { item ->
        val v = item.itemDiscountId?.let { id -> vigentes.firstOrNull { it.id == id } } ?: return@map item
        val corregido = item.copy(
            itemDiscountType = v.type,
            itemDiscountValue = v.value,
            itemDiscountName = v.name ?: item.itemDiscountName,
            itemDiscountMax = v.maxDiscountAmount,
        )
        if (corregido.itemDiscountCents != item.itemDiscountCents) cambiados += item.name
        corregido
    }
    return nuevos to cambiados.distinct()
}

/**
 * D7 (hz:ca384958:D7): la corrección del 409 `ORDER_TOTAL_CHANGED` que el cobro le entrega al CARRITO, atada a SU venta: otra venta
 * en pantalla no la toma. Sus `cambiosDePrecio` ya vienen juntados con los de esta venta (`acumularCambiosDePrecio`).
 */
data class TotalCambiadoDelCobro(
    val identidadDeVenta: String,
    val total: TotalCambiado,
    /**
     * Dirección B (hz:ca384958:D3): lo que el cliente ya pagó por fuera de la caja, con su propina (null = se cobraba aquí): el aviso dice
     * que ESE pago no se registró. Lo trae el cobro: al salir el alta, el carrito vivo ya no tiene la cotización (Codex r5 #1, r6 #1).
     */
    val pagadoPorFueraCents: Int? = null,
    val propinaPorFueraCents: Int = 0,
)

/** El aviso del 409 de una venta con combo que el cliente ya pagó por fuera: nada se registró y la diferencia se arregla con él. */
fun avisoDePagoPorFueraSinRegistrar(pagadoCents: Int, propinaCents: Int): String =
    "El total ya no es ${formatMoneyFromCents(pagadoCents)}" +
        (if (propinaCents > 0) " (con ${formatMoneyFromCents(propinaCents)} de propina)" else "") +
        " y el pago que ya hizo el cliente todavía no se registra. " +
        "Toca «Cobrar» otra vez y arregla con el cliente sólo la diferencia."

/**
 * Fase 2 (hz:ca384958:D3), «quitar salvo prueba» (r14 #1, r15 #1): el cobro de [identidadDeVenta] mandó un alta con un premio combo y
 * no tiene prueba de que el premio no quedó en una venta viva. Al cerrar el cobro, el carrito quita el premio [premioId] y enseña
 * [aviso]. `null` = el carrito lo conserva (sin combo enviado, o con la prueba).
 */
data class PremioTrasSalir(
    val identidadDeVenta: String,
    val premioId: String,
    val aviso: String,
    /** false = el SERVIDOR probó que no se creó (efectivo corto, un solo pago): el premio se queda y sólo se dice [aviso]. */
    val quitar: Boolean = true,
)

/** El aviso de «quitar salvo prueba». */
const val AVISO_PREMIO_QUITADO =
    "Se quitó el premio del carrito. Si la venta no se cobró, el premio regresa a la tarjeta del cliente: escanéala otra vez para usarlo."

/** «Salir» con la venta con combo sin confirmar (r8 #10). */
const val AVISO_PREMIO_EN_LA_VENTA_SIN_CONFIRMAR =
    "El premio quedó en la venta sin confirmar: si no se cobró, regresa solo a la tarjeta del cliente."

/** 409 `STAMP_COMBO_CASH_SHORT` (S4): no hay venta y el premio sigue en el carrito (r9 #4). */
const val AVISO_FALTO_EFECTIVO_COMBO = "Faltó efectivo. No se cobró y el premio sigue en el carrito: cobra otra vez."

/** `STAMP_COMBO_ONE_PAYMENT` (S3) y las entradas de dividir o pago mixto en gris con un combo. */
const val COMBO_UN_SOLO_PAGO = "El premio combo se cobra en un solo pago"

/**
 * Codex r9 §2: el mismo rechazo cuando un envío anterior de esa venta sigue sin respuesta y pudo quedarse con el premio: el premio
 * sale del carrito, como en toda alta en duda, y se escanea otra vez.
 */
/** Codex r10 #1: al escanear sin premio mientras una venta con combo se cancela (su premio vuelve al terminar). */
const val AVISO_PREMIO_VOLVIENDO =
    "Se está cancelando una venta anterior con un premio. Si el premio de este cliente no aparece, espera unos segundos y escanea otra vez antes de cobrar."

fun avisoDeRechazoConElAltaEnDuda(codigo: String): String =
    (if (codigo == "STAMP_COMBO_CASH_SHORT") "Faltó efectivo. No se cobró. " else "$COMBO_UN_SOLO_PAGO. No se cobró. ") + AVISO_PREMIO_QUITADO

/** La venta con combo que la limpieza del SERVIDOR canceló (`cuentaCancelada`, v19). Un solo botón: «Volver al carrito». */
const val VENTA_CON_COMBO_CANCELADA_SOLA =
    "Esta venta se canceló sola porque nadie la cobró. Si el premio sigue en la tarjeta del cliente, escanéala otra vez desde el carrito."

/** `stampReward.cobrable = false` con la venta sin pagar ni cancelar (el cuerpo ya no es el de la venta, r9 #7). */
const val VENTA_CAMBIO_MIENTRAS_SE_COBRABA = "La venta cambió mientras se cobraba: cancélala y vuelve a cobrar."

/** Fase 2 (fix round 1 #5 y #8): la caja no pudo leer la venta o su importe; no se manda dinero sin él. */
const val NO_SE_PUDO_LEER_LA_VENTA = "No se pudo leer la venta."

/** Combo que deja la mercancía en $0 con propina por tarjeta (r12 #6). */
const val CUENTA_EN_CERO_SIN_PROPINA_CON_TARJETA =
    "La cuenta quedó en $0: la propina no se puede cobrar con tarjeta; cóbrala en efectivo."

/**
 * 🔴 DINERO. D7: el total que vio el cliente (centavos, sin propina) que viaja con la venta de mostrador para que el SERVIDOR lo registre
 * tal cual o no cree nada; null = no viaja y la venta sale como hoy. Sólo con un premio que se descuenta ya en la caja (quien lo pide
 * decide si el dinero entra por fuera: ahí el de una parte no viaja, v35), sin renglones de promoción (el SERVIDOR los
 * reparte a su modo) y con la hora del catálogo en todo producto (sin ella no puede nombrar un precio cambiado). v27 («1 · candado»):
 * viaja en CADA «Cobrar», también en el que sigue a un 409: el 201 siempre es el total que vio la cajera.
 * Rumbo A (Codex rumbo A r1 #1): con el combo cotizado el total ya es del SERVIDOR, así que viaja también con promociones.
 */
fun totalQueVioElCliente(cart: CartState): Int? = cart.desgloseDelCombo?.totalCents ?: cart.totalCents.takeIf {
    cart.pendingStampReward != null && cart.premioAplica && cart.stampRewardCents > 0 && renglonesCompletos(cart)
}

/**
 * D7 v32 (r33 #2): este SERVIDOR revisa el total (ya contestó un 201 con `totalRevisado` o un 409 `ORDER_TOTAL_CHANGED`). Hasta verlo, la
 * caja no manda el precio visto de los extras: un SERVIDOR anterior lo respetaría sin revisar el total y la caja cobraría otro número.
 * Vive lo que vive el proceso: tras reiniciar la app se vuelve a aprender con la primera venta con premio.
 * A4 (hz:ca384958:D3): con el combo cotizado no se consulta (la cotización y su alta mandan los extras siempre).
 */
object RevisionDelTotal {
    @Volatile var laHaceElServidor = false
}

/** D7 (v21, r22 #3): todos los renglones dicen su precio: sin promoción y con la hora del catálogo en todo producto. */
fun renglonesCompletos(cart: CartState): Boolean =
    cart.items.none { it.promotionInstanceId != null } && cart.items.filter { it.type is CartItemType.ProductItem }.all { it.catalogAt != null }

/**
 * D7: el aviso del CARRITO tras el 409: los precios y los descuentos que cambiaron; qué pasó con el premio ([delPremio]: salió, o cambió
 * de monto; null = sigue igual); y el total del carrito, «nuevo» sólo si cambió.
 */
/** D7 v30 (r31 #3): el 409 de total no trae nada que la caja pueda tomar; la cuenta difiere en algo que no viaja. */
const val AVISO_SIN_NADA_QUE_TOMAR = "El sistema calcula otro total para esta venta. Quita el premio y vuelve a cobrar."

/** D7 v29: el 409 dijo que el premio aplica con otro monto; la venta lo conserva con ése. */
fun avisoDelPremioCambiado(cents: Int): String = "El premio ahora descuenta ${formatMoneyFromCents(cents)}."

fun avisoDelTotalNuevo(
    cambiosDePrecio: List<CambioDePrecio>,
    descuentosCambiados: List<String>,
    delPremio: String?,
    totalAntesCents: Int,
    totalNuevoCents: Int,
): String {
    val renglones = mutableListOf<String>()
    cambiosDePrecio.filter { it.displayedUnitPriceCents != it.unitPriceCents }.takeIf { it.isNotEmpty() }
        ?.let { renglones += avisoDeCambioDePrecio(it) }
    when (descuentosCambiados.size) {
        0 -> Unit
        1 -> renglones += "El descuento de ${descuentosCambiados[0]} cambió."
        else -> renglones += "Cambiaron los descuentos de ${descuentosCambiados.dropLast(1).joinToString(", ")} y ${descuentosCambiados.last()}."
    }
    delPremio?.let { renglones += it }
    renglones += if (totalNuevoCents != totalAntesCents) "Total nuevo: ${formatMoneyFromCents(totalNuevoCents)}." else "Total: ${formatMoneyFromCents(totalNuevoCents)}."
    return renglones.joinToString("\n")
}
