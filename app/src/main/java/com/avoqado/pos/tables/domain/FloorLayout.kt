package com.avoqado.pos.tables.domain

import androidx.compose.runtime.Immutable
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanPayload
import com.avoqado.pos.tables.data.TableTimeColors
import java.text.Collator
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Una pestaña de área. `floorShape` decide la proporción del lienzo (null ⇒ WIDE). */
data class FloorTab(val key: String, val title: String, val floorShape: String?)

/**
 * Una mesa ya puesta en su área, en cuadros: centro (cx, cy), tamaño (w × h) y giro. `@Immutable` (sólo la anotación de
 * Compose, sin Android): cada armado crea instancias nuevas, y así una mesa que no cambió se compara por igualdad y no se
 * vuelve a dibujar.
 */
@Immutable
data class PlacedTable(
    val table: DiningTable,
    val cx: Double,
    val cy: Double,
    val w: Double,
    val h: Double,
    val rotation: Int,
)

/** Todo lo que la pantalla de Mesas necesita para dibujar (tablet) o listar (teléfono). */
data class FloorLayout(
    /** Pestañas del PLANO (tablet). */
    val tabs: List<FloorTab> = emptyList(),
    /** Pestañas de la LISTA (teléfono y tablet sin plano). */
    val listTabs: List<FloorTab> = emptyList(),
    val placedByTab: Map<String, List<PlacedTable>> = emptyMap(),
    val elementsByTab: Map<String, List<FloorGeometry.CellElement>> = emptyMap(),
    val listByTab: Map<String, List<DiningTable>> = emptyMap(),
    /** «N sin acomodar»: sin posición o con un área que ya no existe. */
    val unplaced: List<DiningTable> = emptyList(),
    /** Alguna mesa con posición o algún elemento (spec §4.2; reemplaza el umbral viejo de ≥2 mesas). */
    val hasPlan: Boolean = false,
    val overLimit: Boolean = false,
    /**
     * Cuenta con nombre (fichas de barra): UNA tarjeta por cuenta viva en una ficha —con las provisionales de este aparato y dos
     * cuentas en la misma ficha—, cada una con la ficha reducida a esa cuenta ([soloLaCuenta]). Las fichas libres no salen.
     */
    val cuentasSinMesa: List<Pair<DiningTable, com.avoqado.pos.tables.data.OpenCheckSummary>> = emptyList(),
    /** El negocio tiene fichas: el teléfono enseña la pestaña «Sin mesa» y la tablet la columna. */
    val hayFichas: Boolean = false,
)

/**
 * Arma el plano del POS a partir de las mesas (`/tables`) y del plano (`/floor-plan`) — spec 2026-10-09 §4.2-4.3.
 * Puro y sin Android. Espejo exacto: avoqado-ios `Tables/FloorLayout.swift`.
 */
object FloorLayoutBuilder {
    const val SIN_AREA_KEY = "__sin_area__"
    const val SIN_AREA_TITLE = "Sin área"
    const val SIN_MESA_KEY = "__sin_mesa__"
    const val SIN_MESA_TITLE = "Sin mesa"

    private val porNombre: Collator get() = Collator.getInstance(Locale("es")).apply { strength = Collator.SECONDARY }

    /**
     * Orden natural de las mesas en la lista (sin plano) y en «sin acomodar»: «Mesa 2» antes que «Mesa 10». El SERVIDOR
     * las manda por `number` como texto («1, 10, 2»). Los tramos de dígitos se comparan como números y el resto con el
     * Collator español (sin mayúsculas ni acentos); empate por id. Con plano manda la posición: esto no lo toca.
     */
    /** «Mesa 2» antes que «Mesa 10». También lo usan las listas que eligen otra mesa (mover, fusionar: D7, 27-nov). */
    fun ordenNatural(): Comparator<DiningTable> {
        val texto = porNombre
        val tramos = Regex("\\d+|\\D+")
        val numero = { a: String, b: String ->
            val x = a.trimStart('0')
            val y = b.trimStart('0')
            if (x.length != y.length) x.length.compareTo(y.length) else x.compareTo(y)
        }
        return Comparator<DiningTable> { a, b ->
            val ta = tramos.findAll(a.number).map { it.value }.toList()
            val tb = tramos.findAll(b.number).map { it.value }.toList()
            for (i in 0 until minOf(ta.size, tb.size)) {
                val ambosNumeros = ta[i][0] in '0'..'9' && tb[i][0] in '0'..'9'
                val c = if (ambosNumeros) numero(ta[i], tb[i]) else texto.compare(ta[i], tb[i])
                if (c != 0) return@Comparator c
            }
            ta.size.compareTo(tb.size)
        }.thenBy { it.id }
    }

    private data class AreaInfo(val id: String, val name: String, val floorShape: String?, val sortOrder: Int)

