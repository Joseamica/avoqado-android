package com.avoqado.pos.settings

import com.avoqado.pos.settings.presentation.consecuenciaDeLaCalificacion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lo que dice «Pedir calificación» en ESTE aparato: las estrellas sólo salen en la pantalla del cliente, ya pagado (25-dic-2026). */
class ConsecuenciaDeLaCalificacionTest {
    @Test
    fun `prendida y con el cliente eligiendo en su pantalla, dice cuando sale`() =
        assertEquals("Ya pagado, el cliente toca de 1 a 5 estrellas en su pantalla.", consecuenciaDeLaCalificacion(prendida = true, hayPantalla = true, clienteElige = true))

    @Test
    fun `en un aparato de una pantalla lo explica aunque este prendida`() =
        assertEquals("Este aparato no tiene pantalla para el cliente: aquí no se piden estrellas.", consecuenciaDeLaCalificacion(prendida = true, hayPantalla = false, clienteElige = false))

    /** De fábrica «El cliente elige propina y calificación» viene apagado: sin decirlo, el dueño la prende y no pasa nada. */
    @Test
    fun `prendida pero sin que el cliente pueda elegir dice que hay que prender`() =
        assertTrue(consecuenciaDeLaCalificacion(prendida = true, hayPantalla = true, clienteElige = false).contains("prende «El cliente elige propina y calificación»"))

    @Test
    fun `apagada dice que no se piden`() =
        assertEquals("No se le piden estrellas al cliente.", consecuenciaDeLaCalificacion(prendida = false, hayPantalla = true, clienteElige = true))
}
