package com.avoqado.pos.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:05efe1a4:D3: la misma tabla que `palabrasDelPaquete` del SERVIDOR, más el SERVIDOR viejo, que no manda los tipos. */
class PalabrasDelPaqueteTest {
    private fun palabras(vararg tipos: String?) = palabrasDelPaquete(tipos.toList()).let { it.reserva to it.unidades }

    @Test
    fun `puras clases, puras citas y lo mezclado`() {
        assertEquals("clase" to "clases", palabras("CLASS", "CLASS"))
        assertEquals("cita" to "créditos", palabras("APPOINTMENTS_SERVICE"))
        assertEquals("clase o cita" to "créditos", palabras("CLASS", "APPOINTMENTS_SERVICE"))
    }

    @Test
    fun `un shake no decide la palabra, pero ya no todo son clases`() {
        assertEquals("clase" to "créditos", palabras("CLASS", "FOOD_AND_BEV"))
        assertEquals("cita" to "créditos", palabras("APPOINTMENTS_SERVICE", "FOOD_AND_BEV"))
    }

    @Test
    fun `sin tipo, vacio, de evento o uno que esta app no conoce`() {
        assertEquals("clase o cita" to "créditos", palabras("CLASS", null))
        assertEquals("clase o cita" to "créditos", palabras())
        assertEquals("clase o cita" to "créditos", palabras("EVENT"))
        assertEquals("clase o cita" to "créditos", palabras("ALGO_NUEVO"))
    }

    @Test
    fun `un SERVIDOR viejo que no manda los tipos lee lo de siempre`() {
        assertEquals("clase" to "clases", palabrasDelPaquete(null).let { it.reserva to it.unidades })
        assertNull(tiposLeidos(listOf(null, null)))
        assertNull(tiposLeidos(emptyList()))
        assertEquals(listOf("CLASS", null), tiposLeidos(listOf("CLASS", null)))
    }
}
