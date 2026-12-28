package com.avoqado.pos.cashdrawer.data

import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoneyFromCents
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Un movimiento que el SERVIDOR registró en esta caja DESPUÉS de que se firmó su corte (hz:de3ca3e4:D1, plan v12 §5 y B9). No está en
 * el corte ni en su esperado: el corte firmado no se mueve. [montoCents] con signo (venta e ingreso +, retiro y devolución −).
 * [horaDelCobro] es la del cobro (la del aparato si la hubo); [aparato], el que lo subió o el del cobro, `null` si no se sabe.
 */
@Serializable
data class MovimientoQueLlegoDespues(
    val tipo: String,
    val montoCents: Int,
    val horaDelCobro: Long,
    val llave: String? = null,
    /** El nombre de la terminal que lo subió, tal cual lo manda el SERVIDOR; `null` = «Aparato no disponible». */
    val aparato: String? = null,
    /** El id del movimiento en el SERVIDOR (`eventoId`); `null` = servidor viejo. Empata la copia local ya confirmada con ese id. */
    val eventoId: String? = null,
)

/**
 * Lo que llegó después de firmar una caja, como lo manda el SERVIDOR en `GET /cash-drawer/history` (`llegoDespues`,
 * `llegoDespuesSiguiente`, `totalLlegoDespues`, `diferenciaConLoQueLlego`). [movimientos] son las páginas ya leídas; [siguiente] es el
 * cursor de la que falta (`null` = no hay más). [totalCents] es exacto aunque falten páginas. [diferenciaCents] = la diferencia del
 * corte si lo que llegó después se hubiera contado; `null` = el corte no tiene conteo.
 */
@Serializable
data class LoQueLlegoDespues(
    val movimientos: List<MovimientoQueLlegoDespues> = emptyList(),
    val siguiente: String? = null,
    val totalCents: Int = 0,
    val diferenciaCents: Int? = null,
) {
    /** ¿Hay algo que enseñar debajo del corte? */
    val hayAlgo: Boolean get() = movimientos.isNotEmpty() || siguiente != null || totalCents != 0

    /** Las llaves de lo que llegó después: un retiro de este aparato con esa llave no va dentro del corte. */
    val llaves: Set<String> get() = movimientos.mapNotNullTo(mutableSetOf()) { it.llave }

    /** Los ids del SERVIDOR de lo que llegó después: un retiro de este aparato ya confirmado lleva ese id en Room, no su llave. */
    val eventoIds: Set<String> get() = movimientos.mapNotNullTo(mutableSetOf()) { it.eventoId }
}

/**
 * Lo que se guarda en el aparato por caja cerrada: el [bloque] y los ids de los movimientos que el SERVIDOR sí firmó ([idsDelCorte],
 * los `events` de esa lectura). Un movimiento de dinero en Room fuera de esa lista, o con llave de lo que llegó después, ya no es del
 * corte: es un retiro de este aparato confirmado tarde, o una copia que el servidor todavía no conoce.
 */
@Serializable
internal data class LlegoDespuesGuardado(
    val bloque: LoQueLlegoDespues,
    val idsDelCorte: List<String> = emptyList(),
    /**
     * El último historial (trae los ~20 cortes más recientes) ya no trajo esta caja: [bloque] es lo último que se supo y lo que le llegue
     * tarde ya no baja a la tablet; se ve en el panel ([LlegoDespues.LINEA_DEL_PANEL]). Lo marca el mismo escritor del historial; el
     * historial que sí la trae y el cierre local lo dejan en `false`.
     */
    val fueraDelHistorial: Boolean = false,
) {
    fun quedoFuera(m: com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity): Boolean {
        if (m.type !in TIPOS_DE_DINERO && m.type !in NO_REGISTRADOS) return false
        if (m.id in bloque.llaves || m.id in bloque.eventoIds) return true
        return m.type in TIPOS_DE_DINERO && idsDelCorte.isNotEmpty() && m.id !in idsDelCorte
    }
}

private val TIPOS_DE_DINERO = setOf("CASH_SALE", "PAY_IN", "PAY_OUT")

/** hz:da5edf63:D1: si el SERVIDOR sí lo tenía, sale sólo en «Llegó después»; si no, su renglón gris se queda a la vista. */
private val NO_REGISTRADOS = setOf("PAY_IN_NO_REGISTRADA", "PAY_OUT_NO_REGISTRADO")

internal val MAPA_DE_LLEGO_DESPUES =
    kotlinx.serialization.builtins.MapSerializer(String.serializer(), LlegoDespuesGuardado.serializer())

/** Las páginas de «Ver más» ya leídas de una caja, sólo en memoria: [base] es el bloque guardado sobre el que se pidieron. */
data class PaginasDeMas(
    val sessionId: String,
    val base: LoQueLlegoDespues,
    val movimientos: List<MovimientoQueLlegoDespues>,
    val siguiente: String?,
)

object LlegoDespues {

    const val TITULO = "Llegó después"
    const val EXPLICACION = "Efectivo que se registró después de firmar este corte. No cambia sus cifras."

    /** Plan v12 §9 y B5: sale en la pantalla del corte sólo cuando el SERVIDOR ya confirmó la firma. */
    const val FRASE_CORTE_FIRMADO = "Este corte ya no cambia, aunque después lleguen cobros hechos sin internet."

    /**
     * Debajo de [FRASE_CORTE_FIRMADO], sólo en pantalla, cuando el aparato ya no tiene al día el «Llegó después» de ese corte (salió de
     * los ~20 que trae el historial). Como Square, que manda al panel para las cajas anteriores.
     */
    const val LINEA_DEL_PANEL = "Si a este corte le llegó algo después, se ve en el panel: Cortes de caja › Caja."

