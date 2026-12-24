package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import java.time.Instant
import java.time.temporal.ChronoUnit

// hz:a5bfc2b4:D1 · Lo que la caja dice de un pedido para la salida de una clase. PURO: «hoy» y «mañana» van por fecha en la zona del
// NEGOCIO, y [ahora] es la hora del SERVIDOR (`OnlineOrdersViewModel.horaDelServidor`): el reloj de un aparato puede ir corrido.

/** «Para la salida de hoy, 09:00 · Yoga»; de otro día, «de mañana» o «del 24 dic»; sin clase, sin « · …». */
fun lineaDeSalida(salida: SalidaDeClase, ahora: Instant): String =
    TextosPedidosEnLinea.paraLaSalida(diaDeLaSalida(salida.hora, ahora), horaDelNegocio(salida.hora), salida.clase)

/** «Preparar ya» pregunta antes: «Es para la salida de mañana, 09:00. Si lo mandas ahora, sale su comanda en este momento.» */
fun preguntaDePrepararYa(salida: SalidaDeClase, ahora: Instant): String =
    TextosPedidosEnLinea.prepararCuerpo(diaDeLaSalida(salida.hora, ahora), horaDelNegocio(salida.hora))

private fun diaDeLaSalida(hora: Instant, ahora: Instant): String = when (diasHasta(hora, ahora)) {
    0L -> "de hoy"
    1L -> "de mañana"
    else -> "del ${fechaCorta(hora)}"
}

/**
 * Llegó la hora de mandarlo a preparar ([sale]) y esta caja no puede leer la lista ([sinPoderLeer]: sin conexión, o el SERVIDOR no contesta):
 * aquí su papel no sale hasta que vuelva, y no se sabe si ya salió en otra; se dice. Con la lista al día no: el SERVIDOR lo suelta en segundos.
 */
fun yaEsSuHoraSinRed(sale: Instant, sinPoderLeer: Boolean, ahora: Instant): Boolean = sinPoderLeer && !sale.isAfter(ahora)

/** «a las 08:45» si es hoy, «mañana a las 08:45» o «el 24 dic a las 08:45». */
fun cuandoSale(sale: Instant, ahora: Instant): String {
    val hora = "a las ${horaDelNegocio(sale)}"
    return when (diasHasta(sale, ahora)) {
        0L -> hora
        1L -> "mañana $hora"
        else -> "el ${fechaCorta(sale)} $hora"
    }
}

/** hz:be9ff982:D1: «22:40» si fue hoy; de otro día, «21 dic, 22:40». */
fun horaConDia(instante: Instant, ahora: Instant): String =
    horaDelNegocio(instante).let { if (diasHasta(instante, ahora) == 0L) it else "${fechaCorta(instante)}, $it" }

/** hz:be9ff982:D1: «Vale hasta las 14:00» si es hoy, «… hasta mañana a las 14:00» o «… hasta el 21 dic a las 14:00». */
fun lineaDeVigencia(valeHasta: Instant, ahora: Instant): String = TextosPedidosEnLinea.valeHasta(cuandoSale(valeHasta, ahora).removePrefix("a "))

/** Por fecha en la zona del negocio: 0 = hoy, aunque su hora ya haya pasado; negativo = ayer o antes. */
internal fun diasHasta(instante: Instant, ahora: Instant): Long =
    ChronoUnit.DAYS.between(VenueTimeZone.at(ahora).toLocalDate(), VenueTimeZone.at(instante).toLocalDate())

private fun fechaCorta(instante: Instant): String = VenueTimeZone.at(instante).let { "${it.dayOfMonth} ${MESES[it.monthValue - 1]}" }

/** A mano: «MMM» cambia de una versión de Android (y de Java, en WINDOWS) a otra («dic», «dic.»). */
private val MESES = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
