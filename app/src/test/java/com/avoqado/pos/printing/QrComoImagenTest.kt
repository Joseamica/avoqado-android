package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.SavedPrinter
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
    fun `P1 mismo punto que el nativo - 7 puntos por modulo, con 4 modulos en blanco alrededor`() {
        val modulos = Encoder.encode(liga, ErrorCorrectionLevel.M).matrix.width
        for (paper in PaperWidth.entries) {
            val qr = ESCPOSPrinter.qrRaster(liga, 7, paper.dots)!!
            assertEquals("$paper", (modulos + 8) * 7, qr.widthDots)
            assertEquals("$paper", (modulos + 8) * 7, qr.heightDots)
            val q = 4 * 7
            for (y in 0 until qr.heightDots) for (x in 0 until qr.widthDots) {
                if (y in q until qr.heightDots - q && x in q until qr.widthDots - q) continue
                val negro = (qr.bits[y * qr.widthBytes + x / 8].toInt() shr (7 - x % 8)) and 1 == 1
                assertFalse("$paper: zona muda en ($x,$y)", negro)
            }
        }
    }

    @Test
    fun `P1 el QR de la tarjeta de regalo se lee aunque el texto vaya pegado, sin ningun margen extra al leerlo`() {
        val p = SavedPrinter(name = "POS-80", connectionType = "usb", address = "x", paperWidthMm = 58, corregirAcentosYQr = true)
        val tarjeta = ESCPOSPrinter.para(p).generateGiftCardCertificate(
            com.avoqado.pos.printing.data.CertificadoDeTarjeta("Café", 100.0, null, null, null, liga, "K7QZ-ABCD", "ABCD", null),
        )
        assertEquals(listOf(liga), qrsDelPapel(tarjeta, blancoExtra = 0))
    }

    @Test
    fun `P1 un contenido con enie o fuera de Latin-1 se lee igual - UTF-8`() {
        for (contenido in listOf("https://r/x/" + Char(0x00F1), "https://r/x/" + Char(0x20AC))) {
            assertEquals(listOf(contenido), qrsDelPapel(papel(PaperWidth.MM58, contenido)))
        }
    }

    @Test
    fun `P1 el ancho en bytes del QR nunca pasa del area que queda - Codex r5`() {
        for (maxDots in 120..520) {
            val qr = ESCPOSPrinter.qrRaster(liga, 7, maxDots) ?: continue
            assertTrue("$maxDots: ${qr.widthBytes * 8}", qr.widthBytes * 8 <= maxDots)
        }
        // 58 mm con 15 columnas de margen: quedan 180 puntos.
        val bytes = ESCPOSPrinter(PaperWidth.MM58, leftMarginChars = 15, qrComoImagen = true).renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        assertTrue(imagenesDelPapel(bytes).single().anchoPuntos <= 360 - 15 * 12)
        assertEquals(listOf(liga), qrsDelPapel(bytes))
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
        // Con el margen real medido (6 columnas) cabe con su zona muda en los 288 puntos que quedan (360 seguros − 72), a 6 o 7
        // puntos por módulo, y se lee sin agregarle blanco.
        val normal = ESCPOSPrinter(PaperWidth.MM58, leftMarginChars = 6, qrComoImagen = true).renderReceipt(listOf(LogicalLine.Qr(liga))) { _, _ -> null }
        val modulos = Encoder.encode(liga, ErrorCorrectionLevel.M).matrix.width + 8
        val alto = imagenesDelPapel(normal).single().alto
        assertTrue("$alto", alto <= 360 - 6 * 12 && alto / modulos >= 6)
        assertEquals(listOf(liga), qrsDelPapel(normal, blancoExtra = 0))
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
