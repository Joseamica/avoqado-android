package com.avoqado.pos.loyalty.data

import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import kotlinx.serialization.Serializable

/**
 * Tarjeta de sellos, fase 1 (hz:ca384958:D2): la PARTE que regala un premio y la pieza de la cuenta que la cubre.
 *
 * 🔴 DINERO. Es el espejo, caso por caso, de `avoqado-server/src/services/wallet/partesDelPremio.ts` (`elegirPiezas`): el SERVIDOR
 * canjea el premio con esa misma regla y, con la marca `stampRewardPartsAware`, EXIGE el monto que esta caja descontó. Si cambias una,
 * cambia la otra (y la de iOS, `PremioPorAplicar.swift`, cuando le toque: `docs/proyectos/ios-por-hacer.md`).
 *
 * Módulo PURO: sin red, sin reloj, sin Android.
 */

/** Una parte del premio, tal como la manda el escaneo (`rewardsToClaim[].parts`). */
@Serializable
data class ParteDelPremio(
    /**
     * `PRODUCTO` · `CATEGORIA`. Un tipo que esta versión no conoce no se afirma ni se niega: lo decide el SERVIDOR.
     * 🔴 Con default a propósito (ronda 1, C8): una parte mal formada no puede tumbar la lectura de TODO el escaneo; el premio que
     * la trae se trata como ilegible ([legible]) y los demás siguen.
     */
    val tipo: String = "",
    val productId: String? = null,
    val categoryId: String? = null,
    val nombre: String = "",
    /**
     * La foto de la categoría al nacer el premio: un producto que se movió de categoría después sigue contando.
     * 🔴 `null` = el servidor la OMITIÓ (pasó de 500 productos) y NO es lo mismo que `[]`: la caja no puede decir que falta la pieza.
     */
    val productIds: List<String>? = null,
) {
    /** El SERVIDOR siempre manda `tipo` y `nombre`; sin ellos la parte no se puede ni leer ni nombrar al decirle a la cajera qué agregar. */
    val legible: Boolean get() = tipo.isNotBlank() && nombre.isNotBlank()
}

/** Qué da sello (`earnRule` del escaneo). Sin las dos primeras listas no hay regla: toda venta con cliente suma. */
@Serializable
data class ReglaDeSello(
    val productIds: List<String> = emptyList(),
    val categoryIds: List<String> = emptyList(),
    /** La foto de los productos de esas categorías al guardar la regla. 🔴 `null` = pasó de 500: la caja no puede decir «no suma». */
    val categoryProductIds: List<String>? = null,
)

/** Qué renglón (su [CartItem.id]) cubre la parte [parte] (índice en la lista de partes) y cuántos centavos. */
data class PiezaDelPremio(val parte: Int, val renglonId: String, val centavos: Int)

/**
 * [faltantes] = partes sin pieza que la caja SABE que no están en la cuenta. [dudosas] = partes sin pieza que la caja NO puede
 * afirmar que falten (la foto omitida, un renglón sin categoría en la caja, un tipo nuevo): ahí manda el premio y decide el
 * SERVIDOR. Las dos listas nunca comparten un índice.
 */
data class ResultadoDePiezas(
    val piezas: List<PiezaDelPremio>,
    val faltantes: List<Int>,
    val dudosas: List<Int> = emptyList(),
    /**
     * Ronda 2, D5: por parte, TODOS los renglones que empatan para ser la pieza (mismos centavos y mismo precio unitario), con el elegido
     * primero. El SERVIDOR desempata por el id de SU renglón, que la caja no conoce: cualquiera de ellos pudo ser el regalo.
     */
    val empates: Map<Int, List<String>> = emptyMap(),
) {
    val totalCents: Int get() = piezas.sumOf { it.centavos }
}

/**
 * ¿El premio es un combo (fase 2, hz:ca384958:D3)? Más de una parte. El combo NO se calcula aquí: lo cotiza el SERVIDOR
 * (`CotizacionDelCombo`). Una sola parte se comporta exactamente como en la fase 1.
 */
