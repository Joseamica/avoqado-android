package com.avoqado.pos.notifications.data

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.notifications.data.VigilanteDeAvisos.Companion.INTERVALO_MS
import com.avoqado.pos.notifications.data.model.AppNotification
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:9a208117:D1 · el número de «Alertas» y la franja de una reserva de mesa, con reloj virtual y sin red de verdad. */
@OptIn(ExperimentalCoroutinesApi::class)
class VigilanteDeAvisosTest {
    private val owner = mockk<LifecycleOwner>(relaxed = true)

    private fun aviso(id: String, venue: String? = "v1", type: String = "ORDER", leido: Boolean = false, entidad: String? = null) =
        AppNotification(id = id, title = id, type = type, venueId = venue, entityType = entidad, readAt = if (leido) "2026-12-26T00:00:00Z" else null)
    private fun mesa(id: String, venue: String = "v1") = aviso(id, venue, RESERVA_DE_MESA_EN_LINEA)

    private inner class Caja(scope: TestScope) {
        val sesion = MutableStateFlow(1L)
        val red = MutableStateFlow(true)
        val avisos = MutableStateFlow<AvisosDeLaSesion?>(null)
        var venue: String? = "v1"
        var servidor: List<AppNotification> = emptyList()
        var consultas = 0
        var sonidos = 0
        val vigilante = VigilanteDeAvisos(
            leer = {
                consultas++
                if (red.value) avisos.value = AvisosDeLaSesion(sesion.value, servidor, horaDelServidor = HORA + scope.currentTime)
            },
            avisos = avisos, sesion = sesion, sucursal = { venue }, conectado = red, sonar = { sonidos++ }, scope = scope.backgroundScope,
            reloj = { scope.currentTime },
        )
        val sinLeer get() = vigilante.sinLeer.value
        val franja get() = vigilante.deMesa.value?.id
    }

    private fun caja(prueba: TestScope.(Caja) -> Unit) = runTest {
        val c = Caja(this)
        runCurrent()
        prueba(c)
        c.vigilante.onStop(owner)
    }

    private fun TestScope.pasaUnMinuto() { advanceTimeBy(INTERVALO_MS); runCurrent() }

    @Test
    fun `cuenta los de esta sucursal, los personales y los de Avoqado, y no los leidos ni los de otra`() = caja { c ->
        c.servidor = listOf(
            aviso("mio"), aviso("leido", leido = true), aviso("otra", venue = "v2"), aviso("personal", venue = null),
            aviso("avoqado", venue = "v2", entidad = "PlatformAnnouncement"),
        )
        c.vigilante.onStart(owner); runCurrent()
        assertEquals(3, c.sinLeer)
    }

    @Test
    fun `sube solo cuando llega uno, sin abrir la pantalla, y sin consultar a cada rato`() = caja { c ->
        c.servidor = listOf(aviso("a"))
        c.vigilante.onStart(owner); runCurrent()
        assertEquals(1, c.sinLeer)
        c.servidor = listOf(aviso("b"), aviso("a"))
        pasaUnMinuto()
        assertEquals(2, c.sinLeer)
        assertEquals("una al abrir y una por minuto", 2, c.consultas)
        assertEquals("los demás tipos sólo cuentan", 0, c.sonidos)
        assertNull(c.franja)
    }

