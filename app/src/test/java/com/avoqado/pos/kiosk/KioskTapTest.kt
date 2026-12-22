package com.avoqado.pos.kiosk

import com.avoqado.pos.kiosk.data.KioskTap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * La fila de una llegada del kiosco que guardó una versión anterior (Modo Autoservicio 0.e): «Operaciones por revisar» la
 * lee con [KioskTap.parse]. Lo que guarda no depende de ningún reloj del aparato: el cierre que vio la persona (hora del
 * SERVIDOR) y cuánto faltaba para él.
 */
class KioskTapTest {

    private val C = "2026-10-28T19:20:00.000Z"

    @Test
    fun `payload y parse van y vienen, y lo invalido es null`() {
        assertEquals(KioskTap.Saved("v1", C, 900_000), KioskTap.parse(KioskTap.payload("v1", C, 900_000)))
        assertEquals("""{"venueId":"v1","closesAt":"$C","msBeforeClose":900000}""", KioskTap.payload("v1", C, 900_000))
        assertNull(KioskTap.parse(null))
        assertNull(KioskTap.parse("{}"))
        assertNull(KioskTap.parse("no es json"))
        assertNull(KioskTap.parse("""{"venueId":"v1","closesAt":"$C","msBeforeClose":0}"""))
    }
}
