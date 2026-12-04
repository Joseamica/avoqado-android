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
)

fun ScannedReward.comoPremioPorAplicar(): PremioPorAplicar =
    PremioPorAplicar(id = id, etiqueta = rewardLabel, tipo = rewardType, valor = rewardValue, partes = parts)

/**
 * Lo que la caja SABE que le falta a la cuenta para usar el premio: «Agrega Cafés para usar el premio». null = nada que agregar, o
 * la caja no puede afirmarlo (foto omitida, un producto sin categoría, una promoción en la cuenta): ahí el premio viaja y decide el
 * SERVIDOR. Sólo un «producto gratis» con partes tiene qué faltarle.
 */
fun queFaltaAlPremio(premio: PremioPorAplicar, items: List<CartItem>): String? {
    if (premio.tipo != "FREE_PRODUCT") return null
    val partes = premio.partes?.takeIf { it.isNotEmpty() } ?: return null
    // Con promociones en la cuenta el precio de cada línea ya viene repartido: tampoco se estima (ver `premioEstimadoCents`).
    if (items.any { it.promotionInstanceId != null }) return null
    return textoDeFaltantes(partes, elegirPiezas(partes, items).faltantes).takeIf { it.isNotEmpty() }
}

/**
 * El premio que ofrece el escaneo de la tarjeta: el primero (del más viejo al más nuevo) que aplica a la cuenta de ahora; si
 * ninguno aplica —se escanea antes de agregar productos—, el más viejo, y la caja le dice qué agregar. 🔴 Un premio con partes
 * ilegibles no se ofrece ni se estima como «lo más caro»: el canje lo rechazaría (`STAMP_REWARD_PARTS_UNREADABLE`).
 */
fun premioParaOfrecer(premios: List<ScannedReward>, items: List<CartItem>): ScannedReward? {
    val legibles = premios.filter { it.partsUnreadable != true }
    return legibles.firstOrNull { queFaltaAlPremio(it.comoPremioPorAplicar(), items) == null } ?: legibles.firstOrNull()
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
            else -> elegirPiezas(premio.partes, items).let { if (it.faltantes.isEmpty() && it.dudosas.isEmpty()) it.totalCents else 0 }
        }
        // Un tipo que esta versión no conoce: no se inventa un descuento. El servidor lo
        // confirma al cobrar y ese número manda.
        else -> 0
    }
    // 🔴 Tope contra la cuenta, como el servidor: sin él la cuenta quedaría en negativo.
    return bruto.coerceIn(0, baseCents)
}
