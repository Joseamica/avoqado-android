package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.printing.data.ESCPOSPrinter

/**
 * «Vales sin cobrar» al cerrar (hz:ddfcd1d0:D2): los textos del cuarto renglón de «Antes de cerrar» y la sección del papel del
 * corte, en un solo lugar para que pantalla y papel digan lo mismo.
 *
 * En un negocio con vales por área, cada mostrador emite un vale y el cliente lo paga en la caja. Un vale emitido que nadie
 * cobró y cuyo producto ya no está en el área es dinero que no llegó a la caja. La lista sirve para ir a preguntar: avisa, no
 * bloquea el cierre.
 *
 * Los textos son los oficiales: iOS los copia tal cual (ficha en el recetario).
 */
object ValesSinCobrar {

    const val TEXTO_RESUELTO = "Sin vales por cobrar"

    /** Qué hacer con la lista, en pantalla. */
    const val QUE_HACER = "Revisa en cada área si el producto sigue ahí. Si ya no está, se entregó sin cobrar."

    /** Lo mismo en el papel: renglones cortos (≤ 32, el papel de 58 mm), sin depender de cómo parta el texto la impresora. */
    val QUE_HACER_TICKET = listOf(
        "Revisa en cada área si el",
        "producto sigue ahí. Si ya no",
        "está, se entregó sin cobrar.",
    )

    const val TITULO_TICKET = "VALES SIN COBRAR"

    /**
     * El título del papel dice DE QUÉ DÍA son los vales, con la fecha y no con «hoy»: «VALES SIN COBRAR (02/12/2026)». Una caja
     * que abrió el lunes y cierra el martes a las 00:05 lleva la fecha del lunes en el encabezado del corte y los vales del
     * martes; «hoy» en un papel que se archiva no dice cuál de los dos. [desde] es el inicio del día de los vales (instante
     * ISO), leído en la hora del negocio. Cabe en los 32 caracteres del papel de 58 mm.
     */
    fun tituloDelTicket(desde: String): String = runCatching {
        VenueTimeZone.at(java.time.Instant.parse(desde)).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    }.getOrNull()?.let { "$TITULO_TICKET ($it)" } ?: TITULO_TICKET

    fun resuelto(vales: UnpaidAreaTickets): Boolean = vales.count == 0

    /** «1 vale sin cobrar» · «3 vales sin cobrar». */
    fun cuantos(vales: UnpaidAreaTickets): String = Plurales.contar(vales.count, "vale sin cobrar", "vales sin cobrar")

    /** El renglón en advertencia: «3 vales sin cobrar ($410.60)». */
    fun aviso(vales: UnpaidAreaTickets): String = "${cuantos(vales)} (${formatMoneyFromCents(vales.totalCents)})"

    /** Los que el servidor contó pero no mandó en la lista (la acota): se dicen, nunca se pierden en silencio. */
    fun sinDetallar(vales: UnpaidAreaTickets): Int = (vales.count - vales.tickets.size).coerceAtLeast(0)

    /** «09:04» en la hora del negocio, o null si la fecha no se entiende. */
    fun hora(iso: String): String? = runCatching {
        VenueTimeZone.at(java.time.Instant.parse(iso)).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
    }.getOrNull()

    /** Quién lo emitió: el empleado; si no viene, el aparato; si tampoco, nadie (no se inventa). */
    fun quien(vale: UnpaidAreaTicket): String? =
        vale.issuedByName?.trim()?.ifEmpty { null } ?: vale.terminalName?.trim()?.ifEmpty { null }

    /**
     * Lo que hay que saber del estado; «emitido» es lo normal y no se dice. `CLAIMED` = una caja lo tiene a medio cobro (puede
     * llevar ya un abono): por ese vale el gerente va a la CAJA, no al área.
     */
    fun estado(status: String): String? = when (status) {
        "EXPIRED" -> "vencido"
        "CLAIMED" -> "en cobro en caja"
        else -> null
    }

