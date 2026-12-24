package com.avoqado.pos.onlineorders.data

import java.math.BigDecimal
import java.math.RoundingMode

/** Las acciones de un pedido en línea que puede autorizar un gerente con su PIN. */
enum class AccionDeFolio(val texto: String) {
    LISTO("listo"), ENTREGADO("entregado"), CANCELAR("cancelar"), ACEPTAR("aceptar"), RECHAZAR("rechazar"),
    PREPARAR("preparar"),
    /** hz:be9ff982:D1: «Ya llegó» de uno ya pagado en línea (el de un guardado lleva su total: [LlavesDeAutorizacion.deYaLlego]). */
    YA_LLEGO("ya-llego"),
}

/**
 * Permisos 4e-1 (hz:1c2e2347:D7): la llave que ata el PIN del gerente a ESE pedido (o guardado) y ESA acción; la de «Ya llegó», además,
 * al total aceptado y a los beneficios que se quitan. Mismo texto exacto que el SERVIDOR (`llavesDeAutorizacion.ts`) y que la TPV: el
 * PIN se pide con esta llave y la ruta lo gasta con la suya.
 */
object LlavesDeAutorizacion {
    fun deFolio(accion: AccionDeFolio, orderId: String): String = "pedido-en-linea:${accion.texto}:$orderId"

    fun deGuardado(guardadoId: String): String = "pedido-guardado:cancelar:$guardadoId"

    /** `totalAceptado` y `quitar`: los MISMOS que van en el cuerpo de «Ya llegó» (sin ellos, `t-` y `q-`). */
    fun deYaLlego(guardadoId: String, totalAceptado: String?, quitar: List<String>?): String {
        val t = totalAceptado?.let { BigDecimal(it).movePointRight(2).setScale(0, RoundingMode.HALF_UP).toPlainString() } ?: "-"
        val q = quitar.orEmpty().distinct().sorted().joinToString("+").ifEmpty { "-" }
        return "pedido-guardado:ya-llego:$guardadoId:t$t:q$q"
    }
}
