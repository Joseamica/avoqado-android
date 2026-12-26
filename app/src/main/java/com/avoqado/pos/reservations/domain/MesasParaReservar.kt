package com.avoqado.pos.reservations.domain

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.modoSugeridoPorGiro
import com.avoqado.pos.tables.data.Table
import com.avoqado.pos.tables.domain.etiquetaDeMesa

/** hz:dfe25992:D27: qué mesas necesita otra reserva en el rato de ésta. Lo dice el SERVIDOR; aquí no se calcula. */
sealed interface MesasOcupadas {
    data object Revisando : MesasOcupadas

    /** Sin red, o un SERVIDOR que todavía no lo contesta: ninguna se marca «Ocupada» y la pantalla lo dice. */
    data object NoSeSabe : MesasOcupadas
    data class Son(val ids: Set<String>) : MesasOcupadas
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
private fun MesasOcupadas.tiene(id: String) = this is MesasOcupadas.Son && id in ids

/** Un lugar de barra no se reserva: el SERVIDOR lo rechaza. */
val Table.seReserva: Boolean get() = active && !isTabSlot

/** Primero las libres donde cabe el grupo, luego las libres más chicas y al final las ocupadas; dentro de cada una, el orden de siempre. */
fun mesasParaReservar(mesas: List<Table>, ocupadas: MesasOcupadas, personas: Int): List<MesaParaReservar> =
    mesas.filter { it.seReserva }
        .map { MesaParaReservar(it, ocupadas.tiene(it.id)) }
        .sortedBy { if (it.ocupada) 2 else if (it.mesa.esChicaPara(personas)) 1 else 0 }

/**
 * Qué decir de la mesa elegida. No impide guardar: RECEPCIÓN puede sentar de más a propósito, y si la mesa ya está puesta en otra reserva,
 * el SERVIDOR la rechaza.
 */
fun avisoDeLaMesa(mesas: List<Table>, ocupadas: MesasOcupadas, personas: Int, elegida: String?): String? {
    val mesa = mesas.find { it.id == elegida } ?: return null
    val nombre = etiquetaDeMesa(mesa.number)
    return when {
        ocupadas.tiene(mesa.id) -> "$nombre la necesita otra reserva en ese horario. Elige otra o «Sin mesa»."
        mesa.esChicaPara(personas) -> "$nombre es para ${Plurales.personas(mesa.capacity!!)} y la reserva es de $personas."
        else -> null
    }
}

/** Lo que todavía no se sabe de las mesas, dicho; `null` si ya se sabe. */
fun loQueFaltaSaber(ocupadas: MesasOcupadas): String? = when (ocupadas) {
    MesasOcupadas.Revisando -> "Revisando qué mesas están ocupadas…"
    MesasOcupadas.NoSeSabe -> "No sabemos qué mesas están ocupadas a esa hora."
    is MesasOcupadas.Son -> null
}

/** Los giros que reservan MESA: ahí se dice «reserva» y no «cita». Los mismos que `recibeMesas` del SERVIDOR (hz:dfe25992:D22). */
fun reservaMesas(giro: String?): Boolean = giro?.trim()?.uppercase() in setOf(
    "RESTAURANT", "BAR", "CAFE", "BAKERY", "FOOD_TRUCK", "FAST_FOOD", "CATERING", "CLOUD_KITCHEN", "HOTEL_RESTAURANT", "NIGHTCLUB",
)

/** Cómo se le dice en pantalla, según el giro: «reserva» o «cita» (las dos, femeninas). */
fun cosaQueSeReserva(giro: String?): String = if (reservaMesas(giro)) "reserva" else "cita"

/** Los productos que se reservan: servicios y clases. */
val TIPOS_QUE_SE_RESERVAN = setOf("SERVICE", "APPOINTMENTS_SERVICE", "CLASS")

/**
 * Una mesa se reserva sin elegir servicio (hz:b0318b41:D1). En un giro que no es de comida, sólo si tiene mesas, no es de los que
 * trabajan con cita y no ofrece servicios: una estética dada de alta como «Otro» los sigue pidiendo.
 */
fun servicioOpcional(giro: String?, hayMesas: Boolean, ofreceServicios: Boolean): Boolean =
    reservaMesas(giro) || (hayMesas && !ofreceServicios && modoSugeridoPorGiro(giro) != PosMode.RESERVATIONS)
