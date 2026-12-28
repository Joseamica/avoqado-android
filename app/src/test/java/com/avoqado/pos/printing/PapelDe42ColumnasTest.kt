package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.SavedPrinter
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * La Galeterie (5-oct): su impresora de barra es de 80 mm pero sólo imprime 512 puntos (42 columnas), no 576 (48).
 * Con «80mm» cada línea de 48 columnas se pasaba del borde: el código del vale salía a medias («90219») y el «$73.00»
 * quedaba en «$». Un rollo de 80 mm con área de 72 mm a 180 dpi es lo normal en estas impresoras.
 */
class PapelDe42ColumnasTest {

    @Test
    fun `el papel de 42 columnas mide 42 columnas y 512 puntos`() {
        assertEquals(42, PaperWidth.MM72.charsPerLine)
        assertEquals(512, PaperWidth.MM72.dots)
    }

    @Test
    fun `los anchos de siempre no cambian`() {
        assertEquals(32, PaperWidth.MM58.charsPerLine)
        assertEquals(384, PaperWidth.MM58.dots)
        assertEquals(48, PaperWidth.MM80.charsPerLine)
        assertEquals(576, PaperWidth.MM80.dots)
    }

    @Test
    fun `una impresora guardada con 72 usa el papel de 42 columnas y las demas siguen igual`() {
        fun papel(mm: Int) = SavedPrinter(id = "p", name = "BARRA", connectionType = "USB", address = "x", paperWidthMm = mm).paperWidth
        assertEquals(PaperWidth.MM72, papel(72))
        assertEquals(PaperWidth.MM58, papel(58))
        assertEquals(PaperWidth.MM80, papel(80))
        assertEquals("Un valor raro cae al de 80 como antes", PaperWidth.MM80, papel(60))
    }

    @Test
    fun `una fila de dos columnas y un divisor miden justo el papel de 42 columnas`() {
        val impresora = ESCPOSPrinter(paperWidth = PaperWidth.MM72)
        impresora.printTwoColumns("Importe de referencia", "\$73.00")
        impresora.printDivider('=')

        val (fila, divisor) = String(impresora.getData(), Charsets.ISO_8859_1).lines()
        assertEquals(42, fila.length)
        assertEquals("El importe termina en su sitio", "\$73.00", fila.takeLast(6))
        assertEquals(42, divisor.length)
    }

    /** hz:d97109a2:D4: tronaba y la hoja entera no salía («Mesa 10 · ¡MARCHAR Plato fuerte!» mide 32, el rollo de 58 mm también). */
    @Test
    fun `un valor que no cabe junto a su titulo baja a los renglones que ocupe`() {
        val tipo = "Mesa 10 · ¡MARCHAR Plato fuerte! · REIMPRESIÓN"
        val lineas = String(ESCPOSPrinter(paperWidth = PaperWidth.MM58).apply { printTwoColumns("Tipo:", tipo) }.getData(), Charsets.ISO_8859_1)
            .trimEnd('\n').lines()
        assertEquals(3, lineas.size)
        assertEquals("Tipo:", lineas[0])
        assertEquals(32, lineas[1].length)
        assertEquals(tipo.length - 32, lineas[2].length)
    }

    /** hz:9a3fa1e1:D2: con un nombre de cuenta y un tiempo largos, la hoja de liberar no pierde ninguno de los dos. */
    @Test
    fun `la hoja de liberar conserva la mesa y el tiempo en papel angosto y ancho`() {
        // El punto medio sale en la tabla de la impresora, no en ISO: aquí se compara todo menos él.
        fun tipo(papel: PaperWidth, texto: String) =
            String(ESCPOSPrinter(paperWidth = papel).apply { printTwoColumns("Tipo:", texto) }.getData(), Charsets.ISO_8859_1).trimEnd('\n').lines()
        fun palabras(texto: String) = Regex("[A-Za-z0-9]+").findAll(texto).map { it.value }.toList()
        val corta = "Mesa M4 · LIBERAR · Postres"
        val larga = "Cumple de Fernanda y sus amigas · LIBERAR · Segundo plato fuerte"
        for (papel in listOf(PaperWidth.MM58, PaperWidth.MM80)) {
            assertEquals(palabras(corta), palabras(tipo(papel, corta).single()).drop(1))
            val renglones = tipo(papel, larga)
            assertEquals("Tipo:", renglones.first())
            assertEquals(palabras(larga).joinToString(""), palabras(renglones.drop(1).joinToString("")).joinToString(""))
            assertEquals(larga.length, renglones.drop(1).sumOf { it.length })
        }
    }

    /** hz:0dc01bdd:D1: visto en papel de 80 mm: con «Para llevar» y el tiempo salía «Ti Mesa M1 · …», y en 58 mm partía las palabras. */
    @Test
    fun `la comanda no corta el titulo ni las palabras del tipo`() {
        fun renglones(papel: PaperWidth, tipo: String) = String(ESCPOSPrinter(paperWidth = papel).generateKitchenTicket(
            com.avoqado.pos.printing.data.model.KitchenTicketData(orderNumber = "ORD-1", orderType = tipo, items = emptyList())), Charsets.ISO_8859_1)
            .lines().map { it.replace(Regex("[^A-Za-z0-9: ]"), "").trim() }
        fun delTipo(papel: PaperWidth, tipo: String) = renglones(papel, tipo).let { r -> r.drop(r.indexOfFirst { it.startsWith("Ti") }).takeWhile { it.isNotEmpty() } }
        val larga = "Mesa M1 - Para llevar - Postres - REIMPRESION"
        for (papel in listOf(PaperWidth.MM58, PaperWidth.MM72, PaperWidth.MM80)) {
            val salio = delTipo(papel, larga)
            assertEquals("Tipo:", salio.first())
            assertEquals(Regex("[A-Za-z0-9]+").findAll(larga).map { it.value }.toList(), salio.drop(1).flatMap { it.split(Regex(" +")) })
        }
        assertEquals("Tipo:                Para llevar", delTipo(PaperWidth.MM58, "Para llevar").single())
    }

    @Test
    fun `el reset fija el area de impresion en 512 puntos para este papel`() {
        val comando = ESCPOSPrinter(paperWidth = PaperWidth.MM72).apply { reset() }.getData()
        // GS W nL nH con 512 = 0x0200 → 1D 57 00 02
        val enHex = comando.joinToString(" ") { "%02X".format(it) }
        assert(enHex.contains("1D 57 00 02")) { "No fija 512 puntos: $enHex" }
    }
}
