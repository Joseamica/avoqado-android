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

/**
 * La rejilla del calendario empieza a las 06:00, o antes si algo de lo que enseña empieza antes: lo de las 05:00 no se pintaba
 * (hz:94a235df:D23). [inicios] va en la hora del negocio y sólo trae lo que se ve (ese día o esa semana).
 */
fun primeraHoraDelCalendario(inicios: List<ZonedDateTime>, porDefecto: Int = 6): Int =
    minOf(porDefecto, inicios.minOfOrNull { it.hour } ?: porDefecto)