    /**
     * Áreas en el orden del dueño: `sortOrder`, empate por nombre como el dashboard (`localeCompare(b, 'es')`: collation
     * en español sin distinguir mayúsculas, enmienda A1), luego id. Sin plano: de las mesas.
     */
    private fun areasOf(tables: List<DiningTable>, plan: FloorPlanPayload?): List<FloorTab> {
        val areas = if (plan != null) {
            plan.areas.map { AreaInfo(it.id, it.name, it.floorShape, it.sortOrder) }
        } else {
            tables.mapNotNull { t -> t.areaId?.let { AreaInfo(it, t.areaName ?: "Área", t.areaFloorShape, t.areaSortOrder ?: 0) } }
                .distinctBy { it.id }
        }
        return areas
            .sortedWith(compareBy<AreaInfo> { it.sortOrder }.thenBy(porNombre) { it.name }.thenBy { it.id })
            .map { FloorTab(it.id, it.name, it.floorShape) }
    }

    /**
     * `tablesFloorPlanVersion`: la versión del plano que anunciaron las mesas (`/tables`). Si el plano guardado es OTRO
     * (llegaron las mesas y falló `/floor-plan`), está atrasado: pestañas, orden y forma salen de las mesas, y sólo se
     * dibujan los elementos de áreas que siguen existiendo. Nunca mesas nuevas sobre un área vieja (auditoría Codex C6). Una versión ausente —el servidor no pudo
     * calcularla— no confirma el plano guardado: camino atrasado.
     */
    fun build(todas: List<DiningTable>, plan: FloorPlanPayload?, tablesFloorPlanVersion: String? = null): FloorLayout {
        // Las fichas de barra no se dibujan ni se acomodan: sus cuentas van a «Sin mesa».
        val (fichas, tables) = todas.partition { it.isTabSlot }
        val planAlDia = plan != null && plan.floorPlanVersion == tablesFloorPlanVersion
        val areas = areasOf(tables, plan.takeIf { planAlDia })
        val areaIds = areas.map { it.key }.toSet()
        val elements = when {
            plan == null -> emptyList()
            planAlDia -> plan.elements
            // Atrasado: sólo los de un área que sigue existiendo Y con la misma forma que anuncian las mesas; si la forma
            // cambió, sus coordenadas 0–1 viejas caerían en otro lugar (enmienda A6).
            else -> {
                val formaGuardada = plan.areas.associate { it.id to FloorGeometry.gridOf(it.floorShape) }
                val formaDeLasMesas = areas.associate { it.key to FloorGeometry.gridOf(it.floorShape) }
                plan.elements.filter { it.areaId != null && it.areaId in areaIds && formaGuardada[it.areaId] == formaDeLasMesas[it.areaId] }
            }
        }
        val sinArea = FloorTab(SIN_AREA_KEY, SIN_AREA_TITLE, null)

        // Tablet: «Sin área» sólo si hay mesas con posición y sin área (o elementos y ninguna área donde ponerlos).
        val needsSinArea = tables.any { it.hasPosition && it.areaId == null } || (areas.isEmpty() && elements.isNotEmpty())
        val tabs = if (needsSinArea) areas + sinArea else areas
        val shapeOf = tabs.associate { it.key to it.floorShape }

        val placed = linkedMapOf<String, MutableList<PlacedTable>>()
        val unplaced = mutableListOf<DiningTable>()
        tables.forEach { t ->
            val key = when {
                !t.hasPosition -> null
                t.areaId == null -> SIN_AREA_KEY
                t.areaId in areaIds -> t.areaId
                else -> null
            }
            if (key == null) {
                unplaced += t
                return@forEach
            }
            val g = FloorGeometry.gridOf(shapeOf[key])
            val size = FloorGeometry.tableSize(t.shape, t.capacity, t.width, t.height, g)
            // Una mesa heredada en el borde se mete al lienzo (sin reacomodar): regla de `placeTable` del dashboard (S3).
            // La redonda es un círculo: diámetro × diámetro a cualquier giro (`tableExtent` del dashboard, Codex C2).
            val e = if (t.shape == "ROUND") size else FloorGeometry.rotatedExtent(size.w, size.h, t.rotation)
            // `positionX/Y` son Float: 0.525f llega como 0.52499997… y daría 20.999999. Redondeado primero a 6 decimales
            // cae exacto, como en iOS y el dashboard (enmienda A5).
            placed.getOrPut(key) { mutableListOf() } += PlacedTable(
                table = t,
                // `min(max())` y no `coerceIn`: una mesa que ya girada no cabe (sólo puede venir de la PAX) no tumba la
                // pantalla con un rango vacío; queda pegada a la orilla, como el `clamp` del dashboard y iOS.
                cx = (FloorGeometry.round6(t.positionX!!.toDouble()) * g.cols).let { min(max(FloorGeometry.round6(it), e.w / 2), g.cols - e.w / 2) },
                cy = (FloorGeometry.round6(t.positionY!!.toDouble()) * g.rows).let { min(max(FloorGeometry.round6(it), e.h / 2), g.rows - e.h / 2) },
                w = size.w,
                h = size.h,
                rotation = t.rotation,
            )
        }

        // Un elemento sin área (o con un área borrada) cae en la primera pestaña, como en el dashboard. Con el plano
        // truncado (overLimit), uno de un área que el tope cortó se omite: no es de la primera (enmienda A3).
        val elementsByTab = linkedMapOf<String, MutableList<FloorGeometry.CellElement>>()
        val firstKey = tabs.firstOrNull()?.key
        if (firstKey != null) {
            elements.forEach { e ->
                val key = when {
                    e.areaId != null && e.areaId in areaIds -> e.areaId
                    e.areaId != null && plan?.overLimit == true -> return@forEach
                    else -> firstKey
                }
                elementsByTab.getOrPut(key) { mutableListOf() } += FloorGeometry.elementToCells(e, FloorGeometry.gridOf(shapeOf[key]))
            }
        }

        // Teléfono (y tablet sin plano): las mismas áreas; lo que no tiene un área conocida va a «Sin área».
        val listKey = { t: DiningTable -> if (t.areaId != null && t.areaId in areaIds) t.areaId else SIN_AREA_KEY }
        val listTabs = (if (tables.any { listKey(it) == SIN_AREA_KEY }) areas + sinArea else areas) +
            listOfNotNull(FloorTab(SIN_MESA_KEY, SIN_MESA_TITLE, null).takeIf { fichas.isNotEmpty() })
        val cuentasSinMesa = fichas
            .flatMap { f -> f.openOrders.ifEmpty { listOfNotNull(f.primaryCheck) }.map { c -> f.soloLaCuenta(c) to c } }
            // La más antigua primero; las provisionales (sin hora del servidor) al final.
            .sortedWith(compareBy<Pair<DiningTable, com.avoqado.pos.tables.data.OpenCheckSummary>> { it.second.createdAt == null }
                .thenBy { it.second.createdAt }.thenBy { it.second.orderNumber })

        return FloorLayout(
            tabs = tabs,
            listTabs = listTabs,
            placedByTab = placed,
            elementsByTab = elementsByTab,
            listByTab = tables.sortedWith(ordenNatural()).groupBy(listKey),
            unplaced = unplaced.sortedWith(ordenNatural()),
            hasPlan = tables.any { it.hasPosition } || elements.isNotEmpty(),
            overLimit = plan?.overLimit == true,
            cuentasSinMesa = cuentasSinMesa,
            hayFichas = fichas.isNotEmpty(),
        )
    }

