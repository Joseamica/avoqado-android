package com.avoqado.pos.reports.presentation

import com.avoqado.pos.reports.data.model.ReportPeriod
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

/** «Reportes» del POS con días de negocio (hz:117e7d39:D12): de 4:00 a. m. a 4:00 a. m., como el «Resumen de ventas» del panel. */
class RangoDelPeriodoTest {

    private val domingo = LocalDate.of(2026, 12, 6)

    @Test
    fun `P1 cada periodo empieza en su primer dia de negocio`() {
        assertEquals(domingo, primerDiaDelPeriodo(ReportPeriod.TODAY, domingo, DayOfWeek.MONDAY))
        assertEquals(LocalDate.of(2026, 11, 30), primerDiaDelPeriodo(ReportPeriod.THIS_WEEK, domingo, DayOfWeek.MONDAY))
        assertEquals(domingo, primerDiaDelPeriodo(ReportPeriod.THIS_WEEK, domingo, DayOfWeek.SUNDAY))
        assertEquals(LocalDate.of(2026, 12, 1), primerDiaDelPeriodo(ReportPeriod.THIS_MONTH, domingo, DayOfWeek.MONDAY))
        assertEquals(LocalDate.of(2026, 9, 6), primerDiaDelPeriodo(ReportPeriod.THREE_MONTHS, domingo, DayOfWeek.MONDAY))
        assertEquals(LocalDate.of(2026, 1, 1), primerDiaDelPeriodo(ReportPeriod.THIS_YEAR, domingo, DayOfWeek.MONDAY))
    }

    @Test
    fun `P1 el 1 de enero a la 1 30 todavia es el ano que termina`() {
        val nocheVieja = LocalDate.of(2026, 12, 31) // el día de negocio a la 1:30 del 1-ene-2027
        assertEquals(LocalDate.of(2026, 1, 1), primerDiaDelPeriodo(ReportPeriod.THIS_YEAR, nocheVieja, DayOfWeek.MONDAY))
    }

    @Test
    fun `P1 personalizado con fechas del calendario va de las 4 00 de Desde a las 3 59 59 999 del dia despues de Hasta`() {
        // El calendario guarda 00:00 de «Desde» y 23:59:59.999 de «Hasta» en la zona del negocio (Ciudad de México, UTC-6).
        val desde = Instant.parse("2026-12-01T06:00:00Z").toEpochMilli() // 1-dic 00:00
        val hasta = Instant.parse("2026-12-04T05:59:59.999Z").toEpochMilli() // 3-dic 23:59:59.999
        val (inicio, fin) = rangoPersonalizado(desde, hasta, "America/Mexico_City")
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), inicio)
        assertEquals(Instant.parse("2026-12-04T09:59:59.999Z"), fin)
    }

    @Test
    fun `P1 el extremo que nadie toco cuenta por la fecha que ensena el selector`() {
        // Se abrió la pantalla a la 1:30 del 5-dic: «Hasta» dice 05/12/2026 y eso es lo que se pide, el día de negocio del 5 entero.
        val alAbrir = Instant.parse("2026-12-05T07:30:00Z").toEpochMilli()
        val (inicio, fin) = rangoPersonalizado(alAbrir, alAbrir, "America/Mexico_City")
        assertEquals(Instant.parse("2026-12-05T10:00:00Z"), inicio)
        assertEquals(Instant.parse("2026-12-06T09:59:59.999Z"), fin)
    }

    @Test
    fun `P2 Personalizado abre en el dia de negocio de hoy, no en la fecha del reloj`() {
        // 2:28 a. m. del sábado 5 en Tokio (17:28 UTC del 4): todavía es el viernes 4, como «1D» (QA D12 en la SAMSUNG).
        val tokio = "Asia/Tokyo"
        val inicial = fechaInicialDelSelector(Instant.parse("2026-12-04T17:28:30Z"), tokio)
        assertEquals(
            Instant.parse("2026-12-03T19:00:00Z") to Instant.parse("2026-12-04T18:59:59.999Z"),
            rangoPersonalizado(inicial, inicial, tokio),
        )
        // A las 10:00 de la mañana ya es el día del reloj.
        val manana = fechaInicialDelSelector(Instant.parse("2026-12-05T01:00:00Z"), tokio)
        assertEquals(Instant.parse("2026-12-04T19:00:00Z"), rangoPersonalizado(manana, manana, tokio).first)
    }

    @Test
    fun `R3 Personalizado abierto despues de las 4 00 usa el dia nuevo si nadie aplico fechas`() {
        // Codex D12 r3 #1: Informes abierto a las 3:55 a. m. (todavía el 4) y «Personalizado» tocado a las 4:10 (ya el 5).
        val cdmx = "America/Mexico_City"
        val alAbrirInformes = fechaInicialDelSelector(Instant.parse("2026-12-05T09:55:00Z"), cdmx)
        val a410 = Instant.parse("2026-12-05T10:10:00Z")
        val dia5 = Instant.parse("2026-12-05T10:00:00Z").toEpochMilli()
        assertEquals(dia5 to dia5, fechasAlAbrirElSelector(false, alAbrirInformes to alAbrirInformes, a410, cdmx))
        // Si ya aplicó fechas a mano, se respetan.
        val suyas = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli() to Instant.parse("2026-11-22T10:00:00Z").toEpochMilli()
        assertEquals(suyas, fechasAlAbrirElSelector(true, suyas, a410, cdmx))
    }
}
