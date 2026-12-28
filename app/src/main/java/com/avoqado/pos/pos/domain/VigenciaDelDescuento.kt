package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.domain.VigenciaDelDescuento.Disponible
import com.avoqado.pos.pos.domain.VigenciaDelDescuento.FueraDeHorario
import com.avoqado.pos.pos.domain.VigenciaDelDescuento.NoEmpieza
import com.avoqado.pos.pos.domain.VigenciaDelDescuento.Terminado
import com.avoqado.pos.pos.presentation.promotions.horaLegible
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Si un descuento con fechas, días u horas se puede dar en un momento (hz:2eb4740a:D2). [razon]: lo que se lee en su fila cuando no. */
sealed class VigenciaDelDescuento(val razon: String? = null) {
    data object Disponible : VigenciaDelDescuento()
    class FueraDeHorario(horario: String) : VigenciaDelDescuento("Fuera de horario · $horario")
    class NoEmpieza(fecha: String) : VigenciaDelDescuento("Empieza el $fecha")
    data object Terminado : VigenciaDelDescuento("Ya terminó")
}

/** [ahora]: el momento en la zona del negocio ([PonAutomaticos.ahora]). Un dato que no se entiende no cuenta: nunca estorba para darlo. */
fun Discount.vigencia(ahora: ZonedDateTime): VigenciaDelDescuento {
    // `VenueTimeZone.at` y no la zona de [ahora]: en un aparato con ICU viejo usa las zonas del sistema.
    fun local(instante: Instant) = VenueTimeZone.at(instante, ahora.zone.id)
    val instante = ahora.toInstant()
    val empieza = VenueDateTimeFormatter.parseIso(validFrom)
    val termina = VenueDateTimeFormatter.parseIso(validUntil)
    val dias = daysOfWeek.orEmpty().filter { it in 0..6 }
    val horas = listOfNotNull(timeFrom, timeUntil).filter(HORA::matches).takeIf { it.size == 2 }
    return when {
        termina != null && termina < instante -> Terminado
        empieza != null && empieza > instante -> NoEmpieza(diaLegible(local(empieza)))
        AutomaticosDeCaja.enSuVentana(dias, horas?.first(), horas?.last(), local(instante)) -> Disponible
        else -> FueraDeHorario(
            listOfNotNull(diasLegibles(dias), horas?.let { (desde, hasta) -> "de ${horaLegible(desde)} a ${horaLegible(hasta)}" }).joinToString(", "),
        )
    }
}

/**
 * La lista como se ofrece [ahora]: sin los que ya terminaron y con los que no tocan al final. Los de [puestos] (ya dados, elegidos o en
 * camino) se quedan en su lugar aunque su hora haya pasado: se cobran igual y se pueden quitar. Se ordena al abrir la lista y no cada vez
 * que cambia la hora: una fila que se mueve queda debajo del dedo.
 */
fun List<Discount>.paraOfrecer(ahora: ZonedDateTime, puestos: Set<String> = emptySet()): List<Discount> =
    filter { it.id in puestos || it.vigencia(ahora) != Terminado }.sortedBy { it.id !in puestos && it.vigencia(ahora) != Disponible }

private val HORA = Regex("([01]\\d|2[0-3]):[0-5]\\d")

/** A mano y no con el patrón «EEE»: su texto cambia entre el JDK y el Android del aparato. 0 = domingo, como el SERVIDOR. */
private val DIAS = listOf("dom", "lun", "mar", "mié", "jue", "vie", "sáb")

/** «vie 2 de enero». */
private fun diaLegible(dia: ZonedDateTime): String =
    "${DIAS[dia.dayOfWeek.value % 7]} ${dia.format(DateTimeFormatter.ofPattern("d 'de' MMMM", VenueDateTimeFormatter.SPANISH_MX))}"

/** «lun a vie», «sáb y dom», «mar y jue a dom»; todos los días no se dice. */
private fun diasLegibles(dias: List<Int>): String? {
    // La semana empieza en lunes: el domingo va al final.
    val semana = dias.map { (it + 6) % 7 }.distinct().sorted()
    if (semana.isEmpty() || semana.size == 7) return null
    val corridas = mutableListOf<MutableList<Int>>()
    semana.forEach { if (corridas.lastOrNull()?.last() == it - 1) corridas.last() += it else corridas += mutableListOf(it) }
    fun nombre(dia: Int) = DIAS[(dia + 1) % 7]
    val partes = corridas.flatMap { if (it.size >= 3) listOf("${nombre(it.first())} a ${nombre(it.last())}") else it.map(::nombre) }
    return if (partes.size == 1) partes.single() else partes.dropLast(1).joinToString(", ") + " y " + partes.last()
}
