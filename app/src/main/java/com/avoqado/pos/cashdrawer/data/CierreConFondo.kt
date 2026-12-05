package com.avoqado.pos.cashdrawer.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.max
import kotlin.math.min

/**
 * Cierre de caja con «Fondo para mañana» (hz:38821b26:D6): el cajero cuenta TODO el cajón y el POS
 * calcula cuánto retirar. Archivo puro (sin android.*): lo compila también WINDOWS.
 */
data class CuentaDelCierre(val contadoCents: Int, val fondoCents: Int) {
    val retiroCents: Int get() = max(0, contadoCents - fondoCents)
    val quedaCents: Int get() = min(contadoCents, fondoCents)
    val faltaCents: Int get() = max(0, fondoCents - contadoCents)
    val alcanza: Boolean get() = contadoCents >= fondoCents
}

/** Lo que este aparato recuerda del interruptor y del fondo, por negocio. */
data class PreferenciasDelCierre(
    val prendido: Boolean = false,
    val fondoCents: Int? = null,
    /** Cuánto calculó dejar el último cierre (para el recordatorio al abrir). */
    val quedoCents: Int? = null,
    /** El id de la caja cuyo cierre calculó [quedoCents]: el recordatorio sólo vale mientras ESA caja siga bien cerrada. */
    val quedoDeLaCaja: String? = null,
) {
    fun toJson(): String = buildJsonObject {
        put("prendido", JsonPrimitive(prendido))
        put("fondoCents", fondoCents?.let { JsonPrimitive(it) } ?: JsonNull)
        put("quedoCents", quedoCents?.let { JsonPrimitive(it) } ?: JsonNull)
        put("quedoDeLaCaja", quedoDeLaCaja?.let { JsonPrimitive(it) } ?: JsonNull)
    }.toString()

    companion object {
        /** JSON roto o `null`: valores por defecto, nunca truena. */
        fun fromJson(json: String?): PreferenciasDelCierre {
            if (json == null) return PreferenciasDelCierre()
            return try {
                val o: JsonObject = Json.parseToJsonElement(json).jsonObject
                PreferenciasDelCierre(
                    prendido = o["prendido"]?.jsonPrimitive?.booleanOrNull ?: false,
                    fondoCents = o["fondoCents"]?.jsonPrimitive?.intOrNull,
                    quedoCents = o["quedoCents"]?.jsonPrimitive?.intOrNull,
                    quedoDeLaCaja = o["quedoDeLaCaja"]?.jsonPrimitive?.contentOrNull,
                )
            } catch (e: Exception) {
                PreferenciasDelCierre()
            }
        }
    }
}

object CierreConFondo {

    const val RENGLON_FONDO = "Fondo para mañana"
    const val RENGLON_RETIRO = "Retiro calculado"
    const val ETIQUETA_INTERRUPTOR = "Dejar fondo para mañana"
    const val AYUDA_INTERRUPTOR = "Cuenta todo el cajón y el POS te dice cuánto retirar."
    const val ETIQUETA_FONDO = "Fondo para mañana (\$)"

    /** «Cerrar caja» se prende con un conteo válido y, si el interruptor está prendido, con un fondo válido (`0` lo es). */
    fun puedeCerrar(contadoCents: Int?, prendido: Boolean, fondoCents: Int?, cerrando: Boolean): Boolean =
        !cerrando && contadoCents != null && (!prendido || fondoCents != null)

    fun llaveDelCierre(venueId: String): String = "cierreConFondo.$venueId"

    private fun p(cents: Int) = ConteoSospechoso.pesos(cents)

    fun textoAntesDeCerrar(c: CuentaDelCierre): String =
        if (c.alcanza && c.retiroCents == 0) "No hay nada que retirar: dejas ${p(c.quedaCents)} en el cajón."
        else if (c.alcanza) "Vas a retirar ${p(c.retiroCents)} y dejar ${p(c.quedaCents)} en el cajón."
        else "No alcanza para dejar ${p(c.fondoCents)} de fondo: faltan ${p(c.faltaCents)}. No retires nada."

