package com.avoqado.pos.reservations.domain

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Lo que propone el «+» del calendario a «Crear cita» y «Crear clase»: la siguiente hora en punto, como Square.
 * La hora de este minuto caducaba antes de tocar «Crear». [ahora] va en la hora del negocio.
 * Si «hoy» a las 23:xx la siguiente hora ya es mañana, la fecha pasa a mañana; otro día elegido se respeta.
 */
fun horaPropuesta(diaElegido: LocalDate, ahora: ZonedDateTime): Pair<LocalDate, LocalTime> {
    val siguiente = ahora.truncatedTo(ChronoUnit.HOURS).plusHours(1)
    val dia = if (diaElegido == ahora.toLocalDate()) siguiente.toLocalDate() else diaElegido
    return dia to siguiente.toLocalTime()
}
