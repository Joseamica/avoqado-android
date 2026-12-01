package com.avoqado.pos.printing.data

/**
 * El recibo en papel de una compra hecha en el kiosco (diseño r3/r4 · D4), con todo ya formateado: renglones con
 * «Ilimitado», total con centavos y moneda, fecha y vigencia en hora del negocio.
 *
 * Sin nombre de la alumna (r4 #31). Lleva su teléfono y, si lo tiene, su correo (pedido del founder, 1-dic): el papel se
 * lo lleva ella, no se enseña en la pantalla.
 */
data class ReciboDeCompraDelKiosco(
    val negocio: String?,
    val paquete: String,
    val renglones: List<String>,
    val total: String,
    val folio: String,
    val fecha: String,
    val vigencia: String,
    /** El teléfono con el que compró, ya formateado. Opcional. */
    val telefono: String? = null,
    /** El correo TAPADO como lo manda el SERVIDOR («a***@gmail.com»): se imprime tal cual, nunca completo. */
    val correo: String? = null,
)