fun esCombo(partes: List<ParteDelPremio>?): Boolean = (partes?.size ?: 0) > 1

/** Un renglón de la cuenta como lo lee la regla: sólo los productos del catálogo pueden regalarse. */
private class RenglonParaPartes(
    val id: String,
    val productId: String,
    /** La categoría con que la caja agregó el producto. `null` = la caja no la sabe. */
    val categoryId: String?,
    val unitPriceCents: Int,
    /** Unidades regalables: las líneas que se venden por peso no se regalan por pieza (0). */
    val cantidad: Int,
    /** Lo que el renglón TODAVÍA cobra, en total: un descuento de la línea la baja; una cortesía la deja en 0. */
    val capacidadCents: Int,
)

private fun CartItem.comoRenglonParaPartes(): RenglonParaPartes? {
    val productId = (type as? CartItemType.ProductItem)?.productId ?: return null
    return RenglonParaPartes(
        id = id,
        productId = productId,
        categoryId = categoryId,
        unitPriceCents = unitPrice,
        cantidad = if (weightKg != null) 0 else quantity,
        capacidadCents = if (isCortesia) 0 else minOf(unitPrice * quantity, totalPrice.coerceAtLeast(0)),
    )
}

/**
 * Para cada parte, en orden, elige UNA pieza de la cuenta: entre los renglones que coinciden y aún tienen una unidad libre, el de
 * mayor `min(precio unitario, lo que aún cobra)` mayor a 0; empate: mayor precio unitario y luego `id` menor. Consume esa unidad y
 * esos centavos (una parte siguiente ya no los ve). Sin pieza ⇒ la parte va en [ResultadoDePiezas.faltantes] (o en
 * [ResultadoDePiezas.dudosas] si la caja no puede afirmarlo) y el premio no se estima.
 *
 * Coincidencia: PRODUCTO = el mismo `productId`; CATEGORIA = la categoría del renglón, o su producto está en la foto. Una cortesía
 * (capacidad 0) y una línea por peso no cuentan.
 */
