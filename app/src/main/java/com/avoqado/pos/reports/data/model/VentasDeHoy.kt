package com.avoqado.pos.reports.data.model

import kotlinx.serialization.Serializable

/**
 * Lo que contesta `GET /mobile/venues/:id/ventas-de-hoy` (hz:e255fb63:D1, fase 6). El día lo pone el SERVIDOR: la app no manda fechas.
 * [cobrado] es la suma de [formasDePago]: con propina, ya sin devoluciones y sin quitar comisiones. No es «Ventas netas».
 * Sin valores por omisión en las cifras: si falta una, es una lectura fallida, nunca $0.
 */
@Serializable
data class VentasDeHoy(
    val dia: String,
    val hasta: String,
    val cobrado: Double,
    val cobros: Int,
    val devoluciones: Double,
    val formasDePago: List<Forma>,
    val legacyUnavailable: Boolean = false,
) {
    @Serializable
    data class Forma(val clave: String, val importe: Double) {
        val nombre: String get() = PaymentMethodBreakdown(method = clave).label
    }
}
