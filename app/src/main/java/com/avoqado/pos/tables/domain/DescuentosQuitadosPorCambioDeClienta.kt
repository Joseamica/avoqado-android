package com.avoqado.pos.tables.domain

/**
 * hz:d8f737a3:D3 (D1 del SERVIDOR, hz:1b1ff063:D1): al cambiar o quitar la clienta de una cuenta abierta, el SERVIDOR quita lo que sólo
 * era de la anterior (su premio de referidos, su cupón asignado, sus canjes de puntos o sellos) y dice cuáles en su respuesta. El mesero
 * tiene que ver por qué subió el total. Sin el total: la pantalla ya enseña el suyo, al día (con lo que falte por enviar).
 * null = no se quitó nada (el aviso de siempre).
 */
fun avisoDeDescuentosQuitados(nombres: List<String>): String? {
    val quitados = nombres.map { it.ifBlank { "Descuento" } }
    if (quitados.isEmpty()) return null
    return if (quitados.size == 1) {
        "Se quitó el descuento «${quitados[0]}» porque era del cliente anterior."
    } else {
        val lista = quitados.dropLast(1).joinToString(", ") { "«$it»" } + " y «${quitados.last()}»"
        "Se quitaron los descuentos $lista porque eran del cliente anterior."
    }
}

/** Si [mensaje] es el aviso de [avisoDeDescuentosQuitados] o de [avisoDeLoEnviadoIgual] (la pantalla lo deja más tiempo para leerlo). */
fun esAvisoDeDescuentosQuitados(mensaje: String): Boolean =
    mensaje.startsWith("Se quitó el descuento «") || mensaje.startsWith("Se quitaron los descuentos «") ||
        mensaje == LO_ENVIADO_IGUAL_POR_UN_PAGO || mensaje == LO_ENVIADO_IGUAL_POR_LA_TERMINAL

/** hz:2eb4740a:D14: por qué lo ya enviado se quedó con su precio al cambiar al cliente ([motivo]: `sentItemsKept` del SERVIDOR). */
fun avisoDeLoEnviadoIgual(motivo: String?): String? = when (motivo) {
    "PAYMENT" -> LO_ENVIADO_IGUAL_POR_UN_PAGO
    "TERMINAL_CHARGE" -> LO_ENVIADO_IGUAL_POR_LA_TERMINAL
    else -> null
}
const val LO_ENVIADO_IGUAL_POR_UN_PAGO = "Ya hay un pago: lo enviado se queda igual"
const val LO_ENVIADO_IGUAL_POR_LA_TERMINAL = "Hay un cobro en la terminal: lo enviado se queda igual"
/** El cambio quedó en la cola, sin internet o detrás de algo por subir. */
const val LO_ENVIADO_IGUAL_AL_SINCRONIZAR = "$SE_APLICARA_AL_SINCRONIZAR: lo ya enviado puede quedarse con su precio"