    @Test
    fun `una reserva de mesa nueva suena una vez y saca la franja aunque la lista la traiga otra vez`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.servidor = listOf(mesa("m1"))
        repeat(3) { pasaUnMinuto() }
        assertEquals("m1", c.franja)
        assertEquals(1, c.sonidos)
        // La abre en «Notificaciones», que lee la misma lista: tampoco suena otra vez.
        c.avisos.value = AvisosDeLaSesion(1L, listOf(mesa("m1"), aviso("x"))); runCurrent()
        assertEquals(1, c.sonidos)
    }

    @Test
    fun `lo que ya estaba al abrir la caja solo cuenta`() = caja { c ->
        c.servidor = listOf(mesa("vieja"))
        c.vigilante.onStart(owner); runCurrent()
        assertEquals(1, c.sinLeer)
        assertEquals(0, c.sonidos)
        assertNull(c.franja)
    }

    @Test
    fun `abrio sin internet y al volver la primera lista avisa lo que llego mientras, no lo de antes`() = caja { c ->
        fun a(id: String, ms: Long) = mesa(id).copy(createdAt = java.time.Instant.ofEpochMilli(HORA + ms).toString())
        c.red.value = false
        c.vigilante.onStart(owner); runCurrent()
        pasaUnMinuto()
        c.servidor = listOf(a("mientras", 30_000), a("de-ayer", -86_400_000))
        c.red.value = true; runCurrent()
        assertEquals(2, c.sinLeer)
        assertEquals("mientras", c.franja)
        assertEquals(1, c.sonidos)
        c.vigilante.entendido("mientras"); runCurrent()
        assertNull("la de ayer no esperaba turno", c.franja)
    }

    @Test
    fun `lo de quien salio no le suena a quien entra`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        // La lista de la 1 se publica y, antes de procesarla, entra la 2.
        c.avisos.value = AvisosDeLaSesion(1L, listOf(mesa("m1")))
        c.sesion.value = 2L
        runCurrent()
        assertEquals(0, c.sonidos)
        assertNull(c.franja)
    }

    @Test
    fun `ver una en la lista no descarta las demas`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.servidor = listOf(mesa("m2"), mesa("m1"))
        pasaUnMinuto()
        c.vigilante.entendido("m2"); runCurrent()
        assertEquals("m1", c.franja)
    }

    @Test
    fun `la de otra sucursal no suena ni sale`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.servidor = listOf(mesa("ajena", venue = "v2"))
        pasaUnMinuto()
        assertEquals(0, c.sonidos)
        assertNull(c.franja)
    }

    @Test
    fun `leerla quita la franja y Entendido la quita sin bajar el numero`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.servidor = listOf(mesa("m2"), mesa("m1"))
        pasaUnMinuto()
        assertEquals("la más nueva", "m2", c.franja)
        assertEquals("dos juntas, un solo timbre", 1, c.sonidos)
        c.avisos.value = AvisosDeLaSesion(1L, listOf(mesa("m2").copy(readAt = "2026-12-26T00:00:00Z"), mesa("m1"))); runCurrent()
        assertEquals("m1", c.franja)
        assertEquals(1, c.sinLeer)
        c.vigilante.entendido(); runCurrent()
        assertNull(c.franja)
        assertEquals(1, c.sinLeer)
    }

    @Test
    fun `al entrar otra persona o cambiar de sucursal no queda el numero ni la franja de la anterior, tampoco sin red`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.servidor = listOf(mesa("m1"))
        pasaUnMinuto()
        assertEquals(1, c.sinLeer)
        c.red.value = false; runCurrent()
        c.venue = "v2"; c.sesion.value = 2L; runCurrent()
        assertEquals(0, c.sinLeer)
        assertNull(c.franja)
        // Vuelve la red: se lee la suya al momento, y lo que ya tenía no suena.
        c.servidor = listOf(mesa("suya", venue = "v2"), mesa("m1"))
        c.red.value = true; runCurrent()
        assertEquals(1, c.sinLeer)
        assertEquals(1, c.sonidos)
        assertNull(c.franja)
    }

    @Test
    fun `sin red se queda el ultimo numero y al volver se pone al dia sin esperar el minuto`() = caja { c ->
        c.servidor = listOf(aviso("a"))
        c.vigilante.onStart(owner); runCurrent()
        c.red.value = false
        repeat(3) { pasaUnMinuto() }
        assertEquals(1, c.sinLeer)
        c.servidor = listOf(mesa("m1"), aviso("a"))
        c.red.value = true; runCurrent()
        assertEquals(2, c.sinLeer)
        assertEquals("m1", c.franja)
    }

    @Test
    fun `una consulta colgada de quien salio no detiene la de quien entra`() = runTest {
        val sesion = MutableStateFlow(1L)
        val pedidas = mutableListOf<Long>()
        val v = VigilanteDeAvisos(
            leer = { pedidas += sesion.value; if (sesion.value == 1L) kotlinx.coroutines.awaitCancellation() },
            avisos = MutableStateFlow(null), sesion = sesion, sucursal = { "v1" }, conectado = MutableStateFlow(true), sonar = {}, scope = backgroundScope, reloj = { currentTime },
        )
        v.onStart(owner); runCurrent()
        sesion.value = 2L; runCurrent()
        assertEquals(listOf(1L, 2L), pedidas)
        v.onStop(owner)
    }

    @Test
    fun `en segundo plano no se consulta y lo que llego avisa al volver`() = caja { c ->
        c.vigilante.onStart(owner); runCurrent()
        c.vigilante.onStop(owner)
        c.servidor = listOf(mesa("m1"))
        repeat(5) { pasaUnMinuto() }
        assertEquals(1, c.consultas)
        c.vigilante.onStart(owner); runCurrent()
        assertEquals("m1", c.franja)
        assertEquals(1, c.sonidos)
    }

    @Test
    fun `de diez en adelante dice 9+`() {
        assertEquals("9", textoDeSinLeer(9))
        assertEquals("9+", textoDeSinLeer(10))
    }

    private companion object { const val HORA = 1_798_300_000_000L }
}
