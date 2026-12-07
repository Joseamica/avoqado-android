package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.printing.presentation.aplicarCambiosDelUsuario
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:b0c28cec:D4/D5 (3-dic): una térmica genérica china de 80 mm por USB imprimía «expedici椭» y «M閏ico» (arranca en modo
 * chino, GB18030) y el QR como texto (no conoce `GS ( k`). El arreglo es un ajuste POR IMPRESORA, apagado por default:
 * «Impresora genérica: corregir acentos y QR». Prendido: `FS .` justo después de `ESC @` y el QR como imagen `GS v 0`.
 * Apagado: lo de siempre (lo fija `NadaCambiaSinElAjusteTest`).
 */
class ImpresoraGenericaChinaTest {

    private fun impresora(conexion: String, mm: Int = 80, ajuste: Boolean, tabla: TablaDeAcentos = TablaDeAcentos.WINDOWS_1252) =
        SavedPrinter(
            name = "POS-80", connectionType = conexion, address = "usb:1fc9:2016", paperWidthMm = mm,
            tablaDeAcentos = tabla.name.takeIf { tabla != TablaDeAcentos.WINDOWS_1252 }, corregirAcentosYQr = ajuste,
        )

    private val papeles = PapelesDelPos.todos(ESCPOSPrinter::para) { it.empiezaEnUnByte }

    @Test
    fun `P1 con el ajuste todo papel arranca con ESC arroba, FS punto y la tabla de acentos, en ese orden`() {
        for (conexion in listOf("usb", "wifi", "bluetooth")) for (mm in listOf(58, 72, 80)) for (tabla in TablaDeAcentos.entries) {
            val p = impresora(conexion, mm, ajuste = true, tabla = tabla)
            assertTrue(p.empiezaEnUnByte)
            val bytes = ESCPOSPrinter.para(p).apply { reset() }.getData()
            assertEquals("$conexion $mm $tabla", listOf<Byte>(0x1B, 0x40, 0x1C, 0x2E, 0x1B, 0x74, tabla.escT), bytes.take(7))
        }
    }

    @Test
    fun `P1 con el ajuste el recibo lleva los acentos en un byte, nunca vuelve al modo chino, y su QR se lee como imagen`() {
        for (tabla in TablaDeAcentos.entries) {
            val p = impresora("usb", ajuste = true, tabla = tabla)
            val bytes = ESCPOSPrinter.para(p).generateReceipt(reciboConAcentos)
            assertEquals(listOf<Byte>(0x1B, 0x40, 0x1C, 0x2E), bytes.take(4))
            val texto = sinImagenes(bytes)
            val mexico = "M".toByteArray() + tabla.codificar("é") + "xico".toByteArray()
            assertTrue("$tabla: «México» en un byte por letra", texto.toList().windowed(mexico.size).any { it == mexico.toList() })
            // `FS &` prende el modo chino otra vez: nada del ticket lo manda. Y `ESC @` (que también lo prende) sólo al principio.
            assertTrue(texto.toList().windowed(2).none { it == listOf<Byte>(0x1C, 0x26) })
            assertEquals(1, texto.toList().windowed(2).count { it == listOf<Byte>(0x1B, 0x40) })
            // El QR: como imagen que el teléfono lee, y nada del comando nativo.
            assertEquals(listOf(LIGA), qrsDelPapel(bytes))
            assertFalse(texto.toList().windowed(3).any { it == listOf<Byte>(0x1D, 0x28, 0x6B) })
        }
    }

    @Test
    fun `P1 con el ajuste el vale externo y la tarjeta de regalo tambien llevan su QR como imagen que se lee`() {
        val p = impresora("wifi", mm = 58, ajuste = true)
        val vale = ESCPOSPrinter.para(p).generateAreaTicket(
            com.avoqado.pos.printing.data.model.AreaTicketData(
                areaTicketCode = "9470000015", areaName = "Cafetería", items = emptyList(), totalCents = 0, externalRoute = true,
            ),
        )
        assertEquals(listOf("9470000015"), qrsDelPapel(vale))
        val tarjeta = ESCPOSPrinter.para(p).generateGiftCardCertificate(
            com.avoqado.pos.printing.data.CertificadoDeTarjeta("Café", 100.0, null, null, null, LIGA, "K7QZ-ABCD", "ABCD", null),
        )
        assertEquals(listOf(LIGA), qrsDelPapel(tarjeta))
    }

