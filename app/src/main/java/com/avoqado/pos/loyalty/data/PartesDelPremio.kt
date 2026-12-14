package com.avoqado.pos.loyalty.data

import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import kotlinx.serialization.Serializable

/**
 * Tarjeta de sellos, fase 1 (hz:ca384958:D2) y fase 2, el combo (hz:ca384958:D3): las PARTES que regala un premio y la pieza de la
 * cuenta que cubre cada una.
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
) {
    val totalCents: Int get() = piezas.sumOf { it.centavos }
}

/** ¿El premio es un combo (fase 2, hz:ca384958:D3)? Más de una parte. Una sola parte se comporta exactamente como en la fase 1. */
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
) {
    /** Lo que vale su PRIMERA unidad: un renglón cuenta para una parte sólo si es mayor a 0 (y le queda una unidad). */
    val primeraUnidadCents: Int get() = if (cantidad < 1) 0 else minOf(unitPriceCents, capacidadCents)
}

private fun CartItem.comoRenglonParaPartes(): RenglonParaPartes? {
    val productId = (type as? CartItemType.ProductItem)?.productId ?: return null
    return RenglonParaPartes(
        id = id,
        productId = productId,
        categoryId = categoryId.takeUnless { fueraDelCatalogo }, // Codex r9 §4: la categoría de un producto archivado no decide
        unitPriceCents = unitPrice,
        cantidad = if (weightKg != null) 0 else quantity,
        capacidadCents = if (isCortesia) 0 else minOf(unitPrice * quantity, totalPrice.coerceAtLeast(0)),
    )
}

/** PRODUCTO = el mismo `productId`; CATEGORIA = la categoría del renglón, o su producto está en la foto. */
private fun ParteDelPremio.coincide(r: RenglonParaPartes): Boolean =
    if (tipo == "PRODUCTO") productId != null && r.productId == productId
    else (categoryId != null && r.categoryId == categoryId) || productIds?.contains(r.productId) == true

/** Una parte que la caja no puede decidir: un tipo que esta versión no conoce, o la foto de la categoría OMITIDA (ronda 1, C5). */
private fun ParteDelPremio.indecidible(): Boolean =
    (tipo != "PRODUCTO" && tipo != "CATEGORIA") || (tipo == "CATEGORIA" && productIds == null)

/** Por parte, los renglones que pueden cubrirla, en el orden del SERVIDOR: más centavos, mayor precio unitario, `id` menor. */
private fun candidatos(partes: List<ParteDelPremio>, renglones: List<RenglonParaPartes>): List<List<RenglonParaPartes>> =
    partes.map { parte ->
        if (parte.indecidible()) emptyList()
        else renglones.filter { parte.coincide(it) && it.primeraUnidadCents > 0 }
            .sortedWith(
                compareByDescending<RenglonParaPartes> { it.primeraUnidadCents }.thenByDescending { it.unitPriceCents }.thenBy { it.id },
            )
    }

/**
 * Elige UNA pieza de la cuenta por parte: entre todas las asignaciones posibles, la que cubre más partes y vale más. Es el espejo,
 * paso por paso, de `elegirPiezas` del SERVIDOR (fase 2, hz:ca384958:D3), y los casos dorados (`partesDelPremio.casos.json`) lo atan.
 * En la caja «lo que baja la cuenta» (`cobraCents` del SERVIDOR) es igual al total: no hay % de artículo que se re-derive.
 *
 * Un renglón cuenta si le queda una unidad libre y su PRIMERA unidad vale más de 0; cada pieza regala `min(precio, lo que el renglón
 * aún cobra)`. Gana: más partes cubiertas → mayor total → la que primero cubre las primeras partes → la primera en el orden de
 * candidatos. Poda: por parte sólo sus N mejores renglones (N = número de partes; con N ≤ 5, a lo más 6⁵ hojas).
 *
 * Lo que la caja no puede ver no se declara faltante (queda en [ResultadoDePiezas.dudosas]): una parte [indecidible], o una parte de
 * CATEGORIA sin pieza con un producto que la caja no sabe de qué categoría es. Con una parte, igual que la fase 1.
 */
