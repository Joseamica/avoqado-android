package com.avoqado.pos.printing.data

/**
 * El recibo en papel de una compra hecha en el kiosco (diseño r3/r4 · D4), con todo ya formateado: renglones con
 * «Ilimitado», total con centavos y moneda, fecha y vigencia en hora del negocio.
 *
 * Sin nombre ni correo de la alumna (r4 #31). Lleva el teléfono COMPLETO que tecleó en el kiosco (founder, 1-dic, «B: tel
 * completo»): el papel se lo lleva ella, no se enseña en la pantalla. 🔴 Aceptado por el founder: si ella se va sin tocar
 * «Listo», quien llegue en esos 20 s puede imprimir este recibo con su número (Codex contacto r3 #1).
 */
data class ReciboDeCompraDelKiosco(
    val negocio: String?,
    val paquete: String,
    val renglones: List<String>,
    val total: String,
    val folio: String,
    val fecha: String,
    val vigencia: String,
    /** El teléfono con el que compró (el que tecleó en el kiosco), ya formateado. Opcional. */
    val telefono: String? = null,
)