fun elegirPiezas(partes: List<ParteDelPremio>, items: List<CartItem>): ResultadoDePiezas {
    val renglones = items.mapNotNull { it.comoRenglonParaPartes() }
    val unidadesUsadas = mutableMapOf<String, Int>()
    val centavosUsados = mutableMapOf<String, Int>()
    val piezas = mutableListOf<PiezaDelPremio>()
    val faltantes = mutableListOf<Int>()
    val dudosas = mutableListOf<Int>()
    val empates = mutableMapOf<Int, List<String>>()

    partes.forEachIndexed { indice, parte ->
        if (parte.tipo != "PRODUCTO" && parte.tipo != "CATEGORIA") {
            dudosas += indice
            return@forEachIndexed
        }
        // 🔴 Ronda 1, C5: con la foto de la categoría OMITIDA, el SERVIDOR puede ver otro candidato (quizá más caro) que la caja no ve.
        // Una pieza local nunca es definitiva: estimarla daría un «monto cambiado». La parte queda en duda y decide el SERVIDOR.
        if (parte.tipo == "CATEGORIA" && parte.productIds == null) {
            dudosas += indice
            return@forEachIndexed
        }
        val enLaFoto = parte.productIds?.toSet()
        fun coincide(r: RenglonParaPartes): Boolean =
            if (parte.tipo == "PRODUCTO") parte.productId != null && r.productId == parte.productId
            else (parte.categoryId != null && r.categoryId == parte.categoryId) || (enLaFoto != null && r.productId in enLaFoto)

        var mejor: RenglonParaPartes? = null
        var mejorCentavos = 0
        var haySinCategoria = false
        for (r in renglones) {
            if (r.cantidad - (unidadesUsadas[r.id] ?: 0) < 1) continue
            val centavos = minOf(r.unitPriceCents, r.capacidadCents - (centavosUsados[r.id] ?: 0))
            if (centavos <= 0) continue
            if (!coincide(r)) {
                // Un producto cuya categoría la caja no sabe podría ser de la categoría del premio para el SERVIDOR.
                if (parte.tipo == "CATEGORIA" && r.categoryId == null) haySinCategoria = true
                continue
            }
            val actual = mejor
            if (actual == null || centavos > mejorCentavos ||
                (centavos == mejorCentavos && (r.unitPriceCents > actual.unitPriceCents ||
                    (r.unitPriceCents == actual.unitPriceCents && r.id < actual.id)))
            ) {
                mejor = r
                mejorCentavos = centavos
            }
        }

        if (mejor == null) {
            // Sólo una categoría puede tener algo que la caja no ve; un producto exacto se encuentra o no.
            if (haySinCategoria) dudosas += indice else faltantes += indice
            return@forEachIndexed
        }
        val elegido: RenglonParaPartes = mejor
        val iguales = renglones.filter { r ->
            r.id != elegido.id && coincide(r) && r.cantidad - (unidadesUsadas[r.id] ?: 0) >= 1 && r.unitPriceCents == elegido.unitPriceCents &&
                minOf(r.unitPriceCents, r.capacidadCents - (centavosUsados[r.id] ?: 0)) == mejorCentavos
        }
        if (iguales.isNotEmpty()) empates[indice] = listOf(elegido.id) + iguales.map { it.id }
        unidadesUsadas[mejor.id] = (unidadesUsadas[mejor.id] ?: 0) + 1
        centavosUsados[mejor.id] = (centavosUsados[mejor.id] ?: 0) + mejorCentavos
        piezas += PiezaDelPremio(parte = indice, renglonId = mejor.id, centavos = mejorCentavos)
    }
    return ResultadoDePiezas(piezas, faltantes, dudosas, empates)
}

/** «Agrega Cafés para usar el premio». Con varias partes: «Agrega Café y Pan…» / «Agrega A, B y C…». Nada que agregar ⇒ ''. */
fun textoDeFaltantes(partes: List<ParteDelPremio>, faltantes: List<Int>): String {
    val lista = unirNombres(faltantes.mapNotNull { partes.getOrNull(it)?.nombre })
    if (lista.isEmpty()) return ""
    return "Agrega $lista para usar el premio"
}

/** «Café», «Café y Pan», «A, B y C». */
fun unirNombres(nombres: List<String>): String =
    if (nombres.size <= 1) nombres.firstOrNull().orEmpty() else nombres.dropLast(1).joinToString(", ") + " y " + nombres.last()

/**
 * ¿Esta venta da sello? Espejo de `ventaCalificaParaSello` del SERVIDOR, con una diferencia a propósito: la caja sólo dice NO cuando
 * lo SABE. Sin regla (o vacía), sí. Con regla, sí si algún renglón que cobra algo coincide por producto, por categoría o por la foto.
 * Una cuenta vacía no se decide (se escanea antes de agregar productos), y lo que la caja no puede ver —la foto omitida o un producto
 * sin categoría— tampoco se niega: el aviso queda como siempre y el SERVIDOR decide al sellar.
 */
fun ventaCalifica(regla: ReglaDeSello?, items: List<CartItem>): Boolean {
    if (regla == null || (regla.productIds.isEmpty() && regla.categoryIds.isEmpty()) || items.isEmpty()) return true
    val foto = regla.categoryProductIds?.toSet()
    var algoQueNoVe = foto == null
    for (item in items) {
        val productId = (item.type as? CartItemType.ProductItem)?.productId ?: continue
        if (item.isCortesia || item.totalPrice <= 0) continue
        if (productId in regla.productIds || (item.categoryId != null && item.categoryId in regla.categoryIds) ||
            (foto != null && productId in foto)
        ) return true
        if (item.categoryId == null) algoQueNoVe = true
    }
    return algoQueNoVe
}

