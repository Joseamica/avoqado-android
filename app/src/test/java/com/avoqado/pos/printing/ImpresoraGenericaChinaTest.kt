package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:b0c28cec:D4 (3-dic): una térmica genérica china de 80 mm por USB imprimía «expedici椭» y «M閏ico»: viene en
 * modo chino (GB18030) de fábrica, y cada acento se juntaba con la letra siguiente en un carácter chino, con
 * cualquiera de las tres tablas. `FS .` sólo iba a la integrada de Sunmi; ahora va a TODA impresora, justo
 * después de `ESC @` (que en esas impresoras vuelve a prender el modo chino) y antes de la tabla de acentos.
 */
class ImpresoraGenericaChinaTest {

    @Test
    fun `P1 todo papel arranca con ESC arroba, FS punto y la tabla de acentos, en ese orden`() {
        for (papel in PaperWidth.entries) for (tabla in TablaDeAcentos.entries) {
            val bytes = ESCPOSPrinter(papel, tablaDeAcentos = tabla).apply { reset() }.getData()
            assertEquals("$papel $tabla", listOf<Byte>(0x1B, 0x40, 0x1C, 0x2E, 0x1B, 0x74, tabla.escT), bytes.take(7))
        }
    }

    @Test
    fun `P1 el recibo con acentos va en un solo byte por letra y nunca vuelve al modo chino`() {
        val recibo = ReceiptData(
            orderNumber = "7",
            orderType = "En tienda",
            items = listOf(ReceiptItem(name = "Café de olla", quantity = 1, unitPrice = 4500, totalPrice = 4500)),
            subtotal = 4500,
            taxAmount = 0,
            total = 4500,
            venueName = "Ciudad de México",
        )
        for (tabla in TablaDeAcentos.entries) {
            val bytes = sinImagenes(ESCPOSPrinter(PaperWidth.MM80, tablaDeAcentos = tabla).generateReceipt(recibo))
            assertEquals(listOf<Byte>(0x1B, 0x40, 0x1C, 0x2E), bytes.take(4))
            val mexico = "M".toByteArray() + tabla.codificar("é") + "xico".toByteArray()
            assertTrue("$tabla: «México» en un byte por letra", bytes.toList().windowed(mexico.size).any { it == mexico.toList() })
            // `FS &` prende el modo chino otra vez: nada del ticket lo manda.
            assertTrue(bytes.toList().windowed(2).none { it == listOf<Byte>(0x1C, 0x26) })
            // Y `ESC @` (que en estas impresoras también lo prende) sólo va al principio.
            assertEquals(1, bytes.toList().windowed(2).count { it == listOf<Byte>(0x1B, 0x40) })
        }
    }
}
