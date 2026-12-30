package com.avoqado.pos.tables.presentation

import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.tables.data.AppliedOrderDiscount

/** D15: cómo se enseña el «Quitar» de una rebaja de la cuenta en el diálogo «Descuentos» de Mesas. */
internal data class QuitarDeLaRebaja(
    val quitarActivo: Boolean,
    /** Texto corto debajo del nombre. */
    val nota: String? = null,
    /** No nula = tocar la fila la explica. */
    val razon: String? = null,
)

internal const val NOTA_REBAJA_FIJA = "Fija: viene del cobro de vales"
/**
 * El SERVIDOR deja quitar un descuento con un pago hecho, pero no poner uno nuevo ni un cupón (founder, 7 y 10-dic: precedentes.md). Se dice
 * siempre: otra caja pudo recibir un abono que este aparato todavía no sabe.
 */
internal const val NOTA_AL_QUITAR = "Si la cuenta ya tiene un pago o anticipo, el descuento que quites ya no se puede cambiar por otro."
internal const val RAZON_REBAJA_FIJA =
    "Esta rebaja quedó fija al cobrar los vales y no se quita desde la caja. Si hay que cambiarla, avisa a un encargado."

/**
 * D15 (pizarrón hz:e82938e1:D15, 18-nov): la rebaja que quedó fija al cobrar vales (`congeladoPorVales`, del SERVIDOR) enseña su
 * «Quitar» en GRIS con su nota, y tocar la fila dice sólo por qué. No manda a cancelar, cobrar ni reembolsar: con un abono o sin red esa
 * salida puede estar bloqueada (Codex r3 #1). Las demás rebajas siguen como hoy y el SERVIDOR decide al tocar «Quitar».
 */
internal fun quitarDeLaRebaja(d: AppliedOrderDiscount): QuitarDeLaRebaja =
    if (d.congeladoPorVales) {
        QuitarDeLaRebaja(quitarActivo = false, nota = NOTA_REBAJA_FIJA, razon = RAZON_REBAJA_FIJA)
    } else {
        QuitarDeLaRebaja(quitarActivo = true)
    }

/**
 * hz:39c8d06e:D2: «Disponibles» sin los del catálogo que ya están en la cuenta, con la regla con la que el SERVIDOR contesta «ya está
 * aplicado»: una fila con ese `discountId` (la rebaja fija de vales no cuenta). [quitados] = filas que el SERVIDOR ya borró aunque la
 * pantalla todavía las enseñe (la relectura falló): ésas ya no esconden nada. Con un SERVIDOR que no manda `discountId`, como antes.
 */
internal fun descuentosSinAplicar(
    catalogo: List<Discount>,
    aplicados: List<AppliedOrderDiscount>,
    quitados: Set<String> = emptySet(),
): List<Discount> {
    val puestos = aplicados.filterNot { it.congeladoPorVales || it.id in quitados }.mapNotNullTo(HashSet()) { it.discountId }
    return catalogo.filterNot { it.id in puestos }
}
