package com.avoqado.pos.loyalty.data

import com.avoqado.pos.pos.data.model.CartItem
import kotlin.math.roundToInt

/**
 * El premio de cartilla que el cajero aplicó a la venta en curso. Todavía NO está canjeado:
 * el servidor lo canjea al crear la venta.
 *
 * 🔴 DINERO. Estándar de Square y Toast: el premio es un descuento en la cuenta ANTES de elegir
 * cómo se paga, así que el carrito resta [premioEstimadoCents] de su total y efectivo, tarjeta
 * y pago dividido ven el mismo número. Al crear la venta manda lo que el servidor CONFIRMA
 * (`stampReward.discountAmount`), no este estimado — ver `totalACobrarCents`.
 */
@kotlinx.serialization.Serializable
data class PremioPorAplicar(
    val id: String,
    val etiqueta: String,
    val tipo: String?,
    val valor: Double?,
    /**
     * Tarjeta de sellos fase 1: lo que el premio regala (su producto o su categoría), congelado al nacer. `null` = un premio de antes
     * de la fase 1 o de un servidor viejo: «producto gratis» se estima como siempre, con lo más caro de la cuenta.
     */
    val partes: List<ParteDelPremio>? = null,
    /**
     * Ronda 1, C4: lo que el SERVIDOR dijo que descuenta el premio (el 409 del saldo de regalo), para el reintento. El premio SIGUE
     * siendo «producto gratis» con sus partes; este monto sólo vale mientras la cuenta sea la que el SERVIDOR calculó ([MontoDelServidor.huella]).
     */
    val montoDelServidor: MontoDelServidor? = null,
    /**
     * Fase 2 (hz:ca384958:D3): la versión del premio que leyó el escaneo (su `createdAt`; sólo cambia si el premio se vuelve a ganar).
     * Viaja en la venta sólo con un combo ([versionSiEsCombo]): si el SERVIDOR ve otra, contesta «El premio cambió: vuelve a leer la tarjeta».
     */
    val version: String? = null,
    /**
     * Fase 2 (hz:ca384958:D3): «Usar sin …». Los índices (en [partes]) de lo que el cliente decidió no llevarse. Sólo cuenta mientras
     * sea vigente ([eleccionVigente]); el carrito la borra en cuanto deja de serlo. No entra en [huellaDeLaCuenta] (r5 #9).
     */
    val sinPartes: List<Int> = emptyList(),
    /**
     * Codex r2 #4: el importe que enseñó la ventana de «Usar sin …» al confirmarse (centavos). Si la cuenta cambia y el premio ya
     * regalaría otro importe, la elección se borra y hay que volver a preguntar. `null` = sin elección (o de una versión anterior).
     */
    val montoSinPartesCents: Int? = null,
    /**
     * Codex r3 #2: la mercancía que cubría «Usar sin …» al confirmarse ([mercanciaDeLaCuenta]). Cualquier diferencia (otro producto
     * del mismo precio, otra cantidad) borra la elección. `null` = sin elección (o de una versión anterior).
     */
    val mercanciaSinPartes: String? = null,
)

/** `stampRewardVersion` de la venta: la versión, sólo si el premio es un combo (es la señal del SERVIDOR, r10 #9). */
fun PremioPorAplicar.versionSiEsCombo(): String? = version?.takeIf { esCombo(partes) }

/**
 * «Usar sin …» vale sólo si las partes que faltan AHORA son exactamente [PremioPorAplicar.sinPartes], queda al menos una cubierta y la
 * caja sabe el importe (sin promociones ni piezas en duda). Si no, no cuenta: se calcula con todas las partes.
 */
fun eleccionVigente(premio: PremioPorAplicar, items: List<CartItem>): Boolean {
    val partes = premio.partes ?: return false
    val sin = premio.sinPartes
    if (sin.isEmpty() || premio.tipo != "FREE_PRODUCT" || !esCombo(partes)) return false
    if (sin.toSet().size != sin.size || sin.size >= partes.size || items.any { it.promotionInstanceId != null }) return false
    val r = elegirPiezas(partes, items)
    return r.dudosas.isEmpty() && r.faltantes.sorted() == sin.sorted()
}

