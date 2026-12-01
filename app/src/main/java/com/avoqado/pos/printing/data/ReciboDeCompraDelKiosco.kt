package com.avoqado.pos.printing.data

/**
 * El recibo en papel de una compra hecha en el kiosco (diseño r3/r4 · D4), con todo ya formateado: renglones con
 * «Ilimitado», total con centavos y moneda, fecha y vigencia en hora del negocio.
 *
 * 🔴 Sin nombre ni correo de la alumna (r4 #31): la D3 puede imprimirlo con quien sigue en la fila enfrente.
 */
data class ReciboDeCompraDelKiosco(
    val negocio: String?,
    val paquete: String,
    val renglones: List<String>,
    val total: String,
    val folio: String,
    val fecha: String,
    val vigencia: String,
)
