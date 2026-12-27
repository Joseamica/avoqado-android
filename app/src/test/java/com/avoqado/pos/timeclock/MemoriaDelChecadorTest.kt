package com.avoqado.pos.timeclock

import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.PersonaRecordada
import com.avoqado.pos.timeclock.data.TurnoRecordado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** A quién reconoce esta caja sin internet (hz:45c542ef:D4): sólo a quien ya se identificó aquí con internet, y con su mismo PIN. */
class MemoriaDelChecadorTest {
    private val almacen = AlmacenEnMemoria()
    private val memoria = MemoriaDelChecador(almacen).apply { ahora = { DIA_0 } }

    private fun persona(id: String, vistoEn: Long = DIA_0, turno: TurnoRecordado? = null) =
        PersonaRecordada(staffId = id, nombre = "Ana $id", role = "WAITER", roleDisplayName = "Mesera", pideFoto = true, firma = "firma-$id", turno = turno, vistoEn = vistoEn)

    private fun recordar(pin: String, persona: PersonaRecordada, venue: String = VENUE) = memoria.recordar(venue, pin, persona, memoria.epoca())

    @Test fun `reconoce a quien ya se identifico aqui y a nadie mas`() {
        recordar("2468", persona("ana"))

        assertEquals(persona("ana"), memoria.buscar(VENUE, "2468"))
        assertNull(memoria.buscar(VENUE, "2469"))
        assertNull("Otra sucursal no la conoce", memoria.buscar("venue-2", "2468"))
    }

    @Test fun `el PIN no queda escrito en ningun lado`() {
        recordar("86420975", persona("ana"))

        assertFalse(almacen.datos.values.any { "86420975" in it })
        assertFalse(almacen.datos.keys.any { "86420975" in it })
    }

    @Test fun `si un PIN pasa a otra persona, la nueva pisa a la anterior`() {
        recordar("2468", persona("ana"))
        recordar("2468", persona("beto"))

        assertEquals("beto", memoria.buscar(VENUE, "2468")?.staffId)
    }

    @Test fun `quien cambio de PIN deja de entrar con el viejo`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("ana"))

        assertNull(memoria.buscar(VENUE, "2468"))
        assertEquals("ana", memoria.buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `un PIN que el SERVIDOR rechazo se olvida`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("beto"))

        memoria.olvidar(VENUE, "2468")

        assertNull(memoria.buscar(VENUE, "2468"))
        assertEquals("beto", memoria.buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `a los 60 dias sin verla ya no la reconoce - su firma tampoco serviria`() {
        recordar("2468", persona("ana"))

        memoria.ahora = { DIA_0 + 59 * UN_DIA }
        assertEquals("ana", memoria.buscar(VENUE, "2468")?.staffId)
        memoria.ahora = { DIA_0 + 60 * UN_DIA }
        assertNull(memoria.buscar(VENUE, "2468"))
    }

    @Test fun `lo que una persona checa cambia su turno sin saber su PIN y no toca a las demas`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("beto"))
        val turno = TurnoRecordado(clockInTime = "2026-12-25T15:02:00Z", llaveEntrada = "llave-1")

        memoria.cambiarTurno(VENUE, "ana") { turno }

        assertEquals(turno, memoria.buscar(VENUE, "2468")?.turno)
        assertNull(memoria.buscar(VENUE, "1357")?.turno)
    }

    @Test fun `cerrar la sesion del aparato la borra, y lo que venia en camino ya no escribe`() {
        recordar("2468", persona("ana"))
        val antes = memoria.epoca()

        almacen.vaciar()
        assertNull(memoria.buscar(VENUE, "2468"))
        memoria.recordar(VENUE, "2468", persona("ana"), antes)

        assertNull(memoria.buscar(VENUE, "2468"))
    }

    @Test fun `al arrancar en otra sucursal se suelta la de la anterior`() {
        recordar("2468", persona("ana"))
        recordar("2468", persona("beto"), venue = "venue-2")

        almacen.soltarOtrasSucursales("venue-2", almacen.epoca())

        assertNull(memoria.buscar(VENUE, "2468"))
        assertEquals("beto", memoria.buscar("venue-2", "2468")?.staffId)
    }

    @Test fun `lo ilegible se lee como vacio y se vuelve a llenar`() {
        almacen.datos[LlavesDactilares.checador(VENUE)] = "{no es json"

        assertNull(memoria.buscar(VENUE, "2468"))
        recordar("2468", persona("ana"))
        assertEquals("ana", memoria.buscar(VENUE, "2468")?.staffId)
    }

    private companion object {
        const val VENUE = "venue-1"
        const val DIA_0 = 1_798_200_000_000L
        const val UN_DIA = 24 * 3_600_000L
    }
}