    /** El estado en el papel, de la forma más larga a la más corta: se usa la primera que quepa junto al nombre. */
    internal fun estadoEnPapel(status: String): List<String> = when (status) {
        "EXPIRED" -> listOf("(vencido)")
        "CLAIMED" -> listOf("(en cobro en caja)", "(en caja)")
        else -> emptyList()
    }

    /** Un vale en pantalla: «Cremería · 9100000017 · $185.50 · 09:04 · Rosa Pérez». */
    fun renglon(vale: UnpaidAreaTicket): String = listOfNotNull(
        vale.areaName.trim().ifEmpty { null },
        vale.code,
        formatMoneyFromCents(vale.totalCents),
        hora(vale.issuedAt),
        quien(vale),
        estado(vale.status),
    ).joinToString(" · ")

    /** El detalle del renglón de «Antes de cerrar»; null cuando no hay vales pendientes. */
    fun detalle(vales: UnpaidAreaTickets): String? {
        if (resuelto(vales)) return null
        val faltan = sinDetallar(vales)
        return (listOf(QUE_HACER) + vales.tickets.map(::renglon) + listOfNotNull("y $faltan más".takeIf { faltan > 0 }))
            .joinToString("\n")
    }

    /**
     * El segundo renglón del letrero «Todo listo para cerrar». Los vales no bloquean el cierre (el servidor no los cuenta en
     * `readyToClose`), pero un letrero verde que no los menciona encima de un renglón en advertencia se contradice.
     */
    fun letreroDeListo(vales: UnpaidAreaTickets?): String =
        "No hay cuentas ni cajas abiertas." +
            if (vales != null && !resuelto(vales)) " Revisa los vales sin cobrar de abajo." else ""

    /**
     * La sección del papel del corte. Va agrupada por área, en el orden en que llegan (el servidor ordena por área y hora):
     * el gerente camina área por área. Cada vale ocupa un renglón (hora, código, total) y, debajo, quién lo emitió.
     */
    fun imprimir(p: ESCPOSPrinter, delDia: ValesDelDia, ancho: Int) {
        val vales = delDia.vales
        p.setBold(true)
        p.printLine(tituloDelTicket(delDia.desde))
        p.setBold(false)
        if (resuelto(vales)) {
            p.printLine("$TEXTO_RESUELTO.")
            return
        }
        p.printLine(cuantos(vales))
        p.printTwoColumns("Total", formatMoneyFromCents(vales.totalCents))
        vales.tickets.groupBy { it.areaName.trim() }.forEach { (area, delArea) ->
            if (area.isNotEmpty()) {
                p.setBold(true)
                p.printLine(area.take(ancho))
                p.setBold(false)
            }
            delArea.forEach { vale ->
                p.printTwoColumns(listOfNotNull(hora(vale.issuedAt), vale.code).joinToString(" "), formatMoneyFromCents(vale.totalCents))
                renglonDeQuien(vale, ancho)?.let(p::printLine)
            }
        }
        sinDetallar(vales).takeIf { it > 0 }?.let { p.printLine("y $it más sin detallar") }
        QUE_HACER_TICKET.forEach(p::printLine)
    }

    /**
     * «  Rosa Pérez (vencido)» · «  Luis (en cobro en caja)». El estado nunca se pierde al final del renglón: si no cabe junto
     * al nombre se usa su forma corta («(en caja)») y, si aun así no cabe, se recorta el nombre.
     */
    internal fun renglonDeQuien(vale: UnpaidAreaTicket, ancho: Int): String? {
        val nombre = quien(vale)
        val sufijos = estadoEnPapel(vale.status)
        if (nombre == null && sufijos.isEmpty()) return null
        val sangria = "  "
        if (sufijos.isEmpty()) return sangria + nombre.orEmpty().take(ancho - sangria.length)
        if (nombre == null) return sangria + sufijos.first()
        val libre = ancho - sangria.length - 1
        val sufijo = sufijos.firstOrNull { nombre.length + it.length <= libre } ?: sufijos.last()
        return sangria + nombre.take((libre - sufijo.length).coerceAtLeast(0)).trimEnd() + " " + sufijo
    }
}
