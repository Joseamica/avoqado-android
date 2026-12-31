package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.model.CartItem

/**
 * Quitar un solo producto de un vale en la caja, o bajarle piezas, sin que se vaya el vale completo (founder, 22-dic, hz:310453f8:D2:
 * docs/audit/2026-12-22-quitar-un-producto-de-un-vale). El vale vive en el SERVIDOR: aquí sólo se decide qué se le pide y qué se dice.
 */

/** Un renglón de vale del carrito, con lo que la ventana necesita. */
internal data class RenglonDeVale(
    val itemId: String,
    val valeId: String,
    val renglonId: String,
    val codigo: String?,
    val producto: String,
    /** Cuántos productos tiene el vale en la cuenta, contando éste. */
    val productosDelVale: Int,
    val importeCents: Int,
    val piezas: Int,
    /** Hasta dónde sube el «+»: lo que el área mandó. */
    val emitidas: Int,
    /** null = sólo se quita entero (por peso o con descuento). */
    val centavosPorPieza: Int?,
    /** false = SERVIDOR de antes: sólo sabe quitar el vale completo. */
    val seQuitaSolo: Boolean,
) {
    /** Un vale de un producto y una pieza: quitarlo y quitar el vale son lo mismo, no hay nada que preguntar. */
    val nadaQueElegir: Boolean get() = productosDelVale == 1 && (piezas == 1 || centavosPorPieza == null)
}

internal fun renglonDeVale(items: List<CartItem>, itemId: String): RenglonDeVale? {
    val item = items.firstOrNull { it.id == itemId } ?: return null
    val valeId = item.areaTicketId ?: return null
    val piezas = item.piezasDelVale
    return RenglonDeVale(
        itemId = itemId,
        valeId = valeId,
        renglonId = item.areaTicketLineId ?: return null,
        codigo = item.areaTicketCode,
        producto = item.name,
        productosDelVale = items.count { it.areaTicketId == valeId },
        importeCents = item.totalPrice,
        piezas = piezas?.vivas ?: 1,
        emitidas = piezas?.emitidas ?: 1,
        centavosPorPieza = piezas?.centavosPorPieza,
        seQuitaSolo = piezas != null,
    )
}

/** Qué salió de la cuenta al vencer su apartado de vales; null si no traía ninguno (hz:4683c57c:D1). */
internal fun avisoDeValesVencidos(items: List<CartItem>): String? {
    val salieron = items.filter { it.areaTicketId != null }.ifEmpty { return null }
    val vales = salieron.distinctBy { it.areaTicketId }.size
    val importe = com.avoqado.pos.core.util.formatMoneyFromCents(salieron.sumOf { it.totalPrice })
    return "Esta venta estuvo abierta demasiado tiempo y " +
        if (vales == 1) "salió de la cuenta 1 vale por $importe. Vuelve a escanearlo antes de cobrar."
        else "salieron de la cuenta $vales vales por $importe. Vuelve a escanearlos antes de cobrar."
}

/** Lo que se le pide al SERVIDOR. Cada uno lleva lo que hace falta para deshacerlo y para decirlo. */
sealed interface CambioDeVale {
    /** El renglón queda en [quedan] piezas; 0 lo quita. */
    data class Piezas(
        val valeId: String, val renglonId: String, val codigo: String?, val producto: String, val antes: Int, val quedan: Int,
    ) : CambioDeVale
    data class QuitarVale(val valeId: String, val codigo: String?, val productos: List<String>) : CambioDeVale
    /** Sólo para «Deshacer» de un vale que se fue completo: se pide otra vez por su código, como con la pistola. */
    data class TraerVale(val codigo: String) : CambioDeVale
}

internal fun RenglonDeVale.quedarCon(cuantas: Int) = CambioDeVale.Piezas(valeId, renglonId, codigo, producto, antes = piezas, quedan = cuantas)

internal fun quitarElVale(items: List<CartItem>, valeId: String): CambioDeVale.QuitarVale {
    val suyos = items.filter { it.areaTicketId == valeId }
    return CambioDeVale.QuitarVale(valeId, suyos.firstNotNullOfOrNull { it.areaTicketCode }, suyos.map { it.name })
}

/**
 * Lo marcado en «Cancelar productos»: sólo eso. Si se marcaron todos los productos de un vale (o el SERVIDOR es de antes y sólo sabe
 * quitarlo completo), el vale se quita una vez.
 */
