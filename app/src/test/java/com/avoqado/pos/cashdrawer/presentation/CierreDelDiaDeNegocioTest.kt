package com.avoqado.pos.cashdrawer.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** «Cierre del día» con el día de negocio (hz:117e7d39:D12): dice de qué día es y no confunde «cero» con «sin ventas». */
class CierreDelDiaDeNegocioTest {

    @Test
    fun `P1 con el SERVIDOR nuevo dice el dia y que va de 4 00 a 4 00`() {
        assertEquals(
            "Viernes 4 de diciembre · de 4:00 a. m. a 4:00 a. m.",
            textoDelDiaDelCierre("2026-12-04T10:00:00.000Z", "America/Mexico_City"),
        )
        assertEquals(
            "Viernes 4 de diciembre · de 4:00 a. m. a 4:00 a. m.",
            textoDelDiaDelCierre("2026-12-04T12:00:00.000Z", "America/Tijuana"),
        )
    }

    @Test
    fun `con un SERVIDOR que todavia corta a medianoche, solo la fecha`() {
        assertEquals("Sábado 5 de diciembre", textoDelDiaDelCierre("2026-12-05T06:00:00.000Z", "America/Mexico_City"))
    }

    @Test
    fun `un from ilegible no ensena nada`() {
        assertNull(textoDelDiaDelCierre("", "America/Mexico_City"))
        assertNull(textoDelDiaDelCierre("ayer", "America/Mexico_City"))
    }

    @Test
    fun `P1 cobros que suman cero no se ven como un dia sin ventas ni se inventan devoluciones`() {
        assertEquals("Sin ventas hoy", etiquetaSinDesglose(0))
        // Una venta con su devolución (2) o una sola cortesía cerrada con un cobro de $0 (1).
        assertEquals("Sin importe (cortesías o devoluciones)", etiquetaSinDesglose(2))
        assertEquals("Sin importe (cortesías o devoluciones)", etiquetaSinDesglose(1))
    }
}
