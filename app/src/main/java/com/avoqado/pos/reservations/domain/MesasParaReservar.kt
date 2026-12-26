package com.avoqado.pos.reservations.domain

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.modoSugeridoPorGiro
import com.avoqado.pos.tables.data.Table
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import java.time.LocalTime

/** hz:dfe25992:D27: qué mesas se le pueden dar a la reserva a la hora elegida. Lo dice el SERVIDOR; aquí no se calcula. */
sealed interface MesasLibres {
    data object Revisando : MesasLibres

    /** Sin red, o una hora que el SERVIDOR no mandó: ninguna se marca «Ocupada» y la pantalla lo dice. */
    data object NoSeSabe : MesasLibres
    data class Son(val ids: Set<String>) : MesasLibres
}

data class MesaParaReservar(val mesa: Table, val ocupada: Boolean) {
    val texto: String
        get() = listOfNotNull(
            etiquetaDeMesa(mesa.number),
            if (ocupada) "Ocupada" else mesa.personas?.let(Plurales::personas),
        ).joinToString(" · ")
}

/** Una mesa con 0 personas no dice para cuántas es. */
private val Table.personas: Int? get() = capacity?.takeIf { it > 0 }
private fun Table.esChicaPara(personas: Int) = this.personas?.let { it < personas } ?: false
private fun MesasLibres.ocupada(id: String) = this is MesasLibres.Son && id !in ids

/** Primero las libres donde cabe el grupo, luego las libres más chicas y al final las ocupadas; dentro de cada una, el orden de siempre. */
fun mesasParaReservar(mesas: List<Table>, libres: MesasLibres, personas: Int): List<MesaParaReservar> =
    // Un lugar de barra no se reserva: el SERVIDOR lo rechaza.
    mesas.filter { it.active && !it.isTabSlot }
        .map { MesaParaReservar(it, libres.ocupada(it.id)) }
        .sortedBy { if (it.ocupada) 2 else if (it.mesa.esChicaPara(personas)) 1 else 0 }

/**
 * Qué decir de la mesa elegida. No impide guardar: RECEPCIÓN puede sentar de más a propósito, y si la mesa ya está puesta en otra reserva,
 * el SERVIDOR la rechaza.
 */
fun avisoDeLaMesa(mesas: List<Table>, libres: MesasLibres, personas: Int, elegida: String?, hora: LocalTime): String? {
    val mesa = mesas.find { it.id == elegida } ?: return null
    val nombre = etiquetaDeMesa(mesa.number)
    return when {
        libres.ocupada(mesa.id) -> "$nombre está ocupada a las %02d:%02d. Elige otra o «Sin mesa».".format(hora.hour, hora.minute)
        mesa.esChicaPara(personas) -> "$nombre es para ${Plurales.personas(mesa.capacity!!)} y la reserva es de $personas."
        else -> null
    }
}

/** Los giros que reservan MESA: ahí se dice «reserva» y no «cita». Los mismos que `recibeMesas` del SERVIDOR (hz:dfe25992:D22). */
fun reservaMesas(giro: String?): Boolean = giro?.trim()?.uppercase() in setOf(
    "RESTAURANT", "BAR", "CAFE", "BAKERY", "FOOD_TRUCK", "FAST_FOOD", "CATERING", "CLOUD_KITCHEN", "HOTEL_RESTAURANT", "NIGHTCLUB",
)

/** Una mesa se reserva sin elegir servicio (hz:b0318b41:D1). En otro giro, sólo si tiene mesas y no es de los que trabajan con cita. */
fun servicioOpcional(giro: String?, hayMesas: Boolean): Boolean =
    reservaMesas(giro) || (hayMesas && modoSugeridoPorGiro(giro) != PosMode.RESERVATIONS)
