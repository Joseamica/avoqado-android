package com.avoqado.pos.navigation

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** El reloj y las iniciales ocupan 108 dp a la izquierda; las pestañas nunca se les enciman ni se cortan. */
class BarraDeAbajoTest {
    private fun forma(ancho: Int, pestanas: Int) = formaDeLaBarra(ancho.dp, izquierda = 108.dp, pestanas = pestanas.dp)

    @Test fun `en una tableta grande van al centro de toda la barra`() =
        assertEquals(FormaDeLaBarra.AL_CENTRO, forma(1256, 503))

    @Test fun `si al centro se encimarian con el reloj se recorren pero siguen en fila`() =
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(700, 560))

    @Test fun `siete pestanas en una tableta de 600 van con el nombre abajo`() =
        assertEquals(FormaDeLaBarra.ANGOSTA, forma(576, 607))

    @Test fun `en el limite exacto todavia cabe`() {
        assertEquals(FormaDeLaBarra.AL_CENTRO, forma(716, 500))
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(715, 500))
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(608, 500))
        assertEquals(FormaDeLaBarra.ANGOSTA, forma(607, 500))
    }
}