    @Test
    fun `P1 la integrada recibe FS punto con o sin ajuste, y las demas sin ajuste no`() {
        assertTrue(impresora("internal", ajuste = false).empiezaEnUnByte)
        for (conexion in listOf("usb", "wifi", "bluetooth")) assertFalse(conexion, impresora(conexion, ajuste = false).empiezaEnUnByte)
        // Sin ajuste, el corte y el retiro de una USB arrancan como siempre: sin `FS .`.
        for (llave in listOf("usb-80/corte", "usb-80/retiro", "wifi-58/corte-parcial")) {
            assertEquals(llave, listOf<Byte>(0x1B, 0x40, 0x1B, 0x74, 0x10), papeles.getValue(llave).take(5))
        }
        assertEquals(listOf<Byte>(0x1B, 0x40, 0x1C, 0x2E), papeles.getValue("internal-80/corte").take(4))
    }

    @Test
    fun `P1 en la integrada el ajuste no cambia ni un byte, tampoco la de Sunmi guardada por Bluetooth`() {
        // Codex r3, bloqueante 3: la integrada ya arranca con `FS .` y sí conoce el QR nativo; el ajuste ahí no se ofrece ni se obedece.
        val integradas = listOf(58, 72, 80).map { mm ->
            SavedPrinter(id = "internal-$mm", name = "Impresora integrada", connectionType = "internal", address = "internal", paperWidthMm = mm, dateAdded = 0)
        } + SavedPrinter(id = "bt-inner", name = "Inner Printer", connectionType = "bluetooth", address = "00:11:22:33:44:55", paperWidthMm = 58, dateAdded = 0)
        assertTrue(integradas.all { it.esIntegrada })
        val apagado = PapelesDelPos.todos(ESCPOSPrinter::para, integradas) { it.empiezaEnUnByte }
        val prendido = PapelesDelPos.todos(ESCPOSPrinter::para, integradas.map { it.copy(corregirAcentosYQr = true) }) { it.empiezaEnUnByte }
        assertEquals(apagado.mapValues { PapelesDelPos.huella(it.value) }, prendido.mapValues { PapelesDelPos.huella(it.value) })
        assertFalse(impresora("bluetooth", ajuste = false).esIntegrada)
        // El nombre «InnerPrinter» sólo cuenta por Bluetooth: una de red o USB que alguien bautizó así sí ofrece el ajuste.
        for (conexion in listOf("usb", "wifi")) {
            val p = SavedPrinter(name = "Inner Printer", connectionType = conexion, address = "x", corregirAcentosYQr = true)
            assertFalse(conexion, p.esIntegrada)
            assertTrue(conexion, p.corregirAcentosYQrVigente)
        }
    }

    @Test
    fun `P1 una impresora guardada antes del ajuste lo lee apagado, y prendido se guarda`() {
        val json = Json { ignoreUnknownKeys = true }
        val vieja = """[{"id":"a","name":"POS-80","connectionType":"usb","address":"usb:1fc9:2016","paperWidthMm":80}]"""
        assertFalse(json.decodeFromString<List<SavedPrinter>>(vieja).single().corregirAcentosYQr)
        val prendida = impresora("usb", ajuste = true)
        assertTrue(json.decodeFromString<SavedPrinter>(json.encodeToString(prendida)).corregirAcentosYQr)
    }

    @Test
    fun `P1 prender el ajuste en la hoja se guarda sin pisar lo que el servicio corrigio`() {
        val abierta = impresora("wifi", ajuste = false).copy(address = "192.168.1.50")
        val vigente = abierta.copy(address = "192.168.1.77") // el servicio halló la impresora en otra IP mientras tanto
        val guardada = aplicarCambiosDelUsuario(vigente, abierta, abierta.copy(corregirAcentosYQr = true))
        assertTrue(guardada.corregirAcentosYQr)
        assertEquals("192.168.1.77", guardada.address)
        // Y apagarlo otra vez también se guarda.
        assertFalse(aplicarCambiosDelUsuario(guardada, guardada, guardada.copy(corregirAcentosYQr = false)).corregirAcentosYQr)
    }

    private companion object {
        const val LIGA = "https://dashboard.avoqado.io/receipts/public/cmabc123def456ghi789jkl0"
        val reciboConAcentos = com.avoqado.pos.printing.data.model.ReceiptData(
            orderNumber = "7", orderType = "En tienda",
            items = listOf(com.avoqado.pos.printing.data.model.ReceiptItem(name = "Café de olla", quantity = 1, unitPrice = 4500, totalPrice = 4500)),
            subtotal = 4500, taxAmount = 0, total = 4500, venueName = "Ciudad de México", receiptUrl = LIGA,
        )
    }
}
