package com.avoqado.pos.core.util

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * El día de negocio del POS (hz:117e7d39:D12) tiene que dar los MISMOS instantes que `diaDeNegocio.ts` del SERVIDOR: de 4:00 a. m.
 * a 3:59:59.999 del día siguiente en la zona del negocio. Los casos son los de `tests/unit/utils/diaDeNegocio.test.ts` de allá.
 */
class DiaDeNegocioTest {

    private fun t(iso: String) = Instant.parse(iso)

    @Test
    fun `P1 a la 1 30 de la madrugada todavia es el dia anterior, a las 4 00 ya es el nuevo`() {
        val cdmx = "America/Mexico_City"
        assertEquals(LocalDate.of(2026, 12, 4), DiaDeNegocio.de(t("2026-12-05T07:30:00Z"), cdmx)) // 1:30
        assertEquals(LocalDate.of(2026, 12, 4), DiaDeNegocio.de(t("2026-12-05T09:59:59.999Z"), cdmx)) // 3:59:59.999
        assertEquals(LocalDate.of(2026, 12, 5), DiaDeNegocio.de(t("2026-12-05T10:00:00Z"), cdmx)) // 4:00
        assertEquals(LocalDate.of(2026, 12, 4), DiaDeNegocio.de(t("2026-12-05T05:50:00Z"), cdmx)) // 23:50 del 4
    }

    @Test
    fun `P1 inicio y fin del dia en Ciudad de Mexico`() {
        val dia = LocalDate.of(2026, 12, 4)
        assertEquals(t("2026-12-04T10:00:00Z"), DiaDeNegocio.inicio(dia, "America/Mexico_City"))
        assertEquals(t("2026-12-05T09:59:59.999Z"), DiaDeNegocio.fin(dia, "America/Mexico_City"))
    }

    @Test
    fun `P1 Tijuana en invierno y el dia del cambio de horario de primavera`() {
        val tj = "America/Tijuana"
        assertEquals(t("2026-12-04T12:00:00Z"), DiaDeNegocio.inicio(LocalDate.of(2026, 12, 4), tj))
        // 8-mar-2026: a las 2:00 salta a las 3:00. El día empieza a las 4:00 PDT (UTC-7) y dura 23 horas.
        assertEquals(t("2026-03-08T11:00:00Z"), DiaDeNegocio.inicio(LocalDate.of(2026, 3, 8), tj))
        assertEquals(t("2026-03-08T10:59:59.999Z"), DiaDeNegocio.fin(LocalDate.of(2026, 3, 7), tj))
        // 1-nov-2026: a las 2:00 regresa a la 1:00. El día del 31-oct dura 25 horas.
        assertEquals(t("2026-11-01T12:00:00Z"), DiaDeNegocio.inicio(LocalDate.of(2026, 11, 1), tj))
        assertEquals(t("2026-11-01T11:59:59.999Z"), DiaDeNegocio.fin(LocalDate.of(2026, 10, 31), tj))
        // La mañana del cambio, a las 3:30 PDT (10:30 UTC) todavía es el 7 de marzo.
        assertEquals(LocalDate.of(2026, 3, 7), DiaDeNegocio.de(t("2026-03-08T10:30:00Z"), tj))
    }

    @Test
    fun `los dias se tocan sin hueco ni encime`() {
        var dia = LocalDate.of(2026, 3, 1)
        repeat(300) {
            assertEquals(DiaDeNegocio.fin(dia, "America/Tijuana").plusMillis(1), DiaDeNegocio.inicio(dia.plusDays(1), "America/Tijuana"))
            dia = dia.plusDays(1)
        }
    }
}
