package com.avoqado.pos.pos.domain

import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** La hora que cuenta para un descuento automático es la del SERVIDOR (hz:3d4be3d8:D3), aunque el reloj del aparato esté mal. */
class HoraDelServidorTest {

    private val catalogAt = Instant.parse("2026-10-02T18:00:00.000Z")
    private val segundo = Duration.ofSeconds(1).toMillis()
    private val minuto = Duration.ofMinutes(1).toMillis()
    private val hora = Duration.ofHours(1).toMillis()

    // El reloj del aparato ya iba 3 horas adelantado cuando bajó el catálogo.
    private val relojAlBajar = catalogAt.toEpochMilli() + 3 * hora

    private fun guardado(arranque: String = "arranque-a", catalogo: String = catalogAt.toString()) = AutomaticosGuardados(
        venueId = "venue-a", reglas = emptyList(), catalogAt = catalogo, arranque = arranque,
        transcurridoAlBajar = 1_000 * segundo, relojDelAparatoAlBajar = relojAlBajar,
    )

    @Test
    fun `en el mismo arranque mover el reloj del aparato no cambia la hora`() {
        listOf(0L, 3 * hora, -3 * hora).forEach { movido ->
            assertEquals(
                catalogAt.plusMillis(10 * minuto),
                horaDelServidor(guardado(), "arranque-a", 1_000 * segundo + 10 * minuto, relojAlBajar + 10 * minuto + movido),
            )
        }
    }

    @Test
    fun `tras reiniciar usa el reloj del aparato con el desfase guardado`() {
        assertEquals(
            catalogAt.plusMillis(2 * hora),
            horaDelServidor(guardado(), "arranque-b", 5 * segundo, relojAlBajar + 2 * hora),
        )
    }

    @Test
    fun `con el arranque de respaldo no se fia del reloj monotono`() {
        // WINDOWS: «t…» puede repetirse entre dos arranques y su monótono puede no contar la suspensión.
        assertEquals(
            catalogAt.plusMillis(5 * minuto),
            horaDelServidor(guardado(arranque = "t29000000"), "t29000000", 1_000 * segundo + minuto, relojAlBajar + 5 * minuto),
        )
    }

    /** CA-4: WINDOWS siempre trae el de respaldo. Sin internet, corregir hacia atrás el reloj de la PC dejaba parada la hora del descuento. */
    @Test
    fun `en el mismo arranque de respaldo nunca pasa menos de lo que dice el monotono`() {
        mapOf(
            "el reloj se atrasa una hora" to (10 * minuto - hora) to 10 * minuto,
            "el reloj se queda igual" to 10 * minuto to 10 * minuto,
            "la PC durmio y su monotono no lo conto" to hora to hora,
        ).forEach { (caso, transcurrido) ->
            assertEquals(
                caso.first, catalogAt.plusMillis(transcurrido),
                horaDelServidor(guardado(arranque = "t29000000"), "t29000000", 1_000 * segundo + 10 * minuto, relojAlBajar + caso.second),
            )
        }
    }

    @Test
    fun `con otro arranque de respaldo el monotono no cuenta`() {
        assertEquals(
            catalogAt.plusMillis(5 * minuto),
            horaDelServidor(guardado(arranque = "t29000000"), "t29000090", 1_000 * segundo + hora, relojAlBajar + 5 * minuto),
        )
    }

    @Test
    fun `un monotono que retrocede cuenta como reinicio`() {
        assertEquals(
            catalogAt.plusMillis(hora),
            horaDelServidor(guardado(), "arranque-a", 999 * segundo, relojAlBajar + hora),
        )
    }

    @Test
    fun `nunca antes de la hora del catalogo`() {
        assertEquals(catalogAt, horaDelServidor(guardado(), "arranque-b", 5 * segundo, relojAlBajar - hora))
    }

    @Test
    fun `con la hora del catalogo ilegible queda el reloj del aparato`() {
        val reloj = relojAlBajar + hora
        assertEquals(
            Instant.ofEpochMilli(reloj),
            horaDelServidor(guardado(catalogo = "sin hora"), "arranque-a", 2_000 * segundo, reloj),
        )
    }
}
