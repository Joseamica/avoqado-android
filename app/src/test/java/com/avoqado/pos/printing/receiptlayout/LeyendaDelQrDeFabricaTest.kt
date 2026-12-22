package com.avoqado.pos.printing.receiptlayout

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Glosario de un mismo nombre (hz:abdd85a0:D2): la leyenda de fábrica del QR cambió de «recibo» a «ticket». Las plantillas
 * guardadas, y el SERVIDOR al mandarla a los aparatos, traen la de ANTES: también es de fábrica, así que se imprime la de hoy
 * y, sin autofactura, la que no promete factura. Una leyenda propia del negocio no se toca.
 */
class LeyendaDelQrDeFabricaTest {

    private val base = GoldenFixtures.read(GoldenFixtures.files().first { it.name == "qr-sin-autofactura.32.json" }).input

    private fun leyenda(caption: String, autofactura: Boolean): String {
        val input = base.copy(sale = base.sale.copy(receiptUrl = "https://x.example/r", autofacturaAvailable = autofactura, pagos = null))
        val lines = ReceiptLayoutInterpreter.interpret(listOf(ReceiptBlock.Qr(caption)), input, 32)
        return lines.filterIsInstance<LogicalLine.Text>().map { it.text }.filter { it.startsWith("Escanea") || it.startsWith("Síguenos") }.joinToString(" ")
    }

    @Test
    fun `P1 la leyenda de fabrica de antes cuenta como de fabrica`() {
        assertEquals("Escanea para tu ticket digital", leyenda("Escanea para tu recibo y factura", autofactura = false))
        assertEquals("Escanea para tu ticket y factura", leyenda("Escanea para tu recibo y factura", autofactura = true))
    }

    @Test
    fun `la de hoy sin factura cae a ticket digital y una propia no se toca`() {
        assertEquals("Escanea para tu ticket digital", leyenda("Escanea para tu ticket y factura", autofactura = false))
        assertEquals("Síguenos y factura", leyenda("Síguenos y factura", autofactura = false))
    }
}
