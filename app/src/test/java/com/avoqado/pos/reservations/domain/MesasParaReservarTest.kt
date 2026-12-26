package com.avoqado.pos.reservations.domain

import com.avoqado.pos.tables.data.Table
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalTime

/** hz:dfe25992:D27: al apuntar una reserva, cada mesa dice para cuántas personas es y si a esa hora ya la necesita otra. */
class MesasParaReservarTest {
    private val salon = listOf(
        Table("m1", "1", 2), Table("m2", "2", 4), Table("m3", "3", 6), Table("m4", "Terraza 1", 1),
        Table("m5", "5", 0), Table("vieja", "9", 4, active = false), Table("barra", "Barra 1", 1, isTabSlot = true),
    )

    @Test
    fun `primero las libres donde caben, luego las chicas y al final las ocupadas`() {
        val lista = mesasParaReservar(salon, MesasLibres.Son(setOf("m1", "m3", "m4", "m5")), personas = 4)
        assertEquals(
            listOf("Mesa 3 · 6 personas", "Mesa 5", "Mesa 1 · 2 personas", "Terraza 1 · 1 persona", "Mesa 2 · Ocupada"),
            lista.map { it.texto },
        )
        assertEquals(listOf("m2"), lista.filter { it.ocupada }.map { it.mesa.id })
    }

    @Test
    fun `si no se sabe, ninguna sale ocupada`() {
        for (libres in listOf(MesasLibres.Revisando, MesasLibres.NoSeSabe)) {
            assertEquals(0, mesasParaReservar(salon, libres, 4).count { it.ocupada })
        }
    }

    @Test
    fun `una mesa apagada o un lugar de barra no se ofrecen`() {
        val ids = mesasParaReservar(salon, MesasLibres.NoSeSabe, 1).map { it.mesa.id }
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), ids)
    }

    @Test
    fun `avisa si la elegida está ocupada o es chica, y nada si queda bien o no se sabe`() {
        fun aviso(id: String?, libres: MesasLibres, personas: Int) = avisoDeLaMesa(salon, libres, personas, id)
        val libres = MesasLibres.Son(setOf("m1", "m3"))
        assertEquals("Mesa 2 la necesita otra reserva en ese horario. Elige otra o «Sin mesa».", aviso("m2", libres, 2))
        assertEquals("Mesa 1 es para 2 personas y la reserva es de 4.", aviso("m1", libres, 4))
        assertNull(aviso("m3", libres, 4))
        assertNull(aviso(null, libres, 4))
        assertNull(aviso("m2", MesasLibres.NoSeSabe, 2))
        assertNull("sin dato de personas no se inventa", aviso("m5", MesasLibres.NoSeSabe, 9))
    }

    @Test
    fun `quien llega entre dos horarios ve las mesas libres en los dos`() {
        val porHora = mapOf(LocalTime.of(14, 30) to setOf("m1", "m2"), LocalTime.of(15, 0) to setOf("m2", "m3"), LocalTime.of(18, 0) to setOf("m1"))
        fun a(h: Int, m: Int, duracion: Int = 90) = mesasLibresA(LocalTime.of(h, m), porHora, duracion)
        assertEquals("la del horario, tal cual", MesasLibres.Son(setOf("m1", "m2")), a(14, 30))
        assertEquals(MesasLibres.Son(setOf("m2")), a(14, 37))
        assertEquals("entre los dos falta un rato que nadie revisó", MesasLibres.NoSeSabe, a(16, 0))
        assertEquals(MesasLibres.NoSeSabe, a(14, 37, duracion = 20))
        assertEquals("antes de abrir", MesasLibres.NoSeSabe, a(9, 0))
        assertEquals("después del último", MesasLibres.NoSeSabe, a(19, 0))
    }

    @Test
    fun `mientras pregunta o si no supo, lo dice`() {
        assertEquals("Revisando qué mesas están ocupadas…", loQueFaltaSaber(MesasLibres.Revisando))
        assertEquals("No sabemos qué mesas están ocupadas a esa hora.", loQueFaltaSaber(MesasLibres.NoSeSabe))
        assertNull(loQueFaltaSaber(MesasLibres.Son(emptySet())))
    }

    // MARK: - hz:b0318b41:D1: una mesa se reserva sin elegir servicio

    @Test
    fun `el servicio es opcional donde se reservan mesas, y no en una estética aunque tenga estaciones`() {
        assertEquals(true, servicioOpcional("RESTAURANT", hayMesas = false))
        assertEquals(true, servicioOpcional("bar", hayMesas = true))
        for (giro in listOf("OTHER", "HOTEL", null)) {
            assertEquals("$giro con mesas", true, servicioOpcional(giro, hayMesas = true))
            assertEquals("$giro sin mesas", false, servicioOpcional(giro, hayMesas = false))
        }
        for (giro in listOf("SALON", "CLINIC", "SPA")) assertEquals(giro, false, servicioOpcional(giro, hayMesas = true))
    }
}