fun elegirPiezas(partes: List<ParteDelPremio>, items: List<CartItem>): ResultadoDePiezas {
    val renglones = items.mapNotNull { it.comoRenglonParaPartes() }
    val n = partes.size
    val podados = candidatos(partes, renglones).map { it.take(n) }

    val unidadesUsadas = mutableMapOf<String, Int>()
    val centavosUsados = mutableMapOf<String, Int>()
    val actual = ArrayList<PiezaDelPremio>()
    var mejor: List<PiezaDelPremio>? = null
    var mejorTotal = 0
    var mejorMascara = 0

    fun recorrer(i: Int, total: Int, mascara: Int) {
        if (i == n) {
            val previo = mejor
            if (previo == null || actual.size > previo.size ||
                (actual.size == previo.size && (total > mejorTotal || (total == mejorTotal && mascara > mejorMascara)))
            ) {
                mejor = actual.toList(); mejorTotal = total; mejorMascara = mascara
            }
            return
        }
        for (r in podados[i]) {
            val usadas = unidadesUsadas[r.id] ?: 0
            if (r.cantidad - usadas < 1) continue
            val ya = centavosUsados[r.id] ?: 0
            val centavos = minOf(r.unitPriceCents, r.capacidadCents - ya)
            unidadesUsadas[r.id] = usadas + 1
            centavosUsados[r.id] = ya + centavos
            actual += PiezaDelPremio(parte = i, renglonId = r.id, centavos = centavos)
            recorrer(i + 1, total + centavos, mascara or (1 shl (n - 1 - i)))
            actual.removeAt(actual.lastIndex)
            unidadesUsadas[r.id] = usadas
            centavosUsados[r.id] = ya
        }
        recorrer(i + 1, total, mascara) // la parte sin cubrir
    }
    recorrer(0, 0, 0)

    val piezas = mejor.orEmpty()
    val cubiertas = piezas.map { it.parte }.toSet()
    // Un producto cuya categoría la caja no sabe podría ser, para el SERVIDOR, de la categoría de una parte sin pieza.
    val haySinCategoria = renglones.any { it.categoryId == null && it.primeraUnidadCents > 0 }
    // A1 r1: si ese renglón cubriera la parte de categoría, otra pieza quedaría libre para otra parte: con una parte de categoría en el
    // premio, nada sin cubrir se puede afirmar como faltante. Con una sola parte es lo mismo que antes. Codex r6 #4: también con la foto
    // de la parte, porque el SERVIDOR mira además la categoría de HOY. La caja le pone a cada renglón la categoría de su catálogo
    // (`conCategoriaDelCatalogo`): sólo un producto que su catálogo no trae llega aquí sin ella.
    val todoEnDuda = haySinCategoria && partes.any { it.tipo == "CATEGORIA" }
    // Codex r1 #3, r3 #3 y r4 #3: la unidad que le falta a una parte de PRODUCTO falta de seguro, salvo que el SERVIDOR pudiera
    // conseguirla. Cada unidad cubre A LO MÁS una parte, también aquí: por producto, las unidades que tiene la cuenta menos las que ya
    // cubren una parte de ese producto son las únicas que el SERVIDOR podría darle (una libre, o una que aquí cubre una parte de
    // CATEGORIA que él podría cubrir con un renglón sin categoría). Cada parte sin cubrir gasta una; sin ninguna, falta («Agrega …»).
    // Una promoción ajena, o la misma unidad ya usada por otra parte, no la vuelve dudosa.
    val disponibles = renglones.filter { it.primeraUnidadCents > 0 }.groupBy { it.productId }
        .mapValues { (_, rs) -> rs.sumOf { it.cantidad } }.toMutableMap()
    piezas.forEach { p -> partes[p.parte].takeIf { it.tipo == "PRODUCTO" }?.productId?.let { disponibles[it] = (disponibles[it] ?: 0) - 1 } }
    fun tomarUnidad(productId: String?): Boolean {
        val quedan = disponibles[productId ?: return false] ?: 0
        if (quedan < 1) return false
        disponibles[productId] = quedan - 1
        return true
    }
    val (dudosas, faltantes) = partes.indices.filter { it !in cubiertas }.partition { i ->
        partes[i].indecidible() || (todoEnDuda && (partes[i].tipo != "PRODUCTO" || tomarUnidad(partes[i].productId)))
    }
    return ResultadoDePiezas(piezas, faltantes, dudosas)
}

