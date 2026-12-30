package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * El papel del monto inicial al abrir la caja, para que lo firme quien recibe el efectivo (hz:308c6202:D1). Sólo lo arma; cuándo sale lo
 * decide [PapelDeApertura].
 */
object AperturaTicketBuilder {

    fun build(
        caja: CashDrawerSessionEntity,
        negocio: String,
        /** Sólo si NO es la principal, como en el corte. */
        nombreDeLaCaja: String?,
        aparato: String?,
        /** Lo que contó al abrir. Sale sólo si suma el monto: si cambió el total a mano, el desglose diría otra cosa. */
        conteo: ConteoDeEfectivo?,
        reimpresion: Boolean,
        paperWidth: PaperWidth,
        switchToSingleByteFirst: Boolean = false,
        tablaDeAcentos: TablaDeAcentos = TablaDeAcentos.WINDOWS_1252,
    ): ByteArray {
        val p = ESCPOSPrinter(paperWidth, switchToSingleByteFirst, tablaDeAcentos = tablaDeAcentos)
        val ancho = paperWidth.charsPerLine
        fun renglones(texto: String) = texto.chunked(ancho).forEach { p.printLine(it) }
        val abierta = VenueTimeZone.at(Instant.ofEpochMilli(caja.openedAt))

        p.reset()
        p.setAlignment(ESCPOSPrinter.TextAlignment.CENTER)
        p.setBold(true)
        renglones(negocio)
        p.printDivider()
        p.printTitle("MONTO INICIAL DE CAJA", bold = true)
        p.printDivider()
        if (reimpresion) p.printLine("REIMPRESIÓN")
        p.setBold(false)
        p.setAlignment(ESCPOSPrinter.TextAlignment.LEFT)
        p.printTwoColumns(abierta.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), abierta.format(DateTimeFormatter.ofPattern("HH:mm")))
        nombreDeLaCaja?.let { renglones("Caja: $it") }
        aparato?.takeIf { it.isNotBlank() }?.let { renglones("Aparato: $it") }
        renglones("Abrió: ${caja.openedByName}")
        p.printLine()
        p.setBold(true)
        p.printTwoColumns("Monto inicial:", formatMoneyFromCents(caja.startingAmountCents))
        p.setBold(false)
        conteo?.takeIf { !it.vacio && it.totalCents == caja.startingAmountCents }?.let { c ->
            p.printLine()
            for ((titulo, billetes) in listOf("Billetes" to true, "Monedas" to false)) {
                val piezas = PiezaDeEfectivo.entries.filter { it.esBillete == billetes && c.cantidad(it) > 0 }
                if (piezas.isNotEmpty()) p.printLine(titulo)
                piezas.forEach { p.printTwoColumns("  ${c.cantidad(it)} x ${it.etiqueta}", formatMoneyFromCents(it.cents * c.cantidad(it))) }
            }
            if (c.otroCents > 0) p.printTwoColumns("Otro importe", formatMoneyFromCents(c.otroCents))
        }
        p.printDivider()
        p.setAlignment(ESCPOSPrinter.TextAlignment.CENTER)
        p.feedLines(2)
        p.printLine("______________________")
        p.printLine("Firma de quien recibe")
        p.feedLines(3)
        p.cut()
        return p.getData()
    }
}
