package com.avoqado.pos.reservations.domain

import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.tables.data.Table
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:dfe25992:D27: al apuntar una reserva, cada mesa dice para cuántas personas es y si a esa hora ya la necesita otra. */
class MesasParaReservarTest {
    private val salon = listOf(
        Table("m1", "1", 2), Table("m2", "2", 4), Table("m3", "3", 6), Table("m4", "Terraza 1", 1),
        Table("m5", "5", 0), Table("vieja", "9", 4, active = false), Table("barra", "Barra 1", 1, isTabSlot = true),
    )

    @Test
    fun `primero las libres donde caben, luego las chicas y al final las ocupadas`() {
        val lista = mesasParaReservar(salon, MesasOcupadas.Son(setOf("m2")), personas = 4)
        assertEquals(
            listOf("Mesa 3 · 6 personas", "Mesa 5", "Mesa 1 · 2 personas", "Terraza 1 · 1 persona", "Mesa 2 · Ocupada"),
            lista.map { it.texto },
        )
        assertEquals(listOf("m2"), lista.filter { it.ocupada }.map { it.mesa.id })
    }

    @Test
    fun `si no se sabe, ninguna sale ocupada`() {
        for (ocupadas in listOf(MesasOcupadas.Revisando, MesasOcupadas.NoSeSabe)) {
            assertEquals(0, mesasParaReservar(salon, ocupadas, 4).count { it.ocupada })
        }
    }

    @Test
    fun `una mesa apagada o un lugar de barra no se ofrecen`() {
        val ids = mesasParaReservar(salon, MesasOcupadas.NoSeSabe, 1).map { it.mesa.id }
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), ids)
    }

    @Test
    fun `avisa si la elegida está ocupada o es chica, y nada si queda bien o no se sabe`() {
        fun aviso(id: String?, ocupadas: MesasOcupadas, personas: Int) = avisoDeLaMesa(salon, ocupadas, personas, id)
        val ocupadas = MesasOcupadas.Son(setOf("m2"))
        assertEquals("Mesa 2 la necesita otra reserva en ese horario. Elige otra o «Sin mesa».", aviso("m2", ocupadas, 2))
        assertEquals("Mesa 1 es para 2 personas y la reserva es de 4.", aviso("m1", ocupadas, 4))
        assertNull(aviso("m3", ocupadas, 4))
        assertNull(aviso(null, ocupadas, 4))
        assertNull(aviso("m2", MesasOcupadas.NoSeSabe, 2))
        assertNull("sin dato de personas no se inventa", aviso("m5", MesasOcupadas.NoSeSabe, 9))
    }

    @Test
    fun `mientras pregunta o si no supo, lo dice`() {
        assertEquals("Revisando qué mesas están ocupadas…", loQueFaltaSaber(MesasOcupadas.Revisando))
        assertEquals("No sabemos qué mesas están ocupadas a esa hora.", loQueFaltaSaber(MesasOcupadas.NoSeSabe))
        assertNull(loQueFaltaSaber(MesasOcupadas.Son(emptySet())))
    }

    // MARK: - hz:b0318b41:D1: una mesa se reserva sin elegir servicio

    @Test
    fun `el servicio es opcional donde se reservan mesas, y no donde se trabaja con cita o se ofrecen servicios`() {
        assertEquals(true, servicioOpcional("RESTAURANT", hayMesas = false, ofreceServicios = true))
        assertEquals(true, servicioOpcional("bar", hayMesas = true, ofreceServicios = true))
        for (giro in listOf("OTHER", "HOTEL", null)) {
            assertEquals("$giro con mesas", true, servicioOpcional(giro, hayMesas = true, ofreceServicios = false))
            assertEquals("$giro sin mesas", false, servicioOpcional(giro, hayMesas = false, ofreceServicios = false))
            assertEquals("$giro con servicios", false, servicioOpcional(giro, hayMesas = true, ofreceServicios = true))
        }
        for (giro in listOf("SALON", "CLINIC", "SPA")) assertEquals(giro, false, servicioOpcional(giro, hayMesas = true, ofreceServicios = false))
    }

    @Test
    fun `cada giro con su palabra, también el canal de quien llegó sin apartar`() {
        for (giro in listOf("RESTAURANT", "cafe")) assertEquals("reserva", cosaQueSeReserva(giro))
        for (giro in listOf("SPA", "OTHER", null)) assertEquals("cita", cosaQueSeReserva(giro))
        assertEquals("Sin reserva", ReservationChannel.WALK_IN.displayLabel(cosaQueSeReserva("BAR")))
    }
}
