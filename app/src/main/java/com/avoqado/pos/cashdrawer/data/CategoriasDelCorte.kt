package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.receiptlayout.ReceiptText

/**
 * Lo que se sabe de las «Ventas por categoría» de UN corte (hz:310453f8:D3). El SERVIDOR reparte los mismos cobros que suma el corte;
 * aquí no se suma nada con lo que haya en el aparato.
 */
sealed interface VentasPorCategoria {
    /** [unidades] `null` = no es una categoría (cargos por servicio, importe libre, devoluciones). */
    data class Renglon(val nombre: String, val unidades: Int?, val totalCents: Int)

    data class Lista(val renglones: List<Renglon>, val totalCents: Int) : VentasPorCategoria

    data object Consultando : VentasPorCategoria

    /** Conteo ciego: el SERVIDOR no manda los importes de una caja abierta. */
    data object Ocultas : VentasPorCategoria

    /** Sin red, el SERVIDOR no contestó a tiempo o contestó algo ilegible. */
    data object NoDisponible : VentasPorCategoria

    /** Un SERVIDOR que todavía no tiene esta consulta: la sección no sale. */
    data object SinSoporte : VentasPorCategoria
}

/** Los textos y las reglas de la sección, en un solo lugar para que la pantalla y el papel digan lo mismo (iOS los copia tal cual). */
object CategoriasDelCorte {
    const val TITULO = "Ventas por categoría"

    /** Más › Informes tiene otra «Ventas por categoría», en bruto y por fechas: aquí se dice qué es ésta. */
    const val SUBTITULO = "Lo cobrado en este corte, ya con descuentos."
    const val CONSULTANDO = "Consultando las ventas por categoría…"
    const val NO_DISPONIBLE = "No se pudieron consultar las ventas por categoría. Tu corte no cambia."
    const val NO_DISPONIBLE_TICKET = "No se pudieron consultar. Aparecerán al volver a imprimirlo con conexión."
    const val SIN_COBROS = "No hubo cobros en este corte."

    /** No da una causa que no conoce, y deja claro que el dinero contado no se toca. */
    const val NO_CUADRA = "No suma igual que «Ventas netas». No es un faltante y tu corte no cambia."

    /** El corte salió sin su desglose y sólo trae el efectivo: sin esto, el total por categoría parecería de más. */
    const val SIN_DESGLOSE = "Suma todas las formas de pago, no sólo el efectivo."

    /** Lo que se enseña de [ventas] en este corte; `null` = la sección no sale. */
    fun aLaVista(
        ventas: VentasPorCategoria?,
        events: List<CashDrawerEventEntity>,
        isPartial: Boolean,
        ciego: Boolean,
    ): VentasPorCategoria? = when {
        ventas == null || ventas == VentasPorCategoria.SinSoporte -> null
        ciego -> VentasPorCategoria.Ocultas
        // La caja ya cerró aquí y el SERVIDOR todavía la ve abierta: no hay nada que «se revele al cerrar».
        ventas == VentasPorCategoria.Ocultas && !isPartial -> VentasPorCategoria.NoDisponible
        // Como el desglose ([CorteTicketBuilder.desgloseCreible]): vacía con una venta en efectivo que todavía no sube no es «no hubo».
        ventas is VentasPorCategoria.Lista && ventas.renglones.isEmpty() &&
            events.any { it.type == CashDrawerEventType.CASH_SALE.name } -> VentasPorCategoria.NoDisponible
        else -> ventas
    }

    /** Lo que va debajo del total, si hace falta. [ventasNetasCents] `null` = el corte salió sin desglose y no trae «Ventas netas». */
    fun aclaracion(lista: VentasPorCategoria.Lista, ventasNetasCents: Int?): String? = when (ventasNetasCents) {
        null -> SIN_DESGLOSE
        lista.totalCents -> null
        else -> NO_CUADRA
    }

    /** «Bebidas · 12 unidades»; sin piezas, sólo el nombre. */
    fun etiqueta(r: VentasPorCategoria.Renglon): String =
        listOfNotNull(r.nombre, r.unidades?.takeIf { it != 0 }?.let { Plurales.contar(it, "unidad", "unidades") }).joinToString(" · ")

    /** La sección del papel: cantidad, categoría e importe, como los renglones de un ticket. El nombre se parte, nunca se recorta. */
    fun imprimir(p: ESCPOSPrinter, ventas: VentasPorCategoria, ventasNetasCents: Int?, ancho: Int) {
        fun texto(t: String) = ReceiptText.wrap(t, ancho).forEach(p::printLine)
        p.setBold(true)
        p.printLine(TITULO.uppercase())
        p.setBold(false)
        when (ventas) {
            is VentasPorCategoria.Lista -> if (ventas.renglones.isEmpty()) texto(SIN_COBROS) else {
                ventas.renglones.forEach { r ->
                    val piezas = r.unidades?.takeIf { it != 0 }?.toString().orEmpty()
                    ReceiptText.itemLines(piezas, ReceiptText.force(r.nombre), formatMoneyFromCents(r.totalCents), ancho).forEach(p::printLine)
                }
                p.setBold(true)
                p.printTwoColumns("Total", formatMoneyFromCents(ventas.totalCents))
                p.setBold(false)
                aclaracion(ventas, ventasNetasCents)?.let(::texto)
            }
            VentasPorCategoria.Ocultas -> texto(CorteTicketBuilder.OCULTO_CIEGO)
            else -> texto(NO_DISPONIBLE_TICKET)
        }
    }
}
