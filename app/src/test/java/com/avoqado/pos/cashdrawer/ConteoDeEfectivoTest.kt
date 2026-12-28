package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** hz:1d0a1223:D1: contar billetes y monedas llena el mismo total que la cajera escribía a mano, al centavo. */
class ConteoDeEfectivoTest {

    @Test
    fun `cada pieza vale lo suyo y todas se suman`() {
        val unaDeCadaUna = PiezaDeEfectivo.entries.fold(ConteoDeEfectivo()) { c, p -> c.con(p, 1) }

        assertEquals(
            listOf(100_000, 50_000, 20_000, 10_000, 5_000, 2_000, 2_000, 1_000, 500, 200, 100, 50, 20, 10),
            PiezaDeEfectivo.entries.map { it.cents },
        )
        assertEquals(190_880, unaDeCadaUna.totalCents)
    }

    @Test
    fun `el total del ejemplo real, con morralla y un importe suelto`() {
        val conteo = ConteoDeEfectivo()
            .con(PiezaDeEfectivo.BILLETE_200, 4)
            .con(PiezaDeEfectivo.BILLETE_100, 16)
            .con(PiezaDeEfectivo.CENTAVOS_10, 3)
            .conOtro("250.29")

        assertEquals(265_059, conteo.totalCents)
        assertEquals("2650.59", conteo.textoDelCampo)
    }

    @Test
    fun `lo que se escribe en el campo regresa a los mismos centavos`() {
        for (cents in listOf(0, 1, 29, 12_814, 99_999_999)) {
            val conteo = ConteoDeEfectivo().conOtro("${cents / 100}.${(cents % 100).toString().padStart(2, '0')}")
            assertEquals(cents, conteo.totalCents)
            // La cuenta que ya hacen «Abrir caja» y «Cerrar caja» con su campo.
            assertEquals(cents, (conteo.textoDelCampo.toDouble() * 100).roundToInt())
        }
    }

    @Test
    fun `el importe suelto no acepta lo que no es un importe`() {
        val conteo = ConteoDeEfectivo().conOtro("250")
        for (malo in listOf("250,5", "1,250", "2.505", "abc", "-5", "1.2.3", "1000000")) assertEquals(malo, conteo, conteo.conOtro(malo))
        assertEquals(50, conteo.conOtro(".5").totalCents)
        assertEquals(25_000, conteo.conOtro("250.").totalCents)
        assertEquals(0, conteo.conOtro(".").totalCents)
        assertEquals(0, conteo.conOtro("").totalCents)
    }

    @Test
    fun `el conteo mas grande posible cabe en los centavos de la caja`() {
        val lleno = PiezaDeEfectivo.entries.fold(ConteoDeEfectivo().conOtro("999999.99")) { c, p -> c.con(p, 1_000_000) }

        assertEquals(9_999L * 190_880 + 99_999_999, lleno.totalCents.toLong())
        assertEquals(0, lleno.con(PiezaDeEfectivo.BILLETE_500, -1).cantidad(PiezaDeEfectivo.BILLETE_500))
    }

    @Test
    fun `cada tecla agrega o quita la ultima cifra de lo elegido`() {
        val cien = PiezaDeEfectivo.BILLETE_100
        fun teclear(texto: String, pieza: PiezaDeEfectivo?) = texto.fold(ConteoDeEfectivo()) { c, t -> if (t == '.') c.conPunto() else c.conDigito(pieza, t - '0') }
        assertEquals(45, teclear("45", cien).cantidad(cien))
        assertEquals(7, teclear("007", cien).cantidad(cien))
        assertEquals("la quinta no cabe", 9_999, teclear("99999", cien).cantidad(cien))
        assertEquals(4, teclear("45", cien).sinLaUltima(cien).cantidad(cien))
        assertEquals(true, teclear("4", cien).sinLaUltima(cien).sinLaUltima(cien).vacio)
        for ((texto, queda) in listOf("250.29" to "250.29", ".5" to "0.5", "05" to "5", "1.2.3" to "1.23", "1.234" to "1.23", "1234567" to "123456")) {
            assertEquals(queda, teclear(texto, null).otro)
        }
        assertEquals("250.", teclear("250.2", null).sinLaUltima(null).otro)
        assertEquals("", ConteoDeEfectivo().sinLaUltima(null).otro)
    }

    @Test
    fun `quitar todo lo deja vacio`() {
        val conteo = ConteoDeEfectivo().con(PiezaDeEfectivo.MONEDA_5, 1)
        assertFalse(conteo.vacio)
        assertTrue(conteo.con(PiezaDeEfectivo.MONEDA_5, 0).vacio)
        assertFalse(ConteoDeEfectivo().conOtro("1").vacio)
    }

    @Test
    fun `el resumen dice lo mas grande y cuantos faltan`() {
        assertEquals("2 de $1,000, 4 de $500", ConteoDeEfectivo()
            .con(PiezaDeEfectivo.BILLETE_500, 4).con(PiezaDeEfectivo.BILLETE_1000, 2).resumen)
        assertEquals("1 de $20, 3 de $20 en moneda, $250.00 de otro importe", ConteoDeEfectivo()
            .con(PiezaDeEfectivo.MONEDA_20, 3).con(PiezaDeEfectivo.BILLETE_20, 1).conOtro("250").resumen)
        assertEquals("1 de $1,000, 1 de $500, 1 de $200 y 11 tipos más", PiezaDeEfectivo.entries.fold(ConteoDeEfectivo()) { c, p -> c.con(p, 1) }.resumen)
    }

    @Test
    fun `se guarda y se recupera igual`() {
        val conteo = ConteoDeEfectivo().con(PiezaDeEfectivo.MONEDA_20, 3).con(PiezaDeEfectivo.BILLETE_20, 1).conOtro("250.")
        assertEquals(conteo, ConteoDeEfectivo.recuperar(conteo.guardar()))
        assertEquals(ConteoDeEfectivo(), ConteoDeEfectivo.recuperar(ConteoDeEfectivo().guardar()))
    }
}
