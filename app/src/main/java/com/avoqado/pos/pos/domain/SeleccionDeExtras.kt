package com.avoqado.pos.pos.domain

import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroup
import com.avoqado.pos.pos.data.model.SelectedModifier

/*
 * Repetir la misma opción en un grupo de extras («2 de Cochinita + 1 de Papa»; encargo a508f4, Flautas Coyoacán), como Square
 * («multiple quantities of a modifier») y el «max.» por opción de Fudo. Lo prende el DASHBOARD (`ModifierGroup.allowRepeat`).
 *
 * Cada vez que se elige es un [SelectedModifier] más en la lista, con el mismo id: así viaja al SERVIDOR (`modifierIds` con el id
 * repetido), que lo cobra a su precio cada vez y guarda un renglón por vez. Nada nuevo en el contrato, también sin red.
 * Cuenta para el mínimo y el máximo del grupo, como Square: 2 de Cochinita + 1 de Papa = 3.
 *
 * Reglas puras: las usan el panel del platillo suelto (`ProductDetailPanel`) y la pieza del combo (`PromotionSheet`). iOS las copiará.
 */

/** ¿Este grupo enseña contador (− 2 +) en cada opción? Sólo si deja elegir varias y el negocio prendió «repetir». */
val ProductModifierGroup.dejaRepetir: Boolean get() = multipleSelect && allowRepeat

/**
 * Cuántas hay que elegir para poder agregar. Uno obligatorio pide al menos 1 aunque su mínimo diga 0 (hz:00e03653:D12), como el
 * SERVIDOR (`minimoExigido`), la TPV y el letrero «Requerido 0/1»; uno opcional no pide nada.
 */
val ProductModifierGroup.minimoExigido: Int get() = if (required) maxOf(1, minSelections ?: 0) else 0

/** Un grupo sin opciones (todas archivadas) no se puede contestar: ni se enseña ni frena la venta, suelto o dentro de un combo. */
val Product.gruposConOpciones: List<ProductModifierGroup> get() = sortedModifierGroups.filter { it.modifiers.isNotEmpty() }

/** ¿A este grupo le falta elegir para poder agregar el producto? */
fun faltaElegir(actuales: List<SelectedModifier>, grupo: ProductModifierGroup): Boolean =
    actuales.count { it.groupId == grupo.id } < grupo.minimoExigido

/**
 * Cuántos extras caben en el grupo: el máximo si deja elegir varios, uno si no. null = sin tope. Nunca menos que su mínimo: un menú
 * importado puede traer máximo 0 en un obligatorio, y el producto no se podría vender.
 */
fun topeDelGrupo(grupo: ProductModifierGroup): Int? = if (grupo.multipleSelect) grupo.maxSelections?.coerceAtLeast(grupo.minimoExigido) else 1

/**
 * Marca o desmarca un extra. Grupo de uno solo: elegir otro reemplaza. Grupo de varios: agrega sólo si no llega al tope
 * (y no repite el mismo). Quitar siempre quita.
 */
fun alternarExtra(
    actuales: List<SelectedModifier>,
    grupo: ProductModifierGroup,
    extra: Modifier,
    seleccionado: Boolean,
): List<SelectedModifier> {
    if (!seleccionado) {
        return actuales.filterNot { it.groupId == grupo.id && it.modifierId == extra.id }
    }
    val nuevo = SelectedModifier(
        groupId = grupo.id,
        groupName = grupo.name,
        modifierId = extra.id,
        modifierName = extra.name,
        priceInCents = extra.priceInCents,
    )
    if (!grupo.multipleSelect) {
        return actuales.filterNot { it.groupId == grupo.id } + nuevo
    }
    if (actuales.any { it.groupId == grupo.id && it.modifierId == extra.id }) return actuales
    val tope = topeDelGrupo(grupo)
    val yaElegidos = actuales.count { it.groupId == grupo.id }
    if (tope != null && yaElegidos >= tope) return actuales
    return actuales + nuevo
}

/** Cuántas veces está elegida esta opción en ESTE grupo. */
fun vecesElegida(actuales: List<SelectedModifier>, grupo: ProductModifierGroup, extra: Modifier): Int =
    actuales.count { it.groupId == grupo.id && it.modifierId == extra.id }

/** ¿Cabe una vez más? El máximo del grupo (si tiene) y el de la opción (si tiene) mandan los dos. */
fun puedeSumar(actuales: List<SelectedModifier>, grupo: ProductModifierGroup, extra: Modifier): Boolean {
    val enElGrupo = actuales.count { it.groupId == grupo.id }
    val tope = topeDelGrupo(grupo)
    if (tope != null && enElGrupo >= tope) return false
    val topeDeLaOpcion = extra.maxQuantity
    return topeDeLaOpcion == null || vecesElegida(actuales, grupo, extra) < topeDeLaOpcion
}

/** Una vez más de esta opción, al final de la lista; si ya no cabe, la lista queda igual. */
fun sumarExtra(actuales: List<SelectedModifier>, grupo: ProductModifierGroup, extra: Modifier): List<SelectedModifier> {
    if (!puedeSumar(actuales, grupo, extra)) return actuales
    return actuales + SelectedModifier(
        groupId = grupo.id,
        groupName = grupo.name,
        modifierId = extra.id,
        modifierName = extra.name,
        priceInCents = extra.priceInCents,
        // D40: la nota es de la opción, no de cada vez: la vez nueva lleva la que ya tenía.
        note = notaDelExtra(actuales, grupo.id, extra.id),
    )
}

/** Una vez menos: quita la ÚLTIMA vez que se eligió esta opción en este grupo. */
fun restarExtra(actuales: List<SelectedModifier>, grupo: ProductModifierGroup, extra: Modifier): List<SelectedModifier> {
    val i = actuales.indexOfLast { it.groupId == grupo.id && it.modifierId == extra.id }
    return if (i < 0) actuales else actuales.toMutableList().also { it.removeAt(i) }
}

/**
 * Cómo se lee en el carrito, la comanda, el ticket y la pantalla de cocina: la misma opción una vez con su número delante
 * («2x Flautas Cochinita»), en el orden en que apareció por primera vez — como el «Consolidate modifiers» de Toast («2x
 * Chocolate»). Con «x» y no «×» (Codex r2 #4): las impresoras en PC850/PC437 no tienen «×» y lo imprimen «?».
 * Sin repetidos, la lista sale igual que antes.
 */
fun juntarExtrasRepetidos(nombres: List<String>): List<String> {
    if (nombres.size < 2) return nombres
    val cuantos = LinkedHashMap<String, Int>()
    nombres.forEach { cuantos[it] = (cuantos[it] ?: 0) + 1 }
    if (cuantos.size == nombres.size) return nombres
    return cuantos.map { (nombre, n) -> if (n > 1) "${n}x $nombre" else nombre }
}

/**
 * hz:2d85d6fc:D3 · Los extras de un renglón ya guardado, en una línea («2x Shot extra, Leche de avena (Nota: poca)»), o null si no tiene.
 * Va donde se elige o se confirma un renglón (devolver, cancelar, cortesía…): dos productos iguales sólo se distinguen por ellos. Nunca se corta.
 */
fun lineaDeExtras(extras: List<Pair<String?, String?>>): String? = juntarExtrasRepetidos(
    extras.mapNotNull { (nombre, nota) -> nombre?.takeIf { it.isNotBlank() }?.let { etiquetaEnCocina(it, nota) } },
).joinToString(", ", transform = ::enUnRenglon).ifEmpty { null }
