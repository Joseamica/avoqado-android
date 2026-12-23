package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableTimeColors

/** Colores de mesa por tiempo: cómo se pinta una mesa ocupada según lo que lleva abierta su cuenta más vieja. */
enum class NivelDeEspera { NORMAL, NARANJA, ROJO }

/** La hora del servidor manda; sin ella, la de la apertura sin red en este aparato. */
fun horaDeApertura(check: OpenCheckSummary): String? = check.createdAt ?: check.abiertaLocalEn

/** La cuenta abierta más vieja de la mesa (la que da el reloj y el color). Sin lista de cuentas, la principal. */
fun cuentaMasVieja(table: DiningTable): OpenCheckSummary? =
    table.openOrders.ifEmpty { listOfNotNull(table.primaryCheck) }
        .minByOrNull { FloorLayoutBuilder.epochMillis(horaDeApertura(it)) ?: Long.MAX_VALUE }

/** Límites inclusivos: a los [TableTimeColors.orangeMinutes] ya es naranja. Una hora ilegible o futura no pinta. */
fun nivelDeEspera(table: DiningTable, ajuste: TableTimeColors?, nowMs: Long): NivelDeEspera {
    if (ajuste == null || !ajuste.enabled || !table.isOccupied) return NivelDeEspera.NORMAL
    val minutos = FloorLayoutBuilder.minutesSince(cuentaMasVieja(table)?.let(::horaDeApertura), nowMs) ?: return NivelDeEspera.NORMAL
    return when {
        minutos >= ajuste.redMinutes -> NivelDeEspera.ROJO
        minutos >= ajuste.orangeMinutes -> NivelDeEspera.NARANJA
        else -> NivelDeEspera.NORMAL
    }
}