/** «Agrega Cafés para usar el premio». Con varias partes: «Agrega Café y Pan…» / «Agrega A, B y C…». Nada que agregar ⇒ ''. */
fun textoDeFaltantes(partes: List<ParteDelPremio>, faltantes: List<Int>): String {
    val lista = nombresDePartes(partes, faltantes)
    if (lista.isEmpty()) return ""
    return "Agrega $lista para usar el premio"
}

/** «Café», «Café y Pan», «A, B y C»: los nombres de las partes [indices]. */
fun nombresDePartes(partes: List<ParteDelPremio>, indices: List<Int>): String {
    val nombres = indices.mapNotNull { partes.getOrNull(it)?.nombre }
    if (nombres.isEmpty()) return ""
    return if (nombres.size == 1) nombres[0] else nombres.dropLast(1).joinToString(", ") + " y " + nombres.last()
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

/**
 * Ronda 1, C7: ¿el premio (o un descuento de la cuenta) puede dejar en $0 TODOS los renglones que dan sello? Entonces el SERVIDOR dirá
 * «Esta compra no suma sello» al cerrar y el escaneo no debe prometer «le suma otro». La caja sólo avisa por lo que SABE que puede pasar
 * (cota conservadora: avisar de más sólo calla una promesa; callarla de menos promete un sello que no llega):
 *  - un «producto gratis» regala UNA pieza: si esa pieza (o, si no se sabe cuál, cualquiera de una sola unidad) es lo único que da
 *    sello, lo deja en $0;
 *  - un combo (fase 2) regala una pieza por parte: si algún reparto posible deja en $0 todo lo que da sello, o la caja no puede
 *    seguirlo (duda, promoción, más de [TOPE_DE_ESCENARIOS] repartos), tampoco se promete;
 *  - un descuento de la cuenta que cubre todo, o uno dirigido a todo lo que da sello.
 * Sin regla de qué da sello (toda venta suma) o sin renglón que dé sello, `false`.
 */
fun puedeDejarSinSello(
    regla: ReglaDeSello?,
    items: List<CartItem>,
    premio: PremioPorAplicar?,
    descuento: com.avoqado.pos.pos.data.model.Discount?,
    descuentoCents: Int,
): Boolean {
    if (regla == null || (regla.productIds.isEmpty() && regla.categoryIds.isEmpty())) return false
    val foto = regla.categoryProductIds?.toSet()
    val califican = items.filter { item ->
        val productId = (item.type as? CartItemType.ProductItem)?.productId
        productId != null && !item.isCortesia && item.totalPrice > 0 &&
            (productId in regla.productIds || (item.categoryId != null && item.categoryId in regla.categoryIds) ||
                (foto != null && productId in foto))
    }
    if (califican.isEmpty()) return false

    if (premio?.tipo == "FREE_PRODUCT") {
        val escenarios = regaloDelPremio(premio, items)
        if (escenarios == null) {
            // Fase 2 (r4 #9, r5 #12): un combo que la caja no puede seguir (duda, promoción o más escenarios que el tope) podría cubrir
            // todo lo que da sello: sólo el avance.
            if (esCombo(premio.partes)) return true
            // No se sabe qué pieza regalará el SERVIDOR: si lo único que da sello es UNA unidad, podría ser esa.
            if (califican.size == 1 && califican[0].totalPrice <= califican[0].unitPrice) return true
        } else if (escenarios.any { regalo -> califican.all { (regalo[it.id] ?: 0) >= it.totalPrice } }) {
            // Ronda 2, D5: basta UN escenario posible (un empate de piezas incluido) que deje en $0 todo lo que da sello.
            return true
        }
    }

    val neto = items.sumOf { it.totalPrice.coerceAtLeast(0) }
    val deLaCuenta = if (premio != null && premio.tipo != "FREE_PRODUCT") {
        premioEstimadoCents(premio, items, (neto - descuentoCents).coerceAtLeast(0))
    } else 0
    if (neto > 0 && descuentoCents + deLaCuenta >= neto) return true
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
 * Los repartos POSIBLES del regalo (renglón → centavos que el premio le quita); `null` = no se sabe (promociones, una parte en duda o,
 * en un combo, más de [TOPE_DE_ESCENARIOS]). El SERVIDOR desempata por el id de SU renglón, que la caja no conoce: cada reparto que
 * pudo elegir es un escenario (ronda 2, D5). Con una parte, cada renglón empatado (mismos centavos y mismo precio), como la fase 1. Con
 * un combo, TODAS las asignaciones completas del mismo total, sin la poda de [elegirPiezas] (que conserva el valor, no los empates).
 */
internal fun regaloDelPremio(premio: PremioPorAplicar, items: List<CartItem>): List<Map<String, Int>>? {
    if (items.any { it.promotionInstanceId != null }) return null
    // Con «Usar sin …» vigente, sólo lo que queda (A1 r1).
    val partes = partesQueRegala(premio, items)?.takeIf { it.isNotEmpty() }
    if (partes == null) {
        val (id, cents) = renglonDelProductoGratis(items) ?: return listOf(emptyMap())
        val precio = items.first { it.id == id }.unitPrice
        val iguales = items.filter { it.unitPrice == precio && minOf(it.unitPrice, it.totalPrice.coerceAtLeast(0)) == cents }
        return iguales.map { mapOf(it.id to cents) }
    }
    val r = elegirPiezas(partes, items)
    if (r.dudosas.isNotEmpty()) return null
    if (r.faltantes.isNotEmpty()) return listOf(emptyMap()) // sin su pieza el premio no se aplica: no quita nada
    val renglones = items.mapNotNull { it.comoRenglonParaPartes() }
    if (!esCombo(partes)) {
        val pieza = r.piezas.single()
        val precio = renglones.first { it.id == pieza.renglonId }.unitPriceCents
        return candidatos(partes, renglones).single()
            .filter { it.unitPriceCents == precio && it.primeraUnidadCents == pieza.centavos }
            .map { mapOf(it.id to pieza.centavos) }
    }
    return asignacionesDelMismoTotal(candidatos(partes, renglones), r.totalCents)
}

/** Más escenarios que éstos y la caja no promete nada del sello: sólo enseña el avance (r4 #9, r5 #12). */
internal const val TOPE_DE_ESCENARIOS = 20

/**
 * Los repartos distintos de las asignaciones que cubren TODAS las partes y suman [total] (el máximo). `null` si pasan de
 * [TOPE_DE_ESCENARIOS]. Corta las ramas que ya no llegan al total.
 * ponytail: tope de 100,000 pasos; una cuenta que lo pase (muchos renglones que caben en varias partes) se trata como «no se sabe».
 */
private fun asignacionesDelMismoTotal(candidatos: List<List<RenglonParaPartes>>, total: Int): List<Map<String, Int>>? {
    val n = candidatos.size
    // Lo más que pueden sumar las partes desde la i: cada una, a lo más su mejor primera unidad.
    val techo = IntArray(n + 1).also { t -> for (i in n - 1 downTo 0) t[i] = t[i + 1] + (candidatos[i].maxOfOrNull { it.primeraUnidadCents } ?: 0) }
    val unidadesUsadas = mutableMapOf<String, Int>()
    val centavosUsados = mutableMapOf<String, Int>()
    val escenarios = LinkedHashSet<Map<String, Int>>()
    var pasos = 0

    fun recorrer(i: Int, suma: Int): Boolean { // false = se pasó del tope
        if (++pasos > 100_000) return false
        if (suma + techo[i] < total) return true
        if (i == n) {
            if (suma == total) escenarios += centavosUsados.filterValues { it > 0 }.toMap()
            return escenarios.size <= TOPE_DE_ESCENARIOS
        }
        for (r in candidatos[i]) {
            val usadas = unidadesUsadas[r.id] ?: 0
            if (r.cantidad - usadas < 1) continue
            val ya = centavosUsados[r.id] ?: 0
            val centavos = minOf(r.unitPriceCents, r.capacidadCents - ya)
            unidadesUsadas[r.id] = usadas + 1
            centavosUsados[r.id] = ya + centavos
            val sigue = recorrer(i + 1, suma + centavos)
            unidadesUsadas[r.id] = usadas
            if (ya == 0) centavosUsados.remove(r.id) else centavosUsados[r.id] = ya
            if (!sigue) return false
        }
        return true
    }
    return if (recorrer(0, 0)) escenarios.toList() else null
}