/** Las partes que el premio regala en esta cuenta: sin las de una elección «Usar sin …» vigente. */
fun partesQueRegala(premio: PremioPorAplicar, items: List<CartItem>): List<ParteDelPremio>? =
    premio.partes?.let { p -> if (eleccionVigente(premio, items)) p.filterIndexed { i, _ -> i !in premio.sinPartes } else p }

/**
 * Lo que «Usar sin …» dejaría fuera (índices), o `null` si no se ofrece: sólo un combo sin elección, con al menos una parte cubierta,
 * faltantes que la caja SABE y un importe que la caja sabe (sin promociones ni piezas en duda, r6 #9).
 */
fun partesQueSePuedenDejar(premio: PremioPorAplicar, items: List<CartItem>): List<Int>? {
    val partes = premio.partes ?: return null
    if (premio.tipo != "FREE_PRODUCT" || !esCombo(partes) || premio.sinPartes.isNotEmpty()) return null
    if (items.any { it.promotionInstanceId != null }) return null
    val r = elegirPiezas(partes, items)
    return r.faltantes.takeIf { r.dudosas.isEmpty() && it.isNotEmpty() && it.size < partes.size }
}

/** `stampRewardSkipParts` de la venta: la identidad de cada parte dejada fuera, sólo con una elección vigente (S5). */
fun partesQueSeSaltan(premio: PremioPorAplicar?, items: List<CartItem>): List<ParteQueSeSalta>? {
    if (premio == null || !eleccionVigente(premio, items)) return null
    return premio.sinPartes.sorted().map { i ->
        val parte = premio.partes!![i]
        if (parte.tipo == "PRODUCTO") ParteQueSeSalta(productId = parte.productId) else ParteQueSeSalta(categoryId = parte.categoryId)
    }
}

/** Una parte dejada fuera, como la reconoce el SERVIDOR: su producto o su categoría (exactamente uno). */
@kotlinx.serialization.Serializable
data class ParteQueSeSalta(val productId: String? = null, val categoryId: String? = null)

/** El monto del SERVIDOR (centavos) y la huella de la cuenta para la que lo calculó: si la venta se edita, deja de valer. */
@kotlinx.serialization.Serializable
data class MontoDelServidor(val cents: Int, val huella: String)

/**
 * Qué renglones, a qué precio y en qué cantidad tenía la cuenta, y cuánto quedaba por pagar tras sus descuentos ([baseCents]: el de
 * la cuenta y el cupón también): cualquier edición de la venta —quitar el cupón incluido— la cambia.
 */
/**
 * TODOS los renglones de la cuenta (producto o no: vales, importes, promociones, cortesías, peso): lo que cubre una elección «Usar sin
 * …» (Codex r3 #2). Codex r4 #2: también los que no son producto, así quitar un vale o una promoción ya no la devuelve.
 */