    fun textoDespuesDeCerrar(c: CuentaDelCierre, puedeRetirar: Boolean): String = when {
        !c.alcanza ->
            "No retires nada: faltan ${p(c.faltaCents)} para el fondo de ${p(c.fondoCents)}. " +
                "Quedan ${p(c.quedaCents)} en el cajón."
        c.retiroCents == 0 ->
            "No hay nada que retirar. Quedan ${p(c.quedaCents)} de fondo para mañana."
        puedeRetirar ->
            "Retira ${p(c.retiroCents)} del cajón y guárdalo. Quedan ${p(c.quedaCents)} de fondo para mañana."
        else ->
            "Entrega ${p(c.retiroCents)} al gerente. Quedan ${p(c.quedaCents)} de fondo para mañana."
    }

    const val NO_RETIRES_SE_CERRO_SOLA = "No retires nada: esta caja ya se había cerrado sola."
    const val NO_RETIRES_RECHAZADO = "No retires nada: el servidor no aceptó este cierre."
    const val NO_RETIRES_LA_CERRO_OTRO = "No retires nada: esta caja ya la había cerrado otro aparato."

    /**
     * Lo que dice el recuadro del corte recién cerrado. Si el corte en pantalla ya cambió al oficial porque el conteo de este
     * aparato no se guardó (la caja se cerró sola u otro aparato la cerró), la orden de retirar ya no vale.
     */
    fun textoDelRecuadro(
        c: CuentaDelCierre,
        puedeRetirar: Boolean,
        conteoNoGuardado: String?,
        /** El servidor rechazó este cierre (403…): lo que se contó no quedó como el cierre de la caja. */
        cierreRechazado: Boolean = false,
    ): String = when {
        conteoNoGuardado == CorteTicketBuilder.conteoNoGuardado(seCerroSola = true) -> NO_RETIRES_SE_CERRO_SOLA
        conteoNoGuardado != null -> NO_RETIRES_LA_CERRO_OTRO
        cierreRechazado -> NO_RETIRES_RECHAZADO
        else -> textoDespuesDeCerrar(c, puedeRetirar)
    }

    /**
     * El fondo tecleado, en centavos. `null` = vacío, no numérico, negativo o que no cabe en un `Int`. `0` es válido.
     * ponytail: el campo del CONTEO redondea igual pero con `roundToInt()`, que topa en silencio en Int.MAX_VALUE; no se toca aquí.
     */
    fun fondoDeTexto(texto: String): Int? {
        if (!Regex("\\d*\\.?\\d{0,2}").matches(texto)) return null
        val pesos = texto.toDoubleOrNull() ?: return null
        val cents = Math.round(pesos * 100)
        return if (cents in 0..Int.MAX_VALUE.toLong()) cents.toInt() else null
    }

    fun recordatorioDeApertura(quedoCents: Int): String =
        "Al cerrar, este aparato calculó dejar ${p(quedoCents)} en el cajón. Cuenta y escribe lo que hay."

    fun notaDelCierre(notaTecleada: String?, c: CuentaDelCierre): String {
        val frase = "Contó ${p(c.contadoCents)} · $RENGLON_FONDO: ${p(c.fondoCents)} · Para retirar: ${p(c.retiroCents)}"
        val nota = notaTecleada?.trim().orEmpty()
        return if (nota.isEmpty()) frase else "$nota · $frase"
    }

    /** Un importe como lo escribe `ConteoSospechoso.pesos`: miles con coma y dos decimales. */
    private const val PESOS = "\\d{1,3}(?:,\\d{3})*\\.\\d{2}"

    private val FRASE = Regex(
        "(?:^|(?<= · ))Contó \\$($PESOS) · Fondo para mañana: \\$($PESOS) · Para retirar: \\$($PESOS)\\z",
    )

    /** Lee SÓLO la frase completa al final de la nota, y sólo si empieza la nota o va tras « · », y sus números cuadran. */
    fun cuentaDeLaNota(nota: String?): CuentaDelCierre? {
        val m = FRASE.find(nota ?: return null) ?: return null
        val (c, y, x) = m.destructured.let { Triple(centavos(it.component1()), centavos(it.component2()), centavos(it.component3())) }
        if (c == null || y == null || x == null) return null
        val cuenta = CuentaDelCierre(c, y)
        // Exactamente como lo escribe `pesos()`: sin ceros de más ni comas fuera de lugar.
        val comoSeEscribe = m.groupValues.drop(1).map { "$" + it } == listOf(p(c), p(y), p(x))
        return if (comoSeEscribe && x == cuenta.retiroCents) cuenta else null
    }

    private fun centavos(s: String): Int? = s.replace(",", "").replace(".", "").toIntOrNull()
}
