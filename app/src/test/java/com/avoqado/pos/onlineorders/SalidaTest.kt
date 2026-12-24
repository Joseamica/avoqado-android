package com.avoqado.pos.onlineorders

import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.cuandoSale
import com.avoqado.pos.onlineorders.presentation.horaConDia
import com.avoqado.pos.onlineorders.presentation.lineaDeSalida
import com.avoqado.pos.onlineorders.presentation.lineaDeVigencia
import com.avoqado.pos.onlineorders.presentation.preguntaDePrepararYa
import com.avoqado.pos.onlineorders.presentation.yaEsSuHoraSinRed
import java.time.Instant
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:a5bfc2b4:D1 · Cómo dice la caja el día y la hora de un pedido para la salida de una clase. «Hoy» y «mañana» van por FECHA y en la zona
 * del NEGOCIO (aquí, la Ciudad de México, UTC-6) aunque el aparato esté en otra (aquí, Tokio, UTC+9).
 */
class SalidaTest {

    private val zonaDelAparato = TimeZone.getDefault()
    private val zonaDelNegocio = VenueTimeZone.current

    @Before fun aparatoEnOtraZona() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        VenueTimeZone.set("America/Mexico_City")
    }

    @After fun restaurar() {
        TimeZone.setDefault(zonaDelAparato)
        VenueTimeZone.set(zonaDelNegocio)
    }

    private fun linea(hora: String, ahora: String, clase: String? = "Yoga") =
        lineaDeSalida(SalidaDeClase(Instant.parse(hora), clase), Instant.parse(ahora))

    @Test
    fun `P1 la linea de su salida dice hoy, el dia siguiente o la fecha`() {
        // La clase termina el 24 de diciembre a las 09:00 del negocio (15:00 UTC).
        assertEquals("Para la salida de hoy, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-24T14:10:00Z"))
        assertEquals("Para la salida de mañana, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-23T14:10:00Z"))
        assertEquals("Para la salida del 24 dic, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-22T14:10:00Z"))
        assertEquals("sin clase", "Para la salida de hoy, 09:00", linea("2026-12-24T15:00:00Z", ahora = "2026-12-24T14:10:00Z", clase = null))
    }

    @Test
    fun `P1 cerca de la medianoche manda la fecha del negocio`() {
        // 23:50 del 23 y 00:00 del 24 en el negocio: en UTC y en el aparato ya era 24.
        assertEquals("Para la salida de mañana, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-24T05:50:00Z"))
        assertEquals("Para la salida de hoy, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-24T06:00:00Z"))
        // La clase de la noche termina el 24 a las 21:00 del negocio: en UTC y en el aparato, el 25.
        assertEquals("Para la salida de hoy, 21:00 · Yoga", linea("2026-12-25T03:00:00Z", ahora = "2026-12-24T14:10:00Z"))
        assertEquals("a 37 horas", "Para la salida de mañana, 21:00 · Yoga", linea("2026-12-25T03:00:00Z", ahora = "2026-12-23T14:10:00Z"))
        // El mismo instante en un negocio de Tijuana (UTC-8) es el 24 a las 23:30.
        VenueTimeZone.set("America/Tijuana")
        assertEquals("Para la salida de hoy, 23:30 · Yoga", linea("2026-12-25T07:30:00Z", ahora = "2026-12-24T20:00:00Z"))
    }

    @Test
    fun `P1 la hora de un pedido lleva su dia solo si no fue hoy en el negocio`() {
        // Se pidió el 21 de diciembre a las 22:40 del negocio: en UTC y en el aparato ya era 22.
        fun hora(ahora: String) = horaConDia(Instant.parse("2026-12-22T04:40:00Z"), Instant.parse(ahora))
        assertEquals("23:59 del 21", "22:40", hora("2026-12-22T05:59:00Z"))
        assertEquals("00:00 del 22", "21 dic, 22:40", hora("2026-12-22T06:00:00Z"))
        assertEquals("21 dic, 22:40", hora("2026-12-24T14:10:00Z"))
    }

    @Test
    fun `P1 hasta cuando vale lleva su dia solo si no es hoy`() {
        fun vale(ahora: String) = lineaDeVigencia(Instant.parse("2026-12-21T20:00:00Z"), Instant.parse(ahora))
        assertEquals("Vale hasta las 14:00", vale("2026-12-21T15:00:00Z"))
        assertEquals("Vale hasta mañana a las 14:00", vale("2026-12-21T04:00:00Z"))
        assertEquals("Vale hasta el 21 dic a las 14:00", vale("2026-12-24T14:10:00Z"))
    }

    @Test
    fun `P1 cuando sale dice la hora, el dia siguiente o la fecha, por la fecha del negocio`() {
        // Se manda a preparar el 24 de diciembre a las 08:45 del negocio (14:45 UTC).
        fun cuando(ahora: String) = cuandoSale(Instant.parse("2026-12-24T14:45:00Z"), Instant.parse(ahora))
        assertEquals("a las 08:45", cuando("2026-12-24T14:10:00Z"))
        assertEquals("00:00 del 24", "a las 08:45", cuando("2026-12-24T06:00:00Z"))
        assertEquals("23:50 del 23", "mañana a las 08:45", cuando("2026-12-24T05:50:00Z"))
        assertEquals("el 24 dic a las 08:45", cuando("2026-12-22T14:10:00Z"))
    }

    @Test
    fun `P1 Preparar ya pregunta con el dia y la hora en que termina la clase`() {
        // Termina el 24 de diciembre a las 09:00 del negocio y sale a las 08:45: la pregunta dice la de la clase.
        val salida = SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga", sale = Instant.parse("2026-12-24T14:45:00Z"))
        fun pregunta(ahora: String) = preguntaDePrepararYa(salida, Instant.parse(ahora))
        val si = "Si lo mandas ahora, sale su comanda en este momento."
        assertEquals("Es para la salida de hoy, 09:00. $si", pregunta("2026-12-24T14:10:00Z"))
        assertEquals("23:50 del 23", "Es para la salida de mañana, 09:00. $si", pregunta("2026-12-24T05:50:00Z"))
        assertEquals("Es para la salida del 24 dic, 09:00. $si", pregunta("2026-12-22T14:10:00Z"))
    }

    @Test
    fun `P1 ya es su hora solo si paso y esta caja no puede leer la lista`() {
        val sale = Instant.parse("2026-12-24T14:45:00Z")
        assertFalse("un minuto antes", yaEsSuHoraSinRed(sale, sinPoderLeer = true, ahora = sale.minusSeconds(60)))
        assertTrue("en punto", yaEsSuHoraSinRed(sale, sinPoderLeer = true, ahora = sale))
        assertTrue("un minuto después", yaEsSuHoraSinRed(sale, sinPoderLeer = true, ahora = sale.plusSeconds(60)))
        assertFalse("con la lista al día el SERVIDOR lo suelta en segundos", yaEsSuHoraSinRed(sale, sinPoderLeer = false, ahora = sale.plusSeconds(60)))
    }

    /** Los mismos en la TPV y en el panel: están en el documento de la función. */
    @Test
    fun `P1 los textos de los que esperan su salida`() {
        assertEquals("Salen solos a su hora", TextosPedidosEnLinea.SALEN_SOLOS)
        assertEquals("Pagado · sale sola a las 08:45", TextosPedidosEnLinea.pagadoSaleSola("a las 08:45"))
        assertEquals("Preparar ya", TextosPedidosEnLinea.PREPARAR_YA)
        assertEquals("¿Preparar W7K3P ya?", TextosPedidosEnLinea.prepararTitulo("W7K3P"))
        assertEquals("No" to "Sí, preparar", TextosPedidosEnLinea.NO to TextosPedidosEnLinea.SI_PREPARAR)
        assertEquals("W7K3P se está preparando", TextosPedidosEnLinea.sePrepara("W7K3P"))
        assertEquals("Ya es su hora. Si su comanda no ha salido en otra caja, prepáralo: aquí puede salir después.", TextosPedidosEnLinea.ES_SU_HORA_SIN_RED)
    }

    @Test
    fun `P2 al cambiar de anio, si ya paso y el nombre de cada mes`() {
        assertEquals("Para la salida de mañana, 09:00 · Yoga", linea("2027-01-01T15:00:00Z", ahora = "2026-12-31T18:00:00Z"))
        assertEquals("la de ayer dice su fecha", "Para la salida del 24 dic, 09:00 · Yoga", linea("2026-12-24T15:00:00Z", ahora = "2026-12-25T14:10:00Z"))
        val meses = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
        meses.forEachIndexed { i, mes ->
            val dia = "2026-${(i + 1).toString().padStart(2, '0')}-07T18:00:00Z"
            assertEquals("Para la salida del 7 $mes, 12:00", linea(dia, ahora = "2025-06-01T18:00:00Z", clase = null))
        }
    }
}
