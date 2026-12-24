package com.avoqado.pos.core.util

/**
 * hz:05efe1a4:D3 · Un paquete sirve para clases, para citas o para las dos, y lo que lee una persona usa SU palabra. Sale del tipo
 * de los productos del paquete, no del giro. Es la misma regla de `palabrasDelPaquete` en el SERVIDOR: si cambia aquí, cambia allá.
 *
 * [reserva]: «clase», «cita» o «clase o cita» («tu primera …»). [unidad]: en qué se cuenta, «clase» o «crédito» (en singular).
 */
data class PalabrasDelPaquete(val reserva: String, val unidad: String) {
    val unidades: String get() = unidad + "s"
}

private val SE_RESERVA = setOf("CLASS", "APPOINTMENTS_SERVICE", "EVENT")

/**
 * [tipos] null: el SERVIDOR es viejo y no los manda ⇒ «clase», lo que se ha dicho siempre. Un tipo null o que esta app no conoce
 * dentro de la lista: no se sabe ⇒ «clase o cita». Lo que no se reserva (un shake) no decide [PalabrasDelPaquete.reserva].
 */
fun palabrasDelPaquete(tipos: List<String?>?): PalabrasDelPaquete {
    if (tipos == null) return PalabrasDelPaquete("clase", "clase")
    fun todosSon(tipo: String, lista: List<String?>) = lista.isNotEmpty() && lista.all { it == tipo }
    val reservables = tipos.filter { it == null || it in SE_RESERVA }
    return PalabrasDelPaquete(
        reserva = when {
            todosSon("CLASS", reservables) -> "clase"
            todosSon("APPOINTMENTS_SERVICE", reservables) -> "cita"
            else -> "clase o cita"
        },
        unidad = if (todosSon("CLASS", tipos)) "clase" else "crédito",
    )
}

/** Los tipos leídos de los renglones de un paquete; si ninguno lo trae, null (un SERVIDOR viejo no los manda). */
fun tiposLeidos(tipos: List<String?>): List<String?>? = tipos.takeIf { lista -> lista.any { it != null } }
