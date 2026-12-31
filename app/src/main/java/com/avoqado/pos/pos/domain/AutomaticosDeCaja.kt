package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Qué descuento automático toca (hz:3d4be3d8:D3). Pura: la hora y la zona del negocio llegan de fuera. */
object AutomaticosDeCaja {

    /**
     * La única regla que entra en ese producto, o `null`: mayor `priority`, luego la que más le rebaja a UNA pieza (o un kilo) a
     * [precioCents], el precio sin extras, y luego `id` menor. La de un grupo de clientes sólo compite si el de la venta es de ese grupo
     * ([grupoId]; `null` = sin cliente, o sin grupo).
     */
    fun elegir(
        reglas: List<ReglaAutomatica>, productId: String, categoryId: String?, precioCents: Long, instante: Instant, zona: ZoneId, grupoId: String?,
    ): ReglaAutomatica? =
        reglas.filter {
            (it.customerGroupId == null || it.customerGroupId == grupoId) && cubre(it, productId, categoryId) && vigente(it, instante, zona)
        }.minWithOrNull(
            compareByDescending<ReglaAutomatica> { it.priority }.thenByDescending { it.fuerza(precioCents) }.thenBy { it.id },
        )

    /**
     * Lo que rebaja, en diezmilésimas de centavo: exacto y en `Long`, igual que el SERVIDOR (tabla `rebajaDelAutomatico.json`). Un producto
     * de $0 compite como de 1 centavo: sus extras sí se cobran.
     */
    private fun ReglaAutomatica.fuerza(precioCents: Long): Long {
        val precio = maxOf(precioCents, 1L)
        return porCiento?.let { precio * Math.round(it * 100) } ?: (minOf((montoCents ?: 0).toLong(), precio) * 10_000L)
    }

    /** Lista vacía = todos. Un alcance que esta versión no conoce no se pone solo: precio completo. */
    private fun cubre(regla: ReglaAutomatica, productId: String, categoryId: String?): Boolean = when (regla.scope) {
        "ITEM" -> regla.productIds.isEmpty() || productId in regla.productIds
        "CATEGORY" -> regla.categoryIds.isEmpty() || categoryId in regla.categoryIds
        else -> false
    }

    /** `validFrom ≤ instante ≤ validUntil` (una fecha ilegible = no aplica) y su ventana de días y horas. */
    internal fun vigente(regla: ReglaAutomatica, instante: Instant, zona: ZoneId): Boolean {
        if (regla.validFrom != null && VenueDateTimeFormatter.parseIso(regla.validFrom)?.let { it <= instante } != true) return false
        if (regla.validUntil != null && VenueDateTimeFormatter.parseIso(regla.validUntil)?.let { instante <= it } != true) return false
        // `VenueTimeZone.at` y no `atZone`: en un aparato con ICU viejo usa las zonas del sistema.
        return enSuVentana(regla.daysOfWeek, regla.timeFrom, regla.timeUntil, VenueTimeZone.at(instante, zona.id))
    }

    /**
     * Igual que `isWithinVenueSchedule` del SERVIDOR (tabla `ventanaDeDescuento.json`): días 0 = domingo, el minuto final cuenta completo,
     * la que cruza la medianoche es del día que la abrió y con una sola hora manda sólo el día. `UpsellRule.isWithinWindow` excluye el final.
     */
    internal fun enSuVentana(dias: List<Int>, desde: String?, hasta: String?, local: ZonedDateTime): Boolean {
        val hoy = local.dayOfWeek.value % 7
        fun marcado(dia: Int) = dias.isEmpty() || dia in dias
        if (desde.isNullOrEmpty() || hasta.isNullOrEmpty()) return marcado(hoy)
        val hora = "${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
        return when {
            desde <= hasta -> marcado(hoy) && hora >= desde && hora <= hasta
            hora >= desde -> marcado(hoy)
            hora <= hasta -> marcado((hoy + 6) % 7)
            else -> false
        }
    }
}
