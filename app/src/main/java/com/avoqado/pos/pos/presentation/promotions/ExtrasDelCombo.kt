package com.avoqado.pos.pos.presentation.promotions

import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroup
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.PromotionOption
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.domain.faltaElegir
import com.avoqado.pos.pos.domain.gruposConOpciones

/*
 * Reglas puras de los extras (modificadores) de cada pieza de un combo. Sin Compose: las usa la hoja del combo.
 * Marcar un extra y su máximo son las mismas reglas del producto suelto: `SeleccionDeExtras.kt`.
 *
 * `extras` va por `groupId` del grupo del COMBO (no del grupo de modificadores): cada pieza elegida guarda ahí sus extras.
 */

/**
 * Grupos de extras que pide esta pieza, o null si se vende como hoy: sin capacidad del SERVIDOR, cantidad distinta de 1
 * o un producto que la tableta no tiene. Un grupo sin opciones (todas archivadas) no se pide, igual que en el platillo suelto.
 */
fun gruposDeLaPieza(opcion: PromotionOption, productos: List<Product>, capacidad: Boolean): List<ProductModifierGroup>? {
    if (!capacidad || opcion.quantity != 1) return null
    val producto = productos.firstOrNull { it.id == opcion.productId } ?: return null
    return producto.gruposConOpciones
}

/**
 * Lo que falta elegir antes de agregar el combo: «Falta elegir «Término» de Hamburguesa.». Un grupo obligatorio pide al
 * menos `max(1, minSelections)`. Una pieza sin grupos (null) no pide nada. Una opción aún sin elegir no se revisa.
 */
fun faltantesDelCombo(
    promocion: Promotion,
    selecciones: Map<String, String>,
    extras: Map<String, List<SelectedModifier>>,
    grupos: (PromotionOption) -> List<ProductModifierGroup>?,
): List<String> {
    val faltantes = mutableListOf<String>()
    promocion.groups.forEach { grupoDelCombo ->
        val opcion = opcionElegida(grupoDelCombo.options, selecciones[grupoDelCombo.id]) ?: return@forEach
        val gruposDeExtras = grupos(opcion) ?: return@forEach
        val elegidos = extras[grupoDelCombo.id].orEmpty()
        gruposDeExtras.filter { faltaElegir(elegidos, it) }.forEach { g ->
            faltantes += "Falta elegir «${g.name}» de ${opcion.productName}."
        }
    }
    return faltantes
}

/** Lo que suman los extras elegidos, en centavos. */
fun extrasCents(extras: Map<String, List<SelectedModifier>>): Int =
    extras.values.sumOf { lista -> lista.sumOf { it.priceInCents } }

/** ¿Alguna pieza del combo (elegida o fija) tiene grupos de extras? Decide si la hoja se abre aunque no haya que escoger. */
fun comboPideExtras(promocion: Promotion, grupos: (PromotionOption) -> List<ProductModifierGroup>?): Boolean =
    promocion.groups.any { g -> g.options.any { grupos(it).orEmpty().isNotEmpty() } }

/** Los grupos del combo cuya pieza elegida (o única) manda su lista de extras: lo que se marca en `comboConExtras`. */
fun piezasConExtras(
    promocion: Promotion,
    selecciones: Map<String, String>,
    grupos: (PromotionOption) -> List<ProductModifierGroup>?,
): Set<String> = promocion.groups.mapNotNull { g ->
    val opcion = opcionElegida(g.options, selecciones[g.id]) ?: return@mapNotNull null
    if (grupos(opcion) != null) g.id else null
}.toSet()

/** La opción elegida de un grupo; si el grupo sólo tiene una, es esa. */
private fun opcionElegida(opciones: List<PromotionOption>, optionId: String?): PromotionOption? =
    opciones.firstOrNull { it.id == optionId } ?: opciones.singleOrNull()