internal fun cambiosAlQuitar(items: List<CartItem>, marcados: Set<String>): List<CambioDeVale> =
    items.filter { it.id in marcados && it.areaTicketId != null }.groupBy { it.areaTicketId!! }.flatMap { (valeId, suyos) ->
        val completo = items.none { it.areaTicketId == valeId && it.id !in marcados }
        if (completo || suyos.any { it.piezasDelVale == null }) listOf(quitarElVale(items, valeId))
        else suyos.mapNotNull { renglonDeVale(items, it.id)?.quedarCon(0) }
    }

/** SERVIDOR de antes: un vale del que se marcaron algunos productos y no todos se va completo, y se avisa antes. */
internal fun valeQueSeVaCompleto(items: List<CartItem>, marcados: Set<String>): RenglonDeVale? =
    marcados.firstNotNullOfOrNull { id ->
        renglonDeVale(items, id)?.takeIf { r -> !r.seQuitaSolo && items.any { it.areaTicketId == r.valeId && it.id !in marcados } }
    }

internal fun avisoDeValeCompleto(r: RenglonDeVale): String =
    "Este producto es del vale ${r.codigo ?: ""}".trimEnd() +
        ". Se quitarán los ${r.productosDelVale} productos del vale; si el cliente sí se lleva alguno, agrégalo a mano."

private val CambioDeVale.productos: List<String>
    get() = when (this) {
        is CambioDeVale.Piezas -> listOf(producto)
        is CambioDeVale.QuitarVale -> productos
        is CambioDeVale.TraerVale -> emptyList()
    }

/** Lo que dice la franja de «Deshacer». */
internal fun loQueSeHizo(hechos: List<CambioDeVale>): String {
    val unico = hechos.singleOrNull()
    val productos = hechos.flatMap { it.productos }
    return when {
        unico is CambioDeVale.Piezas && unico.quedan > 0 -> "Dejaste ${unico.quedan} de ${unico.producto}"
        productos.size == 1 -> "Quitaste ${productos.single()}"
        unico is CambioDeVale.QuitarVale && unico.codigo != null -> "Quitaste el vale ${unico.codigo} (${productos.size} productos)"
        // «de vales»: «Cancelar productos» también quita lo suelto, y «Deshacer» sólo regresa lo de los vales.
        else -> "Quitaste ${productos.size} productos de vales"
    }
}

/** Cómo se regresa [hecho]. [elValeSeFue]: era lo último del vale, así que ya no está en la venta y se pide otra vez por su código. */
internal fun alReves(hecho: CambioDeVale, elValeSeFue: Boolean): CambioDeVale? = when (hecho) {
    is CambioDeVale.Piezas ->
        if (elValeSeFue) hecho.codigo?.let(CambioDeVale::TraerVale) else hecho.copy(antes = hecho.quedan, quedan = hecho.antes)
    is CambioDeVale.QuitarVale -> hecho.codigo?.let(CambioDeVale::TraerVale)
    is CambioDeVale.TraerVale -> null
}

/** De lo que no se alcanzó a cambiar, lo que sigue en la cuenta. Vacío = nada que decir (un solo cambio lo dice su propio aviso). */
internal fun loQueSigueEnLaCuenta(faltaron: List<CambioDeVale>, deCuantos: Int, items: List<CartItem>): String {
    if (deCuantos < 2) return ""
    val siguen = faltaron.flatMap { cambio ->
        when (cambio) {
            is CambioDeVale.Piezas -> items.filter { it.areaTicketLineId == cambio.renglonId }
            is CambioDeVale.QuitarVale -> items.filter { it.areaTicketId == cambio.valeId }
            is CambioDeVale.TraerVale -> emptyList()
        }
    }.map { it.name }
    return if (siguen.isEmpty()) "" else " Siguen en la cuenta: ${siguen.joinToString(", ")}."
}

/** La franja «Quitaste Jamón · Deshacer». Vale mientras la cuenta siga como quedó ([cuenta]). */
data class DeshacerVales(
    val texto: String,
    internal val cambios: List<CambioDeVale>,
    internal val venta: String,
    internal val cuenta: List<CartItem>,
)

internal const val COBRO_DE_VALES_SOLTADO =
    "El cobro de esta venta ya había empezado y lo soltamos. Vuelve a escanear sus vales."
/** El mismo texto que el SERVIDOR (`AREA_TICKET_NOT_IN_CHECKOUT`). */
internal const val VALE_YA_NO_ESTA = "Ese vale ya no está en esta venta. Vuelve a escanearlo."
internal const val CAMBIO_DE_VALES_EN_CURSO = "Todavía se está quitando lo anterior de los vales. Inténtalo otra vez en un momento."
internal const val VALE_SIN_REGRESAR = "No pudimos regresar el vale. Vuelve a escanearlo."