/**
 * hz:797e1cc9:D4: ¿la cuenta ya no cobra nada? Con renglones y su total a cobrar (sin propina) en $0 o menos, el SERVIDOR no la sella
 * (D3, `ventaCalificaParaSello`), haya o no regla: la caja no promete el sello. Sin renglones todavía no hay venta que decidir.
 */
fun noCobraNada(items: List<CartItem>, totalCents: Int): Boolean = items.isNotEmpty() && totalCents <= 0

/**
 * hz:797e1cc9:D4 (Codex r5 #4): el renglón del sello de una venta de mostrador encolada sin red. [totalCents] y [premioCents] son los del
 * carrito (el total ya le resta el premio ESTIMADO); [premioConfirmadoCents], lo que el SERVIDOR confirmó del premio al crear la orden
 * (0 = lo rechazó; null = no se sabe o no había). «No suma» sólo si la cuenta no cobra nada sin contar un premio que el SERVIDOR no
 * confirmó; si sólo ese premio la dejaba en $0 (pudo rechazarlo y la caja cobró el importe), no se dice nada: al sincronizar se pinta lo
 * que diga el SERVIDOR.
 */
fun renglonDelSelloSinRed(
    items: List<CartItem>,
    totalCents: Int,
    premioCents: Int,
    premioConfirmadoCents: Int?,
    cobradoCents: Int,
): com.avoqado.pos.loyalty.domain.RenglonDelSello? = when {
    // r6 #2: [cobradoCents] es lo que de verdad se encoló (el SERVIDOR pudo ajustar el precio al crear la orden). Si carrito y cobro no
    // dicen lo mismo, no se afirma nada.
    noCobraNada(items, totalCents + premioCents - (premioConfirmadoCents ?: 0)) && cobradoCents <= 0 ->
        com.avoqado.pos.loyalty.domain.RenglonDelSello.NO_SUMA_SELLO
    !noCobraNada(items, totalCents) && cobradoCents > 0 -> com.avoqado.pos.loyalty.domain.RenglonDelSello.SE_SUMA_AL_SINCRONIZAR
    else -> null
}

/**
 * hz:797e1cc9:D4: la frase «esta compra …» del aviso del escaneo y del «Ver» del premio; `null` = no se dice nada del sello.
 * [premio] es el que se ofrece «Aplicar» (o null); el ya aplicado lo trae [cart].
 * - Una cuenta que ya no cobra nada no suma sello (SERVIDOR, D3), también con un combo (Codex r1 #1).
 * - Con un combo que no la deja en $0, lo que regala lo sabe el SERVIDOR al cobrar: no se dice nada (rumbo A).
 * - «Aplicar» quita el descuento de la clienta (D2: nunca suman): con un premio que se ofrece, ese descuento no cuenta (Codex r1 #2).
 * - El premio ya aplicado es un ESTIMADO: lo canjea el SERVIDOR al cobrar y pudo cambiar (otra caja lo usó, un reembolso lo canceló o volvió
 *   con otra versión). El «no suma» sale sólo de lo que la cuenta ya no cobra SIN ese premio; si el premio la puede dejar en $0, no se dice
 *   nada (Codex r1 #3, r2 #1, r3 #1 y r4 #1: comparar con la lectura abría un caso nuevo en cada ronda; callar nunca es falso).
 * - Codex r5: lo mismo cuando la respuesta depende de algo que la caja no decide. Si el premio aplicado, junto con lo demás, deja la
 *   cuenta en $0 (#1, #2), o si el $0 viene del descuento de la clienta y el premio que se ofrece lo reemplazaría al «Aplicar» (#3),
 *   no se dice nada.
 */
