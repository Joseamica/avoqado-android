package com.avoqado.pos.core.util

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * El día de negocio (hz:117e7d39:D12, fase 1b de D6): de 4:00 a. m. a 3:59:59.999 del día siguiente en la zona del negocio. Una
 * venta de la 1:30 a. m. del sábado es del viernes, como en el panel, el correo, la IA y la caja que cierra sola a las 4:00.
 *
 * Espejo de `avoqado-server/src/utils/diaDeNegocio.ts`, con las mismas reglas:
 *  - una hora local que no existió (salto de primavera) se va a la siguiente que sí; una que se repite (otoño) toma la primera.
 *    Lo resuelve [VenueTimeZone.fromLocalDateTime], que ya hace eso (con las reglas de zona más nuevas del aparato);
 *  - los días se tocan sin hueco ni encime: fin(D) + 1 ms = inicio(D + 1).
 */
object DiaDeNegocio {
    const val HORA_DE_CORTE = 4

    /** Cómo se le dice al usuario. */
    const val LEYENDA = "Días de 4:00 a. m. a 4:00 a. m. del día siguiente"

    /** El día de negocio del instante: la fecha de su hora local menos el corte (a la 1:30 a. m. todavía es ayer). */
    fun de(instante: Instant, zona: String? = null): LocalDate =
        VenueTimeZone.at(instante, zonaDelCalculo(zona ?: VenueTimeZone.current)).toLocalDateTime()
            .minusHours(HORA_DE_CORTE.toLong()).toLocalDate()

    /** El primer instante del día [dia]: sus 4:00 locales. */
    fun inicio(dia: LocalDate, zona: String? = null): Instant =
        VenueTimeZone.fromLocalDateTime(dia.atTime(HORA_DE_CORTE, 0), zonaDelCalculo(zona ?: VenueTimeZone.current)).toInstant()

    /**
     * La zona con que el SERVIDOR cuenta el día (`zonaDelCalculo` de avoqado-server `src/utils/sanitizeTimezone.ts`; Codex D12 r3 #2):
     * una zona IANA tal cual, «GMT»/«UTC» como UTC y cualquier otra cosa («GMT-7», «-07:00», vacía) como Ciudad de México. Sin esto,
     * un negocio con la zona vieja «GMT-7» veía «Informes» cortado a las 4:00 de UTC−7 y el «Cierre del día» a las de Ciudad de México.
     */
    fun zonaDelCalculo(zona: String?): String {
        val id = zona?.takeIf { it.isNotBlank() } ?: return VenueTimeZone.DEFAULT_TZ
        if (id == "UTC" || id == "GMT") return "UTC"
        return id.takeIf { ZONA_IANA.matches(it) && it in ZoneId.getAvailableZoneIds() } ?: VenueTimeZone.DEFAULT_TZ
    }

    private val ZONA_IANA = Regex("^[A-Za-z0-9_+-]+/[A-Za-z0-9_+-]+(?:/[A-Za-z0-9_+-]+)?$")

    /** El último milisegundo del día [dia]: 1 ms antes de que empiece el siguiente. */
    fun fin(dia: LocalDate, zona: String? = null): Instant = inicio(dia.plusDays(1), zona).minusMillis(1)
}
