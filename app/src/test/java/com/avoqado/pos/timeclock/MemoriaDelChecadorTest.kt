package com.avoqado.pos.timeclock

import com.avoqado.pos.auth.data.model.UserData
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.core.domain.MARCA_COSTOS_OCULTOS
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.timeclock.data.AccesoRecordado
import com.avoqado.pos.timeclock.data.ComoQuedo
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.PersonaRecordada
import com.avoqado.pos.timeclock.data.Reconocido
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

    private fun buscar(venue: String, pin: String) = (memoria.buscar(venue, pin) as? Reconocido.Es)?.quien

    private fun recordar(pin: String, persona: PersonaRecordada, venue: String = VENUE) = memoria.recordar(venue, pin, persona, memoria.epoca())

    @Test fun `reconoce a quien ya se identifico aqui y a nadie mas`() {
        recordar("2468", persona("ana"))

        assertEquals(persona("ana"), buscar(VENUE, "2468"))
        assertNull(buscar(VENUE, "2469"))
        assertNull("Otra sucursal no la conoce", buscar("venue-2", "2468"))
    }

    @Test fun `el PIN no queda escrito en ningun lado`() {
        recordar("86420975", persona("ana"))

        assertFalse(almacen.datos.values.any { "86420975" in it })
        assertFalse(almacen.datos.keys.any { "86420975" in it })
    }

    @Test fun `si un PIN pasa a otra persona, la nueva pisa a la anterior`() {
        recordar("2468", persona("ana"))
        recordar("2468", persona("beto"))

        assertEquals("beto", buscar(VENUE, "2468")?.staffId)
    }

    @Test fun `quien cambio de PIN deja de entrar con el viejo`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("ana"))

        assertNull(buscar(VENUE, "2468"))
        assertEquals("ana", buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `un PIN que el SERVIDOR rechazo se olvida`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("beto"))

        memoria.olvidar(VENUE, "2468", memoria.momento())

        assertNull(buscar(VENUE, "2468"))
        assertEquals("beto", buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `a los 60 dias sin verla ya no la reconoce - su firma tampoco serviria`() {
        recordar("2468", persona("ana"))

        memoria.ahora = { DIA_0 + 59 * UN_DIA }
        assertEquals("ana", buscar(VENUE, "2468")?.staffId)
        memoria.ahora = { DIA_0 + 60 * UN_DIA }
        assertNull(buscar(VENUE, "2468"))
    }

    @Test fun `lo que una persona checa cambia su turno sin saber su PIN y no toca a las demas`() {
        recordar("2468", persona("ana"))
        recordar("1357", persona("beto"))
        val turno = TurnoRecordado(clockInTime = "2026-12-25T15:02:00Z", llaveEntrada = "llave-1")

        memoria.cambiarTurno(VENUE, "ana") { turno }

        assertEquals(turno, buscar(VENUE, "2468")?.turno)
        assertNull(buscar(VENUE, "1357")?.turno)
    }

    /** hz:5930cb52:D2, Codex r4 #2: la confirmación llegó antes de que la caja la conociera. Desde hz:47a60776:D7 lo dice el SERVIDOR. */
    @Test fun `de dos respuestas vale la que el SERVIDOR leyo despues, lleguen como lleguen`() {
        val turno = TurnoRecordado(clockInTime = "2026-12-25T15:02:00Z", timeEntryId = "te-1")
        fun contesta(pin: String, de: String, leidoEn: Long?) = memoria.recordar(VENUE, pin, persona(de, turno = turno), memoria.epoca(), leidoEn = leidoEn).turno
        memoria.quedo(VENUE, "ana", ComoQuedo(null, leidoEn = 20))   // subió su salida; a su PIN le contestan lo que él leyó antes
        repeat(60) { memoria.quedo(VENUE, "otra-$it", ComoQuedo(turno, leidoEn = 30L + it)) }

        assertNull(contesta("2468", "ana", leidoEn = 10))
        assertNull(buscar(VENUE, "2468")!!.turno)
        assertEquals("Beto no salió", turno, contesta("1357", "beto", leidoEn = 10))
        assertEquals("La leyó después de esa salida", turno, contesta("2468", "ana", leidoEn = 21))

        memoria.quedo(VENUE, "ana", ComoQuedo(null, leidoEn = 15))   // la confirmación de otra checada, atrasada
        assertEquals(turno, buscar(VENUE, "2468")!!.turno)
        memoria.quedo(VENUE, "ana", ComoQuedo(null, leidoEn = 22))
        assertNull(buscar(VENUE, "2468")!!.turno)
        assertEquals("Un SERVIDOR que no dice cuándo: vale lo que contesta", turno, contesta("2468", "ana", leidoEn = null))
    }

    @Test fun `de una pregunta vieja que él leyo despues se queda su turno, y no su PIN ni su nombre`() {
        val turno = TurnoRecordado(clockInTime = "2026-12-25T15:02:00Z", timeEntryId = "te-1")
        val vieja = memoria.momento()
        memoria.recordar(VENUE, "2468", persona("ana"), memoria.epoca(), leidoEn = 10)

        assertEquals(turno, memoria.recordar(VENUE, "9753", persona("ana", turno = turno), memoria.epoca(), vieja, leidoEn = 11).turno)
        assertEquals(turno, buscar(VENUE, "2468")!!.turno)
        assertNull("Su PIN de antes", buscar(VENUE, "9753"))
    }

    /** Lo que contestó a su PIN no contaba algo que ella tocó aquí: de esa respuesta vale todo menos el turno. */
    @Test fun `una respuesta que no cuenta todo lo de aqui no cambia su turno, y hasta que toque se sabe viaja con el (hz 47a60776 D7)`() {
        val deAntes = TurnoRecordado(clockInTime = "2026-12-25T15:00:00Z", timeEntryId = "te-1")
        val otro = TurnoRecordado(clockInTime = "2026-12-25T16:00:00Z", timeEntryId = "te-2")
        fun contesta(turno: TurnoRecordado?, leidoEn: Long, completo: Boolean) =
            memoria.recordar(VENUE, "2468", persona("ana", turno = turno), memoria.epoca(), leidoEn = leidoEn, completo = completo).run { this.turno to hasta }

        assertEquals("Si no sabía nada de ella, vale lo que dijo", deAntes to 0L, contesta(deAntes, 10, completo = false))
        assertEquals(deAntes to 0L, contesta(otro, 11, completo = false))
        memoria.quedo(VENUE, "ana", ComoQuedo(null, leidoEn = 12, hasta = 7))
        assertEquals("La leyó antes de lo que contestó al subir", null to 7L, contesta(otro, 9, completo = true))
        assertEquals("Todavía no cuenta lo de aquí", null to 7L, contesta(otro, 13, completo = false))
        assertEquals("Ya lo cuenta: vale la que él leyó al último (Codex r9 #3)", otro to 7L, contesta(null, 9, completo = true))
        assertEquals(otro to 7L, contesta(otro, 14, completo = true))
        assertEquals("Al reabrir la app", otro to 7L, MemoriaDelChecador(almacen).apply { ahora = { DIA_0 } }.de(VENUE, "ana")?.run { turno to hasta })
        memoria.quedo(VENUE, "ana", ComoQuedo(null, leidoEn = 13, hasta = 8))
        assertEquals("Una atrasada no cambia el turno; el que hay ya cuenta ese toque", otro to 8L, memoria.de(VENUE, "ana")?.run { turno to hasta })
        assertEquals(8L, memoria.hasta(VENUE, "ana"))
        assertEquals("Las demás van aparte", 0L, memoria.hasta("venue-2", "ana"))
    }

    @Test fun `la respuesta atrasada de quien tenia ese PIN no se lo quita a quien lo tiene ahora (Codex r4 #3)`() {
        val pregunta = memoria.momento()
        recordar("2468", persona("beto"))

        memoria.recordar(VENUE, "2468", persona("ana"), memoria.epoca(), pregunta)

        assertEquals("beto", buscar(VENUE, "2468")?.staffId)
        assertNull(memoria.de(VENUE, "ana"))
    }

    /** «Cambiar usuario» rechaza el PIN mientras el checador todavía espera una respuesta de cuando servía; aunque la caja no conozca a nadie. */
    @Test fun `un PIN rechazado al cambiar de usuario no vuelve a servir porque llegue una respuesta anterior (Codex r6 #2)`() {
        for (yaConoceA in listOf(null, "beto")) {
            yaConoceA?.let { recordar("1357", persona(it)) }
            val pregunta = memoria.momento()
            memoria.olvidar(VENUE, "2468", memoria.momento())

            memoria.recordar(VENUE, "2468", persona("ana"), memoria.epoca(), pregunta)

            assertNull("Conoce a $yaConoceA", buscar(VENUE, "2468"))
        }
    }

    @Test fun `cerrar la sesion del aparato la borra, y lo que venia en camino ya no escribe`() {
        recordar("2468", persona("ana"))
        val antes = memoria.epoca()

        almacen.vaciar()
        assertNull(buscar(VENUE, "2468"))
        memoria.recordar(VENUE, "2468", persona("ana"), antes)

        assertNull(buscar(VENUE, "2468"))
    }

    @Test fun `al arrancar en otra sucursal se suelta la de la anterior`() {
        recordar("2468", persona("ana"))
        recordar("2468", persona("beto"), venue = "venue-2")

        almacen.soltarOtrasSucursales("venue-2", almacen.epoca())

        assertNull(buscar(VENUE, "2468"))
        assertEquals("beto", buscar("venue-2", "2468")?.staffId)
    }

    @Test fun `lo ilegible se lee como vacio y se vuelve a llenar`() {
        almacen.datos[LlavesDactilares.checador(VENUE)] = "{no es json"

        assertNull(buscar(VENUE, "2468"))
        recordar("2468", persona("ana"))
        assertEquals("ana", buscar(VENUE, "2468")?.staffId)
    }

    // MARK: - Entrar a la caja sin internet

    private fun quien(id: String, vararg permisos: String) =
        UserData(id = id, email = "$id@x.com", firstName = id, venues = listOf(VenueData(id = VENUE, name = "Local", role = "CASHIER", permissions = permisos.toList())))

    private fun acceso(id: String, version: String = "sv-$id:1") = AccesoRecordado(quien(id, "orders:create"), version, "credencial-$id", DIA_0)

    private fun recordarAcceso(pin: String, a: AccesoRecordado) =
        memoria.recordarAcceso(VENUE, pin, a.quien, a.pinVersion, a.credencial, memoria.epoca())

    private fun entra(pin: String) = (memoria.acceso(VENUE, pin) as? Reconocido.Es)?.quien?.quien?.id

    @Test fun `deja entrar a quien ya entro aqui con su PIN, y checar no da entrada`() {
        recordarAcceso("2468", acceso("ana"))
        recordar("1357", persona("beto"))

        assertEquals(acceso("ana"), (memoria.acceso(VENUE, "2468") as Reconocido.Es).quien)
        assertNull("Beto sólo ha checado aquí", entra("1357"))
        assertNull("Ana nunca ha checado aquí", buscar(VENUE, "2468"))
        assertEquals("beto", buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `entrar y checar no se borran uno al otro, y el PIN rechazado se olvida en los dos`() {
        recordar("2468", persona("ana"))
        recordarAcceso("2468", acceso("ana"))
        recordar("2468", persona("ana"))
        assertEquals("ana", entra("2468"))

        memoria.olvidar(VENUE, "2468", memoria.momento())

        assertNull(entra("2468"))
        assertNull(buscar(VENUE, "2468"))
    }

    @Test fun `con PIN nuevo ya no entra con el viejo, y a los 60 dias tampoco`() {
        recordarAcceso("2468", acceso("ana"))
        recordarAcceso("9753", acceso("ana", version = "sv-ana:2"))
        assertNull(entra("2468"))
        assertEquals("ana", entra("9753"))

        memoria.ahora = { DIA_0 + 60 * UN_DIA }
        assertNull(entra("9753"))
    }

    @Test fun `el SERVIDOR confirma quien sigue - cambia lo que puede y olvida a los demas`() {
        recordarAcceso("2468", acceso("ana"))
        recordarAcceso("1357", acceso("beto"))
        recordarAcceso("8642", acceso("carla"))
        val preguntados = memoria.accesos(VENUE).filter { it.quien.id != "carla" }

        memoria.confirmarAccesos(VENUE, preguntados, mapOf("sv-ana:1" to quien("ana", "orders:create", "orders:refund")))

        assertEquals(listOf("orders:create", "orders:refund"), (memoria.acceso(VENUE, "2468") as Reconocido.Es).quien.quien.venues.single().permissions)
        assertNull("A Beto lo dieron de baja", entra("1357"))
        assertEquals("Por Carla no se preguntó", "carla", entra("8642"))
    }

    @Test fun `quien entro con PIN nuevo mientras se preguntaba por el viejo se queda`() {
        recordarAcceso("2468", acceso("ana"))
        val preguntados = memoria.accesos(VENUE)
        recordarAcceso("9753", acceso("ana", version = "sv-ana:2"))

        memoria.confirmarAccesos(VENUE, preguntados, emptyMap())

        assertEquals("ana", entra("9753"))
    }

    @Test fun `lo que le quitan con la caja abierta tampoco vuelve al entrar sin internet`() {
        recordarAcceso("2468", acceso("ana"))
        recordarAcceso("1357", acceso("beto"))
        val deBeto = memoria.acceso(VENUE, "1357")

        memoria.ponerPermisosAlDia(VENUE, "ana", listOf("orders:read", MARCA_COSTOS_OCULTOS))
        memoria.ponerPermisosAlDia(VENUE, "nadie", emptyList())

        val ana = (memoria.acceso(VENUE, "2468") as Reconocido.Es).quien.quien.venues.single()
        assertEquals(listOf("orders:read", MARCA_COSTOS_OCULTOS), ana.permisosPorGuardar)
        assertEquals(deBeto, memoria.acceso(VENUE, "1357"))
    }

    // MARK: - PIN que nadie conoce

    @Test fun `tres PIN desconocidos entre el checador y la caja esperan 30 segundos, aunque se reinicie la app`() {
        recordar("2468", persona("ana"))
        recordarAcceso("2468", acceso("ana"))
        memoria.buscar(VENUE, "0001")
        memoria.acceso(VENUE, "0002")
        assertEquals("Entrar con el bueno no borra la cuenta", "ana", entra("2468"))
        assertEquals(Reconocido.NoLoConoce, memoria.buscar(VENUE, "0003"))

        val alReabrir = MemoriaDelChecador(almacen).apply { ahora = { DIA_0 + 1_000 } }
        assertEquals("Ni el PIN bueno: si no, diría cuál es", Reconocido.Espera(29_000), alReabrir.acceso(VENUE, "2468"))
        assertEquals(Reconocido.Espera(29_000), alReabrir.buscar(VENUE, "2468"))
        alReabrir.ahora = { DIA_0 + 30_000 }
        assertEquals("ana", (alReabrir.acceso(VENUE, "2468") as Reconocido.Es).quien.quien.id)
    }

    @Test fun `ni el PIN de quien solo checa ni un dedazo de hace rato cuentan`() {
        recordar("1357", persona("beto"))
        repeat(5) { assertEquals(Reconocido.NoLoConoce, memoria.acceso(VENUE, "1357")) }
        assertEquals("beto", buscar(VENUE, "1357")?.staffId)

        repeat(2) { memoria.buscar(VENUE, "0001") }
        memoria.ahora = { DIA_0 + 11 * 60_000 }
        repeat(2) { memoria.buscar(VENUE, "0001") }
        assertEquals("beto", buscar(VENUE, "1357")?.staffId)
    }

    @Test fun `un reloj que se atrasa no deja la caja esperando para siempre`() {
        recordarAcceso("2468", acceso("ana"))
        repeat(3) { memoria.acceso(VENUE, "0001") }
        memoria.ahora = { DIA_0 - UN_DIA }
        assertEquals("ana", entra("2468"))
    }

    private companion object {
        const val VENUE = "venue-1"
        const val DIA_0 = 1_798_200_000_000L
        const val UN_DIA = 24 * 3_600_000L
    }
}
