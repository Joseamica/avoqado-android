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
    /** `PRODUCTO` · `CATEGORIA`. Un tipo que esta versión no conoce no se afirma ni se niega: lo decide el SERVIDOR. */
    val tipo: String,
    val productId: String? = null,
    val categoryId: String? = null,
    val nombre: String,
    /**
     * La foto de la categoría al nacer el premio: un producto que se movió de categoría después sigue contando.
     * 🔴 `null` = el servidor la OMITIÓ (pasó de 500 productos) y NO es lo mismo que `[]`: la caja no puede decir que falta la pieza.
     */
    val productIds: List<String>? = null,
)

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
) {
    val totalCents: Int get() = piezas.sumOf { it.centavos }
}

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

    partes.forEachIndexed { indice, parte ->
        if (parte.tipo != "PRODUCTO" && parte.tipo != "CATEGORIA") {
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
            val noSePuedeAfirmar = parte.tipo == "CATEGORIA" && (parte.productIds == null || haySinCategoria)
            if (noSePuedeAfirmar) dudosas += indice else faltantes += indice
            return@forEachIndexed
        }
        unidadesUsadas[mejor.id] = (unidadesUsadas[mejor.id] ?: 0) + 1
        centavosUsados[mejor.id] = (centavosUsados[mejor.id] ?: 0) + mejorCentavos
        piezas += PiezaDelPremio(parte = indice, renglonId = mejor.id, centavos = mejorCentavos)
    }
    return ResultadoDePiezas(piezas, faltantes, dudosas)
}

/** «Agrega Cafés para usar el premio». Con varias partes: «Agrega Café y Pan…» / «Agrega A, B y C…». Nada que agregar ⇒ ''. */
fun textoDeFaltantes(partes: List<ParteDelPremio>, faltantes: List<Int>): String {
    val nombres = faltantes.mapNotNull { partes.getOrNull(it)?.nombre }
    if (nombres.isEmpty()) return ""
    val lista = if (nombres.size == 1) nombres[0] else nombres.dropLast(1).joinToString(", ") + " y " + nombres.last()
    return "Agrega $lista para usar el premio"
}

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
