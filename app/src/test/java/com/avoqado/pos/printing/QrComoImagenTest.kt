package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.receiptlayout.LogicalLine
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:b0c28cec:D5 (3-dic): una térmica genérica no conocía el QR nativo (`GS ( k`) y escribía su contenido como
 * texto («1A21C1E1I1P0https://…»). Con el ajuste «Impresora genérica» de esa impresora el QR sale como imagen
 * (`GS v 0`, lo mismo que el logo), al mismo tamaño de punto que el nativo. Se comprueba leyéndolo como el teléfono
 * del cliente. Sin el ajuste sale el nativo de siempre (ver `NadaCambiaSinElAjusteTest`).
 */
class QrComoImagenTest {

    private val liga = "https://dashboard.avoqado.io/receipts/public/cmabc123def456ghi789jkl0"

    private fun papel(paper: PaperWidth, contenido: String): ByteArray =
        ESCPOSPrinter(paper, qrComoImagen = true).renderReceipt(listOf(LogicalLine.Qr(contenido))) { _, _ -> null }

    @Test
    fun `P1 el QR del recibo sale como imagen centrada y el telefono lo lee en cada papel`() {
        for (paper in PaperWidth.entries) {
            val bytes = papel(paper, liga)
            assertEquals("$paper", listOf(liga), qrsDelPapel(bytes))
            val sinPuntos = sinImagenes(bytes).toList()
            assertFalse("$paper: nada de GS ( k", sinPuntos.windowed(3).any { it == listOf<Byte>(0x1D, 0x28, 0x6B) })
            val img = imagenesDelPapel(bytes).single()
            assertEquals(listOf<Byte>(0x1B, 0x61, 0x01), bytes.copyOfRange(img.inicio - 3, img.inicio).toList())
            assertTrue("$paper: cabe", img.anchoPuntos <= paper.dots)
        }
    }

    @Test
    fun `P1 mismo tamano que el nativo - 7 puntos por modulo, sin zona muda que alargue el ticket`() {
        val modulos = Encoder.encode(liga, ErrorCorrectionLevel.M).matrix.width
        for (paper in PaperWidth.entries) {
            val qr = ESCPOSPrinter.qrRaster(liga, 7, paper.dots)!!
            assertEquals("$paper", modulos * 7, qr.heightDots)
            assertEquals("$paper", modulos * 7, qr.widthDots)
        }
    }

    @Test
    fun `P1 un contenido con enie o fuera de Latin-1 se lee igual - UTF-8`() {
        for (contenido in listOf("https://r/x/" + Char(0x00F1), "https://r/x/" + Char(0x20AC))) {
            assertEquals(listOf(contenido), qrsDelPapel(papel(PaperWidth.MM58, contenido)))
        }
    }

    @Test
    fun `P2 un QR que no cabe a 7 puntos baja el punto hasta caber, y se sigue leyendo`() {
        val larga = "https://dashboard.avoqado.io/receipts/public/" + "a".repeat(300)
        val modulos = Encoder.encode(larga, ErrorCorrectionLevel.M).matrix.width
        assertTrue("la prueba necesita uno que no quepa en 58 mm a 7", modulos * 7 > PaperWidth.MM58.dots)
        val bytes = papel(PaperWidth.MM58, larga)
        val img = imagenesDelPapel(bytes).single()
        assertTrue(img.anchoPuntos <= PaperWidth.MM58.dots)
        assertEquals(listOf(larga), qrsDelPapel(bytes))
    }

    @Test
    fun `P1 con margen izquierdo el QR cabe en lo que queda y se lee - Codex r1`() {
        // 58 mm con 16 columnas de margen (192 puntos): quedan 192 de 384. A 7 puntos la liga mide más y se recortaría.
        val bytes = ESCPOSPrinter(PaperWidth.MM58, leftMarginChars = 16, qrComoImagen = true)
            .renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        val img = imagenesDelPapel(bytes).single()
        assertTrue("${img.anchoPuntos}", img.anchoPuntos <= PaperWidth.MM58.dots - 16 * 12)
        assertEquals(listOf(liga), qrsDelPapel(bytes))
        // Con el margen real medido (6 columnas) el QR sale a su tamaño de siempre.
        val normal = ESCPOSPrinter(PaperWidth.MM58, leftMarginChars = 6, qrComoImagen = true).renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        assertEquals(ESCPOSPrinter.qrRaster(liga, 7, PaperWidth.MM58.dots)!!.heightDots, imagenesDelPapel(normal).single().alto)
    }

    @Test
    fun `P1 en 58 mm el QR cabe tambien en una Epson de 180 dpi con margen - Codex r2`() {
        // Una Epson en modo 58 mm imprime 360 puntos, no 384: con 9 columnas de margen le quedan 252.
        val bytes = ESCPOSPrinter(PaperWidth.MM58, leftMarginChars = 9, qrComoImagen = true)
            .renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        val img = imagenesDelPapel(bytes).single()
        assertTrue("${img.anchoPuntos}", img.anchoPuntos <= 360 - 9 * 12)
        assertEquals(listOf(liga), qrsDelPapel(bytes))
    }

    @Test
    fun `P2 lo que no entra en un QR sale como texto - el ticket nunca se queda a medias`() {
        val enorme = "x".repeat(5000) // más de lo que cabe en el QR más grande con corrección M
        val bytes = papel(PaperWidth.MM80, enorme)
        assertTrue(imagenesDelPapel(bytes).isEmpty())
        assertTrue(String(bytes, Charsets.ISO_8859_1).contains("x".repeat(48)))
        assertNull(ESCPOSPrinter.qrRaster("hola", 7, maxDots = 20)) // 21 módulos no caben ni a 1 punto
    }

    @Test
    fun `P1 sin el ajuste el QR sale nativo como siempre`() {
        val bytes = ESCPOSPrinter(PaperWidth.MM80)
            .renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        assertTrue(imagenesDelPapel(bytes).isEmpty())
        assertTrue(bytes.toList().windowed(3).any { it == listOf<Byte>(0x1D, 0x28, 0x6B) })
    }
}
