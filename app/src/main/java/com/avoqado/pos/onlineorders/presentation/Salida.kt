package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import java.time.Instant
import java.time.temporal.ChronoUnit

// hz:a5bfc2b4:D1 · Lo que la caja dice de un pedido para la salida de una clase. PURO: «hoy» y «mañana» van por fecha en la zona del
// NEGOCIO, y [ahora] es la hora del SERVIDOR (`OnlineOrdersViewModel.horaDelServidor`): el reloj de un aparato puede ir corrido.

/** «Para la salida de hoy, 09:00 · Yoga»; de otro día, «de mañana» o «del 24 dic»; sin clase, sin « · …». */
fun lineaDeSalida(salida: SalidaDeClase, ahora: Instant): String {
    val dia = when (diasHasta(salida.hora, ahora)) {
        0L -> "de hoy"
        1L -> "de mañana"
        else -> "del ${fechaCorta(salida.hora)}"
    }
    return TextosPedidosEnLinea.paraLaSalida(dia, horaDelNegocio(salida.hora), salida.clase)
}

/** «a las 08:45» si es hoy, «mañana a las 08:45» o «el 24 dic a las 08:45». */
fun cuandoSale(sale: Instant, ahora: Instant): String {
    val hora = "a las ${horaDelNegocio(sale)}"
    return when (diasHasta(sale, ahora)) {
        0L -> hora
        1L -> "mañana $hora"
        else -> "el ${fechaCorta(sale)} $hora"
    }
}

/** Por fecha en la zona del negocio: 0 = hoy, aunque su hora ya haya pasado; negativo = ayer o antes. */
internal fun diasHasta(instante: Instant, ahora: Instant): Long =
    ChronoUnit.DAYS.between(VenueTimeZone.at(ahora).toLocalDate(), VenueTimeZone.at(instante).toLocalDate())

private fun fechaCorta(instante: Instant): String = VenueTimeZone.at(instante).let { "${it.dayOfMonth} ${MESES[it.monthValue - 1]}" }

/** A mano: «MMM» cambia de una versión de Android (y de Java, en WINDOWS) a otra («dic», «dic.»). */
private val MESES = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