fun mercanciaDeLaCuenta(items: List<CartItem>): String = items.joinToString("|") { item ->
    val tipo = (item.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId ?: item.type::class.simpleName
    val modificadores = item.selectedModifiers.joinToString(";") { it.modifierId } // Codex r5 #2: también uno de $0
    "${item.id},$tipo,${item.quantity},${item.weightKg},${item.locked},${item.promotionInstanceId},${item.isCortesia},$modificadores"
}

fun huellaDeLaCuenta(items: List<CartItem>, baseCents: Int): String = items.joinToString("|") {
    listOf(
        it.id, (it.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId.orEmpty(), it.unitPrice, it.quantity,
        it.totalPrice, it.isCortesia, it.weightKg, it.promotionInstanceId.orEmpty(),
    ).joinToString(",")
} + "#base=$baseCents"

/** [pesos] = lo que dijo el SERVIDOR (`details.discount`), válido para ESTA cuenta ([items] y su [baseCents]). Conserva el tipo del premio. */
fun PremioPorAplicar.conMontoDelServidor(pesos: Double, items: List<CartItem>, baseCents: Int): PremioPorAplicar =
    copy(montoDelServidor = MontoDelServidor(cents = (pesos * 100).roundToInt(), huella = huellaDeLaCuenta(items, baseCents)))

private fun PremioPorAplicar.montoVigente(items: List<CartItem>, baseCents: Int): Int? =
    montoDelServidor?.takeIf { it.huella == huellaDeLaCuenta(items, baseCents) }?.cents

fun ScannedReward.comoPremioPorAplicar(): PremioPorAplicar =
    PremioPorAplicar(id = id, etiqueta = rewardLabel, tipo = rewardType, valor = rewardValue, partes = parts, version = version)

/** Qué ve la caja del premio en ESTA cuenta (ronda 1, C6): lo que SABE que falta, lo que sólo el SERVIDOR puede confirmar, o nada. */
private class LecturaDelPremio(val partes: List<ParteDelPremio>, val faltantes: List<Int>, val enDuda: Boolean)

/**
 * `null` = nada que leer: no es un «producto gratis» con partes. Primero QUÉ PARTES CABEN (decide las faltantes y `premioAplica`),
 * siempre, también con el monto del SERVIDOR vigente; después si el IMPORTE queda en duda (r3 #7).
 */
private fun leerPremio(premio: PremioPorAplicar, items: List<CartItem>, baseCents: Int): LecturaDelPremio? {
    if (premio.tipo != "FREE_PRODUCT") return null
    val partes = partesQueRegala(premio, items)?.takeIf { it.isNotEmpty() } ?: return null
    if (!esCombo(partes) && items.any { it.promotionInstanceId != null }) return leerPremioDeUnaParteConPromocion(premio, partes, items, baseCents)
    val r = elegirPiezas(partes, items)
    val enDuda = if (items.none { it.promotionInstanceId != null }) {
        r.dudosas.isNotEmpty()
    } else {
        // Con promociones el precio de cada línea ya viene repartido: el IMPORTE no se calcula (ver `premioEstimadoCents`). Pero las
        // UNIDADES sí se cuentan: un producto exacto sin unidades que alcancen falta, aunque haya una promoción. Lo que sólo cabe con
        // una línea de la promoción, o una categoría, queda por confirmar (ronda 2, D4).
        val sueltas = elegirPiezas(partes, items.filter { it.promotionInstanceId == null })
        r.dudosas.isNotEmpty() || partes.any { it.tipo != "PRODUCTO" } || sueltas.faltantes.size > r.faltantes.size
    }
    val faltantes = r.faltantes.filter { partes[it].tipo == "PRODUCTO" || items.none { i -> i.promotionInstanceId != null } }
    // El monto que el SERVIDOR calculó para ESTA cuenta ya no está en duda; lo que falta, sí se sigue diciendo.
    return LecturaDelPremio(partes, faltantes, enDuda && premio.montoVigente(items, baseCents) == null)
}

/**
 * Codex r1 #4: un premio de una parte con una promoción en la cuenta, exactamente como la fase 1. El precio de una línea de promoción
 * viene repartido (puede redondear a $0 por pieza aunque la línea cobre un centavo): sólo se afirma que falta un producto exacto que
 * ningún renglón trae; uno que está fuera de la promoción es una pieza segura; lo demás lo confirma el SERVIDOR.
 */
private fun leerPremioDeUnaParteConPromocion(
    premio: PremioPorAplicar, partes: List<ParteDelPremio>, items: List<CartItem>, baseCents: Int,
): LecturaDelPremio {
    fun productoDe(i: CartItem) = (i.type as? com.avoqado.pos.pos.data.model.CartItemType.ProductItem)?.productId
    val seguros = partes.indices.filter { i -> partes[i].tipo == "PRODUCTO" && items.none { productoDe(it) == partes[i].productId } }
    val enDuda = partes.indices.any { i ->
        i !in seguros && !(partes[i].tipo == "PRODUCTO" && partes[i].productId != null && items.any {
            productoDe(it) == partes[i].productId && it.promotionInstanceId == null && !it.isCortesia && it.weightKg == null && it.totalPrice > 0
        })
    }
    return LecturaDelPremio(partes, seguros, enDuda && premio.montoVigente(items, baseCents) == null)
}

/**
 * Lo que la caja SABE que le falta a la cuenta para usar el premio: «Agrega Cafés para usar el premio». null = nada que agregar, o
 * la caja no puede afirmarlo (foto omitida, un producto sin categoría, una promoción con una categoría): ahí el premio viaja y decide
 * el SERVIDOR. Sólo un «producto gratis» con partes tiene qué faltarle.
 */
fun queFaltaAlPremio(premio: PremioPorAplicar, items: List<CartItem>, baseCents: Int): String? =
    leerPremio(premio, items, baseCents)?.let { textoDeFaltantes(it.partes, it.faltantes) }?.takeIf { it.isNotEmpty() }

/** Las partes que la caja SABE que faltan (las de «Agrega …»), para ofrecer «Agregar {producto}» por cada una. */
fun partesQueFaltan(premio: PremioPorAplicar, items: List<CartItem>, baseCents: Int): List<ParteDelPremio> =
    leerPremio(premio, items, baseCents)?.let { l -> l.faltantes.map { l.partes[it] } }.orEmpty()

/** Ronda 1, C6: ¿el premio aplica a esta cuenta, le falta su producto, o sólo el SERVIDOR puede confirmarlo? */
enum class EstadoDelPremio { APLICA, POR_CONFIRMAR, FALTA }

fun estadoDelPremio(premio: PremioPorAplicar, items: List<CartItem>, baseCents: Int): EstadoDelPremio {
    val lectura = leerPremio(premio, items, baseCents) ?: return EstadoDelPremio.APLICA
    return when {
        lectura.faltantes.isNotEmpty() -> EstadoDelPremio.FALTA
        lectura.enDuda -> EstadoDelPremio.POR_CONFIRMAR
        else -> EstadoDelPremio.APLICA
    }
}

/**
 * El premio que ofrece el escaneo de la tarjeta, del más viejo al más nuevo: el primero que APLICA a la cuenta de ahora; si no hay,
 * el primero POR CONFIRMAR; y nunca antes uno al que le falta su producto. Si todos faltan —se escanea antes de agregar productos—, el
 * más viejo, y la caja le dice qué agregar. 🔴 Un premio con partes ilegibles no se ofrece ni se estima como «lo más caro»: el canje lo
 * rechazaría (`STAMP_REWARD_PARTS_UNREADABLE`).
 */
fun premioParaOfrecer(premios: List<ScannedReward>, items: List<CartItem>): ScannedReward? {
    val legibles = premios.filterNot { it.ilegible }
    // Los premios del escaneo son recién leídos (sin `montoDelServidor`): la base de la cuenta no cambia su estado.
    val estados = legibles.map { it to estadoDelPremio(it.comoPremioPorAplicar(), items, baseCents = 0) }
    return estados.firstOrNull { it.second == EstadoDelPremio.APLICA }?.first
        ?: estados.firstOrNull { it.second == EstadoDelPremio.POR_CONFIRMAR }?.first
        ?: legibles.firstOrNull()
}

/**
 * Cuánto baja la cuenta [premio] — ESTIMADO con la regla del servidor (`calcularDescuento` de
 * `avoqado-server/src/services/wallet/redeemStampReward.service.ts`). Si cambias una, cambia
 * la otra (y la de iOS, `PremioPorAplicar.swift`).
 *
 * [baseCents] es la cuenta ya descontada (subtotal − descuentos), igual que en el servidor.
 */
/**
 * El renglón al que el SERVIDOR le regala el «producto gratis» y cuánto (`redeemStampReward.calcularDescuento`): UNA pieza del
 * que más le regala al cliente, sin pasar de lo que ese renglón cobra (su neto); empate ⇒ el de mayor precio. D10 (27-oct,
 * Codex r1 #2): antes se tomaba el `unitPrice` más alto aunque su renglón cobrara menos (un descuento propio).
 */
fun renglonDelProductoGratis(items: List<CartItem>): Pair<String, Int>? =
    items.map { Triple(it.id, it.unitPrice, minOf(it.unitPrice, it.totalPrice.coerceAtLeast(0))) }
        .filter { it.third > 0 }
        .sortedWith(compareByDescending<Triple<String, Int, Int>> { it.third }.thenByDescending { it.second })
        .firstOrNull()?.let { it.first to it.third }

/**
 * D10 (Codex r2 #1): dos renglones empatan como «producto gratis» (mismo regalo y mismo precio). El SERVIDOR desempata por
 * el id de SU renglón, que la tablet no conoce antes de crear la orden: no se puede saber a cuál le tocará.
 */
fun productoGratisEmpatado(items: List<CartItem>): Boolean {
    val (id, premio) = renglonDelProductoGratis(items) ?: return false
    val precio = items.first { it.id == id }.unitPrice
    return items.count { it.id != id && it.unitPrice == precio && minOf(it.unitPrice, it.totalPrice.coerceAtLeast(0)) == premio } > 0
}

fun premioEstimadoCents(premio: PremioPorAplicar, items: List<CartItem>, baseCents: Int): Int {
    if (baseCents <= 0) return 0
    // El 409 del saldo de regalo dijo cuánto descuenta AHORA, para esta misma cuenta, descuentos incluidos (ronda 1 C4; ronda 2 D3:
    // de CUALQUIER tipo de premio, conservando el suyo).
    premio.montoVigente(items, baseCents)?.let { return it.coerceIn(0, baseCents) }
    val valor = premio.valor
    val bruto = when (premio.tipo) {
        "FIXED_AMOUNT" -> valor?.let { (it * 100).roundToInt() } ?: 0
        // 🔴 El porcentaje es de la CUENTA: tratar el 10 como pesos cobra de menos en una cuenta
        // grande y de más en una chica.
        "PERCENTAGE" -> valor?.let { (baseCents * it / 100.0).roundToInt() } ?: 0
        // Con PARTES (fase 1), la pieza que cubre SU producto o categoría; sin ellas, el artículo MÁS CARO (decisión D10, como
        // Square), por su precio unitario — el mismo `unitPrice` que el servidor lee de cada línea.
        // 🔴 Con promociones en la cuenta NO se estima: una línea de promoción guarda su precio ya
        // repartido y el servidor usa el de lista (2 cafés de $50 en 2×1: $25 contra $50). Lo
        // calcula el servidor al cobrar. Y con una parte sin pieza (o que la caja no puede ver) tampoco: si falta, el premio ni
        // viaja (`CartState.premioAplica`); si está en duda, «Se calcula al cobrar».
        "FREE_PRODUCT" -> when {
            items.any { it.promotionInstanceId != null } -> 0
            premio.partes.isNullOrEmpty() -> renglonDelProductoGratis(items)?.second ?: 0
            else -> elegirPiezas(partesQueRegala(premio, items)!!, items).let { if (it.faltantes.isEmpty() && it.dudosas.isEmpty()) it.totalCents else 0 }
        }
        // Un tipo que esta versión no conoce: no se inventa un descuento. El servidor lo
        // confirma al cobrar y ese número manda.
        else -> 0
    }
    // 🔴 Tope contra la cuenta, como el servidor: sin él la cuenta quedaría en negativo.
    return bruto.coerceIn(0, baseCents)
}
