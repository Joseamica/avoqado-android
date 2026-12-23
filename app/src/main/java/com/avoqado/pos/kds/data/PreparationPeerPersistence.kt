package com.avoqado.pos.kds.data

import androidx.room.withTransaction
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.kds.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** hz:74e85c6b:D2: lo que una comanda vive en la pantalla (12 h); un avance más viejo ya no espera a su producto. */
internal const val VENTANA_DE_RECIBOS_MS = 12L * 60 * 60 * 1_000

internal fun prefijoDeRecibos(venueId: String) = "preparation:$venueId:receipt:"

/**
 * hz:74e85c6b:D2: los avances de otros aparatos recibidos hace poco, por producto (`stableKey`). Uno ilegible se salta. Con [folio], sólo los
 * de esa comanda: poner al día una pantalla los pide comanda por comanda, y en una noche se juntan miles (Codex código r1 #6).
 */
internal suspend fun CachedPayloadDao.recibosPorProducto(venueId: String, ahora: Long = System.currentTimeMillis(),
    folio: String? = null): Map<String, List<PreparationPeerProgress>> =
    recibosDePreparacion(venueId, prefijoDeRecibos(venueId), ahora - VENTANA_DE_RECIBOS_MS, folio?.let { "\"sourceKey\":" + JsonPrimitive(it) }.orEmpty())
        .mapNotNull { runCatching { PreparationPeerProtocol.json.decodeFromString<PreparationPeerProgress>(it.json) }.getOrNull() }
        .flatMap { recibo -> recibo.items.map { it.stableKey to recibo } }.groupBy({ it.first }, { it.second })

/** One SQLite transaction for all known products and the receipt, before the transport may acknowledge. */
class PreparationPeerPersistence(private val database: AvoqadoDatabase) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Guarda SIEMPRE el recibo y contesta cuántos productos de ESTE aparato cambió (0 = nada que repintar ni que avisar). hz:74e85c6b:D2:
     * el avance de un producto que aquí todavía no está, o al que le falta otro anterior, espera en su recibo y se aplica al embonar
     * ([conciliar]); antes se contestaba «recibido» y se tiraba. Lo que contradice lo guardado sigue siendo un error, sin recibo.
     */
    suspend fun receive(command: PreparationPeerProgress): Int {
        command.validate()
        val cache = database.cachedPayloadDao()
        return database.withTransaction {
            val capability = cache.get("preparation_capabilities:${command.venueId}")
                ?.takeIf { it.venueId == command.venueId }
                ?.let { json.decodeFromString<PreparationCapabilities>(it.json) }
            check(capability?.version == 1 && capability.enabled) { "Conecta para confirmar preparación por producto" }
            check(command.version == 1 || capability.urgencyVersion == 1) { "Conecta para confirmar los avisos urgentes" }
            val receiptKey = prefijoDeRecibos(command.venueId) + command.deliveryId
            val previous = cache.get(receiptKey)?.let { json.decodeFromString<PreparationPeerProgress>(it.json) }
            if (previous != null) {
                check(previous.copy(phase = "ACTION") == command.copy(phase = "ACTION")) { "Esta acción ya tiene otro contenido" }
                // El mismo aviso otra vez, o su «ACTION» que llega cuando aquí ya se sabe cómo terminó: recibido.
                if (previous.phase == command.phase || command.phase == "ACTION") return@withTransaction 0
                check(previous.phase == "ACTION") { "Esta acción ya tiene una resolución diferente" }
            }
            val ahora = System.currentTimeMillis()
            val saved = cache.preparationSnapshots(command.venueId, command.items.map { "preparation:${command.venueId}:${it.stableKey}" })
                .associateBy { it.cacheKey }
            val recibos = if (saved.isEmpty()) emptyMap() else cache.recibosPorProducto(command.venueId, ahora)
            val cambiadas = command.items.mapNotNull { item ->
                val photo = saved["preparation:${command.venueId}:${item.stableKey}"] ?: return@mapNotNull null
                val local = json.decodeFromString<PreparationLocalLine>(photo.json)
                check(local.base.unavailableReason == null) { "Revisa la ronda antes de recibir su avance" }
                // hz:fb02e3e1:D8: también uno SIN confirmar. El SERVIDOR ya pasó esa revisión: o es este mismo avance, que esta pantalla leyó
                // de él antes que por el WiFi, o ganó otro y su rechazo le llega a quien lo hizo. En los dos casos aquí ya está lo más nuevo.
                val yaContado = command.phase != "REJECTED" && local.base.preparationRevision > item.expectedRevision
                val adelantado = command.phase != "REJECTED" &&
                    runCatching { local.projected().preparationRevision < item.expectedRevision }.getOrDefault(false)
                val aplicada = if (yaContado || adelantado) local else applyPreparationPeerProgress(local, item, command)
                val corrected = conciliar(aplicada, recibos[item.stableKey].orEmpty().filterNot { it.deliveryId == command.deliveryId } + command)
                if (corrected == local) null
                else photo.copy(json = json.encodeToString(PreparationLocalLine.serializer(), corrected), updatedAt = ahora)
            }
            cache.upsertAll(cambiadas + CachedPayloadEntity(receiptKey, command.venueId,
                json.encodeToString(PreparationPeerProgress.serializer(), command), ahora))
            cambiadas.size
        }
    }

    /**
     * hz:74e85c6b:D2 (Codex código r1 #1 y r2 #1): ¿[command] ya está en TODOS sus productos? [receive] también guarda el que espera a su producto
     * o a un avance anterior, y el que contradice al que quedó: ésos están recibidos, pero la cocina no ve lo que dicen. Está si aplicarlo otra
     * vez no cambia nada, o si el SERVIDOR ya lo sumó a lo confirmado; y si lo que se pinta llega hasta él: uno al que le rechazaron el anterior
     * sigue guardado, pero no se ve (r3 #4). Sin confirmar también está si lo del SERVIDOR es justo lo que ese avance deja: esta pantalla lo leyó
     * de él antes que por el WiFi (hz:fb02e3e1:D8). Si ya va más adelante, o si es «Liberar» sólo una parte (otra caja pudo liberar la suya, como en
     * [convergen]), no se sabe si es éste: hasta que venga confirmado.
     */
    suspend fun aplicado(command: PreparationPeerProgress): Boolean {
        val filas = database.cachedPayloadDao().preparationSnapshots(command.venueId, command.items.map { "preparation:${command.venueId}:${it.stableKey}" })
            .associateBy { it.cacheKey }
        return command.items.all { item ->
            val fila = filas["preparation:${command.venueId}:${item.stableKey}"] ?: return@all false
            runCatching {
                val linea = json.decodeFromString<PreparationLocalLine>(fila.json)
                val loDejoAsi = command.phase != "REJECTED" && linea.base.preparationRevision == item.expectedRevision + 1 &&
                    linea.base.preparation == item.before.move(command.action, command.quantity, command.from, command.reason, command.intentId) &&
                    (command.action != PreparationAction.RELEASE || linea.base.preparation.HELD == 0)
                (command.phase == "REJECTED" || linea.hastaDondeEncadena().preparationRevision > item.expectedRevision) &&
                    (loDejoAsi || command.phase == "ACKED" && linea.base.preparationRevision > item.expectedRevision ||
                        applyPreparationPeerProgress(linea, item, command) == linea)
            }.getOrDefault(false)
        }
    }
}
