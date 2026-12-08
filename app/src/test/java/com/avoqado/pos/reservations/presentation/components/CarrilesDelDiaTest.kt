package com.avoqado.pos.reservations.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:fa9494ad:D10: lo que se cruza en la vista del día va lado a lado, no encimado. */
class CarrilesDelDiaTest {

    private fun h(hora: Int, min: Int = 0) = hora * 60 + min

    @Test
    fun `sin cruces cada bloque usa todo el ancho`() {
        val r = repartirEnCarriles(listOf(h(10) to h(11), h(12) to h(13)))
        assertEquals(listOf(Carril(0, 1), Carril(0, 1)), r)
    }

    @Test
    fun `una clase y una cita a la misma hora van lado a lado`() {
        // Pilates 18:00–19:00 y la cita 18:00–18:45: antes la clase tapaba la cita.
        val r = repartirEnCarriles(listOf(h(18) to h(18, 45), h(18) to h(19)))
        assertEquals(2, r[0].total)
        assertEquals(2, r[1].total)
        assertEquals(setOf(0, 1), setOf(r[0].indice, r[1].indice))
    }

    @Test
    fun `el carril que se libera se reusa dentro del mismo grupo`() {
        // A 10–11, B 10:30–11:30, C 11–12: C cabe donde terminó A; los tres son un grupo de 2 columnas.
        val r = repartirEnCarriles(listOf(h(10) to h(11), h(10, 30) to h(11, 30), h(11) to h(12)))
        assertEquals(listOf(Carril(0, 2), Carril(1, 2), Carril(0, 2)), r)
    }

    @Test
    fun `dos bloques que sólo se tocan no se cruzan`() {
        val r = repartirEnCarriles(listOf(h(10) to h(11), h(11) to h(12)))
        assertEquals(listOf(Carril(0, 1), Carril(0, 1)), r)
    }

    @Test
    fun `tres a la vez son tres columnas y el resto del día sigue a lo ancho`() {
        val r = repartirEnCarriles(listOf(h(9) to h(10), h(9) to h(10), h(9, 15) to h(9, 45), h(15) to h(16)))
        assertEquals(listOf(3, 3, 3, 1), r.map { it.total })
        assertEquals(setOf(0, 1, 2), r.take(3).map { it.indice }.toSet())
        assertEquals(Carril(0, 1), r[3])
    }

    @Test
    fun `sin bloques no hay carriles`() {
        assertEquals(emptyList<Carril>(), repartirEnCarriles(emptyList()))
    }
}