    /** La pestaña recordada si todavía existe; si no, la primera. */
    fun pickActiveTab(tabs: List<FloorTab>, remembered: String?): String? =
        tabs.firstOrNull { it.key == remembered }?.key ?: tabs.firstOrNull()?.key

    /** «Mesa 7, ocupada, 12 minutos» — lo que dice un lector de pantalla al tocar una mesa (spec §4.2). */
    fun tableAccessibilityLabel(table: DiningTable, nowMs: Long, ajuste: TableTimeColors? = null): String {
        val base = etiquetaDeMesa(table.number)
        return when {
            table.isOccupied -> {
                val detalle = if (table.openOrders.size > 1) {
                    "${table.openOrders.size} cuentas"
                } else {
                    minutesSince(cuentaMasVieja(table)?.let(::horaDeApertura), nowMs)?.let { durationText(it) }
                }
                // Colores de mesa por tiempo: el lector de pantalla dice el umbral que ya pasó (el color no se oye).
                val umbral = when (nivelDeEspera(table, ajuste, nowMs)) {
                    NivelDeEspera.ROJO -> "más de ${ajuste?.redMinutes} minutos"
                    NivelDeEspera.NARANJA -> "más de ${ajuste?.orangeMinutes} minutos"
                    NivelDeEspera.NORMAL -> null
                }
                listOfNotNull(base, "ocupada", detalle, umbral).joinToString(", ")
            }
            table.isReserved -> "$base, reservada"
            table.capacity > 0 -> "$base, libre, ${table.capacity} ${if (table.capacity == 1) "persona" else "personas"}"
            else -> "$base, libre"
        }
    }

    fun minutesSince(iso: String?, nowMs: Long): Int? {
        val startMs = epochMillis(iso) ?: return null
        return ((nowMs - startMs).coerceAtLeast(0L) / 60_000L).toInt()
    }

    fun epochMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(iso).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }

    fun durationText(minutes: Int): String {
        fun plural(n: Int, uno: String, varios: String) = "$n ${if (n == 1) uno else varios}"
        if (minutes < 60) return plural(minutes, "minuto", "minutos")
        if (minutes < 24 * 60) {
            val horas = plural(minutes / 60, "hora", "horas")
            val resto = minutes % 60
            return if (resto == 0) horas else "$horas y ${plural(resto, "minuto", "minutos")}"
        }
        return plural(minutes / (24 * 60), "día", "días")
    }
}