    const val APARATO_NO_DISPONIBLE = "Aparato no disponible"
    const val VER_MAS = "Ver más"

    /**
     * El bloque de una sesión del historial, o `null` si el SERVIDOR no lo manda (servidor de antes, o la sesión sigue abierta).
     * Un renglón ilegible se salta: el total exacto viene aparte y sigue siendo el del servidor.
     */
    fun leer(sesion: JsonObject): LoQueLlegoDespues? {
        val total = (sesion["totalLlegoDespues"] ?: return null).jsonPrimitive.doubleOrNull ?: return null
        val movimientos = (sesion["llegoDespues"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tipo = obj["tipo"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val monto = obj["monto"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val hora = obj["hora"]?.jsonPrimitive?.contentOrNull ?: obj["horaDeRegistro"]?.jsonPrimitive?.contentOrNull
            MovimientoQueLlegoDespues(
                tipo = tipo,
                montoCents = centavos(monto),
                horaDelCobro = hora?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return@mapNotNull null,
                llave = obj["llave"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                aparato = obj["aparato"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                eventoId = obj["eventoId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            )
        }
        return LoQueLlegoDespues(
            movimientos = movimientos,
            siguiente = sesion["llegoDespuesSiguiente"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            totalCents = centavos(total),
            diferenciaCents = sesion["diferenciaConLoQueLlego"]?.jsonPrimitive?.doubleOrNull?.let(::centavos),
        )
    }

    /**
     * Lo que se pinta (Codex v12 clientes r4 B1): el bloque [guardado], con su total y su diferencia SIEMPRE, y los renglones de «Ver más»
     * pegados sólo si se pidieron sobre ESE bloque. Si el historial trae otro bloque, las páginas viejas dejan de pintarse.
     */
    fun enPantalla(guardado: LoQueLlegoDespues, mas: PaginasDeMas?, sessionId: String): LoQueLlegoDespues =
        if (mas == null || mas.sessionId != sessionId || mas.base != guardado) guardado
        else guardado.copy(movimientos = guardado.movimientos + mas.movimientos, siguiente = mas.siguiente)

    /**
     * El esperado que firmó el SERVIDOR: `actualAmount − overShort` (plan v12 §1). `null` si la caja no trae las dos cifras (sin conteo
     * o todavía no confirmada): entonces se calcula como hoy.
     */
    fun esperadoFirmadoCents(caja: CashDrawerSessionEntity): Int? {
        val contado = caja.actualAmountCents ?: return null
        val diferencia = caja.overShortCents ?: return null
        return contado - diferencia
    }

    fun etiquetaDelTipo(m: MovimientoQueLlegoDespues): String = when (m.tipo) {
        "CASH_SALE" -> "Venta en efectivo"
        "PAY_IN" -> "Entrada de efectivo"
        "PAY_OUT" -> if (m.llave?.startsWith("srv-refund:") == true) "Reembolso en efectivo" else "Retiro de efectivo"
        else -> "Movimiento"
    }

    /** «+$80.00» / «-$50.00». */
    fun importeConSigno(cents: Int): String = (if (cents > 0) "+" else "") + formatMoneyFromCents(cents)

    /** «20:41 · Barra», con el día si el cobro no fue el día en que se cerró la caja. */
    fun detalle(m: MovimientoQueLlegoDespues, cierreMillis: Long?): String =
        "${horaDelCobro(m.horaDelCobro, cierreMillis)} · ${m.aparato ?: APARATO_NO_DISPONIBLE}"

    /** «20:41», o «26 dic, 20:41» si no fue el mismo día que [referenciaMillis]. En el reloj del negocio. */
    fun horaDelCobro(millis: Long, referenciaMillis: Long?): String {
        val cobro = VenueTimeZone.at(java.time.Instant.ofEpochMilli(millis))
        val mismoDia =
            referenciaMillis != null && VenueTimeZone.at(java.time.Instant.ofEpochMilli(referenciaMillis)).toLocalDate() == cobro.toLocalDate()
        val patron = if (mismoDia) "HH:mm" else "dd MMM, HH:mm"
        return cobro.format(java.time.format.DateTimeFormatter.ofPattern(patron, java.util.Locale("es", "MX")))
    }

    /** «Con lo que llegó después: sobrante $20.00». `null` = sin conteo: no se pinta. */
    fun lineaDeDiferencia(diferenciaCents: Int?): String? = when {
        diferenciaCents == null -> null
        diferenciaCents > 0 -> "Con lo que llegó después: sobrante ${formatMoneyFromCents(diferenciaCents)}"
        diferenciaCents < 0 -> "Con lo que llegó después: faltante ${formatMoneyFromCents(abs(diferenciaCents))}"
        else -> "Con lo que llegó después: sin diferencia"
    }

    /** Plan v12 §9: «Última actividad de Barra: 20:45», para la hoja de «Cerrar caja». */
    fun lineaDeActividad(nombre: String, ultimaVez: Long): String =
        "Última actividad de $nombre: " +
            VenueTimeZone.at(java.time.Instant.ofEpochMilli(ultimaVez)).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))

    /** `/current.aparatosSinConectar` como líneas de [lineaDeActividad]. Sin el campo, o renglones ilegibles: se saltan. */
    fun leerAparatosSinConectar(raiz: JsonObject): List<String> = (raiz["aparatosSinConectar"] as? JsonArray).orEmpty().mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val nombre = obj["nombre"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val ultimaVez = obj["ultimaVez"]?.jsonPrimitive?.contentOrNull
            ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return@mapNotNull null
        lineaDeActividad(nombre, ultimaVez)
    }

    private fun centavos(pesos: Double): Int = (pesos * 100).roundToInt()
}
