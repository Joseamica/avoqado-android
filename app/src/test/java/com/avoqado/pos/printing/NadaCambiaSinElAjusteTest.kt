package com.avoqado.pos.printing

import com.avoqado.pos.printing.data.ESCPOSPrinter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:b0c28cec:D4/D5: el ajuste «Impresora genérica: corregir acentos y QR» viene apagado, y apagado NADA cambia. Cada papel
 * que imprime el POS (recibo, comanda, vale, corte, retiro, página de prueba, etiquetas y los demás de [PapelesDelPos]),
 * en cada conexión y ancho, sale byte por byte igual que en `develop` antes del ajuste.
 *
 * `dorados-de-develop.txt` lo sacó este mismo [PapelesDelPos] corrido en `develop` (84a38cf18) con su mapeo de entonces
 * ([PapelesDelPos.mapeoDeDevelop]). Nunca se edita a mano: si un cambio de papel es a propósito, se regenera en `develop`.
 */
class NadaCambiaSinElAjusteTest {

    private val dorados: Map<String, String> =
        javaClass.classLoader!!.getResource("impresion/dorados-de-develop.txt")!!.readText()
            .lines().filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { it.substringBefore(' ') to it.substringAfter(' ') }

    @Test
    fun `P1 sin el ajuste cada papel sale identico a develop en toda conexion y ancho`() {
        val hoy = PapelesDelPos.todos(ESCPOSPrinter::para) { it.empiezaEnUnByte }
        assertEquals("los mismos papeles que en develop", dorados.keys, hoy.keys)
        val distintos = hoy.filter { (llave, bytes) -> PapelesDelPos.huella(bytes) != dorados[llave] }.keys
        assertTrue("distintos a develop: $distintos", distintos.isEmpty())
    }

    @Test
    fun `P1 sin el ajuste el mapeo de cada impresora es el de develop`() {
        for (p in PapelesDelPos.impresoras) {
            assertEquals(p.id, PapelesDelPos.unByteDeDevelop(p), p.empiezaEnUnByte)
            assertEquals(p.id, PapelesDelPos.mapeoDeDevelop(p).apply { reset() }.getData().toList(), ESCPOSPrinter.para(p).apply { reset() }.getData().toList())
        }
    }
}