fun estaCompraAlEscanear(
    pronostico: StampThisSale?,
    regla: ReglaDeSello?,
    cart: com.avoqado.pos.pos.presentation.cart.CartState,
    premio: PremioPorAplicar?,
    conCombo: Boolean,
): String? {
    val enCero = noCobraNada(cart.items, cart.totalCents + cart.stampRewardCents)
    if (!enCero && noCobraNada(cart.items, cart.totalCents)) return null
    val sinElDeLaClienta = premio != null && cart.descuentoEsDelCliente
    // r6 #3: sólo si es ESE descuento el que la deja en $0 (una cortesía ya la deja en $0 con o sin él).
    if (enCero && sinElDeLaClienta && !noCobraNada(cart.items, cart.totalCents + cart.stampRewardCents + cart.orderDiscountCents)) return null
    if (conCombo && !enCero) return null
    val descuento = cart.orderDiscount.takeUnless { sinElDeLaClienta }
    val descuentoCents = if (sinElDeLaClienta) 0 else cart.orderDiscountCents
    // r6 #1: el ofrecido y el aplicado, cada uno: la CAJERA puede cerrar la ventana y quedarse con el aplicado.
    val sinSello = !conCombo && listOfNotNull(premio, cart.pendingStampReward).distinct()
        .ifEmpty { listOf(null) }
        .any { puedeDejarSinSello(regla, cart.items, it, descuento, descuentoCents) }
    return com.avoqado.pos.loyalty.domain.TextosDelSello.estaCompra(
        pronostico, califica = ventaCalifica(regla, cart.items) && !enCero, puedeQuedarSinSello = sinSello,
    )
}

/**
 * Ronda 1, C7: ¿el premio (o un descuento de la cuenta) puede dejar en $0 TODOS los renglones que dan sello? Entonces el SERVIDOR dirá
 * «Esta compra no suma sello» al cerrar y el escaneo no debe prometer «le suma otro». La caja sólo avisa por lo que SABE que puede pasar
 * (cota conservadora: avisar de más sólo calla una promesa; callarla de menos promete un sello que no llega):
 *  - un «producto gratis» regala UNA pieza: si esa pieza (o, si no se sabe cuál, cualquiera de una sola unidad) es lo único que da
 *    sello, lo deja en $0;
 *  - un descuento de la cuenta que cubre todo, o uno dirigido a todo lo que da sello.
 * Sin regla de qué da sello, «lo que da sello» es todo lo que cobra: desde hz:797e1cc9:D4 el SERVIDOR (D3) no sella una venta que
 * no cobra nada, haya o no regla. Una cuenta con renglones que ya no cobra nada, o que el premio y el descuento pueden dejar en $0, `true`
 * (r9: antes de mirar la regla); una cuenta vacía o, con regla, sin renglón que dé sello, `false` (eso lo dice `ventaCalifica`).
 */
