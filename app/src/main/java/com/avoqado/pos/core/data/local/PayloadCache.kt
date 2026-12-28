package com.avoqado.pos.core.data.local

import android.util.Log
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Offline-first (Corte A): fachada string-based sobre `cached_payloads`.
 * Los repositorios serializan/deserializan con SU propio kotlinx Json (mismas
 * opciones que usan para la red), así el cache nunca diverge del parser real.
 *
 * Regla de uso (patrón cache-first):
 * 1. Al arrancar/antes del fetch: si el estado está vacío, hidratar del cache.
 * 2. En cada fetch exitoso: `save()` el payload crudo.
 * 3. En fetch fallido: el estado hidratado del cache se queda — nunca se borra
 *    por un error de red.
 */
@Singleton
class PayloadCache @Inject constructor(
    private val dao: CachedPayloadDao,
) {
    data class Cached(val json: String, val updatedAt: Long) {
        val ageMinutes: Long get() = (System.currentTimeMillis() - updatedAt) / 60_000L
    }

    suspend fun load(type: String, venueId: String): Cached? = runCatching {
        loadDurable(type, venueId)
    }.onFailure { Log.e(TAG, "❌ load $type falló: ${it.message}") }.getOrNull()

    /** Como [load], pero LANZA si la lectura falla: aquí `null` es sólo «no hay nada guardado». */
    suspend fun loadDurable(type: String, venueId: String): Cached? =
        dao.get(key(type, venueId))?.let { Cached(it.json, it.updatedAt) }

    suspend fun save(type: String, venueId: String, json: String) {
        runCatching { saveDurable(type, venueId, json) }
            .onFailure { Log.e(TAG, "❌ save $type falló: ${it.message}") }
    }

    /** A local mutation must be on disk before the caller lets the user continue. */
    suspend fun saveDurable(type: String, venueId: String, json: String) {
        dao.upsert(fila(type, venueId, json))
    }

    /** La fila que [saveDurable] escribiría, para guardarla dentro de otra transacción (D16: con su `OPEN_TABLE`). */
    fun fila(type: String, venueId: String, json: String) = CachedPayloadEntity(key(type, venueId), venueId, json, System.currentTimeMillis())

    /** Al cambiar de venue no arrastramos catálogo ajeno. */
    suspend fun pruneOtherVenues(venueId: String) {
        runCatching { dao.deleteOtherVenues(venueId) }
    }

    /**
     * Soltar UN payload porque el server dijo que ya no le toca a este local.
     *
     * 🔴 NO se llama nunca por un error de red — ahí el cache es justo lo que
     * salva la operación (regla 3 de arriba). Sólo ante una negativa EXPLÍCITA
     * y clasificada del server, como el 403 con `featureCode` del upsell.
     */
    suspend fun clear(type: String, venueId: String) {
        runCatching { dao.delete(key(type, venueId)) }
            .onFailure { Log.e(TAG, "❌ clear $type falló: ${it.message}") }
    }

    private fun key(type: String, venueId: String) = "$type:$venueId"

    companion object {
        private const val TAG = "PayloadCache"

        // Tipos conocidos (Corte A)
        const val TYPE_PRODUCTS = "products"

        /** hz:3d4be3d8:D3: los descuentos que la caja pone sola; aparte de los productos, que se reescriben con cada venta sin red. */
        const val TYPE_AUTOMATICOS = "automaticos_de_caja"
        const val TYPE_TABLES = "tables"
        const val TYPE_MENUS = "menus"
        const val TYPE_PRINT_CONFIG = "print_config"
        const val TYPE_AREA_TICKET_SETTINGS = "area_ticket_settings"

        /** Plano en el POS (spec 2026-10-09 §4.1). Mismo nombre que iOS `CachedPayloadStore.typeFloorPlan`. */
        const val TYPE_FLOOR_PLAN = "floor_plan"

        /** D12: copia de las cuentas abiertas de «Pedidos», para cobrarlas en efectivo sin red (`orders.data.CopiaDeCuentas`). */
        const val TYPE_COPIA_DE_PEDIDOS = "copia_de_pedidos"

        /** D12: las cuentas que abrió ESTE aparato, por sucursal (`orders.data.CuentasAbiertasAqui`). */
        const val TYPE_CUENTAS_ABIERTAS_AQUI = "cuentas_abiertas_aqui"

        /** D39 (Codex r5 #1): las cuentas a las que ESTE aparato les mandó un canje de puntos; sin red no se cobran (`CuentasAbiertasAqui.tieneCanje`). */
        const val TYPE_CUENTAS_CON_CANJE_AQUI = "cuentas_con_canje_aqui"

        /** D12 · Opción D: el registro de la caja DUEÑA de cada cuenta que abrió (`core.data.lan.DuenoDeCuentas`). */
        const val TYPE_REGISTRO_DE_CUENTAS = "registro_de_cuentas"

        /** D12 · Opción D: quién abrió cada cuenta ajena y los avisos «cobrada»/«suelta» pendientes (`core.data.lan.CuentasEntreCajas`). */
        const val TYPE_CUENTAS_ENTRE_CAJAS = "cuentas_entre_cajas"

        /** D12 · tubería: las cajas que NSD resolvió en la sucursal, para seguir hablándoles por TCP si NSD las pierde (`core.data.lan.CajasRecordadas`). */
        const val TYPE_CAJAS_RECORDADAS = "cajas_recordadas"

        /** hz:c17d3715:D1: el nombre de las cuentas que ya salieron del plano con algo por subir o por revisar (`TableServiceRepository`). */
        const val TYPE_NOMBRES_POR_REVISAR = "nombres_por_revisar"

        /** D12 · tubería, ronda 1: el último puerto propio en la sucursal, para que las otras cajas lo sigan encontrando tras reiniciar la app. */
        const val TYPE_PUERTO_PROPIO = "puerto_propio"
    }
}
