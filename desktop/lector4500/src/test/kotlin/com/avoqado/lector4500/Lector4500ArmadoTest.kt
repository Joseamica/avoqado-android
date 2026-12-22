package com.avoqado.lector4500

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * El lector se arma UNA vez por espera (hz:45c542ef:D1, sesión del dedo 9-dic): la caja espera el dedo en tramos de 1 s, y
 * volver a escribir «espera el dedo» en cada tramo hacía parpadear la luz y perdía el dedo que llegaba justo en ese momento.
 */
class Lector4500ArmadoTest {
    private class SinDedo : Transporte {
        val modos = mutableListOf<Int>()
        override fun leerRegistros(registro: Int, cuantos: Int) = ByteArray(cuantos)
        override fun escribirRegistros(registro: Int, valores: ByteArray) {
            if (registro == 0x4e) modos += valores[0].toInt() and 0xff
        }
        override fun leerInterrupcion(ms: Int): ByteArray? { Thread.sleep(ms.toLong()); return null }
        override fun leerImagen(largoMaximo: Int, ms: Int) = ByteArray(0)
        override fun close() {}
    }

    @Test
    fun `dos tramos seguidos sin dedo arman el lector una sola vez`() {
        val usb = SinDedo()
        val lector = Lector4500(usb)
        repeat(2) { runCatching { lector.capturar(1) } }
        assertEquals(listOf(0x10), usb.modos)
    }

    @Test
    fun `al apagarlo se vuelve a armar en la siguiente espera`() {
        val usb = SinDedo()
        val lector = Lector4500(usb)
        runCatching { lector.capturar(1) }
        lector.apagar()
        runCatching { Lector4500(usb).capturar(1) }
        assertEquals(listOf(0x10, 0x70, 0x10), usb.modos)
    }
}
