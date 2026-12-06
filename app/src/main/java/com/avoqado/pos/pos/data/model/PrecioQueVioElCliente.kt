package com.avoqado.pos.pos.data.model

import com.avoqado.pos.core.util.formatMoneyFromCents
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
 * Corrige `unitPrice` SÓLO de la línea de producto que el servidor nombró (`id == externalId`); todo lo demás queda intacto.
 * 🔴 Por identidad de línea, nunca por `productId`: el mismo producto puede ir en dos líneas con precios mostrados distintos.
 */
fun aplicarCambiosDePrecio(items: List<CartItem>, cambios: List<CambioDePrecio>): List<CartItem> = items.map { item ->
    if (item.type !is CartItemType.ProductItem) return@map item
    val cambio = cambios.firstOrNull { it.externalId == item.id } ?: return@map item
    item.copy(unitPrice = cambio.unitPriceCents)
}

/**
 * El aviso al cajero: un renglón por producto y precio distintos, luego el cambio y el total nuevo si aplican. El cambio va en los dos
 * sentidos (redondeo de efectivo, r10 #3): [cambioDeMasCents] > 0 «Devuelve $X más de cambio»; < 0, con [cambioCorrectoCents], «El
 * cambio correcto es $Y: diste $X de más».
 */
fun avisoDeCambioDePrecio(cambios: List<CambioDePrecio>, totalNuevoCents: Int? = null, cambioDeMasCents: Int = 0, cambioCorrectoCents: Int? = null): String {
    val renglones = cambios.distinctBy { it.productId to it.unitPriceCents }.map { c ->
        val verbo = if (c.unitPriceCents < c.displayedUnitPriceCents) "bajó" else "cambió"
        "${c.productName} $verbo de precio: ahora cuesta ${formatMoneyFromCents(c.unitPriceCents)}."
    }.toMutableList()
    if (cambioDeMasCents > 0) renglones += "Devuelve ${formatMoneyFromCents(cambioDeMasCents)} más de cambio."
    if (cambioDeMasCents < 0 && cambioCorrectoCents != null) {
        renglones += "El cambio correcto es ${formatMoneyFromCents(cambioCorrectoCents)}: diste ${formatMoneyFromCents(-cambioDeMasCents)} de más."
    }
    totalNuevoCents?.let { renglones += "Total nuevo: ${formatMoneyFromCents(it)}." }
    return renglones.joinToString("\n")
}

/**
 * Junta las correcciones de UNA venta (p. ej. un 409 y luego el 201 del reintento): una entrada por `externalId`, con el ÚLTIMO
 * precio cobrado y el PRIMER precio mostrado —el que vio el cajero; el intermedio nunca lo vio—. Los cambios sin `externalId`
 * no se correlacionan y se suman tal cual. Igual que `acumular` de iOS.
 */
fun acumularCambiosDePrecio(acumulados: List<CambioDePrecio>, nuevos: List<CambioDePrecio>): List<CambioDePrecio> =
    nuevos.fold(acumulados) { lista, c ->
        val i = c.externalId?.let { id -> lista.indexOfFirst { it.externalId == id } } ?: -1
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
        fun huella(item: CartItem): String =
            with(item) { "$quantity|$unitPrice|$priceAdjustment|$itemDiscountId|$weightKg|$isCortesia" }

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
    val amountDueCents: Int,
    val premioAplicado: Boolean,
    val premioCents: Int?,
    val motivoDelPremio: String?,
    val descuentos: List<DescuentoVigente>,
    val cambiosDePrecio: List<CambioDePrecio>,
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

/** D7 B: el renglón del premio en el aviso: cambió su monto o ya no aplica. null = el premio quedó igual. */
fun lineaDelPremio(etiqueta: String?, antesCents: Int, total: TotalCambiado): String? = when {
    !total.premioAplicado -> "No se aplicó el premio: ${total.motivoDelPremio?.trim()?.trimEnd('.') ?: "ya no aplica a esta venta"}."
    total.premioCents != null && total.premioCents != antesCents ->
        "El premio ${etiqueta ?: ""}".trimEnd() + " ahora descuenta ${formatMoneyFromCents(total.premioCents)}."
    else -> null
}

/**
 * D7 B: el aviso tras el 409 `ORDER_TOTAL_CHANGED`: los precios, los descuentos y el premio que cambiaron, y siempre «Total nuevo». Si no
 * hay nada que nombrar (centavos de un combo, un descuento de cuenta), «El total cambió.».
 */
fun avisoDelTotalNuevo(cambiosDePrecio: List<CambioDePrecio>, descuentosCambiados: List<String>, lineaDelPremio: String?, totalNuevoCents: Int): String {
    val renglones = mutableListOf<String>()
    cambiosDePrecio.filter { it.displayedUnitPriceCents != it.unitPriceCents }.takeIf { it.isNotEmpty() }
        ?.let { renglones += avisoDeCambioDePrecio(it) }
    when (descuentosCambiados.size) {
        0 -> Unit
        1 -> renglones += "El descuento de ${descuentosCambiados[0]} cambió."
        else -> renglones += "Cambiaron los descuentos de ${descuentosCambiados.dropLast(1).joinToString(", ")} y ${descuentosCambiados.last()}."
    }
    lineaDelPremio?.let { renglones += it }
    if (renglones.isEmpty()) renglones += "El total cambió."
    renglones += "Total nuevo: ${formatMoneyFromCents(totalNuevoCents)}."
    return renglones.joinToString("\n")
}