fun puedeDejarSinSello(
    regla: ReglaDeSello?,
    items: List<CartItem>,
    premioOfrecido: PremioPorAplicar?,
    descuento: com.avoqado.pos.pos.data.model.Discount?,
    descuentoCents: Int,
): Boolean {
    if (items.isNotEmpty() && items.none { !it.isCortesia && it.totalPrice > 0 }) return true
    // Codex D4 r1 #2: el carrito sólo resta el premio si lleva un producto (`CartState.premioAplica`); «Otro importe» o un vale no.
    val premio = premioOfrecido?.takeIf { items.any { it.type is CartItemType.ProductItem } }

    val escenarios = if (premio?.tipo == "FREE_PRODUCT") regaloDelPremio(premio, items) else null
    val neto = items.sumOf { it.totalPrice.coerceAtLeast(0) }
    val deLaCuenta = when {
        premio == null -> 0
        premio.tipo != "FREE_PRODUCT" -> premioEstimadoCents(premio, items, (neto - descuentoCents).coerceAtLeast(0))
        // r7 #2: la pieza regalada junto con un descuento de la cuenta también la puede dejar en $0 (cota alta: el regalo más caro posible).
        escenarios != null -> escenarios.maxOfOrNull { it.values.sum() } ?: 0
        // r8: con una promoción la caja ve el precio rebajado y el SERVIDOR regala al de lista (hasta lo que falte): no se sabe, calla.
        items.any { it.promotionInstanceId != null } -> neto
        else -> items.filter { it.type is CartItemType.ProductItem }.maxOfOrNull { it.unitPrice } ?: 0
    }
    // r9: si TODA la cuenta puede quedar en $0, no hay sello con regla o sin ella (aunque la caja no reconozca qué da sello).
    if (neto > 0 && descuentoCents + deLaCuenta >= neto) return true
    val sinRegla = regla == null || (regla.productIds.isEmpty() && regla.categoryIds.isEmpty())
    val foto = regla?.categoryProductIds?.toSet()
    val califican = items.filter { item ->
        val productId = (item.type as? CartItemType.ProductItem)?.productId
        !item.isCortesia && item.totalPrice > 0 && (
            sinRegla || (productId != null && regla != null && (productId in regla.productIds ||
                (item.categoryId != null && item.categoryId in regla.categoryIds) || (foto != null && productId in foto)))
            )
    }
    if (califican.isEmpty()) return false
    if (premio?.tipo == "FREE_PRODUCT") {
        if (escenarios == null) {
            // No se sabe qué pieza regalará el SERVIDOR: si lo único que da sello es UNA unidad, podría ser esa.
            if (califican.size == 1 && califican[0].totalPrice <= califican[0].unitPrice) return true
        } else if (escenarios.any { regalo -> califican.all { (regalo[it.id] ?: 0) >= it.totalPrice } }) {
            // Ronda 2, D5: basta UN escenario posible (un empate de piezas incluido) que deje en $0 todo lo que da sello.
            return true
        }
    }

    if (descuento != null && descuentoCents > 0) {
        val dirigidos = descuento.targetItemIds.orEmpty().toSet()
        val categorias = descuento.targetCategoryIds.orEmpty().toSet()
        if (dirigidos.isNotEmpty() || categorias.isNotEmpty()) {
            val alcanzados = items.filter { it.id in dirigidos || (it.categoryId != null && it.categoryId in categorias) }
            if (califican.all { q -> alcanzados.any { it.id == q.id } } && descuentoCents >= califican.sumOf { it.totalPrice }) return true
        }
    }
    return false
}

/**
 * Los repartos POSIBLES del regalo (renglón → centavos que el premio le quita); `null` = no se sabe (promociones o una parte en duda).
 * Con un empate de piezas el SERVIDOR desempata por SU id de renglón: cada pieza empatada es un escenario (ronda 2, D5).
 * ponytail: con varias partes (fase 2) los empates se prueban de uno en uno, no todas las combinaciones.
 */
private fun regaloDelPremio(premio: PremioPorAplicar, items: List<CartItem>): List<Map<String, Int>>? {
    if (items.any { it.promotionInstanceId != null }) return null
    val partes = premio.partes?.takeIf { it.isNotEmpty() }
    if (partes == null) {
        val (id, cents) = renglonDelProductoGratis(items) ?: return listOf(emptyMap())
        val precio = items.first { it.id == id }.unitPrice
        val iguales = items.filter { it.unitPrice == precio && minOf(it.unitPrice, it.totalPrice.coerceAtLeast(0)) == cents }
        return iguales.map { mapOf(it.id to cents) }
    }
    val r = elegirPiezas(partes, items)
    if (r.dudosas.isNotEmpty()) return null
    if (r.faltantes.isNotEmpty()) return listOf(emptyMap()) // sin su pieza el premio no se aplica: no quita nada
    val base = r.piezas.groupBy({ it.renglonId }, { it.centavos }).mapValues { it.value.sum() }
    val variantes = r.piezas.flatMap { pieza ->
        r.empates[pieza.parte].orEmpty().drop(1).map { otro -> (base - pieza.renglonId) + (otro to pieza.centavos) }
    }
    return listOf(base) + variantes
}
